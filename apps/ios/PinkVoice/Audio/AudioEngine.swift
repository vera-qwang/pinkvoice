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
final class AudioEngine {

    /// 采集到的样本回调。
    ///
    /// - Parameters:
    ///   - samples: 采集速率（48 kHz）下的单声道 Float 样本
    ///   - frameCount: 有效样本数
    ///   - timeNs: 这一块**最后一个样本**的采集时刻（纳秒）
    typealias SampleHandler = (_ samples: [Float], _ frameCount: Int, _ timeNs: Int64) -> Void

    /// 引擎。
    private let engine = AVAudioEngine()

    /// 给「别的播放器」用的引擎句柄。
    ///
    /// AI 的语音要从同一个引擎出来 ——
    /// 两个 `AVAudioEngine` 抢音频会话会打架（第二个会报
    /// 「AVAudioSession 在别的 App 里」或者直接没声音）。
    var playerEngine: AVAudioEngine { engine }

    /// 返听播放器（与采集共用同一个引擎）。
    private(set) lazy var monitor = MonitorPlayer(engine: engine)

    /// 回放播放器（与采集共用同一个引擎）。
    private(set) lazy var replay = ReplayPlayer(engine: engine)

    /// 正在采集吗。
    private(set) var isRunning = false

    /// 样本回调。
    var onSamples: SampleHandler?

    /// 分析域数据回调（16 kHz）。
    ///
    /// AI 实时语音的上行音频要的就是这份数据 ——
    /// 同一份信号既用来分析，也用来上传，
    /// 所以「AI 听到的」和「App 分析的」必然是同一段声音。
    ///
    /// - Parameters:
    ///   - samples: 分析域样本（16 kHz，**复用同一个缓冲**）
    ///   - count: 有效样本数
    typealias AnalysisHandler = (_ samples: KFloatArray, _ count: Int) -> Void

    /// 分析域数据回调。
    var onAnalysisSamples: AnalysisHandler?

    /// 返听开关。
    ///
    /// 关掉之后采集到的样本**不再**送给返听通道 ——
    /// 但分析照旧（分析用的是原始信号，与返听无关）。
    var monitoringEnabled: Bool = true

    /// 启动采集。
    ///
    /// - Throws: 引擎启动失败（一般是权限或设备被占用）。
    func start() throws {
        guard !isRunning else { return }

        let input = engine.inputNode
        let format = input.outputFormat(forBus: 0)

        // 采样率不是 48 kHz 就不能用 —— `FirDecimator` 的抽头数与
        // 截止频率是按 48 kHz 算的。系统偶尔会给出别的采样率
        // （比如某些外接设备），这时候宁可停下来也不要给出不一样的读数。
        guard abs(format.sampleRate - AudioSession.sampleRate) < 1.0 else {
            throw AudioEngineError.unexpectedSampleRate(format.sampleRate)
        }
        guard Int(format.channelCount) == 1 else {
            throw AudioEngineError.notMono(Int(format.channelCount))
        }

        input.installTap(onBus: 0, bufferSize: 2048, format: format) { [weak self] buffer, _ in
            self?.handle(buffer: buffer)
        }

        // 返听通道要先准备好（池子填满），
        // 否则引擎一起手就有数据要写，池子空的就得丢第一块。
        monitor.prepare()

        engine.prepare()
        try engine.start()
        // 采集时间的锚点 —— 见 `captureTimeNs` 的说明。
        captureAnchorNs = AudioEngine.nowNs()
        captureSampleIndex = 0
        isRunning = true
    }

    /// 停止采集。
    func stop() {
        guard isRunning else { return }
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        engine.reset()
        isRunning = false
    }

    /// 当前有没有耳机（决定能不能返听）。
    var outputKind: AudioSession.OutputKind {
        AudioSession.currentOutput()
    }

    /// 监听音频路由变化（插拔耳机）。
    ///
    /// 回调在**主线程**上。
    func observeRouteChanges(_ handler: @escaping (AudioSession.OutputKind) -> Void) {
        NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: nil,
            queue: .main
        ) { _ in
            handler(AudioSession.currentOutput())
        }
    }

    // MARK: - 内部

    /// 处理一块采集到的音频。
    private func handle(buffer: AVAudioPCMBuffer) {
        guard let channelData = buffer.floatChannelData else { return }
        let frameCount = Int(buffer.frameLength)
        guard frameCount > 0 else { return }

        // 采集时刻（见 `captureTimeNs` 的说明）。
        let timeNs = captureTimeNs(frameCount: frameCount)

        let handler = onSamples
        guard let handler else { return }

        // 拷贝一份 —— 回调里不能持有 buffer（AVAudioEngine 会复用它）。
        let samples = Array(UnsafeBufferPointer(start: channelData[0], count: frameCount))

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

        // 回放推进：读一段播出去。
        //
        // 回放的数据**不喂分析** —— 分析要喂的是「正在播的内容」，
        // 那由 ReplayPlayer 单独提供给模型（见 PinkVoiceModel）。
        if replay.isPlaying {
            replay.pump(frames: frameCount)
        }

        handler(samples, frameCount, timeNs)
    }
    /**
     * 采集时刻（墙钟纳秒）。
     *
     * ## 为什么用「样本计数」而不是 `AVAudioTime`
     *
     * `AVAudioPCMBuffer` **没有** `timestamp` 属性
     * （只有 `AVAudioTime` 才有，而 buffer 不带）。
     *
     * iOS 也没有 Android 那个 `AudioTimestamp` 的等价物 ——
     * 输入节点的 `AVAudioTime` 拿不到「这块样本是什么时候被麦克风收到的」。
     *
     * 所以用**样本计数**推：
     * 引擎启动时记一个墙钟锚点，之后每收到一块就按采样率累加。
     *
     * ```
     * 时刻 = 锚点 + 已收样本数 ÷ 采样率
     * ```
     *
     * **相对时间是准的**（相邻样本严格连续），
     * **绝对时间有个固定偏移**（采集管线本身的延迟，iOS 上量不出来）。
     *
     * 对这个 App 来说够用：曲线要的是**相对**的时间轴
     * （「刚才那 3 秒」），绝对值只用来跟 AI 的往返对照。
     */
    private func captureTimeNs(frameCount: Int) -> Int64 {
        let timeNs = captureAnchorNs + captureSampleIndex * 1_000_000_000 / Int64(AudioSession.sampleRate)
        captureSampleIndex += Int64(frameCount)
        return timeNs
    }

    /// 采集起点（墙钟纳秒）。
    private var captureAnchorNs: Int64 = 0

    /// 已经过的采集样本数。
    private var captureSampleIndex: Int64 = 0

    /// 当前墙钟纳秒。
    static func nowNs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1_000_000_000.0)
    }
}

/// 采集引擎的错误。
enum AudioEngineError: LocalizedError {
    case unexpectedSampleRate(Double)
    case notMono(Int)

    var errorDescription: String? {
        switch self {
        case .unexpectedSampleRate(let rate):
            return "采集采样率是 \(Int(rate)) Hz，不是预期的 48000 Hz —— 换设备或音频路由再试。"
        case .notMono(let count):
            return "采集是 \(count) 声道，预期单声道。"
        }
    }
}
