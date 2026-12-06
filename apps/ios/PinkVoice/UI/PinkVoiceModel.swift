import AVFoundation
import Foundation
import SwiftUI
import UIKit
import PinkVoiceKit

/// 监听状态。
enum ListenState: Equatable {
    /// 没在监听。
    case idle
    /// 正在监听。
    case running
    /// 出错了。
    case failed(String)

    var isRunning: Bool { self == .running }
}

/// 外观主题。
enum ThemeMode: String, CaseIterable {
    case system
    case light
    case dark

    var displayName: String {
        switch self {
        case .system: return "跟随系统"
        case .light: return "浅色"
        case .dark: return "深色"
        }
    }
}

/// App 的主模型。
///
/// ## 它管什么
///
/// - 采集引擎的起停；
/// - 共享核心的音高分析器（`PitchAnalyzerBridge`）；
/// - 界面要显示的读数；
/// - 设置项。
///
/// ## 它**不**管什么
///
/// 分析算法、频率换算、音名 —— 全在共享核心里（`PinkVoiceCore`），
/// 和 Android 共用同一份实现。这样两端读数必然一致。
@MainActor
final class PinkVoiceModel: ObservableObject {

    // MARK: 共享核心

    /// 音高分析器（Kotlin/Native 的门面）。
    private let analyzer = PitchAnalyzerBridge(
        captureRate: 48000,
        analysisRate: 16000
    )

    // MARK: 采集

    /// 采集引擎。
    private let engine = AudioEngine()

    // MARK: 状态

    /// 监听状态。
    @Published private(set) var state: ListenState = .idle

    /// 麦克风权限状态。
    @Published private(set) var micPermission: MicPermissionState = .unknown

    /// 当前输出设备（有没有耳机）。
    @Published private(set) var output: AudioSession.OutputKind = .speaker

    /// 曲线数据。
    @Published private(set) var curvePoints: [CurvePoint] = []

    /// 当前频率（Hz）。0 = 没检出。
    @Published private(set) var currentHz: Double = 0

    /// 当前音名。
    @Published private(set) var currentNote: String = ""

    /// 当前偏差（音分）。
    @Published private(set) var currentCents: Double = 0

    /// 窗口内的平均音高（Hz）。
    @Published private(set) var averageHz: Double = 0

    /// 窗口内的平均响度。
    @Published private(set) var averageRms: Double = 0

    /// 窗口内的峰值响度。
    @Published private(set) var peakRms: Double = 0

    /// 输入电平（0..1）。
    @Published private(set) var level: Double = 0

    /// 偏差指针的显示值（capped 到 ±50）。
    @Published private(set) var displayCents: Double = 0

    /// 正在回放。
    @Published private(set) var isReplaying: Bool = false

    /// 回放按钮是否可用（有没有录到声音）。
    @Published private(set) var canReplay: Bool = false

    // MARK: 设置

    /// 显示窗口（秒）。
    @Published var windowSeconds: Int = 10 {
        didSet {
            // Kotlin 的 Int 在 Swift 侧是 Int32。
            analyzer.windowSeconds = Int32(windowSeconds)
            updateCurvePointCount()
            UserDefaults.standard.set(windowSeconds, forKey: Keys.windowSeconds)
        }
    }

    /// 外观。
    @Published var themeMode: ThemeMode = ThemeMode(rawValue: UserDefaults.standard.string(forKey: Keys.theme) ?? "system") ?? .system {
        didSet { UserDefaults.standard.set(themeMode.rawValue, forKey: Keys.theme) }
    }

    /// 频率范围下限（Hz）。
    @Published var rangeMin: Double = 80 {
        didSet { UserDefaults.standard.set(rangeMin, forKey: Keys.rangeMin) }
    }

    /// 频率范围上限（Hz）。
    @Published var rangeMax: Double = 270 {
        didSet { UserDefaults.standard.set(rangeMax, forKey: Keys.rangeMax) }
    }

    /// 频率范围（供曲线视图用）。
    var frequencyRange: ClosedRange<Double> {
        let lo = min(rangeMin, rangeMax)
        let hi = max(rangeMin, rangeMax)
        return lo...max(hi, lo + 1)
    }

    /// 按「窗口长度 × 帧率」算曲线要多少个点。
    ///
    /// ## 为什么不能写死
    ///
    /// YIN 每秒出 62.5 帧（16 kHz ÷ 256 跳距）。
    /// 10 秒窗口就是 625 个点 —— 只给 240 个的话，
    /// 曲线只覆盖最近 **3.8 秒**，左边一大片是空的，
    /// 看起来像「数据丢了」。
    ///
    /// 多留 8 个点的余量：分析帧偶尔会丢一帧（切页、暂停），
    /// 留点余量就不会把最左边那一小段切掉。
    private func updateCurvePointCount() {
        let fps = Int(analyzer.framesPerSecond)
        analyzer.curvePoints = Int32(fps * windowSeconds + 8)
    }

