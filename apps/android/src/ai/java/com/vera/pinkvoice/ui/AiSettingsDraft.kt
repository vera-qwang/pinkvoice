package com.vera.pinkvoice.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.vera.pinkvoice.ai.settings.AiSettings

/**
 * AI 设置的**草稿**。
 *
 * ## 为什么草稿要提升到设置菜单外面
 *
 * AI 设置现在是设置面板里的一个**折叠分组**（见 [AiEntry.settingsContent]）——
 * 收起 / 展开会让内容离开组合。
 *
 * 草稿要是留在内容里（`remember`），用户填了一半的 API Key 一收起就没了，
 * 再展开是空的 —— 白填。所以草稿提升到 [rememberAiEntry] 那一层，
 * 跟着 App 的生命周期走：收起再展开多少回，没保存的编辑都还在；
 * 只有点了「保存」才对齐到存下去的值。
 *
 * ## 为什么不用 `rememberSaveable`
 *
 * 那会把 API Key 写进 `savedInstanceState` ——
 * Key 不该进系统保存的状态（见 `docs/ai-conversation.md` 的隐私约定）。
 * `remember` 只活在内存里，App 一关就没了，这正是我们要的。
 */
@Stable
class AiSettingsDraft(initial: AiSettings) {

    // 占位初值只为让委托有地方挂；`init` 里立刻被 `load` 覆盖。
    var workspaceId by mutableStateOf(AiSettings.DEFAULT.workspaceId)
    var region by mutableStateOf(AiSettings.DEFAULT.region)
    var apiKey by mutableStateOf(AiSettings.DEFAULT.apiKey)
    var customEndpoint by mutableStateOf(AiSettings.DEFAULT.customEndpoint)
    var entryModel by mutableStateOf(AiSettings.DEFAULT.entryModel)
    var voice by mutableStateOf(AiSettings.DEFAULT.voice)
    var turnMode by mutableStateOf(AiSettings.DEFAULT.turnMode)
    var silenceWait by mutableStateOf(AiSettings.DEFAULT.silenceWait)
    var micWhileAiSpeaks by mutableStateOf(AiSettings.DEFAULT.micWhileAiSpeaks)
    var includePitch by mutableStateOf(AiSettings.DEFAULT.includePitch)
    var language by mutableStateOf(AiSettings.DEFAULT.language)
    var greetingEnabled by mutableStateOf(AiSettings.DEFAULT.greetingEnabled)

    init {
        load(initial)
    }

    /** 拼成一份完整的设置（`setupCompleted` 置真 —— 填过了就是填过了）。 */
    fun toSettings(): AiSettings = AiSettings(
        workspaceId = workspaceId.trim(),
        region = region,
        apiKey = apiKey.trim(),
        customEndpoint = customEndpoint.trim(),
        entryModel = entryModel.trim(),
        voice = voice.trim(),
        turnMode = turnMode,
        silenceWait = silenceWait,
        micWhileAiSpeaks = micWhileAiSpeaks,
        includePitch = includePitch,
        language = language,
        greetingEnabled = greetingEnabled,
        setupCompleted = true,
    )

    /** 把草稿对齐到一份设置（保存之后调用）。 */
    fun load(settings: AiSettings) {
        workspaceId = settings.workspaceId
        region = settings.region
        apiKey = settings.apiKey
        customEndpoint = settings.customEndpoint
        entryModel = settings.entryModel
        voice = settings.voice
        turnMode = settings.turnMode
        silenceWait = settings.silenceWait
        micWhileAiSpeaks = settings.micWhileAiSpeaks
        includePitch = settings.includePitch
        language = settings.language
        greetingEnabled = settings.greetingEnabled
    }
}
