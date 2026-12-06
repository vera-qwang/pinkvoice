import AVFoundation
import Foundation
import SwiftUI
import PinkVoiceAI
import PinkVoiceCore

/// AI 对话控制器（iOS 版）。
///
/// ## 它管什么
///
/// - 共享核心的 [ChatState]（阶段、AI 有没有在说话、计费时长、错误）；
/// - 实时会话（用共享的 `QwenSession`，协议与 Android 版**同一份**）；
/// - 麦克风与播放的**编排**（各平台自持 —— 这是平台差异最大的部分）。
///
/// ## 与 Android 版的差别
///
/// | | Android | iOS |
/// |---|---|---|
/// | 协议、发什么事件、降级重试 | 共享核心 | **共享核心** |
/// | 提示词、音高摘要 | 共享核心 | **共享核心** |
/// | 对话状态机 | 共享核心 | **共享核心** |
/// | 采集 / 播放 / 麦克风开关 | `AudioRecord` / `AudioTrack` | `AVAudioEngine` |
/// | 传输层 | Java-WebSocket | `URLSessionWebSocketTask` |
///
/// 所以 AI 的**行为**两端一致，差的都是「怎么拿到声音、怎么把声音放出来」。
///
/// ## Kotlin/Native 的命名规矩（第一次做 iOS AI 时踩过）
///
/// - Kotlin 的 `object` → Swift 的 `Xxx.shared`（比如 `ChatReducer.shared`）；
/// - Kotlin 的 `enum class` → Swift 里的类，首字母**小写**的静态属性
///   （`ChatPhase.idle`，不是 `.Idle`）；
/// - Kotlin 的 `sealed interface` → Swift 里的 protocol +
///   **顶层**类（`ChatEventSetSettings(settings:)`，不是嵌套的）；
/// - Kotlin 的 `sealed class` → Swift 里的**嵌套**类
///   （`QwenSessionEvent.SessionReady`）。
@MainActor
final class AiConversationController: ObservableObject {

    /// 对话状态（共享核心的 [ChatState]）。
    @Published private(set) var state: ChatState

    /// 设置存储。
    private let settingsStore = AiSettingsStore(prefs: IosPrefs())

    /// 音频引擎（采集 + 返听）。
    private let engine: AudioEngine

    /// 上行发送器。
    private let sender = RealtimeAudioSender()

    /// 下行播放器。
    private let player: RealtimeAudioPlayer

    /// 实时会话客户端。
    private var client: QwenRealtimeClient?

    /// 构造。
    init(engine: AudioEngine) {
        self.engine = engine
        self.state = ChatState.initial(settings: AiSettingsStore(prefs: IosPrefs()).load())

        // 播放器接到采集引擎上（同一个引擎里，输入输出才不会打架）。
        self.player = RealtimeAudioPlayer(engine: engine.playerEngine)

        // 上行：拿分析域的 16 kHz 数据。
        //
        // 采集回调里已经有分析流水线了 —— AI 用的就是**那份**数据，
        // 不用再抽一次（见 `PitchAnalyzerBridge.setAnalysisSamplesListener`）。
        sender.onAudio = { [weak self] bytes in
            self?.client?.appendInputAudio(pcm: bytes)
        }
    }

    /// 当前设置。
    var settings: AiSettings { state.settings }

    /// 会话阶段。
    var phase: ChatPhase { state.phase }

    /// AI 有没有在说话。
    var aiSpeaking: Bool { state.aiSpeaking }

    /// 出错信息。
    var errorMessage: String? { state.error }

    /// 喂一块分析域数据（16 kHz）。
    ///
    /// 由 `PinkVoiceModel` 从分析流水线上转过来 ——
    /// **同一份信号**既用来画曲线，也用来上传给 AI。
    func feedAnalysis(samples: KFloatArray, count: Int32) {
        sender.feed(samples: samples, count: Int(count))
    }

    /// 保存设置。
    func saveSettings(_ newSettings: AiSettings) {
        settingsStore.save(settings: newSettings)
        dispatch(ChatEventSetSettings(settings: newSettings))
    }

    /// 清掉 API Key。
    func clearApiKey() {
        settingsStore.clearApiKey()
        // `doCopy` 不是 `copy` —— 见 AiSettings+Swift.swift 里的说明。
        let updated = state.settings.doCopy(
            workspaceId: state.settings.workspaceId,
            region: state.settings.region,
            apiKey: "",
            customEndpoint: state.settings.customEndpoint,
            entryModel: state.settings.entryModel,
            frontModel: state.settings.frontModel,
            voice: state.settings.voice,
            turnMode: state.settings.turnMode,
            silenceWait: state.settings.silenceWait,
            micWhileAiSpeaks: state.settings.micWhileAiSpeaks,
            includePitch: state.settings.includePitch,
            language: state.settings.language,
            greetingEnabled: state.settings.greetingEnabled,
            setupCompleted: state.settings.setupCompleted
        )
        saveSettings(updated)
    }

