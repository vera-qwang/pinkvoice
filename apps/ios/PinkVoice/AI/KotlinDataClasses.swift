import PinkVoiceKit

/// Kotlin 的 data class 在 Swift 侧的**构造便捷方法**。
///
/// ## 为什么需要这一层
///
/// Kotlin 的 data class，每个参数都有默认值：
///
/// ```kotlin
/// AiSettings(apiKey = "x")
/// ChatState(settings = s)
/// ```
///
/// 但 Kotlin/Native 导出到 Swift 后，**默认值没了**：
///
/// - `AiSettings` 只剩 `init(workspaceId:region:apiKey:…)` —— **13 个参数全得写**；
///   那个「无参构造」还被标成了 unavailable（会跟带参构造歧义）；
/// - `ChatState` 同理，8 个参数全得写；
/// - `copy()` 改叫 `doCopy(...)`，也是全参数。
///
/// 所以这里给 Swift 侧包一层「**只写要改的**」。
///
/// ## 为什么放在 Swift 而不是 Kotlin
///
/// Kotlin 那边加一个 `fun create(...)` 也一样要写全参数
/// （默认值跨语言后一样丢），所以在 Swift 这边包更省事。
///
/// 真正的「默认是什么」仍然由 Kotlin 那边定义
/// （`AiSettings.DEFAULT`、`ChatState` 的默认值）—— 这里只是转述。
extension AiSettings {

    /// 造一份设置（只写要改的，其余用 Kotlin 那边的默认值）。
    ///
    /// 参数名与 Kotlin 的 `AiSettings` 一一对应。
    static func make(
        workspaceId: String = "",
        apiKey: String = "",
        voice: String = "",
        entryModel: String = "",
        frontModel: String = "",
        greetingEnabled: Bool = true
    ) -> AiSettings {
        AiSettings(
            workspaceId: workspaceId,
            region: BailianRegion.cnBeijing,
            apiKey: apiKey,
            customEndpoint: "",
            entryModel: entryModel,
            frontModel: frontModel,
            voice: voice,
            turnMode: TurnMode.smart,
            silenceWait: SilenceWait.normal,
            micWhileAiSpeaks: MicWhileAiSpeaks.pause,
            includePitch: true,
            language: AiLanguage.system,
            greetingEnabled: greetingEnabled,
            setupCompleted: false
        )
    }
}

extension ChatState {

    /// 一个「刚建好、还没接通」的状态。
    ///
    /// 对应 Kotlin 的 `ChatState()`（所有字段都是默认值），
    /// 只是 Swift 侧没法用无参构造。
    static func initial(settings: AiSettings) -> ChatState {
        ChatState(
            phase: ChatPhase.idle,
            aiSpeaking: false,
            usageSeconds: nil,
            error: nil,
            pitch: nil,
            settings: settings,
            notice: nil,
            greetingPending: false
        )
    }
}
