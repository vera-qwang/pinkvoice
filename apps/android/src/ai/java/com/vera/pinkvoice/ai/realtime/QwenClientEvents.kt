package com.vera.pinkvoice.ai.realtime

import java.util.UUID

/**
 * 客户端事件的构造（纯函数，可单测）。
 *
 * 为什么单独抽出来：这些事件名**就是协议本身**，但真发出去要过 WebSocket，
 * 单测连不上服务器。把构造拆成纯函数之后，
 * 「realtime 用什么事件、live 用什么事件」「system 角色不能变成 user 角色」
 * 这些约定就能在 JVM 单测里守住。
 *
 * 注意两族实时模型的事件名**不通用**，所以每个方法都按
 * [QwenRealtimeClient.Flavor] 分开处理，不要图省事合并。
 */
object QwenClientEvents {

    /** 客户端事件 ID（服务端只要求非空、唯一）。 */
    fun newEventId(): String = "evt_" + UUID.randomUUID().toString().replace("-", "").take(32)

    /**
     * 往会话里补一条「上下文」（**不是**用户说的话）。
     *
     * 两个端点的通道不同：
     * - realtime：`conversation.item.create` + `role=system` ——
     *   官方文档说这条事件用来注入历史上下文、补充文本信息，
     *   `role` 可以是 system / user / assistant；
     * - live：`session.commentary.append` —— live 的 `session.item.create`
     *   只有 user / assistant 两个角色，往里塞东西就等于伪造用户说的话。
     */
    fun contextNote(
        flavor: QwenRealtimeClient.Flavor,
        text: String,
    ): List<Map<String, Any?>> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        return when (flavor) {
            QwenRealtimeClient.Flavor.LIVE -> listOf(
                mapOf(
                    "type" to "session.commentary.append",
                    "event_id" to newEventId(),
                    "content" to trimmed,
                ),
            )

            QwenRealtimeClient.Flavor.REALTIME -> listOf(
                mapOf(
                    "type" to "conversation.item.create",
                    "event_id" to newEventId(),
                    "item" to mapOf(
                        "type" to "message",
                        "role" to "system",
                        "content" to listOf(
                            mapOf("type" to "input_text", "text" to trimmed),
                        ),
                    ),
                ),
            )
        }
    }

    /**
     * 让 AI 先开口打招呼要发的事件。
     *
     * - realtime：一条 `conversation.item.create`（见 [greetingItem]）
     *   **再** `response.create` 显式触发一次生成。
     *   为什么必须多 `response.create`：`smart_turn_v2` 是「用户说完才回」，
     *   不显式触发生成，就没有人让模型开口 —— 它会一直等用户先说话。
     * - live：[contextNote] 就够了（live 的前台模型是全双工，
     *   收到上下文后会自己接话）。
     *
     * @param instruction 元指令。必须是「对模型说的指令」，
     *   不能伪装成用户说的话。
     */
    fun greeting(
        flavor: QwenRealtimeClient.Flavor,
        instruction: String,
    ): List<Map<String, Any?>> {
        val trimmed = instruction.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (flavor != QwenRealtimeClient.Flavor.REALTIME) {
            return contextNote(flavor, trimmed)
        }
        return listOf(greetingItem(trimmed)) + mapOf(
            "type" to "response.create",
            "event_id" to newEventId(),
        )
    }

    /**
     * realtime 的「让 AI 先开口」那条消息。
     *
     * ## 为什么是 `role="user"` 而不是 `role="system"`
     *
     * 真机实测：`role=system` 的 `conversation.item.create` 之后发
     * `response.create`，服务端回
     * `Cannot create response: conversation has no messages or no user message.`
     * —— **这个端点要求对话里至少有一条 user 消息**才会生成回复，
     * system 消息不算。
     *
     * 所以这条元指令只能用 user 角色送出去。
     *
     * **但它不会被显示成用户说的话**：
     * - App 不解析 `conversation.item.created`，界面上不会多出气泡；
     * - 真正的用户发言只来自 `conversation.item.input_audio_transcription.*`
     *   （音频通道），这条文字消息走的是另一条路。
     *
     * 文案要写成「对模型的指令」而不是伪装成用户说的话 ——
     * 模型读到的是「请打个招呼」，它就真的会打招呼，
     * 不会把指令原样念出来。
     */
    private fun greetingItem(text: String): Map<String, Any?> = mapOf(
        "type" to "conversation.item.create",
        "event_id" to newEventId(),
        "item" to mapOf(
            "type" to "message",
            "role" to "user",
            "content" to listOf(
                mapOf("type" to "input_text", "text" to text),
            ),
        ),
    )
}