    /// 频率 → 音名。
    ///
    /// 走共享核心的 `PitchMath` —— 和 Android 同一份实现，
    /// 所以「平均音高」这一格的音名两端一定一致。
    func noteName(for hz: Double) -> String {
        analyzer.noteName(hz: hz)
    }

    /// 这个频率在女声区吗（分界线 E3 归女声区）。
    ///
    /// 和曲线上色带的边界是**同一个判定**（`VoiceBands`），
    /// 所以读数卡的颜色和曲线的色带永远对得上。
    func isFemaleBand(_ hz: Double) -> Bool {
        hz >= analyzer.femaleBandBoundaryHz
    }

    /// 采集 + 播放的固有延迟（毫秒）—— **估计值**。
    ///
    /// iOS 拿不到 Android 那种实测延迟，所以界面必须标「估计」。
    var estimatedLatencyMs: Double {
        AudioSession.estimatedLatencyMs
    }

    /// 窗口的秒数。
    var windowSecondsDouble: Double { Double(windowSeconds) }

    // MARK: 生命周期

    init() {
        let defaults = UserDefaults.standard
        windowSeconds = defaults.object(forKey: Keys.windowSeconds) as? Int ?? 10
        rangeMin = defaults.object(forKey: Keys.rangeMin) as? Double ?? 80
        rangeMax = defaults.object(forKey: Keys.rangeMax) as? Double ?? 270
        analyzer.windowSeconds = Int32(windowSeconds)
        updateCurvePointCount()

        engine.onSamples = { [weak self] samples, count, timeNs in
            self?.handleSamples(samples, count: count, timeNs: timeNs)
        }

        // 分析域数据（16 kHz）转发给引擎 ——
        // AI 实时语音的上行音频要的就是这份数据。
        //
        // 同一份信号既用来分析，也用来上传 ——
        // 所以「AI 听到的」和「App 分析的」必然是同一段声音。
        // `[weak self]` —— 这个闭包会被 `analyzer` 持有，
        // 而 `analyzer` 又是 self 的属性。捕获强 self 就是环。
        analyzer.setAnalysisSamplesListener(
            listener: AnalysisSamplesForwarder { [weak self] samples, count in
                self?.engine.onAnalysisSamples?(samples, count)
            }
        )

        // AI 设置：从存储里读出来。
        let ai = aiSettingsStore.load()
        aiWorkspaceId = ai.workspaceId
        aiApiKey = ai.apiKey
        aiVoice = ai.voice

        engine.observeRouteChanges { [weak self] kind in
            Task { @MainActor in
                guard let self else { return }
                self.output = kind
                // 插拔耳机要立刻反映到返听上：
                // 插上 → 自动开返听；拔掉 → 自动退回「仅监测」。
                // （Android 版是同一套逻辑：见 `VoiceEngine` 的
                // `AudioDeviceCallback` 监听。）
                if self.state.isRunning {
                    self.applyMonitoring()
                }
            }
        }
        refreshPermission()
    }

    /// 麦克风权限状态。
    enum MicPermissionState: Equatable {
        case unknown
        case granted
        case denied
    }

    /// 查一次麦克风权限。
    func refreshPermission() {
        switch AVAudioApplication.shared.recordPermission {
        case .granted:
            micPermission = .granted
        case .denied:
            micPermission = .denied
        case .undetermined:
            micPermission = .unknown
        @unknown default:
            micPermission = .unknown
        }
    }

    /// 申请麦克风权限。
    func requestPermission() {
        AVAudioApplication.requestRecordPermission { [weak self] granted in
            Task { @MainActor in
                self?.micPermission = granted ? .granted : .denied
            }
        }
    }

    // MARK: 监听

    /// 开始监听。
    func start() {
        guard !state.isRunning else { return }
        guard micPermission == .granted else {
            requestPermission()
            return
        }

        do {
            try AudioSession.configure(allowBluetooth: true)
            analyzer.reset()
            try engine.start()
            output = engine.outputKind
            // 返听：没耳机就只监测。
            engine.monitor.volume = Float(monitorVolume)
            applyMonitoring()
            state = .running
            // 练声时不能息屏 —— 息屏就看不到曲线了。
            UIApplication.shared.isIdleTimerDisabled = true
            startRefreshTimer()
        } catch {
            state = .failed(error.localizedDescription)
        }
    }

    /// 停止监听。
    func stop() {
        guard state.isRunning else { return }
        engine.monitor.stop()
        engine.stop()
        AudioSession.deactivate()
        UIApplication.shared.isIdleTimerDisabled = false
        stopRefreshTimer()
        state = .idle
        curvePoints = []
        currentHz = 0
        currentNote = ""
        currentCents = 0
        averageHz = 0
        averageRms = 0
        peakRms = 0
        level = 0
    }

