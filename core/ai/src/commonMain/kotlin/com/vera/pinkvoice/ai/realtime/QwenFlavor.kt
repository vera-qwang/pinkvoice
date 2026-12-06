package com.vera.pinkvoice.ai.realtime

/**
 * 百炼实时语音的**端点类型**。
 *
 * ## 两个端点的区别（很重要）
 *
 * | | [LIVE] | [REALTIME] |
 * |---|---|---|
 * | 路径 | `/api-ws/v1/live` | `/api-ws/v1/realtime` |
 * | 模型 | `qwen-audio-3.1-live` | `qwen-audio-3.1-realtime-*` |
 * | 上行音频 | `input_audio_buffer.append` | `input_audio_buffer.append` |
 * | 会话上下文 | `conversation.item.create`（role=system） | `session.update`（instructions） |
 * | 补历史对话 | 用 `conversation.item.create` | 用 `response.create` + `modalities` |
 *
 * ## 为什么放在共享核心
 *
 * 这个判断决定「发什么事件」——
 * 而事件名**就是协议本身**。两端（Android / iOS）如果各自判断，
 * 抄一遍必然漂。所以放共享核心，各端只管传输。
 */
enum class QwenFlavor {
    /** `/api-ws/v1/live` —— qwen-audio-3.1-live。 */
    LIVE,

    /** `/api-ws/v1/realtime` —— qwen-audio-3.1-realtime-* 系列。 */
    REALTIME,
    ;

    companion object {
        /**
         * 从端点 URL 判断类型。
         *
         * 路径里含 `/live` 就是 LIVE，否则按 REALTIME 处理
         * （REALTIME 是更常用的一支，猜错的话宁可猜这个）。
         */
        fun of(endpoint: String): QwenFlavor =
            if (endpoint.contains("/live")) LIVE else REALTIME
    }
}
