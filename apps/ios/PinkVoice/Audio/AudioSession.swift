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
    ///   - allowBluetooth: 是否允许**蓝牙通话链路**（HFP）。
    ///     蓝牙（A2DP）延迟很大（Android 版实测 378–410 ms），
    ///     戴蓝牙练实时音准效果差，但**能返听**总比不能强。
    ///     注意：A2DP 那条**一直开着**（`options` 里固定有
    ///     `.allowBluetoothA2DP`），这个开关管的是 HFP。
    /// - Throws: 配置失败（一般是权限没给，或者别的 App 正占着麦克风）。
    /// 当前用的会话模式（`configure` 时记下来）。
    ///
    /// `.voiceChat` 和 Bluetooth HFP 是雷区：真机上路由切到 HFP 时，
    /// 后台重启的第一步 `engine.stop()` 就会永久卡住，
    /// 之后用户按停止又去动同一个引擎 → 双双卡死。
    /// 所以模型层要知道「现在是不是 `.voiceChat`」，好决定路由变化时
    /// 是「重启」还是「优雅停止」。
    private(set) static var currentMode: AVAudioSession.Mode = .measurement

    static var isVoiceChatMode: Bool { currentMode == .voiceChat }

    /// 现在是不是媒体播放通道（回放期间）。
    ///
    /// 单独一个标志 —— `.playback` 是**类别**不是模式，塞不进 `currentMode`。
    private(set) static var isPlaybackMode = false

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
            // `.allowBluetoothHFP` —— iOS 8 起的名字。
            //
            // 老的 `.allowBluetooth` 在 iOS 8 被**改名**成它
            // （不是废弃的行为，值也一样），所以这里用新名字，
            // 免得每次编译都报一条 deprecation。
            //
            // 它管的是 **HFP**（通话链路）那条 —— 和 `.allowBluetoothA2DP`
            // （立体声链路）不是一回事，两个都要才能「蓝牙耳机都能用」。
            options.insert(.allowBluetoothHFP)
        }

        // ## 为什么是 `.voiceChat` 而不是 `.measurement`
        //
        // `.measurement` 会关掉系统的**全部**处理（AGC / 降噪 / 高通），
        // 换来的是绝对准确的声学读数。但它也意味着：
        //
        // - 环境的 50 Hz 工频及其 100 Hz 谐波原封不动进分析器 →
        //   真机上**每句话开头闪一个 G2**（≈100 Hz）；
        // - Android 用 `VOICE_RECOGNITION` 采集源，自带 ~80–100 Hz 高通，
        //   从来没有这个问题 —— 两端因此行为不一致。
        //
        // 换成 `.voiceChat`：走系统的语音处理链（高通 + 降噪 + AGC + 回波消除），
        // 嗡声被系统滤掉，和 Android 的口径接近。
        //
        // **代价**：「环境响度 / 响度范围」变成**相对值**
        //（AGC 会把电平拉平，不再是绝对 dBFS）。用户已确认接受这个取舍。
        //
        // 另外顺带的好处：系统回波消除开着，扬声器下也不容易啸叫。
        // ## 统一用 `.voiceChat`（2026-12-13 真机结论）
        //
        // `.measurement` 关掉系统全部处理，读数绝对准确，但**底噪大**：
        // 环境工频的 100 Hz 谐波进分析器（句首闪 G2），
        // 返听和回放也都带着明显的沙沙声。
        //
        // `.voiceChat` 走系统的语音处理（NS + AGC + 回波消除），干净得多。
        //
        // 曾经怀疑 `.voiceChat` 和 Bluetooth HFP 冲突导致卡死 ——
        // **实测证伪**：真正的原因是「路由变化时在后台重启里调
        // `deactivate()` + 重建引擎」。现在路由变化只做
        // 「立刻停引擎 → 延后重建」，两条路都稳。
        //
        // 代价：「环境响度 / 响度范围」变成**相对值**（AGC 会拉平电平），
        // 用户已确认接受。
        //
        // 工频嗡声另有共享核心的 100 Hz 陷波兜底
        //（`PitchPipeline.humNotch`，有单测守着）。
        let mode: AVAudioSession.Mode = .voiceChat

        try session.setCategory(
            .playAndRecord,
            mode: mode,
            options: options
        )
        // **`.voiceChat` 会把输出默认送到听筒**（它按"打电话"理解）。
        //
        // `.defaultToSpeaker` 在这个模式下不保证生效 —— 真机上表现为
        // 外放时声音从听筒出来（又小又闷），插上耳机反而正常。
        // 所以显式覆盖一次：没耳机 → 强制扬声器；有耳机 → 还原。
        let wiredOrWirelessHeadphone: Set<AVAudioSession.Port> = [
            .headphones, .bluetoothA2DP, .bluetoothHFP, .bluetoothLE, .usbAudio,
        ]
        let usingHeadphones = session.currentRoute.outputs.contains {
            wiredOrWirelessHeadphone.contains($0.portType)
        }
        do {
            try session.overrideOutputAudioPort(usingHeadphones ? .none : .speaker)
            #if DEBUG
            NSLog("[AudioSession] overrideOutputAudioPort: %@",
                  usingHeadphones ? "none" : "speaker")
            #endif
        } catch {
            #if DEBUG
            NSLog("[AudioSession] overrideOutputAudioPort failed: %@", "\(error)")
            #endif
        }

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
    /// 回放专用：切成**媒体播放**通道。
    ///
    /// ## 为什么必须换
    ///
    /// App 平时用 `.playAndRecord` + `.defaultToSpeaker` ——
    /// 这在 iOS 里属于**通话场景**，系统给它的是**通话音量曲线**，
    /// 同一个滑块位置比媒体播放低 6~10 dB。
    ///
    /// 真机实测：数字信号推到 -14 dBFS、系统音量 50%，用户仍觉得"回放很小"；
    /// 而 Android 端一直用 `STREAM_MUSIC`（媒体流）——
    /// 两端在同一个滑块位置本来就不该差这么多（这条是我 review 漏掉的）。
    ///
    /// 回放不需要麦克风，所以切成 `.playback`：走媒体音量曲线，
    /// 也不经过 `.playAndRecord` 的通话处理。
    static func configureForPlayback() {
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playback, mode: .default, options: [])
            try session.setActive(true)
            isPlaybackMode = true
            #if DEBUG
            NSLog("[AudioSession] playback category: %@ vol=%.2f",
                  describeRoute(), session.outputVolume)
            #endif
        } catch {
            #if DEBUG
            NSLog("[AudioSession] playback configure failed: %@", "\(error)")
            #endif
        }
    }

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
