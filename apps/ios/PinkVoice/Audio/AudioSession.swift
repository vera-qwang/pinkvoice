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
    ///
    /// ## 这是「App 内部用的」采样率，不是「硬件给的」
    ///
    /// `setPreferredSampleRate(48000)` 只是**请求**——
    /// 硬件给多少由音频路由决定：
    /// 插上 AirPods 走蓝牙 HFP 链路时，输入会变成 **24 kHz**。
    ///
    /// 所以采集层有一层转换（见 `CaptureConverter`）：
    /// 无论硬件给多少，往下游送的都是 48 kHz。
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

        // **必须带 `.defaultToSpeaker`** —— 这是「回放没声音」的那个坑。
        //
        // `.playAndRecord` 的默认输出是**听筒**（receiver），不是扬声器。
        // 实测（iPhone 15 Pro Max / iOS 26.6）不加这个选项时，监听期间的路由是
        //   outputs=[Receiver/'接收器']
        // 于是没戴耳机时：
        //
        // - 回放（`ReplayPlayer`）从听筒出声 —— 音量小到**像没声音**，
        //   手机放桌上基本听不见（Android 那边是 `USAGE_MEDIA`，正常外放）；
        // - 返听本来就不会开（`canMonitor == false`），所以不存在啸叫风险。
        //
        // 加了这个选项之后，没耳机时输出是 **Speaker**，
        // 和 Android 的行为一致。
        var options: AVAudioSession.CategoryOptions = [.allowBluetoothA2DP, .defaultToSpeaker]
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
        //
        // ## 真机实测（iPhone 15 Pro Max / iOS 26.6）
        //
        // 请求 20 ms → 系统给 4800 帧（100 ms）；
        // 请求 10 ms → 还是 4800 帧（100 ms）。
        // **内置麦的输入缓冲是系统定死的**，请求改不动。
        //
        // 后果：采集数据每 ~102 ms 一大块送到，
        // 曲线更新的节奏被限制在 10 Hz（一顿一顿的根因）。
        // 兜底在 `AudioEngine` 里：把大块切成 1024 帧的小块喂分析。
        try session.setPreferredIOBufferDuration(0.005)
        try session.setActive(true, options: .notifyOthersOnDeactivation)

        #if DEBUG
        NSLog("[AudioSession] ioBuffer=%.4fs inputLatency=%.4fs outputLatency=%.4fs sampleRate=%.0f route=%@",
              session.ioBufferDuration, session.inputLatency,
              session.outputLatency, session.sampleRate, describeRoute())
        #endif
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
        let session = AVAudioSession.sharedInstance()
        let outputs = session.currentRoute.outputs
        guard let port = outputs.first else { return .other }

        #if DEBUG
        // 真机排查用：端口类型不在已知列表里时，界面上只会显示「未知」，
        // 看不出到底是「类型不认识」还是「路由是空的」。所以把原始值打出来。
        print("[AudioSession] route \(describeRoute())")
        #endif

        switch port.portType {
        case .bluetoothA2DP, .bluetoothHFP, .bluetoothLE:
            return .bluetooth
        case .headphones, .usbAudio:
            return .wired
        case .builtInSpeaker, .builtInReceiver:
            // `.builtInReceiver` = **听筒**（`AVAudioSessionPortBuiltInReceiver`）。
            //
            // 真机上的坑：会话类别是 `.playAndRecord` 时，
            // 系统把**输出**路由到听筒（不是扬声器）——
            // 实测 iPhone 15 Pro Max 监听时路由是
            //   outputs=[Receiver/'接收器'] inputs=[MicrophoneBuiltIn/'iPhone麦克风']
            // 之前没把听筒列进已知类型，落到 `default` → `.other`
            // → 界面右上角显示「未知」。
            //
            // 听筒和扬声器一样**不是耳机**，所以同样不能返听
            // （扬声器/听筒返听都会啸叫）。
            return .speaker
        default:
            // AirPods 在 iOS 上会报 .bluetoothA2DP，Mac 上可能报 .headphones。
            return .other
        }
    }

    /// 当前的音频路由（人类可读）。
    ///
    /// 真机上「未知」标签的两种典型原因：
    ///
    /// 1. **路由是空的** —— 会话刚激活，路由还没解析出来，
    ///    `currentRoute.outputs` 此刻是空数组；
    /// 2. **端口类型不认识** —— 比如 iOS 26 上新的端口类型，
    ///    `portType` 落在已知列表之外。
    ///
    /// 分不清这两种情况就只能靠猜，所以留一个能直接看的描述。
    static func describeRoute() -> String {
        let route = AVAudioSession.sharedInstance().currentRoute
        let outs = route.outputs
            .map { "\($0.portType.rawValue)/'\($0.portName)'" }
            .joined(separator: ",")
        let ins = route.inputs
            .map { "\($0.portType.rawValue)/'\($0.portName)'" }
            .joined(separator: ",")
        return "outputs=[\(outs)] inputs=[\(ins)]"
    }
}
