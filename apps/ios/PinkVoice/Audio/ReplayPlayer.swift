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


    /// 回放的响度归一化：把这段录音的**峰值**抬到这个电平。
    ///
    /// ## 为什么不是固定增益
    ///
    /// 麦克风的原始电平差别很大（安静地唱约 -45 dBFS，
    /// 凑近唱能到 -12 dBFS）。固定增益要么不够响、要么爆音。
    ///
    /// 所以按 `beginReplay` 量到的峰值算增益：
    /// 安静那段抬得多、响的那段抬得少，**回放永远一样响**。
    ///
    /// 回放的归一化目标峰值（**0.5 ≈ -6 dBFS**）。
    ///
    /// ## 为什么不是满刻度
    ///
    /// 这里踩过一个坑：先设成 0.95（几乎顶格），用户反馈
    /// 「音量 100% 和 400% 完全没区别」—— 因为 **100% 就已经顶格了**，
    /// 再往上只能靠限幅器压缩，听起来当然一样。
    ///
    /// 留 6 dB 余量之后：
    ///
    /// | 音量 | 实际峰值 | 相对响度 |
    /// |---|---|---|
    /// | 100% | 0.5（-6 dBFS） | 基准 |
    /// | 200% | 0.94（限幅） | **+6 dB（响一倍）** |
    /// | 400% | 0.94（压得更狠） | 更响，但动态被压缩 |
    ///
    /// 也就是「100% = 舒服、200% = 最大」—— 滑块终于有用了。
    private static let targetPeak: Float = 0.9



    /// 增益上限（40 倍 ≈ +32 dB）—— 全是底的录音别抬成噪音墙。
    private static let maxGain: Float = 40

    /// 增益下限（4 倍 = **+12 dB**）。
    ///
    /// 上一版固定 +12 dB 时，用户评价「系统 100% + App 100% 刚好」。
    /// 所以这个值就是**基线**：归一化只允许往上加，不许往下掉 ——
    /// 不然遇到一段峰值偏高的录音，算出来的增益反而更小、声音比之前还轻
    /// （用户实测过一次：「系统音量调小以后完全听不见」）。
    ///
    /// 下限 4 倍 + 用户的滑块 → 滑块 50% 时大致等于上一版 100% 的响度，
    /// 往上还有一倍空间，这正是「留余量」想要的效果。
    private static let minGain: Float = 4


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

    /// 输出路径补偿增益。
    ///
    /// `.voiceChat` 是「打电话」场景，iOS 给它的**扬声器输出增益明显低于
    /// 媒体路径**（真机实测：同样系统音量下，回放走 `.playback` 明显更响）。
    /// 耳机路径没有这个差别，所以只对**内置扬声器**补偿。
    ///
    /// 由模型在 `startReplay` 时按当前输出设置（见 `outputKind`）。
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
    func start(seconds: Int) -> Bool {
        lock.lock()
        guard !isPlaying else {
            lock.unlock()
            return false
        }
        let size = bridge.beginReplay(seconds: Int32(seconds))
        guard size > 0 else {
            lock.unlock()
            return false
        }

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

    /// 启动定时泵：每 40 ms 喂一次（约 1/25 秒的数据量。
    ///
    /// 40 ms 比一个缓冲小得多，能保证播放器队列里始终有 2~3 块，
    /// 不会因为调度抖动而断流。
    private func startPumpTimer() {
        stopPumpTimer()
        let timer = DispatchSource.makeTimerSource(queue: pumpQueue)
        timer.schedule(deadline: .now(), repeating: .milliseconds(40))
        timer.setEventHandler { [weak self] in
            guard let self else { return }
            _ = self.pump(frames: Int(0.04 * Double(self.format.sampleRate)))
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
    /// @param frames 要读的帧数
    /// - Returns: 读到的帧数。0 = 放完了。
    @discardableResult
    func pump(frames: Int) -> Int {
        lock.lock()
        let playing = isPlaying
        lock.unlock()
        guard playing else { return 0 }

        // 读 + 解码都在 Kotlin 那边做完（见 `ReplayBridge.readReplaySamples`）。
        //
        // **要传 `frames`**：回放是按采集的节奏喂的 ——
        // 每来一块采集数据就读同样多的回放数据。
        // 不传的话 Kotlin 那边「有多少读多少」，
        // 读的速度远快于播放速度，回放听起来就是**快进**。
        let kotlinSamples = bridge.readReplaySamples(maxSamples: Int32(frames))
        let count = Int(kotlinSamples.size)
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
        // 数字侧峰值早就顶到满刻度，不能再放大（会削顶）。
        // 用户真正的痛点是「系统音量中等就听不清、必须拉满」，
        // 所以这里压**动态**、提**平均电平**（约 +6 dB，见 `LoudnessCompressor`）：
        // 同样峰值下平均能量更高 → 任何系统音量下都更清楚。
        //
        // 顺序：压缩 → ×音量 → 限幅。音量放在压缩之后，
        // 这样滑块调大调小是**线性**的（不会被压缩器吃掉）。
        // **只乘音量，不做归一化、不压动态** —— 电平交给系统 AGC。
        //
        // ## 为什么去掉了 RMS 归一化
        //
        // 会话是 `.voiceChat`，系统 AGC 已经把输入电平拉到 -20 dBFS 附近。
        // 我们再按 RMS 归一到 -14 dBFS，等于**二次放大**：
        // 录音里的底噪和蓝牙编码失真跟着一起放大，
        // 而且长期贴着限幅器 —— 真机听感是「刺啦刺啦」的削波声。
        //
        // 现在回放就是「录音原样 × 音量」，干净、可预期。
        // 限幅器只防你把音量拖到 400% 时数字削顶。
        let gain = max(1, min(VoiceProcessingChain.maxGain, volume)) * outputBoost
        if gain > 1.001 {
            for i in 0..<playbackCount {
                decodeBuffer[i] *= gain
            }
        }
        limiter.process(&decodeBuffer, count: playbackCount)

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
