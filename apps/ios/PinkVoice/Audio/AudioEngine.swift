import AVFoundation
import Foundation
import PinkVoiceCore

/// 采集引擎：`AVAudioEngine` 的输入节点。
///
/// ## 它只做「把麦克风的数据拿出来」
///
/// 分析、返听、回放**都不在这里** ——
/// 分析在共享核心里（`PitchPipeline`），返听在 `MonitorPlayer`。
/// 这里只负责：
///
/// 1. 起停引擎；
/// 2. 把采集到的样本交给回调；
/// 3. 报「当前有没有耳机」。
///
/// ## 为什么不用 `AVAudioRecorder`
///
/// `AVAudioRecorder` 要写文件（哪怕写到内存里的临时文件），
/// 而这个 App 的隐私承诺是「音频只在内存里流转，不落盘」。
/// `AVAudioEngine` 的输入 tap 给的是**内存里的 PCM**，正好。
/// ## 为什么是 `@unchecked Sendable`
///
/// 引擎**按设计**被几个线程共用：
///
/// - 主 actor：起停、返听/回放设置；
/// - 后台重启队列：路由变了要重建整张音频图
///   （`rebuildEngine()` —— 必须离开主线程，见 `PinkVoiceModel.restartCapture`）；
/// - 音频线程：取回放数据（`replay.takeReplaySamples()`）。
///
/// 所以它**不能**被 `@MainActor` 管着（那样音频线程根本够不着它）。
///
/// 标 `@unchecked Sendable` 是在向编译器保证「跨线程用它是对的」：
/// 渲染图由 CoreAudio 自己管，生命周期操作（stop → rebuild → start）
/// 由调用方串行发起。
final class AudioEngine: @unchecked Sendable {

    /// 采集到的样本回调。
    ///
    /// - Parameters:
    ///   - samples: **48 kHz** 下的单声道 Float 样本
    ///     （硬件给的是别的速率时，已经统一转成 48 kHz 了 ——
    ///     见 `CaptureConverter`）
    ///   - offset: 有效样本在 `samples` 里的**起始下标**
    ///   - frameCount: 有效样本数
    ///   - timeNs: 这一块**最后一个样本**的采集时刻（纳秒）
    typealias SampleHandler = (
        _ samples: [Float], _ offset: Int, _ frameCount: Int, _ timeNs: Int64
    ) -> Void

    /// 喂给分析器的小块大小（帧，@48 kHz = 21.3 ms）。
    ///
    /// ## 为什么要有这个「小块」
    ///
    /// **iOS 不听 tap 的 `bufferSize`**：
    /// 实测 iPhone 15 Pro Max 上请求 1024 帧，
    /// 硬件每次给的是 **4800 帧（100 ms）**。
    ///
    /// 而历史环是**整块一起落库**的（`PitchPipeline.detect` 里
    /// 一块里的几帧共用一个 `timeNs`），
    /// 所以「新数据到达的速率」= 1 / 块周期：
    ///
    /// | 块大小 | 块周期 | 数据速率 |
    /// |---|---|---|
    /// | 4800 帧（iOS 给的） | 100 ms | **9.8 Hz** |
    /// | 1024 帧（这里切的） | 21.3 ms | **46.9 Hz** |
    ///
    /// 界面每 33.3 ms 刷一次（30 Hz）——
    /// 9.8 Hz 的话，**每秒有 20 次刷新是「冻帧」**，
    /// 曲线看起来就是一顿一顿的（真机实测 `frozen=67%`）。
    ///
    /// 所以这里把硬件给的大块**切成 1024 帧的小块**再喂，
    /// 每块带自己的时间戳。
    /// Android 那边天然就是这个粒度（`BLOCK_FRAMES = 1024`）。
    private static let analysisChunkFrames = 1024

    /// 引擎。
    ///
    /// ## 为什么是 `var` 而不是 `let`
    ///
    /// 连上蓝牙耳机时输入格式会从 48 kHz 变成 24 kHz，
    /// 而 `AVAudioEngine` **会缓存旧格式** —— `outputFormat(forBus:)`
    /// 还报 48 kHz，`engine.reset()` 也刷不掉。
    /// 拿它去 `installTap` 会抛 ObjC 异常（Swift 抓不住）→ **闪退**：
    ///
    /// ```
    /// Failed to create tap due to format mismatch, <AVAudioFormat 1 ch, 48000 Hz>
    /// ```
    ///
    /// 所以检测到「会话速率和引擎报的不一致」时，**整张音频图重建**
    /// （见 `rebuildEngine`）—— 这是唯一可靠的办法。
    private var engine = AVAudioEngine()

