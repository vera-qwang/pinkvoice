import AVFoundation
import Foundation
import PinkVoiceCore

/// 回放播放器：把刚才录的那几秒再播一遍。
///
/// ## 为什么回放时图形要跟着走
///
/// 回放的目的就是**对比**「我刚才唱的」和「现在听到的」。
/// 如果回放期间曲线还在显示实时麦克风里的东西，那对比就没意义了 ——
/// 耳朵在听回放，眼睛看的是实时信号，两边对不上。
///
/// 所以回放期间，分析要喂**正在播放的那一段**。
/// Android 版特意做过这件事（见 `VoiceEngine` 的回放支路）。
///
/// ## 延迟对齐
///
/// 耳朵听到回放的声音，比曲线上的位置**晚一点** ——
/// 蓝牙耳机尤其明显（Android 版实测 378–410 ms）。
///
/// Android 版用 `AudioTrack.getTimestamp()` 测这个延迟并自动补偿，
/// iOS 没有等价 API（`AVAudioSession.outputLatency` 只是估算）。
/// 所以 iOS 的「视觉对齐」是**估计值**，界面上要如实标注。
final class ReplayPlayer {

    /// 引擎。
    private let engine: AVAudioEngine

    /// 播放器节点。
    private let player = AVAudioPlayerNode()

    /// 共享核心的回放门面（录音缓冲 + 快照 + 进度）。
    ///
    /// ## 为什么要传容量
    ///
    /// Kotlin 的 `ReplayBridge(capacityBytes = 48_000 * 2 * 30)` 有默认值，
    /// 但**默认值跨语言就没了** —— Swift 侧只有 `init(capacityBytes:)`。
    /// 写 `ReplayBridge()` 会报 `'init()' is unavailable`。
    ///
    /// 这里传的就是 Kotlin 那边的默认值：48 kHz × 2 字节 × 30 秒。
    private let bridge = ReplayBridge(capacityBytes: 48_000 * 2 * 30)

    /// 解码用的缓冲。
    private var decodeBuffer = [Float](repeating: 0, count: 8192)

    /// **回放的定时泵**。
    ///
    /// ## 为什么必须有它
    ///
    /// `pump()` 原本只从输入 tap 里被调用（`AudioEngine.handle`）——
    /// 靠"每来一块采集数据就喂同样多的回放数据"来控制节奏。
    ///
    /// 但回放现在走 `.playback` 模式（媒体通道），**没有 tap**，
    /// 于是没人调 `pump` → 播放器一直是空的（真机实测：
    /// `replay start: playerPlaying=N` 之后再无 `pump` 日志，完全没有声音）。
    ///
    /// 所以回放期间用自己的定时器按实时节奏喂数据。
    private var pumpTimer: DispatchSourceTimer?

    /// 泵专用串行队列（不占主线程，也不和音频线程抢锁）。
    private let pumpQueue = DispatchQueue(label: "pinkvoice.replay.pump", qos: .userInitiated)

    /// 播放器控制队列（`play` / `stop` 都走它）。
    ///
    /// ## 为什么不在主线程直接调
    ///
    /// `AVAudioPlayerNode.stop()` 会**同步**到播放器的命令队列，
    /// 而那个队列在等音频渲染线程。回放进行中点「停止监听」时，
    /// 如果渲染线程恰好不响应，**主线程就会死等** ——
    /// 真机实测过（间歇性的「卡住」，复现不了就是这个原因）。
    ///
    /// 放到串行队列：既不冻界面，又保证 play/stop 的先后不乱
    /// （串行队列 = FIFO）。
    private let controlQueue = DispatchQueue(label: "pinkvoice.replay.control")

    /// 峰值限幅器（归一化增益之后的保护）。
    private var limiter = PeakLimiter()

    /// 本次回放快照的总帧数（= `beginReplay` 返回的字节数 / 2，PCM16 单声道）。
    ///
    /// 用在尾部淡出上 —— 需要在读到末尾之前就知道「总共多长」。
    private var snapshotFrames = 0

    /// 已经交给播放器的帧数（在快照里的位置，用来定位开头 / 结尾的淡入淡出）。
    private var fedFrames = 0