    /// 要不要返听。
    ///
    /// 跟耳机状态联动：没耳机就强制关掉。
    @Published var monitoringEnabled: Bool = true {
        didSet { applyMonitoring() }
    }

    /// 切到「仅监测」还是「监测 + 返听」。
    ///
    /// 没接耳机时**不能返听** —— 扬声器会把麦克风的声音再播回来，
    /// 形成啸叫，而且分析到的也是被延迟污染的声音。
    var canMonitor: Bool { output.canMonitor }

    /// 当前是不是「仅监测」模式。
    var isMonitorOnly: Bool { !canMonitor }

    /// 返听音量（0..1）。
    @Published var monitorVolume: Double = 1.0 {
        didSet {
            engine.monitor.volume = Float(monitorVolume)
        }
    }

    /// 降噪强度（0..1）。
    ///
    /// **只影响耳朵里听到的** —— 曲线和读数仍然是真实声音。
    /// （分析走原始信号；见 `NoiseGateBridge` 的说明。）
    @Published var noiseReductionLevel: Double = 0 {
        didSet {
            engine.monitor.noiseReductionLevel = noiseReductionLevel
        }
    }

    // MARK: AI 设置

    /// AI 对话是否开启。
    @Published var aiEnabled: Bool = false

    /// 业务空间 ID。
    @Published var aiWorkspaceId: String = "" {
        didSet { persistAiSettings() }
    }

    /// API Key。
    @Published var aiApiKey: String = "" {
        didSet { persistAiSettings() }
    }

    /// 音色。
    @Published var aiVoice: String = "" {
        didSet { persistAiSettings() }
    }

    /// AI 配置齐了没有（有服务地址 + API Key）。
    ///
    /// 没配齐就只显示「去配置」，不让人点一个必然失败的接通。
    var isAiConfigured: Bool {
        aiSettingsStore.load().endpoint != nil
            && !aiSettingsStore.load().trimmedKey.isEmpty
    }

    /// 可选的音色（共享核心的清单）。
    var aiVoices: [VoiceOption] {
        Voices.shared.forEntry(entryModel: aiEntryModel)
    }

    /// 入口模型（决定用哪一族音色）。
    private var aiEntryModel: String = "qwen-audio-3.1-realtime-flash"

    /// AI 设置存储。
    private let aiSettingsStore = AiSettingsStore(prefs: IosPrefs())

    /// AI 对话控制器。
    ///
    /// 懒加载 —— 用户没开 AI 对话时不建它
    /// （省掉 `AVAudioEngine` 的额外连接）。
    private(set) lazy var ai: AiConversationController = {
        let controller = AiConversationController(engine: engine)
        // 上行音频从「分析域数据」里拿 —— 那正是 16 kHz，AI 要的就是这个。
        engine.onAnalysisSamples = { samples, count in
            // `count` 在 AnalysisHandler 里是 Int（Swift 的）——
            // `feedAnalysis` 要 Int32（Kotlin 的 Int）。这里对齐。
            controller.feedAnalysis(samples: samples, count: Int32(count))
        }
        return controller
    }()

    /// 把 AI 设置写回存储。
    private func persistAiSettings() {
        let settings = aiSettingsStore.load().updating(
            workspaceId: aiWorkspaceId,
            apiKey: aiApiKey,
            voice: aiVoice
        )
        aiSettingsStore.save(settings: settings)
    }

    /// 开始回放最近 [windowSeconds] 秒。
    ///
    /// - Returns: 没录到声音就放不了。
    @discardableResult
    func startReplay() -> Bool {
        guard state.isRunning else { return false }
        let started = engine.replay.start(seconds: windowSeconds)
        isReplaying = started
        return started
    }

    /// 停止回放。
    func stopReplay() {
        engine.replay.stop()
        isReplaying = false
    }

    /// 把「有没有耳机」这个事实落实到返听开关上。
    private func applyMonitoring() {
        let want = monitoringEnabled && canMonitor
        engine.monitoringEnabled = want
        if want {
            engine.monitor.start()
        } else {
            engine.monitor.stop()
        }
    }

    // MARK: 内部

