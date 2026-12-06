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
 * 对话状态。
 *
 * ## 为什么状态里存的是「轮次」而不是「消息列表」
 *
 * realtime 端点的**用户完整转写比 AI 的回复晚一到两秒**才到
 * （服务端的 `conversation.item.input_audio_transcription.completed`
 * 在回复结束之后才发）。
 *
 * 如果气泡的位置靠事件到达顺序决定，用户那句话就必然排在 AI 的
 * 回复后面。而且**没法事后修** —— 等完整文本到的时候消息列表已经
 * 变过了，任何「插入位置」都是过期的。
 *
 * 所以：**顺序由轮次决定，迟到的文本只改内容、不碰位置。**
 *
 * - [turns] 是对话的真相，按发生顺序排列；
 * - [messages] 是从轮次**派生**出来的渲染用列表。
 */
data class ChatState(
    /** 对话轮次，按顺序排。 */
    val turns: List<ChatTurn> = emptyList(),
    /** 本地消息（欢迎语）。不参与轮次排序。 */
    val localMessages: List<ChatMessage> = emptyList(),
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
) {
    /**
     * 渲染用的消息列表：本地消息 + 各轮派生出来的气泡。
     *
     * 每轮最多两个气泡：用户的（在前）和 AI 的（在后）。
     */
    val messages: List<ChatMessage>
        get() = localMessages + turns.flatMap { turn ->
            buildList {
                if (turn.userText.isNotEmpty()) {
                    add(
                        ChatMessage(
                            role = ChatRole.USER,
                            content = turn.userText,
                            // 还没拿到服务端的最终转写 = 还在说。
                            complete = turn.userFinal,
                            turnId = turn.id,
                        ),
                    )
                }
                if (turn.assistantText.isNotEmpty()) {
                    add(
                        ChatMessage(
                            role = ChatRole.ASSISTANT,
                            content = turn.assistantText,
                            complete = turn.assistantDone,
                            turnId = turn.id,
                        ),
                    )
                }
            }
        }

    /** 用户当前正在说的那一轮（用来显示「还在说」）。 */
    val activeTurn: ChatTurn?
        get() = turns.lastOrNull { !it.userFinal || !it.assistantDone }
}

sealed interface ChatEvent {
    data class SetSettings(val settings: AiSettings) : ChatEvent
    data class SetPhase(val phase: ChatPhase) : ChatEvent
    data class SetAiSpeaking(val speaking: Boolean) : ChatEvent
    data class SetUsageSeconds(val seconds: Double) : ChatEvent
    data class SetPitch(val pitch: PitchSummary?) : ChatEvent
    data class SetError(val message: String?) : ChatEvent
    data class SetNotice(val message: String?) : ChatEvent

    /**
     * 开始新一轮。
     *
     * @param itemId 服务端的发言 id（realtime 端点）。用来把这一轮的
     *   多个转写事件对回同一轮。
     */
    data class BeginTurn(val turnId: String, val itemId: String?) : ChatEvent

    /** 用户这一轮说的内容（部分的）。 */
    data class UserPartial(val turnId: String, val text: String) : ChatEvent

    /**
     * 用户这一轮的**最终**文本。
     *
     * 只改内容，不动位置 —— 这正是「迟到也没关系」的关键。
     */
    data class UserFinal(val turnId: String, val text: String) : ChatEvent

    /** AI 这一轮说的内容（增量）。 */
    data class AssistantDelta(val turnId: String, val text: String) : ChatEvent

    /** AI 这一轮说完了。 */
    data class AssistantDone(val turnId: String) : ChatEvent

    /** 已请 AI 先开口 / 它已经开口了。 */
    data class SetGreetingPending(val pending: Boolean) : ChatEvent

    data object ClearMessages : ChatEvent
}

/**
 * 对话状态的纯函数部分：轮次、阶段、错误。Android 侧的录音/播放/网络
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

        is ChatEvent.BeginTurn -> {
            // 同一段话（同一个 item_id）不重复开一轮。
            if (state.turns.any { it.itemId != null && it.itemId == event.itemId }) {
                state
            } else {
                state.copy(
                    turns = state.turns + ChatTurn(id = event.turnId, itemId = event.itemId),
                )
            }
        }

        is ChatEvent.UserPartial -> state.mapTurn(event.turnId) {
            it.copy(userText = event.text, userFinal = false)
        }

        is ChatEvent.UserFinal -> state.mapTurn(event.turnId) {
            it.copy(userText = event.text, userFinal = true)
        }

        is ChatEvent.AssistantDelta -> state.mapTurn(event.turnId) {
            it.copy(assistantText = it.assistantText + event.text)
        }.copy(
            // AI 开口了 —— 开场问候已经到达，不用再等。
            error = null,
            greetingPending = false,
        )

        is ChatEvent.AssistantDone -> state.mapTurn(event.turnId) {
            it.copy(assistantDone = true)
        }

        is ChatEvent.ClearMessages -> state.copy(
            turns = emptyList(),
            localMessages = emptyList(),
            aiSpeaking = false,
            usageSeconds = null,
            pitch = null,
            error = null,
            notice = null,
            phase = ChatPhase.Idle,
            greetingPending = false,
        )
    }

    /**
     * 改某一轮。**找不到就忽略** —— 会话被清空过、或事件乱序时，
     * 绝不能「新建一条到最后」（那会凭空多出气泡）。
     */
    private fun ChatState.mapTurn(
        id: String,
        transform: (ChatTurn) -> ChatTurn,
    ): ChatState {
        if (turns.none { it.id == id }) return this
        return copy(turns = turns.map { if (it.id == id) transform(it) else it })
    }
}