    /// 回放首尾的淡入淡出长度（帧）。48 kHz 下 480 = 10 ms。
    ///
    /// 快照是从录音环里**任意位置**切出来的（`trimRecording` 按秒裁），
    /// 首尾样本几乎不可能刚好是 0。播放器从静音直接跳进这个样本、
    /// 或者播到最后一个样本直接断掉，听起来就是一声轻「咔」（直流跳变）。
    /// 10 ms 的线性淡入淡出把这步跳变抹掉，人耳基本听不出。
    ///
    /// **只作用于播放** —— 喂曲线的 `replaySamples` 是前面拷的原始样本，
    /// 不受影响。
    private static let edgeFadeFrames = 480

    // ## 这里曾经有过「响度归一化」
    //
    // 以前回放会按录音的峰值归一化到固定电平（`targetPeak`），
    // 增益夹在 [4×, 40×]。后来为了避免「长期贴限幅器 → 削波失真」删掉了，
    // 换成现在的「**录音原样 × 音量**」。
    //
    // 代价是：录音本身有多响，回放就有多响 ——
    // 真机实测（iPhone 15 Pro Max / 内置麦 / `.voiceChat`）：
    // 安静地唱一句，录音快照只有 **peak 0.0223 / rms 0.0055**（-33 / -45 dBFS），
    // 远不是注释里假设的「AGC 拉到 -20 dBFS」。
    //
    // 扬声器偏小的问题现在由 [outputBoost] 单独补（只补扬声器），
    // 而不是把归一化整个搬回来 —— 那会把耳机路径也一起弄响。


    /// 总增益上限（16 倍 ≈ **+24 dB**）。
    ///
    /// 滑块最多 4 倍（`VoiceProcessingChain.maxGain`）× 扬声器补偿 2.5 倍
    /// = 10 倍，离上限还有余量。
    ///
    /// ## 为什么要有上限
    ///
    /// 录音本身可能已经很响（凑近麦克风唱能到 -12 dBFS），
    /// 再乘上去就削顶了 —— 限幅器会一直按着，听感就是「压扁」。
    /// 上限只是兜底：正常情况下碰不到它。
    private static let maxTotalGain: Float = 16

    /// 回放音量（0..1）。跟着主界面的「音量」滑块走。
    ///
    /// 之前回放**完全不听**这个滑块：调到 20% 点回放还是 100%。
    var volume: Float = 1.0 {
        didSet { player.volume = max(0, min(1, volume)) }
    }

    /// 超过 100% 的软件增益（并进归一化那一乘，见 `pump`）。
    private var softwareGain: Float {
        max(1, min(VoiceProcessingChain.maxGain, volume))
    }

    /// 输出路径补偿增益（扬声器用）。
    ///
    /// ## 为什么需要
    ///
    /// 手机**内置扬声器**的声压比耳机的同一副耳朵低一截
    /// （同样数字电平下差 8–10 dB）——
    /// 耳机听着「正合适」的时候，外放就是「有点小」。
    ///
    /// 用**数字增益**补这一段，耳机路径不补（那里本来就合适）。
    ///
    /// ## 真机实测（iPhone 15 Pro Max / 外放 / 系统音量 0.55）
    ///
    /// ```
    /// replay snapshot peak=0.0333 rms=0.0048 crest=16.7 dB
    /// pump vol=100% in=0.0459 outPeak=0.0174 outRms=-35.2 dBFS   （补偿 2.5 倍时）
    /// ```
    ///
    /// 回放是「录音原样 × 音量」，滑块在 100% 时增益就是 1.0 ——
    /// 加上扬声器那 8–10 dB 的声压差，外放就明显偏小。
    ///
    /// 倍数是按用户的耳朵定的：2.5 倍（+8 dB）时评价「差不多合适，稍微有点小」，
    /// 于是调到 **3.5 倍（+11 dB）**。
    ///
    /// 由模型在 `startReplay` 时按当前输出设置（见 `outputDevice`）。
    var outputBoost: Float = 1

    /// 播放用的 PCM 缓冲池。
    ///
    /// ## 为什么是池，不是一个复用的 buffer
    ///
    /// `scheduleBuffer` 只是**排队** —— buffer 里的内容要等播到它才读。
    /// 如果反复用同一个 buffer：上一块还没播完就被下一块的内容覆盖了，
    /// 回放听起来就是**断续、串音**。
    ///
    /// 所以用池：拿一块、填好、排出去；播完（completion）再还回来。
    private var pool: [AVAudioPCMBuffer] = []

