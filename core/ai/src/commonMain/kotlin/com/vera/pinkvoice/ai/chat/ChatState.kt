package com.vera.pinkvoice.ai.chat

import com.vera.pinkvoice.ai.prompt.PitchSummary
import com.vera.pinkvoice.ai.settings.AiSettings

enum class ChatPhase {
    /** 没有会话。 */
    Idle,

    /** 正在连接百炼。 */
    Connecting,

    /** 会话已建立，正在实时收听。 */
    Live,
}

/**
 * 对话会话的状态。
 *
 * ## 这里面没有「消息列表」
 *
 * AI 版是**纯语音**的：没有气泡、没有字幕、不留文字记录。
 * 监测页上只有「连上了没 / AI 在说话没」这一行状态。
 *
 * 所以状态里只留真正有用的东西：会话阶段、AI 有没有在说话、
 * 音高摘要、计费时长、错误和提示。
 *
 * （以前这里有一套完整的「轮次 + 气泡」模型 —— 用户的话晚到时
 * 靠它保证气泡顺序。现在没有气泡要排，那个复杂度也就没必要了。）
 */
data class ChatState(
    val phase: ChatPhase = ChatPhase.Idle,
    /** AI 正在说话（正在播它的语音）。 */
    val aiSpeaking: Boolean = false,
    /** 本次会话已计费时长（秒）。 */
    val usageSeconds: Double? = null,
    val error: String? = null,
    val pitch: PitchSummary? = null,
    val settings: AiSettings = AiSettings.DEFAULT,
    /** 上次出错/被打断时的提示，和网络错误分开。 */
    val notice: String? = null,
    /**
     * 已经请 AI 先开口了，但它的第一句话还没到。
     *
     * 接通到开口之间有 1–2 秒的空白，界面上要让人知道
     * 「它要说话了」，而不是以为没接通。
     */
    val greetingPending: Boolean = false,
)

sealed interface ChatEvent {
    data class SetSettings(val settings: AiSettings) : ChatEvent
    data class SetPhase(val phase: ChatPhase) : ChatEvent
    data class SetAiSpeaking(val speaking: Boolean) : ChatEvent
    data class SetUsageSeconds(val seconds: Double) : ChatEvent
    data class SetPitch(val pitch: PitchSummary?) : ChatEvent
    data class SetError(val message: String?) : ChatEvent
    data class SetNotice(val message: String?) : ChatEvent

    /** 已请 AI 先开口 / 它已经开口了。 */
    data class SetGreetingPending(val pending: Boolean) : ChatEvent
}

/**
 * 对话状态的纯函数部分：阶段、状态、错误。Android 侧的录音/播放/网络
 * 只负责把事件喂进来。这样状态转换可以在 JVM 单测里覆盖，不需要设备。
 */
object ChatReducer {

    fun reduce(state: ChatState, event: ChatEvent): ChatState = when (event) {
        is ChatEvent.SetSettings -> state.copy(settings = event.settings)
        is ChatEvent.SetPhase -> state.copy(
            phase = event.phase,
            // 会话断了，就不会再有「你好」了 —— 别让界面一直等着。
            greetingPending = if (event.phase == ChatPhase.Idle) {
                false
            } else {
                state.greetingPending
            },
        )
        is ChatEvent.SetAiSpeaking -> state.copy(aiSpeaking = event.speaking)
        is ChatEvent.SetUsageSeconds -> state.copy(usageSeconds = event.seconds)
        is ChatEvent.SetPitch -> state.copy(pitch = event.pitch)
        is ChatEvent.SetError -> state.copy(error = event.message)
        is ChatEvent.SetNotice -> state.copy(notice = event.message)
        is ChatEvent.SetGreetingPending -> state.copy(greetingPending = event.pending)
    }
}