    /// 采集回调（在音频线程上）。
    private nonisolated func handleSamples(_ samples: [Float], count: Int, timeNs: Int64) {
        // **回放优先**：回放期间分析要看「正在播的那一段」，
        // 不是麦克风里的实时声音 —— 否则耳朵在听回放、眼睛看的是实时信号，
        // 两边对不上，回放就没有对比的意义了。
        //
        // （Android 版特意做过这件事，见 `VoiceEngine` 的回放支路。）
        let replaySamples = engine.replay.takeReplaySamples()
        let feed: [Float]
        let feedCount: Int
        if let replaySamples, replaySamples.count > 0 {
            feed = replaySamples.samples
            feedCount = replaySamples.count
        } else {
            // 共享核心的分析是**同步**的，必须在音频线程上做完
            // —— 放到别处会积压，延迟就上去了。
            feed = samples
            feedCount = count
        }

        // 灌给共享核心。
        //
        // 跨语言的成本：`KFloatArray.set(index:value:)` 传的是普通 C
        // `float`（不是装箱的 NSNumber），每次约 20 ns —— 48 kHz 下 0.2% CPU。
        // 数组复用，不每次分配。
        let kotlinArray = analyzerInput.buffer(count: feedCount)
        for i in 0..<feedCount {
            kotlinArray.set(index: Int32(i), value: feed[i])
        }
        analyzerBridge.submit(samples: kotlinArray, count: Int32(feedCount), timeNs: timeNs)

        // **不在这里刷新界面。**
        //
        // 之前每个音频块都 `Task { @MainActor in refreshReadouts() }` ——
        // 50 块/秒就是 50 个 Task、50 次主线程跳转，
        // 而且和 30 Hz 的定时器重复干活。
        //
        // 现在界面统一由定时器刷（见 `startRefreshTimer`）：
        // 音频线程只做分析，不碰 UI，也不制造 Task。
        // 这对避免音频爆音是实打实的（主线程忙的时候不会反压到音频线程）。
    }

    /// 分析用的 Kotlin 数组（复用，容量只增不减）。
    ///
    /// ## 它在哪个线程上用
    ///
    /// **音频线程**（采集回调里）。不是 UI 状态，所以不该被 @MainActor 管着。
    ///
    /// ## 为什么不用 `nonisolated`
    ///
    /// Swift 5.10 不允许给**存储属性**加 `nonisolated`
    /// （Swift 6 才有 `nonisolated(unsafe)`）。
    ///
    /// 所以这两个成员挪到一个**不隔离**的类型里 ——
    /// 见 `AnalyzerInputBuffer`。
    private let analyzerInput = AnalyzerInputBuffer()

    /// 共享核心的引用（给音频线程用）。
    private nonisolated var analyzerBridge: PitchAnalyzerBridge { analyzer }

    /// 刷新界面读数。
    private func refreshReadouts() {
        currentHz = analyzer.currentHz()
        currentNote = analyzer.currentNoteName()
        currentCents = analyzer.currentCents()
        averageHz = analyzer.averageHz()
        averageRms = analyzer.averageRms()
        peakRms = analyzer.peakRms()

        // 回放按钮：录到过声音就能放。
        //
        // 环形缓冲里只要有数据就够回放（哪怕只有 0.1 秒）。
        canReplay = engine.replay.core.recordedBytes() > 0

        // 偏差指针：夹到 ±50（量程之外没有意义）。
        displayCents = max(-50, min(50, currentCents))

        // 电平：RMS 归一化（-60 dB → 0，满刻度 → 1）。
        let rms = analyzer.currentRms()
        if rms > 0 {
            let db = 20 * log10(rms)
            level = max(0, min(1, (db + 60) / 60))
        } else {
            level = 0
        }

        refreshCurve()
    }

    /// 刷新曲线数据。
    private func refreshCurve() {
        var points: [CurvePoint] = []
        points.reserveCapacity(240)
        let endNs = analyzer.latestTimeNs()
        analyzer.readCurve(
            listener: CurvePointCollector(endNs: endNs, into: &points)
        )
        curvePoints = points
    }

    /// 刷新定时器（界面读数 30 Hz 刷新一次就够，不用每帧刷）。
    private var refreshTimer: Timer?
    private var lastRefresh = Date.distantPast

    /// 启动刷新定时器。
    private func startRefreshTimer() {
        stopRefreshTimer()
        let timer = Timer(timeInterval: 1.0 / 30.0, repeats: true) { [weak self] _ in
            Task { @MainActor in
                guard let self, self.state.isRunning else { return }
                // 读数 + 曲线都在这儿刷。30 Hz 足够 ——
                // 人眼分辨不出更快的刷新，而曲线上一次才 15 ms 的位移。
                self.refreshReadouts()
            }
        }
        RunLoop.main.add(timer, forMode: .common)
        refreshTimer = timer
    }

    /// 停掉刷新定时器。
    private func stopRefreshTimer() {
        refreshTimer?.invalidate()
        refreshTimer = nil
    }

    /// 设置项的键名。
    private enum Keys {
        static let windowSeconds = "pinkvoice.windowSeconds"
        static let theme = "pinkvoice.theme"
        static let rangeMin = "pinkvoice.rangeMin"
        static let rangeMax = "pinkvoice.rangeMax"
    }
}
