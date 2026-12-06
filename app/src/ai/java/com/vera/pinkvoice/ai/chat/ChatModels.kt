package com.vera.pinkvoice.ai.chat

enum class ChatRole(val wire: String) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
}

/**
 * 一条对话消息。
 *
 * @param complete 只有**完整**的助手回复才算一条完整消息；还在流式输出的
 *   半截回复仍然显示在界面上。
 * @param local 本地欢迎语，不来自服务端，也不算对话内容。
 * @param turnId 属于哪一轮（见 [ChatTurn]）。用来做 Compose 的 key ——
 *   气泡会**在中间插入**（用户的完整转写晚于 AI 的回复才到），
 *   用下标当 key 会让 Compose 复用错状态。
 */
data class ChatMessage(
    val role: ChatRole,
    val content: String,
    val complete: Boolean = true,
    val local: Boolean = false,
    val turnId: String? = null,
)

/**
 * 一轮对话 = 用户一句 + AI 一句。
 *
 * ## 为什么要有「轮」这个概念
 *
 * realtime 端点的**用户完整转写比 AI 的回复晚一到两秒**才到
 * （服务端的 `conversation.item.input_audio_transcription.completed`
 * 在 `response.done` 之后才发）。
 *
 * 如果「气泡位置」是靠事件到达顺序决定的，那用户那句话就必然排在
 * AI 的回复后面 —— 顺序错了，而且**没法事后修**：等完整文本到的时候，
 * 消息列表已经变过了，任何「插入位置」都是过期的。
 *
 * 所以顺序必须由**轮次**决定：每一轮在列表里的位置是固定的，
 * 迟到的文本只负责**改那一轮的内容**，不碰位置。
 */
data class ChatTurn(
    /** 本地自增的轮次 id。用它把服务端的事件对回这一轮。 */
    val id: String,
    /**
     * 服务端的发言 id（realtime 端点的 `item_id`）。
     *
     * 同一段话的多个 delta 和最后的 completed 共用它 ——
     * **必须按它分桶**，否则前一段话的完整转写会被后一段冲掉。
     */
    val itemId: String? = null,
    /** 用户的文本（可能是部分的）。 */
    val userText: String = "",
    /** 用户的文本定稿了吗（拿到了服务端的最终 transcript）。 */
    val userFinal: Boolean = false,
    /** AI 说的文本。 */
    val assistantText: String = "",
    /** AI 说完了吗。 */
    val assistantDone: Boolean = false,
)
