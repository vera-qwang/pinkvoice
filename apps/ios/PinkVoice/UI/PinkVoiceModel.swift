import Foundation
import SwiftUI
import UIKit
import PinkVoiceCore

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

    // MARK: 设置

    /// 显示窗口（秒）。
    @Published var windowSeconds: Int = 10 {
        didSet {
            analyzer.windowSeconds = windowSeconds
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

    /// 窗口的秒数。
    var windowSecondsDouble: Double { Double(windowSeconds) }

    // MARK: 生命周期

    init() {
        let defaults = UserDefaults.standard
        windowSeconds = defaults.object(forKey: Keys.windowSeconds) as? Int ?? 10
        rangeMin = defaults.object(forKey: Keys.rangeMin) as? Double ?? 80
        rangeMax = defaults.object(forKey: Keys.rangeMax) as? Double ?? 270
        analyzer.windowSeconds = windowSeconds
        analyzer.curvePoints = 240

        engine.onSamples = { [weak self] samples, count, timeNs in
            self?.handleSamples(samples, count: count, timeNs: timeNs)
        }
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

    /// 要不要返听。
    ///
    /// 跟耳机状态联动：没耳机就强制关掉。
    @Published var monitoringEnabled: Bool = true {
        didSet { applyMonitoring() }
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
        // 共享核心的分析是**同步**的，必须在音频线程上做完
        // —— 放到别处会积压，延迟就上去了。
        //
        // `submit` 是批量接口：一次跨语言调用传整块样本，
        // 而不是让 Swift 逐个 `KotlinFloatArray.set(index:value:)` ——
        // 后者每写一个样本要过一遍 ObjC 桥，2048 个样本就是 2048 次。
        analyzerBridge.submit(samples: samples, count: count, timeNs: timeNs)

        // 读数刷新放到主线程（每帧 20–30 次，不算多）。
        Task { @MainActor [weak self] in
            self?.refreshReadouts()
        }
    }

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
        analyzer.readCurve { timeNs, hz, _, _ in
            points.append(
                CurvePoint(
                    hz: Double(hz),
                    secondsAgo: Double(endNs - timeNs) / 1_000_000_000.0
                )
            )
        }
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
                // 音频回调已经更新了读数，这里只需要刷新曲线。
                self.refreshCurve()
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