    /// 串行化音频图的创建、启动和销毁。
    ///
    /// 生命周期操作现在可能来自主线程（用户操作）和后台（路由变化后的重启）。
    /// 之前只靠“调用方串行发起”的约定；但用户在后台重启期间按停止/回放会
    /// 直接并发操作同一个 `AVAudioEngine`，可能出现两个线程同时 rebuild/installTap。
    /// 这里用递归锁守住整个生命周期；递归是因为 `start()` 内部会调用
    /// `rebuildEngine()` / `teardown()`。重试之间的 `Thread.sleep` 不在锁内。
    private let lifecycleLock = NSRecursiveLock()

    /// 在音频生命周期锁内执行一段需要跨多次引擎调用的工作。
    ///
    /// 后台重启任务用它把“代次仍然有效”和“这次引擎操作”放在同一个临界区里，
    /// 避免检查之后、真正调用之前，主线程已经把这次重启取消掉。
    func withLifecycleLock<T>(_ body: () throws -> T) rethrows -> T {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }
        return try body()
    }

    /// 给「别的播放器」用的引擎句柄。
    var playerEngine: AVAudioEngine { engine }

    /// 返听播放器（与采集共用同一个引擎）。
    private(set) var monitor: MonitorPlayer

    /// 回放播放器（与采集共用同一个引擎）。
    private(set) var replay: ReplayPlayer

    init() {
        let engine = AVAudioEngine()
        self.engine = engine
        self.monitor = MonitorPlayer(engine: engine)
        self.replay = ReplayPlayer(engine: engine)
    }

    /// 重建整张音频图。
    ///
    /// 路由/格式变了（插拔耳机、连蓝牙、音频服务重启）之后调 ——
    /// 旧的引擎会一直记着老的硬件格式，只能丢掉重建。
    ///
    /// **必须在主线程调用**（要动音频图和播放器节点）。
    func rebuildEngine() {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }

        // 录音环挂在 `ReplayPlayer` 里，重建整个换新会把录音丢掉 ——
        // 真机实测：不回放前重建一次引擎，回放就变成「没有数据」。
        let oldReplay = replay

        engine.stop()
        let fresh = AVAudioEngine()
        engine = fresh
        monitor = MonitorPlayer(engine: fresh)
        replay = ReplayPlayer(engine: fresh)
        tapInstalled = false
        converter = nil
        isRunning = false
        tapFormatResolved = nil

        // 录音整体搬过去（在 Kotlin 里搬，非破坏性、不经过逐样本编组）。
        oldReplay.core.transferRecordingTo(target: replay.core)
        #if DEBUG
        NSLog("[PVPerf] carried over recording: %d bytes", replay.core.recordedBytes())
        #endif
    }

    /// 正在采集吗。
    private(set) var isRunning = false

    /// 样本回调。
    var onSamples: SampleHandler?

    /// 采集格式转换器（把硬件给的格式统一成 48 kHz 单声道）。
    ///
    /// 只有采集线程和 `start()` / `stop()` 会碰它。
    private var converter: CaptureConverter?

    /// tap 的块大小（帧，**按硬件的采样率算**）。
    private var tapFrames: AVAudioFrameCount = 1024

    /// tap 是否装在上面。
    ///
    /// ## 为什么不能只看 `isRunning`
    ///
    /// `start()` 里 tap 是**先装、后启动引擎**的。
    /// 如果 `engine.start()` 抛错（来电打断、麦克风被别的 App 占着、
    /// 路由还没就绪），`isRunning` 还是 false ——
    /// 而 `stop()` 用 `guard isRunning` 挡着，于是**tap 留在了 bus 0 上**。
    ///
    /// 用户看到错误后自然再点一次「开始监听」→ 对同一个 bus
    /// 第二次 `installTap` → `AVAudioEngine` 抛 **ObjC 异常**
    /// （`required condition is false: nullptr == Tap()`），
    /// Swift 的 `try/catch` 抓不住 → **直接崩溃**。
    private var tapInstalled = false

    /// 校验通过的 tap 格式（`start` 里用一次）。
    private var tapFormatResolved: AVAudioFormat?

    /// 分析域数据回调（16 kHz）。
    ///
    /// AI 实时语音的上行音频要的就是这份数据 ——
    /// 同一份信号既用来分析，也用来上传，
    /// 所以「AI 听到的」和「App 分析的」必然是同一段声音。
    ///
    /// - Parameters:
    ///   - samples: 分析域样本（16 kHz，**复用同一个缓冲**）
    ///   - count: 有效样本数
    /// 返听开关。
    ///
    /// 关掉之后采集到的样本**不再**送给返听通道 ——
    /// 但分析照旧（分析用的是原始信号，与返听无关）。
    var monitoringEnabled: Bool = true

    /// 启动采集。
    ///
    /// - Throws: 引擎启动失败（一般是权限或设备被占用）。
    /// 挂起采集：**只摘掉 input tap**，引擎继续跑（输出照常）。
    ///
    /// 回放期间用它 —— 音频线程不再回调，也就不会和播放器抢锁
    ///（真机实测过那种卡死）。
    func suspendCapture() {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }

        guard tapInstalled else { return }
        engine.inputNode.removeTap(onBus: 0)
        tapInstalled = false
        #if DEBUG
        NSLog("[PVPerf] capture suspended")
        #endif
    }

    /// 恢复采集：在**仍在运行的引擎**上重新安装 input tap。
    ///
    /// 不能直接调用 `start()`：`suspendCapture()` 只摘 tap、不停止引擎，
    /// 所以 `isRunning` 仍为 true，而 `start()` 一进门就会因为 `isRunning`
    /// 提前返回 —— 结果是日志说“capture resumed”，却没有任何新样本。
    /// 这里只重建转换器和 tap，不重建整张图，保留当前播放器及音量状态。
    func resumeCapture() throws {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }

        guard !tapInstalled else { return }

        // 引擎真的已经停了（路由变化/打断等）才走完整重建路径。
        // 先清掉残留的 isRunning，否则 start() 仍会直接早退。
        guard isRunning, engine.isRunning else {
            isRunning = false
            try start()
            return
        }

        guard let format = AudioEngine.validatedTapFormat(engine: engine) else {
            throw AudioEngineError.inputUnavailable
        }
        try installCaptureTap(format: format)
        captureSampleIndex = 0

        #if DEBUG
        NSLog("[PVPerf] capture resumed")
        #endif
    }

    /// 在当前 `engine.inputNode` 上安装采集 tap。
    ///
    /// 只负责转换器 + tap，不重建引擎、不启动引擎；`start()` 和
    /// `resumeCapture()` 共用，避免两条安装路径的格式/容量规则漂移。
    private func installCaptureTap(format: AVAudioFormat) throws {
        guard format.sampleRate > 0, format.channelCount > 0 else {
            throw AudioEngineError.inputUnavailable
        }

        // 采集速率**不是 App 能定的** —— 它由当前的音频路由决定：
        // 内置麦是 48 kHz，插上 AirPods 走蓝牙 HFP 链路就变成 24 kHz。
        //
        // 共享核心（`PitchPipeline`）是按 48 kHz 写死的
        // （FIR 的抽头数与截止频率都按 48 kHz 算），
        // 所以这里**统一转成 48 kHz** 再往下游送 ——
        // 核心一行都不用改，读数也和 Android 必然一致。
        //
        // （以前这里是直接抛「采样率不对」——
        //  结果是插上 AirPods 整个 App 就用不了。路由是用户的行为，
        //  App 不该因为它罢工。）
        let input = engine.inputNode
        tapFrames = AudioEngine.tapFrames(for: format.sampleRate)
        guard let converter = CaptureConverter(
            inputFormat: format,
            targetRate: AudioSession.sampleRate,
            maxInputFrames: AudioEngine.converterCapacityFrames(for: Int(tapFrames))
        ) else {
            throw AudioEngineError.unsupportedFormat(format)
        }
        self.converter = converter
        tapFormatResolved = format

        // 在输入节点上装 tap。
        //
        // ## 为什么是 4800 帧（改不动）
        //
        // iPhone 15 Pro Max / iOS 26.6 实测：输入 tap **每次给 4800 帧**
        // （48 kHz 下 = 100 ms）。下面这些都试过，全部无效：
        //
        // - `installTap(bufferSize: 1024)` → 照样 4800；
        // - `setPreferredIOBufferDuration` 20/10/5 ms → 会话采纳了（ioBuffer=5 ms），
        //   tap 照样 4800；
        // - 把输入接到 mixer、在 mixer 上装 tap（想让它跟 5 ms 渲染周期走）
        //   → **音频路由直接坏掉**（inputs=[]，麦克风没了），已回退。
        //
        // 结论：内置麦的输入缓冲是系统定死的。要更细的块只能换 Core Audio
        // 的 RemoteIO AudioUnit（不在 AVAudioEngine 这条路上）。
        // 上一次失败留下的残局，先清掉（见 `tapInstalled` 的说明）。
        if tapInstalled {
            input.removeTap(onBus: 0)
            tapInstalled = false
        }

        input.installTap(onBus: 0, bufferSize: tapFrames, format: format) { [weak self] buffer, _ in
            self?.handle(buffer: buffer)
        }
        tapInstalled = true

        // 返听通道要先准备好（池子填满），
        // 否则引擎一起手就有数据要写，池子空的就得丢第一块。
        monitor.prepare()
    }

    /// 纯播放模式启动（回放用）：**不装 input tap**。
    ///
    /// 回放期间会话被切成 `.playback`（媒体通道），没有输入；
    /// 而且 IO 单元仍是按 `.playAndRecord` 建的 —— 直接 start 会报
    /// `PerformCommand(*ioNode, kAUStartIO, ...)`，所以必须重建引擎。
    ///
    /// 录音不会丢：`rebuildEngine()` 会把录音整体搬过去。
    func startPlaybackOnly() throws {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }

        guard !isRunning else { return }
        rebuildEngine()
        engine.prepare()
        try engine.start()
        isRunning = true
        #if DEBUG
        NSLog("[PVPerf] engine started playback-only: %@", AudioSession.describeRoute())
        #endif
    }

    func start() throws {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }

        guard !isRunning else { return }

        // **每次都从一张全新的音频图开始**。
        //
        // 只按「格式变了」重建是不够的 —— 真机实测（蓝牙 HFP）：
        // 停止 → 再开始监听时格式没变（24 kHz），于是复用了旧引擎，
        // `engine.start()` 成功、返听在播，但 **input tap 再也不回调**
        //（`dataArrival=0.0Hz`），界面上什么都没了、返听也成了空信号。
        //
        // 复用旧图这条路在蓝牙/路由切换后太脆：`reset()` 刷不干净。
        // 全新建图的代价约 250 ms（一次「开始监听」），
        // 录音会由 `rebuildEngine()` 整体搬过去，不会丢。
        //
        // 格式校验 (`validatedTapFormat`) 仍然保留 —— 它是防崩溃的最后一道。
        rebuildEngine()

        // **装 tap 之前必须确认节点格式 == 会话格式**（见 `validatedTapFormat`）。
        if let resolved = AudioEngine.validatedTapFormat(engine: engine) {
            tapFormatResolved = resolved
        } else {
            rebuildEngine()
            guard let resolved = AudioEngine.validatedTapFormat(engine: engine) else {
                throw AudioEngineError.inputUnavailable
            }
            tapFormatResolved = resolved
        }
        guard let format = tapFormatResolved,
              format.sampleRate > 0, format.channelCount > 0 else {
            throw AudioEngineError.inputUnavailable
        }
        // 重建过引擎就必须重新取节点，否则装 tap 还是旧节点。
        // 转换器与 tap 的安装在 `installCaptureTap` 里，和 resume 共用。
        try installCaptureTap(format: format)

        engine.prepare()
        do {
            try engine.start()
        } catch {
            // **失败也要把 tap 摘掉** —— 不然后面重试必崩（见 `tapInstalled`）。
            teardown()
            throw error
        }
        // 采集时间戳用单调钟（见 `captureTimeNs` 的说明），这里不用锚点。
        captureSampleIndex = 0
        isRunning = true
    }

    /// 把引擎收干净（可重复调用、可在失败路径调用）。
    ///
    /// `stop()` 和 `start()` 的失败路径共用它 ——
    /// 之前失败路径什么都不清，是「再点一次就崩」的根源。
    func teardown() {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }

        if tapInstalled {
            engine.inputNode.removeTap(onBus: 0)
            tapInstalled = false
        }
        engine.stop()
        engine.reset()
        converter = nil
        isRunning = false
    }

    /// 停止采集。
    func stop() {
        lifecycleLock.lock()
        defer { lifecycleLock.unlock() }

        guard isRunning || tapInstalled else { return }

        // ## 顺序很重要：**先停引擎，再停播放器**
        //
        // `player.stop()` 会同步到播放器的命令队列，而那个队列在等渲染线程。
        // 如果路由刚变过（连蓝牙），引擎被系统废掉、渲染线程不响应 ——
        // 先停播放器就等于**主线程死等**（真机实测：监听中戴 AirPods 卡死）。
        //
        // 先把引擎停掉（渲染线程随之退出），播放器的 stop 就立即返回。
        teardown()

        // 回放也要停 —— 不然下次开始监听时，
        // `replay.isPlaying` 还是 true：录不了音、还把上一次的回放喂给分析。
        replay.stop()
    }

    /// 当前的输出设备（类型 + 名字）。
    var outputDevice: AudioSession.OutputDevice {
        AudioSession.currentOutput()
    }

    /// 监听音频路由变化（插拔耳机）。
    ///
    /// 回调在**主线程**上。
    func observeRouteChanges(_ handler: @escaping (AudioSession.OutputDevice) -> Void) {
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: nil,
            queue: .main
        ) { _ in
            handler(AudioSession.currentOutput())
        }
    }

    // MARK: - 内部

    /// 拿到当前该用的转换器 —— 硬件格式变了就重建。
    ///
    /// ## 为什么路由变了要重建
    ///
    /// 插上 AirPods 之后，硬件给的采集格式会从 48 kHz 变成 24 kHz。
    /// 拿旧格式的转换器去处理新格式的数据，
    /// **不会报错**，只会让声音（和读数）悄悄变错。
    ///
    /// 所以这里按**实际收到的**缓冲格式来判断，而不是靠通知猜。
    private func currentConverter(for format: AVAudioFormat) -> CaptureConverter? {
        if let converter, converter.matches(format) {
            return converter
        }
        let rebuilt = CaptureConverter(
            inputFormat: format,
            targetRate: AudioSession.sampleRate,
            maxInputFrames: AudioEngine.converterCapacityFrames(for: Int(tapFrames))
        )
        converter = rebuilt
        return rebuilt
    }

    /// tap 的块大小（帧）。
    ///
    /// ## 为什么要按硬件速率缩放
    ///
    /// tap 的块大小是**按输入格式的帧数**算的，
    /// 而下游（返听缓冲、抽取块）都按 **48 kHz** 的帧数在算。
    ///
    /// 直接写死 1024 帧的话，24 kHz 时一块就是 43 ms ——
    /// 返听缓冲会对不上。所以按比例缩放：
    /// 让**转完之后的每一块都还是 1024 帧 @ 48 kHz**，下游什么都不用改。
    ///
    /// ## 为什么是 1024 而不是 2048
    ///
    /// **块越大，「新数据到达得越慢」**——
    /// 历史环是整块一起落库的（`PitchPipeline.detect` 里
    /// 一块里的几帧共用一个 `timeNs`），
    /// 所以：
    ///
    /// | 块大小 | 块周期 | 历史前进速率 |
    /// |---|---|---|
    /// | 2048 帧 | 42.7 ms | **23.4 Hz** |
    /// | 1024 帧 | 21.3 ms | **46.9 Hz** |
    ///
    /// 界面每 33.3 ms 刷一次（30 Hz）——
    /// 块是 2048 时，**数据比界面慢**，
    /// 于是每秒有 6~7 帧界面「刷了但没有新数据」，
    /// 曲线看起来就是「顿一下、跳一下」。
    ///
    /// 1024 帧 → 历史每 21.3 ms 前进（46.9 Hz）> 界面 30 Hz，
    /// **每次刷新都有新数据**，顿挫消失；时间戳粒度也减半。
    ///
    /// Android 那边是 `BLOCK_FRAMES = 1024`（`VoiceEngine.kt`），
    /// 两端现在完全一致。
    ///
    /// 下游都装得下 1024 帧：
    /// - `MonitorPlayer.framesPerBuffer = 8192`
    /// - `ReplayPlayer.maxFramesPerBuffer = 8192`
    /// - `CaptureConverter` 输出容量 = ceil(1024×ratio) + 4096
    /// - `PitchPipeline.analysisBuffer = 2000` @16k（1024 帧只需 341）
    private static func tapFrames(for hardwareRate: Double) -> AVAudioFrameCount {
        let frames = (1024.0 * hardwareRate / AudioSession.sampleRate).rounded()
        return AVAudioFrameCount(max(64, frames))
    }

    #if DEBUG
    /// 端到端测试：把送进来的样本换成**合成的颤音**。
    ///
    /// 见 `handle(buffer:)` 里的说明。
    var e2eSyntheticTone = false

    /// 合成音源的载波相位（跨块连续，不然会有咔哒声）。
    private var e2eSyntheticPhase: Double = 0

    /// 合成音源的**颤音**相位（和载波分开走）。
    private var e2eSyntheticModPhase: Double = 0

    /// 合成一段 220 Hz 的颤音。
    ///
    /// ## 颤音要用**相位调制**
    ///
    /// `sin(2π·f(t)·t)` 的瞬时频率是 `f(t) + t·f'(t)` ——
    /// 第二项随时间**线性增长**，那是 chirp 不是颤音
    /// （实测：那样写出来的曲线是上蹿下跳的尖刺）。
    ///
    /// 正确写法：`θ = 2πf₀·t + A·sin(2πf_v·t)`，瞬时频率有界。
    private func syntheticBlock(frameCount: Int) -> [Float] {
        let step = 1.0 / Double(AudioSession.sampleRate)
        let twoPi = 2.0 * Double.pi
        var carrier = e2eSyntheticPhase
        var mod = e2eSyntheticModPhase
        var out = [Float](repeating: 0, count: frameCount)
        for i in 0..<frameCount {
            // 220 Hz 基频，±10 Hz 的颤音（0.7 Hz）——
            // 曲线应该是一条**慢慢摆动的横线**，一眼能看出对不对。
            let value = 0.30 * (0.82 + 0.18 * sin(twoPi * 0.5 * carrier))
                * sin(twoPi * 220.0 * carrier + 14.0 * sin(twoPi * 0.7 * mod))
            out[i] = Float(value)
            carrier += step
            mod += step
        }
        e2eSyntheticPhase = carrier
        e2eSyntheticModPhase = mod
        return out
    }
    #endif

    /// 处理一块采集到的音频。
    private func handle(buffer: AVAudioPCMBuffer) {
        guard let converter = currentConverter(for: buffer.format) else { return }
        guard let (rawSamples, frameCount) = converter.convert(buffer) else { return }
        guard frameCount > 0 else { return }

        #if DEBUG
        // —— 端到端测试用的**合成音源** ——
        //
        // 真机上麦克风可能什么都收不到（实测环境响度 -132 dB），
        // 那样曲线是空的、截图验不了任何东西。
        //
        // 这里在**最上游**把样本换成合成的颤音 —— 录音环和分析**拿到的是同一份**，
        // 所以回放时放出来的也是这段音（游标对不对声音，才验得了）。
        //
        // 时间戳、块大小、整条管线一步都不改。
        #endif
        // `samples` 必须在 `#if DEBUG` **外面**声明 ——
        // 声明放里面的话，Release 构建里这个变量根本不存在 → 编译不过。
        // （`tools/typecheck_ios_swift.py` 抓到的就是这个。）
        var samples = rawSamples
        #if DEBUG
        if e2eSyntheticTone {
            samples = syntheticBlock(frameCount: frameCount)
        }
        #endif

        #if DEBUG
        diagRawFrames = Int(buffer.frameLength)
        inputFormatDescription = "\(Int(buffer.format.sampleRate))Hz/\(buffer.format.channelCount)ch"
        #endif

        // 采集时刻（见 `captureTimeNs` 的说明）。
        let timeNs = captureTimeNs(frameCount: frameCount)

        let handler = onSamples
        guard let handler else { return }

        // 返听走**同一份**原始样本（不加工）。
        //
        // 顺序很重要：先喂返听，再交给分析 ——
        // 这样分析看到的和耳朵听到的是同一段信号，
        // 降噪也只会影响播放，不会污染分析。
        if monitoringEnabled {
            monitor.write(samples, count: frameCount)
        }

        // 录音（回放用）。**只在没回放的时候录** ——
        // 回放期间录进去的是「正在播的旧声音」，会把环形缓冲冲掉，
        // 越回放越乱（Android 版也是这个逻辑）。
        if !replay.isPlaying {
            replay.record(samples, count: frameCount)
        }

        // ## 这里**不再**泵回放
        //
        // 以前这里是 `if replay.isPlaying { replay.pump(frames: frameCount) }` ——
        // 回放由**采集回调**驱动。现在回放由播放器自己的**定时泵**驱动
        // （见 `ReplayPlayer.beginAutoPump`），采集这条路上不该再有泵。
        //
        // ## 为什么必须删掉
        //
        // 回放期间采集是**挂起**的（tap 摘掉了），正常情况下这条路根本走不到。
        // 但只要有一个**待执行的采集重启**在回放期间插进来
        // （路由变化的防抖任务），tap 就会回来 ——
        // 于是两条泵一起吃快照：
        //
        // | 泵源 | 一次要多少 |
        // |---|---|
        // | 定时泵 | 1920 帧（40 ms） |
        // | 采集 tap | **4800 帧**（硬件给的整块） |
        //
        // 快照提前见底 → 回放提前结束、听感是快进。
        // 真机抓到过：6.4 秒的快照只播了 3.46 秒（每次取 3531 帧）。
        //
        // 删掉这条泵源，「回放只有一个时钟」就是硬约束。
        //
        // （回放数据**不喂分析** —— 分析要喂的是「正在播的内容」，
        // 那由 ReplayPlayer 单独提供给模型，见 PinkVoiceModel。）

        if replay.isPlaying {
            // ## 回放期间**不许切块**
            //
            // 切块是为**实时**支路服务的（让历史环按 21 ms 前进一次）。
            // 回放支路的时间轴完全是另一套（模型每次回调都会去
            // `replay.takeReplaySamples()` 拿「正在播的那一段」）。
            //
            // 如果这里也切成 5 块，模型就会被调用 5 次、
            // 每次都取走一段回放音频 —— **同一段回放被分析 5 遍**，
            // 回放曲线会跑到声音前面去（Android 的回放是独立支路，没有这个问题）。
            //
            // 所以回放期间整块交给分析。
            handler(samples, 0, frameCount, timeNs)
        } else {
            feedAnalysis(handler: handler, samples: samples, frameCount: frameCount, blockEndNs: timeNs)
        }
    }

    /// 给 `CaptureConverter` 的输入容量（帧）。
    ///
    /// ## 为什么不能直接用 tap 的**请求值**
    ///
    /// 系统不听 `installTap(bufferSize:)` 的请求 ——
    /// iPhone 15 Pro Max / iOS 26.6 实测：内置麦 48 kHz 每次给 4800 帧；
    /// AirPods HFP 24 kHz 给 2400 帧，转换后 4800 帧。
    /// 块大小不是 API 保证，所以这里仍按 `max(tapFrames, 4800)` 留保守余量。
    ///
    /// 输出容量按「输入帧数 × 采样率比例 + 4096」算；输出缓冲装不下时，
    /// `AVAudioConverter` 只吐容量那一点，剩下的输入会被丢弃。
    private static func converterCapacityFrames(for tapFrames: Int) -> Int {
        max(tapFrames, 4800)
    }

    /// 引擎记的硬件格式和会话对不上吗？（重建的判据）
    var needsFormatRebuild: Bool {
        AudioEngine.needsRebuild(engine: engine)
    }

    /// 引擎记的硬件格式和会话对不上吗？
    ///
    /// 对不上就是「路由刚切过、引擎还在用旧格式」——
    /// 这时候装 tap 会抛 ObjC 异常（闪退），必须先重建音频图。
    private static func needsRebuild(engine: AVAudioEngine) -> Bool {
        let sessionRate = AVAudioSession.sharedInstance().sampleRate
        guard sessionRate > 0 else { return false }   // 会话没激活，没什么可比的
        let nodeRate = engine.inputNode.outputFormat(forBus: 0).sampleRate
        if nodeRate <= 0 { return true }              // 引擎还没就绪
        return abs(nodeRate - sessionRate) > 0.5
    }

    /// 装 tap 用的格式。
    ///
    /// ## 为什么要自己算，而不是直接用 `inputNode.outputFormat(forBus:)`
    ///
    /// 连上蓝牙耳机时，输入格式会从 **48 kHz 切成 24 kHz**（HFP 窄带），
    /// 而 `inputNode.outputFormat` 拿到的可能是**路由切换前的缓存值** ——
    /// 拿它去 `installTap`，`AVAudioEngine` 会抛：
    ///
    /// ```
    /// Failed to create tap due to format mismatch, <AVAudioFormat 1 ch, 48000 Hz>
    /// ```
    ///
    /// 那是 **ObjC 异常**，Swift 的 `try/catch` 抓不住 → **直接闪退**
    /// （真机实测：戴上 AirPods 立刻 SIGABRT）。
    ///
    /// 会话的 `sampleRate` 才是路由切换后的**权威值**，
    /// 所以两者不一致时**以会话为准**重建一个格式。
    /// 校验过的 tap 格式：节点格式必须和**会话的采样率与声道数**一致。
    ///
    /// 不一致返回 `nil`（调用方重建引擎重试）—— **绝不拿不一致的格式装
    /// tap**：`installTap` 遇到格式不匹配抛的是 ObjC 异常，Swift 抓不住。
    ///
    /// 真机踩过：回放期间切成 `.playback`（无输入），切回来后输入节点
    /// 报的是 2 声道（麦克风实际单声道）→ 直接崩在 installTap 上。
    private static func validatedTapFormat(engine: AVAudioEngine) -> AVAudioFormat? {
        let session = AVAudioSession.sharedInstance()
        let sessionRate = session.sampleRate
        let sessionChannels = session.inputNumberOfChannels
        guard sessionRate > 0, sessionChannels > 0 else { return nil }

        let nodeFormat = engine.inputNode.outputFormat(forBus: 0)
        guard nodeFormat.sampleRate > 0, nodeFormat.channelCount > 0 else { return nil }
        let channels = max(1, min(2, nodeFormat.channelCount))
        guard abs(nodeFormat.sampleRate - sessionRate) < 0.5,
              channels == sessionChannels else {
            #if DEBUG
            NSLog("[PVPerf] tap format mismatch: node=%.0fHz/%dch session=%.0fHz/%dch",
                  nodeFormat.sampleRate, nodeFormat.channelCount,
                  sessionRate, sessionChannels)
            #endif
            return nil
        }
        return nodeFormat
    }

    private static func tapFormat(for input: AVAudioInputNode) -> AVAudioFormat? {
        let nodeFormat = input.outputFormat(forBus: 0)
        let sessionRate = AVAudioSession.sharedInstance().sampleRate
        let channels = max(1, min(2, nodeFormat.channelCount))

        if sessionRate <= 0 || abs(nodeFormat.sampleRate - sessionRate) < 0.5 {
            return nodeFormat
        }
        return AVAudioFormat(standardFormatWithSampleRate: sessionRate, channels: channels)
    }

    /// 把采集到的一块样本**切成小块**交给分析。
    ///
    /// 见 `analysisChunkFrames` 的说明：iOS 给的块可能是 4800 帧（100 ms），
    /// 而历史环是整块落库的 → 数据速率只有 9.8 Hz，
    /// 界面 30 Hz 刷新的话 2/3 的刷新都是「冻帧」。
    ///
    /// 切成 1024 帧（21.3 ms）的小块，数据速率回到 46.9 Hz，
    /// 每次刷新都有新数据。
    ///
    /// 每块的时间戳要按**它自己的末尾**算 ——
    /// 整块的时间戳是「整块最后一个样本的时刻」，
    /// 前面的小块要相应地往前挪。
    private func feedAnalysis(
        handler: SampleHandler,
        samples: [Float],
        frameCount: Int,
        blockEndNs: Int64
    ) {
        let chunk = AudioEngine.analysisChunkFrames
        var offset = 0
        while offset < frameCount {
            let n = min(chunk, frameCount - offset)
            // 这一块末尾距离整块末尾还有多少帧 → 时间戳往前挪这么多。
            let tailFrames = frameCount - offset - n
            let chunkEndNs = blockEndNs
                - Int64(tailFrames) * 1_000_000_000 / Int64(AudioSession.sampleRate)
            handler(samples, offset, n, chunkEndNs)
            offset += n
        }

        #if DEBUG
        // —— 诊断：硬件给的块有多大、到得有多快（每 50 块打一行）——
        diagBlocks += 1
        if diagBlocks % 50 == 0 {
            let now = AudioEngine.nowNs()
            let dt = Double(now - diagLastNs) / 1e6
            NSLog("[PVPerf] tap in=%@ raw=%d out=%d dt=%.2fms -> %.1f Hz",
                  inputFormatDescription, diagRawFrames, frameCount,
                  dt / 49.0, 49.0 * 1000.0 / dt)
            diagLastNs = now
        }
        #endif
    }

    #if DEBUG
    private var diagBlocks = 0
    private var diagLastNs: Int64 = 0
    private var diagRawFrames = 0
    private var inputFormatDescription = ""
    #endif
    /**
     * 采集时刻（**墙钟**纳秒）。
     *
     * ## 为什么用墙钟，而不是「样本计数」
     *
     * `AVAudioPCMBuffer` **没有** `timestamp` 属性
     * （只有 `AVAudioTime` 才有，而 buffer 不带）。
     * iOS 也没有 Android 那个 `AudioTimestamp` 的等价物。
     *
     * 之前用的是**样本计数**推的：
     *
     * ```
     * 时刻 = 锚点 + 已收样本数 ÷ 采样率
     * ```
     *
     * 但真机实测这个推法**会漂**：
     * iOS 每次给 4800 帧（100 ms 的音频），
     * 却是每 **102 ms** 才送到 ——
     * 于是「按样本推的时间」比墙钟**每 102 ms 慢 2 ms**，
     * 30 秒后差 200 ms，而且**越用越偏**。
     *
     * 曲线的横轴是按时间画的，时间轴一漂，
     * 曲线就会整体偏离「刚才那几秒」。
     *
     * 所以改成**直接用墙钟**：
     * 数据什么时候到，就标成什么时候 ——
     * 绝对值会有一个**恒定**的偏移（系统在路上的缓冲，~100 ms），
     * 但**不会越用越偏**，而且和界面上的其它时间（墙钟）对得上。
     *
     * 音高本身不受影响：YIN 是在**样本域**里算的，
     * 时间戳只决定「这个点画在横轴的哪个位置」。
     */
    private func captureTimeNs(frameCount: Int) -> Int64 {
        let timeNs = AudioEngine.nowNs()
        captureSampleIndex += Int64(frameCount)
        return timeNs
    }

    /// 已经过的采集样本数（诊断用）。
    private var captureSampleIndex: Int64 = 0

    /// 当前时刻（纳秒，**单调钟**）。
    ///
    /// ## 为什么不用 `Date()`（墙钟）
    ///
    /// 采集时间戳和曲线的横坐标都用它。墙钟会被 NTP 校时、
    /// 用户改时间**回拨或前跳** —— 一旦回拨，新记录的时刻早于
    /// `latestTimeNs`，而历史环的扫描假设时间递增（`if (t < tMinNs) break`），
    /// 于是窗口可能整段扫不到 → 曲线空掉、读数全变「—」，
    /// 要等墙钟追回来才恢复。
    ///
    /// `CACurrentMediaTime()` 是开机以来的单调时间，不受校时影响
    /// （Android 那边用的 `System.nanoTime()` / `AudioTimestamp.nanoTime`
    /// 也是单调钟 —— 两端口径一致）。
    ///
    /// 代价：它和「墙上时间」没有固定关系，所以不能拿去显示日期 ——
    /// 这个 App 也不需要显示日期。
    static func nowNs() -> Int64 {
        Int64(CACurrentMediaTime() * 1_000_000_000.0)
    }
}

/// 采集引擎的错误。
enum AudioEngineError: LocalizedError {
    /// 采集设备不可用（会话没激活、没有麦克风、或者被别的 App 占着）。
    case inputUnavailable

    /// 硬件给的采集格式系统转不了（极少见）。
    case unsupportedFormat(AVAudioFormat)

    var errorDescription: String? {
        switch self {
        case .inputUnavailable:
            return "采集设备不可用 —— 检查麦克风权限，等系统把音频路由切回来再试。"
        case .unsupportedFormat(let format):
            return "采集格式 \(Int(format.sampleRate)) Hz / \(format.channelCount) 声道不被系统支持。"
        }
    }
}