    // MARK: - 会话

    /// 接通 / 挂断。
    func toggleSession() {
        if state.phase == ChatPhase.idle {
            startSession()
        } else {
            stopSession(notice: nil)
        }
    }

    /// 开始会话。
    private func startSession() {
        let current = state.settings
        guard let endpoint = current.endpoint, !current.trimmedKey.isEmpty else {
            dispatch(ChatEventSetError(message: "还没填好服务地址或 API Key"))
            return
        }

        dispatch(ChatEventSetPhase(phase: ChatPhase.connecting))
        dispatch(ChatEventSetError(message: nil))

        let client = QwenRealtimeClient(
            endpoint: endpoint,
            apiKey: current.trimmedKey,
            listener: self
        )
        self.client = client
        sender.start()
        client.connect()
    }

    /// 结束会话。
    private func stopSession(notice: String?) {
        client?.close()
        client = nil
        sender.stop()
        player.stop()
        dispatch(ChatEventSetPhase(phase: ChatPhase.idle))
        dispatch(ChatEventSetAiSpeaking(speaking: false))
        dispatch(ChatEventSetGreetingPending(pending: false))
        if let notice {
            dispatch(ChatEventSetNotice(message: notice))
        }
    }

    /// 送一段音高摘要给 AI（不打断它说话）。
    ///
    /// 用 `session.commentary.append` —— live 端点专门给「补充上下文」用的通道：
    /// 服务端把它加进会话，但**前台模型可以继续用语音回复**。
    private func sendPitchSummary(_ summary: PitchSummary) {
        client?.appendCommentary(content: summary.toPromptText())
    }

    /// 发送会话配置。
    private func sendSessionUpdate() {
        guard let client else { return }
        let current = state.settings
        client.updateSession(
            frontModel: current.trimmedFrontModel,
            voice: current.trimmedVoice,
            instructions: SystemPrompt.shared.build(
                pitch: nil,
                includePitch: current.includePitch,
                languageHint: current.language.promptHint
            ),
            turnDetection: current.turnDetection
        )
    }

    // MARK: - 状态

    /// 把事件喂给共享的归约器。
    private func dispatch(_ event: ChatEvent) {
        state = ChatReducer.shared.reduce(state: state, event: event)
    }
}

// MARK: - 协议回调

extension AiConversationController: QwenRealtimeListener {

    func onOpen() {
        // WebSocket 刚连上，还没配置会话。
        sendSessionUpdate()
    }

    func handle(event: QwenSessionEvent) {
        switch event {
        case is QwenSessionEvent.SessionReady:
            dispatch(ChatEventSetPhase(phase: ChatPhase.live))
            dispatch(ChatEventSetError(message: nil))
            player.start()
            if state.settings.greetingEnabled {
                // 接通到开口之间有 1–2 秒的空白，
                // 界面上要让人知道「它要说话了」。
                dispatch(ChatEventSetGreetingPending(pending: true))
            }

        case is QwenSessionEvent.OutputTranscript:
            // 纯语音模式不显示字幕 —— 解析但不用。
            break

        case let e as QwenSessionEvent.OutputAudio:
            // 服务端下发的是 24 kHz PCM16 小端 —— 转成 Swift 数组再喂播放器。
            player.write(e.bytes.toSwiftBytes())

        case is QwenSessionEvent.OutputAudioDone:
            dispatch(ChatEventSetAiSpeaking(speaking: false))
            dispatch(ChatEventSetGreetingPending(pending: false))

        case let e as QwenSessionEvent.ResponseCreated:
            dispatch(ChatEventSetAiSpeaking(speaking: true))
            sender.aiSpeaking = true
            _ = e.responseId

        case is QwenSessionEvent.ResponseDone:
            dispatch(ChatEventSetAiSpeaking(speaking: false))
            sender.aiSpeaking = false

        case is QwenSessionEvent.SpeechStarted:
            dispatch(ChatEventSetNotice(message: "听到你了"))

        case is QwenSessionEvent.SpeechStopped:
            dispatch(ChatEventSetNotice(message: nil))

        case let e as QwenSessionEvent.Usage:
            dispatch(ChatEventSetUsageSeconds(seconds: e.seconds))

        case let e as QwenSessionEvent.Closed:
            stopSession(notice: e.reason)

        case let e as QwenSessionEvent.Error:
            dispatch(ChatEventSetError(message: e.message))
            stopSession(notice: nil)

        default:
            break
        }
    }
}