    /// 池子大小（8 块 ≈ 340 ms，够扛调度抖动）。
    ///
    /// ## 为什么是 8 而不是 4
    ///
    /// 一块采集数据可能要拆成多块排出去（见 [pump]），
    /// 每块都得**在池子里等着** —— 池子太小就拿不到第二块，
    /// 那块数据就丢了（听起来是断断续续的）。
    private let poolSize = 8

    /// 每块的帧数上限。
    ///
    /// ## 为什么是 8192 而不是 4096
    ///
    /// **必须装得下一整块采集数据**。
    ///
    /// 实测（模拟器）：输入 tap 给的是 **4800 帧**一块 ——
    /// 比 4096 还大。于是每块都有 704 帧被丢掉，
    /// 听起来就是**断断续续的**。
    ///
    /// （真机上是 2048 帧一块，所以真机没这个问题 ——
    ///  但 tap 的块大小只是**建议**，不保证被遵守，
    ///  所以缓冲要按「比可能的最大块还大」来配。）
    private let maxFramesPerBuffer = 8192

    /// 格式。
    private let format: AVAudioFormat

    /// 锁。
    private let lock = NSLock()

    /// 正在回放。
    ///
    /// **只在锁里面读写** —— 音频线程会改它（回放自己播完时），
    /// 主线程要用就走 [isReplayingNow]。
    private(set) var isPlaying = false

    /// 正在回放吗（**线程安全**的读法）。
    ///
    /// 音频线程会在回放播完时把它改成 false（见 `finishOnAudioThread`），
    /// 主线程 30 Hz 对一次账（界面上的「■ 停止」要变回「▶ 回放」）。
    var isReplayingNow: Bool {
        lock.lock()
        defer { lock.unlock() }
        return isPlaying
    }

    /// 回放进度（0...1），按播放器**已经渲染**的帧数计算。
    ///
    /// 不用 `fedFrames`：它是“已经排给播放器”的位置，会比耳朵听到的
    /// 早一段队列延迟。`AVAudioPlayerNode.playerTime(forNodeTime:)`
    /// 给的是音频线程当前播放到的帧，跟着实际播放走。
    var playbackProgress: Double {
        lock.lock()
        let playing = isPlaying
        let total = snapshotFrames
        lock.unlock()
        guard playing, total > 0 else { return 0 }

        guard let renderTime = player.lastRenderTime,
              renderTime.isSampleTimeValid,
              let playerTime = player.playerTime(forNodeTime: renderTime),
              playerTime.sampleRate > 0 else {
            // 引擎还没跑起来时播放器时间不可用——游标先停在起点。
            return 0
        }

        let playedFrames = Double(playerTime.sampleTime)
            * AudioSession.sampleRate / playerTime.sampleRate
        return min(1, max(0, playedFrames / Double(total)))
    }

    /// 这次快照实际包含的音频时长（秒）。
    /// 游标要从“实际录音在窗口里的起点”开始画，而不是整条轴的最左边。
    var snapshotDuration: Double {
        lock.lock()
        let frames = snapshotFrames
        lock.unlock()
        return Double(frames) / AudioSession.sampleRate
    }

    /// 播放器被停过几次（**测试用**）。
    ///
    /// 存在的理由：死锁那个 bug 的根是「在音频线程上停了播放器」，
    /// 而死锁**只在音频渲染线程上**才复现 ——
    /// 单测跑在主线程上，调用 `player.stop()` 不会死锁。
    ///
    /// 所以用这个计数来守住那条不变量：
    /// **泵送路径不能停播放器**。
    private(set) var playerStopCount = 0

