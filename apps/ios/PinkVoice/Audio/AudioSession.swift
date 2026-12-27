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

    /// 我们强制过扬声器（听筒 → 扬声器）—— 粘性，直到耳机出现。
    private static var forcedSpeakerOutput = false

    /// 上次设置的输出覆盖；nil = 还没设过。
    private static var appliedOutputOverride: AVAudioSession.PortOverride?

    /// 设置输出端口覆盖 —— **只在需要变的时候才调用**。
    ///
    /// ## 为什么不能每次都调
    ///
    /// `overrideOutputAudioPort` 每调用一次都会触发一次**路由变化通知** →
    /// 路由变化的处理里要**重启采集** → 重启会重新 `configure()` →
    /// 又调一次 → **死循环**。
    ///
    /// 真机实测（iPhone 15 Pro Max + AirPods Pro）：路由在
    /// `Speaker` 和 `BluetoothHFP` 之间**每 25 秒横跳一次**，
    /// 每次横跳都要重启采集 —— 曲线也会跟着跳。
    private static func applyOutputOverride(_ want: AVAudioSession.PortOverride) {
        if let applied = appliedOutputOverride, applied == want { return }
        do {
            try AVAudioSession.sharedInstance().overrideOutputAudioPort(want)
            appliedOutputOverride = want
        } catch {
            #if DEBUG
            NSLog("[AudioSession] overrideOutputAudioPort failed: %@", "\(error)")
            #endif
        }
    }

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
            //
            // `.allowBluetoothHFP` 是新 SDK 才有的名字（本地 Xcode 27 才有），
            // CI 的 Xcode 16.4（iOS 18.5 SDK）没有 —— 旧 SDK 用回老名字，
            // 两者是同一个选项。不这样分，CI 的类型检查会挂在这。
            #if compiler(>=6.4)
            options.insert(.allowBluetoothHFP)
            #else
            options.insert(.allowBluetooth)
            #endif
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

        // ## 输出端口：只在**真的是听筒**时才强制扬声器
        //
        // `.voiceChat` 按「打电话」理解，默认把输出送到**听筒**。
        // category 的 `.defaultToSpeaker` 已经能兜住「没有耳机时用扬声器」，
        // 但这个模式下它不总是生效 —— 真机上出现过外放的声音从听筒出来
        //（又小又闷）。所以这里再兜一层。
        //
        // ### ⚠️ 判断依据必须是「当前输出是不是听筒」，**不能**是「有没有耳机」
        //
        // `overrideOutputAudioPort(.speaker)` 是**粘性**的：
        // 一旦设上，路由就被钉死在扬声器上 —— 即使蓝牙耳机已经连上，
        // `currentRoute.outputs` 里也只有扬声器，
        // 于是「有没有耳机」的判断永远为假 → 永远不清这个覆盖 →
        // **耳机连上了也还是外放**（死锁）。
        //
        // 真机实测：连着 Galaxy Buds Pro，连续启动两次 App，
        // 一次路由是 `BluetoothHFP`、一次是 `Speaker` —— 就是这个死锁。
        //
        // 所以：**先无条件清掉覆盖**，让系统按「有耳机用耳机」自己选；
        // 只有当输出**落在听筒上**（说明确实没有耳机可用）时才强制扬声器。
        let wiredOrWirelessHeadphone: Set<AVAudioSession.Port> = [
            .headphones, .bluetoothA2DP, .bluetoothHFP, .bluetoothLE, .usbAudio,
        ]
        let outputPorts = session.currentRoute.outputs
        let usingHeadphones = outputPorts.contains {
            wiredOrWirelessHeadphone.contains($0.portType)
        }
        let usingReceiver = outputPorts.contains { $0.portType == .builtInReceiver }
        // ## 决定要不要强制扬声器
        //
        // - 路由里有耳机 → `.none`（用耳机，别管系统选谁）；
        // - 输出落在**听筒**上 → `.speaker`（外放）。
        //   `.voiceChat` 按「打电话」理解，默认送听筒；
        //   category 的 `.defaultToSpeaker` 一般能兜住，
        //   但实测偶尔不生效（外放的声音从听筒出来，又小又闷）。
        // - 已经是扬声器 → `.none`（交给 `.defaultToSpeaker`）。
        //
        // `forcedSpeaker` 是**粘性**的：强制过一次就保持，
        // 直到耳机出现 —— 否则会在「听筒 ↔ 扬声器」之间来回翻。
        if usingHeadphones {
            forcedSpeakerOutput = false
            applyOutputOverride(.none)
        } else if forcedSpeakerOutput {
            applyOutputOverride(.speaker)
        } else if usingReceiver {
            forcedSpeakerOutput = true
            applyOutputOverride(.speaker)
        } else {
            applyOutputOverride(.none)
        }
        #if DEBUG
        NSLog("[AudioSession] output override: %@ (route=%@)",
              appliedOutputOverride.map { "\($0 == .speaker ? "speaker" : "none")" } ?? "none",
              outputPorts.map { "\($0.portName)" }.joined(separator: ","))
        #endif
        // 重新配置回录音会话，就离开了刚才可能处于的媒体播放通道。
        // （之前 recover 完一直忘了清，导致下一次 stopReplay 走错分支。）
        isPlaybackMode = false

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

    /// 当前的输出设备。
    ///
    /// ## 它带名字，不只是类型
    ///
    /// 以前只有一个 `Kind` 枚举，芯片上写「蓝牙」——
    /// 插着 AirPods 和插着另一副耳机，用户看到的字**一模一样**，
    /// 根本不知道声音现在从哪儿出来。
    ///
    /// 现在把**设备名**一起带上（路由端口的 `portName`），
    /// 芯片直接显示「AirPods Pro」这样的真名。
    ///
    /// ## 能不能返听
    ///
    /// 没有耳机时**不能返听**（扬声器会把麦克风的声音再播回来，
    /// 形成啸叫，而且分析到的也是被延迟污染的声音）。
    ///
    /// 与 Android 的判定口径一致：
    /// 蓝牙（.bluetoothA2DP / .bluetoothHFP / .bluetoothLE）、
    /// 有线耳机（.headphones）、USB 耳机都算「有耳机」。
    struct OutputDevice: Equatable {

        /// 设备类型。
        enum Kind: Equatable {
            /// 蓝牙（.bluetoothA2DP / .bluetoothHFP / .bluetoothLE）。
            case bluetooth
            /// 有线耳机 / USB 耳机。
            case wired
            /// 内置扬声器（或听筒）。
            case speaker
            /// 认不出来的设备。
            case other

            /// 名字（诊断用：端到端测试要确认「确实跑在蓝牙路由上」）。
            var name: String {
                switch self {
                case .bluetooth: return "bluetooth"
                case .wired: return "wired"
                case .speaker: return "speaker"
                case .other: return "other"
                }
            }
        }

        /// 类型。
        let kind: Kind

        /// 显示用的名字。
        ///
        /// - 蓝牙：**设备真名**（用户在「设置 → 蓝牙」里改过的名字也算）；
        /// - 其他情况：固定文案（「有线」「扬声器」「未知」）。
        let name: String

        /// 能不能返听。
        var canMonitor: Bool {
            switch kind {
            case .bluetooth, .wired:
                return true
            case .speaker, .other:
                return false
            }
        }
    }

    /// **输出延迟**（毫秒）—— 写进去到耳朵听见，中间那段。
    ///
    /// 曲线的横轴右边界要减掉它，右边界才对得上「**你现在听到**」的声音
    /// （Android 的 `autoOffsetMs` 是同一个意思）。
    ///
    /// ⚠️ iOS 没有 Android 那种实测值（`AudioTimestamp`），
    /// 系统报的数字在蓝牙链路上**可能偏小** ——
    /// 它至少不会让曲线「抢跑」，也不会引入跳动。
    static var outputLatencyMs: Double {
        AVAudioSession.sharedInstance().outputLatency * 1000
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

    /// 当前的输出设备（类型 + 名字）。
    static func currentOutput() -> OutputDevice {
        let session = AVAudioSession.sharedInstance()
        let outputs = session.currentRoute.outputs
        guard let port = outputs.first else {
            return OutputDevice(kind: .other, name: "未知")
        }

        #if DEBUG
        // 真机排查用：端口类型不在已知列表里时，界面上只会显示「未知」，
        // 看不出到底是「类型不认识」还是「路由是空的」。所以把原始值打出来。
        print("[AudioSession] route \(describeRoute())")
        #endif

        switch port.portType {
        case .bluetoothA2DP, .bluetoothHFP, .bluetoothLE:
            return OutputDevice(kind: .bluetooth, name: bluetoothName(port.portName))
        case .headphones, .usbAudio:
            return OutputDevice(kind: .wired, name: "有线")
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
            return OutputDevice(kind: .speaker, name: "扬声器")
        default:
            // AirPods 在 iOS 上会报 .bluetoothA2DP，Mac 上可能报 .headphones。
            //
            // 认不出来的端口就只说「未知」——
            // 设备真名只给**蓝牙**用（蓝牙才是「哪一副」的疑问所在）。
            return OutputDevice(kind: .other, name: "未知")
        }
    }

    /// 蓝牙设备的名字（用户给设备起的名字）。
    ///
    /// ## 为什么要去掉「免提」后缀
    ///
    /// 同一副耳机在 A2DP 和 HFP 两条链路上，端口名不一样：
    /// 「AirPods Pro」和「AirPods Pro Hands-Free」。
    /// 芯片上显示哪个取决于系统此刻选哪条链路 ——
    /// 用户动一下手机就变字，很莫名其妙。
    ///
    /// ## 为什么拿不到别的设备
    ///
    /// `currentRoute.outputs` **只有系统当前选中的那一个**。
    /// iOS 没有公开 API 能列出「所有已连接的蓝牙音频设备」，
    /// 更没有 API 能把输出切到指定的那一副 ——
    /// 音频路由归系统管，App 只能**读**当前状态。
    /// （Android 那边有 `setPreferredDevice`，iOS 这边对不上。）
    ///
    /// 所以「多副蓝牙时让用户选」在 iOS 上**做不到**，
    /// 能做的只有：把当前这一副的真名显示出来 + 引导用户去控制中心切换。
    private static func bluetoothName(_ portName: String) -> String {
        var name = portName
        for suffix in [" Hands-Free", " Handsfree", "麦克风", " Microphone"] {
            if name.hasSuffix(suffix) {
                name = String(name.dropLast(suffix.count))
            }
        }
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? "蓝牙" : trimmed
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
