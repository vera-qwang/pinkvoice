package com.vera.pinkvoice.ai.realtime

/**
 * 传输层接口。
 *
 * ## 为什么只要「发字符串」和「收字符串」
 *
 * 实时语音协议是 **WebSocket 上的 JSON 文本**。
 * 两个平台的 WebSocket 库差别很大（Java-WebSocket vs URLSessionWebSocketTask），
 * 但对协议来说只有两件事：**发一串文本**、**收到一串文本**。
 *
 * 解析、事件名、状态机全在 [QwenSession] 里 —— 那是两端必须一致的部分。
 *
 * ## 各平台的实现
 *
 * - Android：`org.java_websocket`（`java.net.http.WebSocket` 在 android.jar 里不存在）；
 * - iOS：`URLSessionWebSocketTask`（系统自带，不需要第三方库）。
 */
interface QwenTransport {

    /**
     * 发送一条消息（JSON 文本）。
     *
     * 实现方自己处理失败（重试 / 报错）——
     * 但**不要抛异常**给上层，实时会话里一条消息发不出去不该炸掉整个会话。
     */
    fun send(text: String)

    /** 关闭连接。 */
    fun close()
}