    /// 池子里还剩几块（**测试/诊断用**）。
    ///
    /// 池子空了 = 数据要丢（听起来是断断续续的）——
    /// 是个很直接的第一手证据。
    var poolCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return pool.count
    }

    /// 累计排给播放器的帧数（**测试用**）。
    ///
    /// 用来守住「**一块装不下要排多块**」：
    /// 采集块比缓冲大的时候，多出来的部分以前是被**悄悄丢掉**的 ——
    /// 听起来是断断续续的，而且曲线跟声音对不上。
    private(set) var scheduledFrames = 0

    /// 累计排给播放器的**块数**（**测试用**）。
    ///
    /// 用来守住「**一整块采集数据要装进一块缓冲**」：
    /// 缓冲容量配小了（4096 帧）而采集块是 4800 帧时，
    /// 每块都得拆成两块排，池子不够就丢尾巴 —— 断断续续。
    ///
    /// 现在缓冲是 8192 帧，采集块（实测最大 4800 帧）**一块就够**。
    private(set) var scheduledBufferCount = 0


    /// 回放时喂给分析的信号（Swift 侧在采集回调里优先用它）。
    ///
    /// 回放期间麦克风还在开（用户可能继续唱），
    /// 但**分析要看回放的内容**，所以这里给出一个「优先源」。
    private var replaySamples: [Float] = []
    private var replaySampleCount = 0

    /// 初始化。
    init(engine: AVAudioEngine) {
        self.engine = engine
        self.format = AVAudioFormat(
            standardFormatWithSampleRate: AudioSession.sampleRate,
            channels: 1
        )!
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
    }

    /// 共享核心的回放门面（Swift 侧用不到，但测试要用）。
    var core: ReplayBridge { bridge }

    /// 录音（每次采集回调都喂）。
    ///
    /// ## 跨语言的开销
    ///
    /// Kotlin 那边要的是 `FloatArray`（Swift 侧是 `KotlinFloatArray`），
    /// 只能逐个 `set(index:value:)` —— 每次调用传的是普通 C `float`
    /// （不是装箱的 `NSNumber`），大约 20 ns。
    /// 48 kHz 下是 0.2% CPU，可以接受。
    ///
    /// 为了不每次都分配，Kotlin 数组**复用同一个** ——
    /// 它的容量在 `prepare()` 里定好（够装一块采集数据）。
    func record(_ samples: [Float], count: Int) {
        guard count > 0 else { return }
        let n = min(count, samples.count)
        let kotlinArray = kotlinInputBuffer(count: n)
        for i in 0..<n {
            kotlinArray.set(index: Int32(i), value: samples[i])
        }
        bridge.record(samples: kotlinArray, count: Int32(n))
    }

    /// 录音用的 Kotlin 数组（复用，容量只增不减）。
    private var kotlinInput: KotlinFloatArray?

    /// 拿到（必要时扩容）录音用的 Kotlin 数组。
    private func kotlinInputBuffer(count: Int) -> KotlinFloatArray {
        if let existing = kotlinInput, Int(existing.size) >= count {
            return existing
        }
        let created = KotlinFloatArray(size: Int32(count))
        kotlinInput = created
        return created
    }

    /// 开始回放最近 [seconds] 秒。
    ///
    /// - Returns: 成功返回 true；没录到声音返回 false。
    @discardableResult
    func start(seconds: Int, reuseSnapshot: Bool = false) -> Bool {
        lock.lock()
        guard !isPlaying else {
            lock.unlock()
            return false
        }
        var size: Int32 = 0
        if reuseSnapshot {
            size = bridge.beginLastSnapshot()
        }
        if size <= 0 {
            size = bridge.beginReplay(seconds: Int32(seconds))
        }
        guard size > 0 else {
            lock.unlock()
            return false
        }
        // 回放位置与限幅器状态归零（上一次回放留下的衰减不该带到这一次）。
        snapshotFrames = Int(size) / 2
        fedFrames = 0
        limiter = PeakLimiter()

        // 池子要备好 —— 不然第一块就得丢。
        pool.removeAll()
        for _ in 0..<poolSize {
            guard let buffer = AVAudioPCMBuffer(
                pcmFormat: format,
                frameCapacity: AVAudioFrameCount(maxFramesPerBuffer)
            ) else { continue }
            buffer.frameLength = 0
            pool.append(buffer)
        }

        // 电平交给系统 AGC：回放不需要任何预处理/归一化。
        #if DEBUG
        let snapPeak = bridge.snapshotPeak
        let snapRms = bridge.snapshotRms
        let crest = snapRms > 0.00001 ? 20 * log10(snapPeak / snapRms) : 0
        NSLog("[PVPerf] replay snapshot peak=%.4f rms=%.4f crest=%.1f dB",
              snapPeak, snapRms, crest)
        #endif

        isPlaying = true
        lock.unlock()

        // 播放器在**锁外**操作 ——
        // `play()` / `stop()` 要跟播放器的命令队列打交道，
        // 拿着锁做会把音频线程一起堵住（可能死锁，见 `stop`）。
        controlQueue.async { [weak self] in
            self?.player.play()
        }
        #if DEBUG
        NSLog("[PVPerf] replay start: engineRunning=%@ playerPlaying=%@ frames=%d",
              engine.isRunning ? "Y" : "N",
              player.isPlaying ? "Y" : "N",
              size)
        #endif
        return true
    }

    /// 启动定时泵（**回放走媒体通道时由调用方开启**）。
    ///
    /// 不放在 `start()` 里：那样播放器一启动泵就跑起来，
    /// 和单测的计数抢时序（`testWholeChunkFitsInOneBuffer` 因此不稳）。
    func beginAutoPump() {
        startPumpTimer()
    }

    /// 启动定时泵：每 40 ms 喂一次。
    ///
    /// 40 ms 比一个缓冲小得多，能保证播放器队列里始终有 2~3 块，
    /// 不会因为调度抖动而断流。
    ///
    /// ## 喂多少：**按上一次到现在过了多久**算
    ///
    /// 回放必须和录音**同速**（1:1）—— 这个不变量由**时间**保证。
    /// 定时器偶尔会被系统拖一下（后台、别的 App 抢 CPU），
    /// 那一次就该多喂那么多，否则回放会越走越慢（听着像慢放）。
    ///
    /// 上限 160 ms：拖太久就慢慢补，不一口气把好几秒的快照吞掉
    /// （那样会攒出一大截延迟）。
    private func startPumpTimer() {
        stopPumpTimer()
        // 第一次 tick 要**单独算**。
        //
        // `deadline: .now()` 几乎立刻就会触发；如果沿用「距上一次过了多久」
        // 来算帧数，第一次的 elapsed 约等于 0 → `max(..., 1)` → **只喂 1 帧**。
        // 这 1 帧一播完，播放器就要干等下一个 tick（40 ms）才有下一块 ——
        // 开头这一下断流就是一声轻「咔」。
        //
        // 所以第一次直接按一个完整周期（40 ms = 1920 帧）喂。
        var lastTickNs: UInt64?
        let timer = DispatchSource.makeTimerSource(queue: pumpQueue)
        timer.schedule(deadline: .now(), repeating: .milliseconds(40))
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            let now = DispatchTime.now().uptimeNanoseconds
            let frames: Int
            if let last = lastTickNs {
                // 过了多久就喂多少（40 ms → 1920 帧）。
                frames = min(
                    max(Int(now - last) * 48_000 / 1_000_000_000, 1),
                    48_000 * 160 / 1_000
                )
            } else {
                frames = 48_000 * 40 / 1_000
            }
            lastTickNs = now
            _ = self.pump(frames: frames)
        }
        timer.resume()
        pumpTimer = timer
    }

    /// 停掉定时泵。
    private func stopPumpTimer() {
        pumpTimer?.cancel()
        pumpTimer = nil
    }

    /// 停止回放。
    ///
    /// ## **只能在主线程调用**
    ///
    /// `player.stop()` 会同步到播放器的命令队列（`_dispatch_sync`）——
    /// 而那个队列正等着音频渲染线程。
    ///
    /// 在音频渲染线程上调用 = **死锁**：
    /// 实测直接 SIGTRAP（dispatch 的死锁检测），
    /// 堆栈是 `AVAudioPlayerNodeImpl::StopImpl` ← `ReplayPlayer.stop()` ← `pump()`。
    ///
    /// 所以音频线程那条路（[pump] 播完）**不能调这个方法** ——
    /// 它走 `finishOnAudioThread`，只停数据、不碰播放器。
    func stop() {
        NSLog("[PVPerf] replay.stop: begin")
        lock.lock()
        guard isPlaying else {
            lock.unlock()
            NSLog("[PVPerf] replay.stop: not playing, done")
            return
        }
        isPlaying = false
        replaySampleCount = 0
        pool.removeAll()
        lock.unlock()

        // 播放器在**锁外**停 ——
        // 拿着锁停会把音频线程（它也要这把锁）一起堵住，
        // 而音频线程被堵住 → 播放器的命令队列也动不了 → 死锁。
        stopPumpTimer()
        playerStopCount += 1
        // 放后台：这一步会同步等渲染线程，主线程不能等（见 `controlQueue`）。
        controlQueue.async { [weak self] in
            self?.player.stop()
        }
        bridge.stopReplay()
        NSLog("[PVPerf] replay.stop: done (player.stop 已排队)")
    }

    /// 回放期间，喂给分析的信号。
    ///
    /// - Returns: 有数据返回 true。
    func takeReplaySamples() -> (samples: [Float], count: Int)? {
        lock.lock()
        defer { lock.unlock() }
        guard isPlaying, replaySampleCount > 0 else { return nil }
        return (replaySamples, replaySampleCount)
    }

    /// 推进回放：读一段，喂给播放器，同时留给分析。
    ///
    /// ## 这个方法在**音频渲染线程**上跑
    ///
    /// 所以这里**绝不能**调 `player.stop()` ——
    /// 那会跟播放器的命令队列死锁（见 [stop] 的说明）。
    /// 数据播完时走 [finishOnAudioThread]：只停数据，播放器继续把尾巴播完。
    ///
    /// ## 读多少：调用方要多少就取多少（**最多**这么多）
    ///
    /// 「回放和录音同速」这个不变量由**调用方**保证 ——
    /// 定时泵按「距上一次过了多久」算要多少帧（见 [startPumpTimer]）。
    /// 这里只管执行，不掺时间判断，**单测才能确定性地驱动它**。
    ///
    /// @param frames 要读的帧数（上限）
    /// - Returns: 读到的帧数。0 = 放完了。
    @discardableResult
    func pump(frames: Int) -> Int {
        lock.lock()
        let playing = isPlaying
        lock.unlock()
        guard playing else { return 0 }

        // 读 + 解码都在 Kotlin 那边做完（见 `ReplayBridge.readReplaySamples`）。
        //
        // **要传帧数**：Kotlin 那边「有多少读多少」的话，
        // 读的速度远快于播放速度，回放听起来就是**快进**。
        let kotlinSamples = bridge.readReplaySamples(maxSamples: Int32(frames))
        let count = Int(kotlinSamples.size)
        #if DEBUG
        // —— 诊断：这次要了多少、实际读到多少（每 10 次打一行）——
        // 正常情况：定时泵 1920/次、40 ms 一次 → 1.00× 实时。
        // 如果出现 4800 → 采集 tap 还在泵（回放期间麦克风没关干净）。
        //
        // **自己的计数器** —— 不跟下面那个 `pump vol=` 的诊断共用：
        // 共用的话两边都只在一半的次数上命中（一个在偶数位、一个在奇数位），
        // 看着像「泵的次数对不上」。
        diagReqPumpCount += 1
        if diagReqPumpCount == 1 || diagReqPumpCount % 10 == 0 {
            NSLog("[PVPerf] pump req=%d got=%d", frames, count)
        }
        #endif
        guard count > 0 else {
            finishOnAudioThread()
            return 0
        }

        // 逐个拷进 Swift 的数组。
        //
        // `KotlinFloatArray.get(index:)` 返回的是普通 C `float`（不是装箱的
        // NSNumber），每次跨语言调用大约 20 ns ——
        // 48 kHz 下 0.2% CPU，可以接受。
        if decodeBuffer.count < count {
            decodeBuffer = [Float](repeating: 0, count: count)
        }
        for i in 0..<count {
            decodeBuffer[i] = kotlinSamples.get(index: Int32(i))
        }

        // 留给分析。
        lock.lock()
        if replaySamples.count < count {
            replaySamples = Array(repeating: 0, count: count)
        }
        for i in 0..<count {
            replaySamples[i] = decodeBuffer[i]
        }
        replaySampleCount = count
        lock.unlock()

        // 喂给播放器的那一份先过**人声处理链**（降噪 → 人声增强）。
        //
        // ## 为什么回放也要过这一条链
        //
        // 录音是**干声**：手机麦克风原始电平约 -45 dBFS，
        // 不处理的话回放听起来「又轻又薄、像没声音」——
        // 而实时返听一直是有这条链的（+8 dB + 3 kHz 提亮）。
        //
        // Android 的回放支路同样是降噪 + 增强 + 音量全过
        // （`VoiceEngine` 的回放分支），两端口径现在一致。
        //
        // **只作用于播放的那一份**：上面存进 `replaySamples` 的是原始信号，
        // 曲线必须反映真实声音，降噪/增强不能污染读数。
        #if DEBUG
        // —— 诊断：链路三段的峰值（定位「回放没声音」在哪一层丢的）——
        diagInPeak = peak(of: decodeBuffer, count: count)
        #endif
        #if DEBUG
        let stageIn = peak(of: decodeBuffer, count: count)
        #endif
        // 不做二次处理：直接播放录音（电平由系统 AGC 保证）。
        let playback = (samples: decodeBuffer, count: count)
        #if DEBUG
        let stagePostProc = peak(of: playback.samples, count: playback.count)
        #endif
        let playbackCount = playback.count
        if playbackCount > 0, playbackCount <= decodeBuffer.count {
            for i in 0..<playbackCount {
                decodeBuffer[i] = playback.samples[i]
            }
        }

        // **固定补偿增益 + 软削波**。
        //
        // ## 为什么还要再补一档
        //
        // 录音是干声：内置麦原始电平实测约 **-45 dBFS**
        // （`docs/technical-notes.md`），人声增强最多补 +9 dB，
        // 外放听起来还是「比较小」。
        //
        // Android 的音量能拉到 **200%**（`applyPcm16Gain` 补超过 100% 的部分），
        // 也就是它有软件增益余量；iOS 的滑块只到 100%，
        // 一点余量都没有 —— 这是两端音量观感差一截的直接原因。
        //
        // 所以这里固定补 **+12 dB**（4 倍），滑块仍然能往下调。
        // 用 `tanh` 软削波：唱得响时被压住，而不是硬爆
        //（Android 那边是硬 clip，满了会破音）。
        // **响度压缩 + 音量 + 限幅**。
        //
        // ## 现在的电平策略：录音原样 × 音量 × 扬声器补偿
        //
        // 顺序：×增益（滑块 × 扬声器补偿）→ 限幅。
        // 增益放在限幅之前，限幅器只兜住峰值，不会把响度压回去。
        //
        // ## 为什么去掉了 RMS 归一化
        //
        // 以前会按 RMS 归一到 -14 dBFS，但会话是 `.voiceChat`，
        // 系统已经做过一轮处理 —— 再归一化就是**二次放大**：
        // 底噪和蓝牙编码失真跟着放大，而且长期贴着限幅器，
        // 真机听感是「刺啦刺啦」的削波声。
        //
        // 现在就是「录音原样 × 音量」，干净、可预期。
        //
        // ## 扬声器为什么还要补
        //
        // 耳机路径不变（用户实测「正合适」）；
        // 扬声器比耳机低 8–10 dB，由 [outputBoost] 补这一段。
        let gain = min(
            ReplayPlayer.maxTotalGain,
            max(1, min(VoiceProcessingChain.maxGain, volume)) * outputBoost
        )
        if gain > 1.001 {
            for i in 0..<playbackCount {
                decodeBuffer[i] *= gain
            }
        }
        limiter.process(&decodeBuffer, count: playbackCount)

        // 首尾淡入淡出：把快照边界那一步直流跳变抹掉（见 `edgeFadeFrames`）。
        // 放在限幅之后，保证输出的第一个和最后一个样本真的是 0。
        let fade = min(ReplayPlayer.edgeFadeFrames, snapshotFrames / 2)
        if fade > 0 {
            for i in 0..<playbackCount {
                let pos = fedFrames + i
                let head = Float(pos) / Float(fade)
                let tail = Float(max(snapshotFrames - 1 - pos, 0)) / Float(fade)
                let factor = min(1, min(head, tail))
                if factor < 1 {
                    decodeBuffer[i] *= factor
                }
            }
        }
        fedFrames += playbackCount

        #if DEBUG
        NSLog("[PVPerf] stages in=%.4f postProc=%.4f postLimit=%.4f",
              stageIn, stagePostProc, peak(of: decodeBuffer, count: playbackCount))
        #endif

        #if DEBUG
        diagOutPeak = peak(of: decodeBuffer, count: playbackCount)
        diagPumpCount += 1
        if diagPumpCount == 1 || diagPumpCount % 10 == 0 {
            // 输出 **RMS** 才是「听起来的响度」；
            // 峰值被限幅器按住的时候，只有 RMS 能说明增益到底有没有起作用。
            var sumSquares: Double = 0
            for i in 0..<playbackCount {
                let v = Double(decodeBuffer[i])
                sumSquares += v * v
            }
            let rms = playbackCount > 0 ? (sumSquares / Double(playbackCount)).squareRoot() : 0
            let db = rms > 0 ? 20 * log10(rms) : -120
            NSLog("[PVPerf] pump vol=%.0f%% norm=%.2f in=%.4f outPeak=%.4f outRms=%.4f (%.1f dBFS)",
                  volume * 100, diagInPeak, diagOutPeak, rms, db)
        }
        #endif

        // 喂给播放器。
        //
        // ## **分块**：一块装不下就排多块
        //
        // 不这么做的话，`min(块大小, 容量)` 会把超出的部分**直接丢掉** ——
        // 采集块的大小不保证恒定（实测模拟器上是 4800 帧），
        // 丢掉就是**断断续续的**。
        //
        // 缓冲的容量（8192 帧）刻意配得比任何可能的采集块都大，
        // 所以正常情况下**一块就够**；这个循环只是保险。
        //
        // 池空 = 播放线程跟不上 → 丢剩下的
        //（宁可少听到一点，也不能让延迟无限增长）。和返听那边是同一个策略。
        //
        // **取池子必须在锁里** —— `stop()`（主线程）会同时清空池子，
        // 不加锁就是两个线程改同一个数组（会踩坏内存）。
        var offset = 0
        while offset < count {
            lock.lock()
            let buffer = pool.popLast()
            lock.unlock()
            guard let buffer, let channelData = buffer.floatChannelData else {
                #if DEBUG
                NSLog("[PVPerf] replay pool EMPTY, dropped %d frames", count - offset)
                #endif
                return count
            }
            let frames = min(count - offset, Int(buffer.frameCapacity))
            buffer.frameLength = AVAudioFrameCount(frames)
            for i in 0..<frames {
                channelData[0][i] = decodeBuffer[offset + i]
            }
            scheduledFrames += frames
            scheduledBufferCount += 1
            player.scheduleBuffer(buffer) { [weak self] in
                guard let self else { return }
                self.lock.lock()
                self.pool.append(buffer)
                self.lock.unlock()
            }
            offset += frames
        }

        return count
    }

    /// 一段样本的绝对值峰值。
    private func peak(of samples: [Float], count: Int) -> Float {
        var p: Float = 0
        for i in 0..<min(count, samples.count) {
            let a = abs(samples[i])
            if a > p { p = a }
        }
        return p
    }

    #if DEBUG
    private var diagPumpCount = 0

    /// 「这次要了多少帧」的诊断计数（**独立于** `diagPumpCount`）。
    private var diagReqPumpCount = 0
    private var diagInPeak: Float = 0
    private var diagOutPeak: Float = 0

    #endif

    /// 数据播完了（**在音频线程上调用**）。
    ///
    /// ## 这里为什么**不**停播放器
    ///
    /// `player.stop()` 从音频渲染线程调用会**死锁** ——
    /// 它要同步到播放器的命令队列，而那个队列正等着渲染线程。
    /// 实测直接 SIGTRAP（见 [stop] 的完整说明）。
    ///
    /// 所以这里只停**数据**（Kotlin 那边的回放缓冲），
    /// 播放器让它把手里那几块（约 170 ms）播完 —— 听起来更自然，
    /// 也不会突然咔一声。
    ///
    /// 播放器节点的状态由主线程负责（`stop()` / 下一次 `start()`）。
    private func finishOnAudioThread() {
        bridge.stopReplay()
        lock.lock()
        isPlaying = false
        replaySampleCount = 0
        lock.unlock()
    }
}
