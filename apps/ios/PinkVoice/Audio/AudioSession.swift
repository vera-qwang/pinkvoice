import AVFoundation
import Foundation

/// 音频会话的配置。
///
/// ## 为什么必须用 `.measurement` 模式
///
/// iOS 默认会做一些「友好」的信号处理：
/// 自动增益（AGC）和一些滤波。它们对**录音**是好事（人声更清楚），
/// 但对**音高分析**是灾难 —— 系统增益会改变信号的幅度包络，
/// 而 YIN 靠包络找周期，增益一漂，检出的频率就会跟着漂。
///
/// Android 那边是显式关掉 `AutomaticGainControl` 和 `NoiseSuppressor`
/// （见 `VoiceEngine`），iOS 这边的对应物就是 `.measurement` 模式 ——
/// Apple 文档写明：measurement 模式**不做自动增益调整**。
///
/// 这一点不做的话，iOS 的读数会和 Android 对不上，而且很难查 ——
/// 症状是「偶尔偏高半个档位」，看起来像算法问题，其实是系统在动手。
enum AudioSession {

    /// 采集 + 播放用的采样率。
    ///
    /// 48 kHz —— 和 Android 版一致。
    /// 采样率必须一致，否则 `FirDecimator` 的抽头数与截止频率就变了，
    /// 两端的读数会差。
    static let sampleRate: Double = 48000

    /// 分析用的采样率（16 kHz）。
    ///
    /// 分析链路在共享核心里（`PitchPipeline`），这里只负责喂原始采集数据。
    static let analysisRate: Int = 16000

    /// 配置会话。
    ///
    /// - Parameters:
    ///   - allowBluetooth: 是否允许蓝牙耳机。
    ///     蓝牙（A2DP）延迟很大（Android 版实测 378–410 ms），
    ///     戴蓝牙练实时音准效果差，但**能返听**总比不能强。
    /// - Throws: 配置失败（一般是权限没给，或者别的 App 正占着麦克风）。
    static func configure(allowBluetooth: Bool) throws {
        let session = AVAudioSession.sharedInstance()

        var options: AVAudioSession.CategoryOptions = [.allowBluetoothA2DP]
        if allowBluetooth {
            options.insert(.allowBluetooth)
        }

        try session.setCategory(
            .playAndRecord,
            mode: .measurement,
            options: options
        )
        try session.setPreferredSampleRate(sampleRate)
        // 缓冲越小延迟越低，但太小会频繁丢样。
        // 20 ms 是个折中：够小，返听跟手；够大，蓝牙也能稳定跑。
        try session.setPreferredIOBufferDuration(0.02)
        try session.setActive(true, options: .notifyOthersOnDeactivation)
    }

    /// 停掉会话（停止监听时调用，释放麦克风）。
    static func deactivate() {
        try? AVAudioSession.sharedInstance().setActive(
            false,
            options: .notifyOthersOnDeactivation
        )
    }

    /// 当前的输出设备类型。
    ///
    /// 用来判断「有没有耳机」—— 没有耳机时**不能返听**
    /// （扬声器会把麦克风的声音再播回来，形成啸叫，而且分析到的
    /// 也是被延迟污染的声音）。
    ///
    /// 与 Android 的判定口径一致：
    /// 蓝牙（.bluetoothA2DP / .bluetoothHFP / .bluetoothLE）、
    /// 有线耳机（.headphones）、USB 耳机都算「有耳机」。
    enum OutputKind: Equatable {
        case bluetooth
        case wired
        case speaker
        case other

        /// 能不能返听。
        var canMonitor: Bool {
            switch self {
            case .bluetooth, .wired:
                return true
            case .speaker, .other:
                return false
            }
        }

        /// 给界面显示的名字。
        var displayName: String {
            switch self {
            case .bluetooth: return "蓝牙"
            case .wired: return "耳机"
            case .speaker: return "扬声器"
            case .other: return "未知设备"
            }
        }
    }

    /// 采集 + 播放的固有延迟（毫秒）—— **估计值**。
    ///
    /// ## 为什么只是估计
    ///
    /// Android 那边能用 `AudioTimestamp` / `AudioTrack.getTimestamp()` 量出
    /// 真实的延迟（蓝牙耳机实测 378–410 ms），iOS **没有等价物** ——
    /// `inputLatency` / `outputLatency` 是系统**报的**数字，
    /// 不是实测的；蓝牙链路上尤其不准。
    ///
    /// 所以界面上要标「估计值」，不能像 Android 那样写一个精确数字。
    static var estimatedLatencyMs: Double {
        let session = AVAudioSession.sharedInstance()
        return (session.inputLatency + session.outputLatency) * 1000
    }

    /// 当前的输出设备。
    static func currentOutput() -> OutputKind {
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs
        guard let port = outputs.first else { return .other }

        switch port.portType {
        case .bluetoothA2DP, .bluetoothHFP, .bluetoothLE:
            return .bluetooth
        case .headphones, .usbAudio:
            return .wired
        case .builtInSpeaker:
            return .speaker
        default:
            // AirPods 在 iOS 上会报 .bluetoothA2DP，Mac 上可能报 .headphones。
            return .other
        }
    }
}
