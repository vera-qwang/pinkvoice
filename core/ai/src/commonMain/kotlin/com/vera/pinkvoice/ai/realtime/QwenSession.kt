package com.vera.pinkvoice.ai.realtime

import com.vera.pinkvoice.ai.net.Base64Stream
import com.vera.pinkvoice.ai.net.MiniJson
import kotlin.concurrent.Volatile

/**
 * 百炼实时语音的**会话状态机**。
 *
 * ## 它管什么
///
/// | 在这里 | 不在这里 |
/// |---|---|
/// | 发什么事件、什么顺序 | 怎么连（WebSocket / URLSession） |
/// | `turn_detection` 的降级重试 | 怎么收（字符串回调） |
/// | 服务端事件 → 回调的映射 | 日志、打点 |
/// | 音频的 base64 编码 | 播放 |
///
/// **传输层各平台自持**：
/// - Android：`org.java_websocket`（`java.net.http.WebSocket` 在 android.jar 里不存在）；
/// - iOS：`URLSessionWebSocketTask`（系统自带，不需要第三方库）。
///
/// ## 为什么状态机要共享
///
/// 「发什么事件名」**就是协议本身**。
/// 两个平台各写一份，抄错一个字符的后果不是崩溃，
/// 而是「AI 莫名其妙不回话」—— 最难查的一类问题。
///
/// 而且 `turn_detection` 的降级链更不能各写一份：
/// 那是一条**有顺序**的尝试序列（被拒了就退一档），
/// 顺序错了就会出现「有的模型能连上、有的连不上」。
 */
class QwenSession(
    /** 协议方言。 */
    val flavor: QwenFlavor,
    /** 传输层。 */
    private val transport: QwenTransport,
    /** 事件回调。 */
    private val listener: QwenSessionListener,
) {

    /** 会话是否已经配置好（收到 session.updated）。 */
    @Volatile
    var sessionReady: Boolean = false
        private set

    /** 会话的基础配置（模型 / 音色 / 提示词）。 */
    private var sessionBase: SessionBase? = null

    /** `turn_detection` 的候选（从最理想到保底）。 */
    private var turnCandidates: List<Map<String, Any?>?> = listOf(null)

    /** 当前试到第几档。 */
    private var turnIndex: Int = 0

    /** 会话的基础配置。 */
    private data class SessionBase(
        val frontModel: String,
        val voice: String,
        val instructions: String,
    )

    // ------------------------------------------------------------ 客户端事件

    /**
     * 配置会话。
     *
     * @param frontModel 前台语音模型。live 双工用 `qwen-audio-4.0-realtime-preview`；
     *   realtime 系列用 `qwen-audio-3.1-realtime-flash` 这类。
     * @param voice 音色（yunshu / xiaoman / wanfeng / qingyou / poxiao / maiya / wulong / xuesong）
     * @param instructions 系统提示词
     * @param turnDetection `session.turn_detection` 的内容；
     *   `{"type":"duplex"}`（双工）/ `{"type":"server_vad", ...}`（带静音判定参数）；
     *   `null` = 手动
     */
    fun updateSession(
        frontModel: String,
        voice: String,
        instructions: String,
        turnDetection: Map<String, Any?>?,
    ) {
        sessionBase = SessionBase(frontModel, voice, instructions)
        // 服务端不一定认全部参数（实测 live 会回 invalid_value）。
        // 备好一串候选，从最想要的开始试，被拒了就退一档，
        // 保证会话一定能建起来 —— 而不是卡在「连接失败」。
        turnCandidates = fallbackChain(turnDetection)
        turnIndex = 0
        sendSessionUpdate(turnCandidates[0])
    }

    /**
     * `turn_detection` 的候选配置，从最理想退到保底。
     *
     * `turn_detection` 只能在发送第一个音频之前改，所以这几档必须
     * **一次会话里依次试** —— 第一次被拒后还能再发。
     */
    private fun fallbackChain(preferred: Map<String, Any?>?): List<Map<String, Any?>?> {
        if (preferred == null) return listOf(null)
        val type = preferred["type"] as? String ?: return listOf(preferred)
        return when (type) {
            "server_vad" -> listOf(
                preferred,
                mapOf(
                    "type" to "server_vad",
                    "silence_duration_ms" to (preferred["silence_duration_ms"] ?: 1200),
                ),
                mapOf("type" to "server_vad"),
            )
            "smart_turn_v2" -> listOf(
                preferred,
                mapOf("type" to "smart_turn"),
                mapOf("type" to "server_vad"),
            )
            else -> listOf(preferred)
        }
    }

    /** 发一条 session.update（带指定的 turn_detection）。 */
    private fun sendSessionUpdate(turnDetection: Map<String, Any?>?) {
        val base = sessionBase ?: return
        val session = LinkedHashMap<String, Any?>()
        session["modalities"] = listOf("text", "audio")
        session["instructions"] = base.instructions
        session["voice"] = base.voice
        session["input_audio_format"] = "pcm"
        session["output_audio_format"] = "pcm"
        session["turn_detection"] = turnDetection
        if (flavor == QwenFlavor.LIVE) {
            // live 的 session.update 要求指明前台模型和任务模式。
            session["model"] = base.frontModel
            session["delegation"] = mapOf("type" to "client")
        }
        send(
            mapOf(
                "type" to "session.update",
                "event_id" to QwenClientEvents.newEventId(),
                "session" to session,
            ),
        )
    }

    /** 上行一帧音频（16 kHz PCM16 单声道）。 */
    fun appendInputAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val type = if (flavor == QwenFlavor.LIVE) {
            "session.input_audio.append"
        } else {
            "input_audio_buffer.append"
        }
        send(
            mapOf(
                "type" to type,
                "event_id" to QwenClientEvents.newEventId(),
                "audio" to Base64Stream.encode(pcm),
            ),
        )
    }

    /**
     * 提交一条旁注（不打断语音）。
     *
     * `session.commentary.append` 是 live 端点专门给「补充上下文」用的通道：
     * 服务端把它加进会话，但**前台模型可以继续用语音回复**，不会被打断。
     *
     * 我们用它传音高摘要 —— 因为 `session.update` 在会话建立之后
     * 会被服务端拒绝（实测回「The request parameter is invalid」）。
     *
     * @param content 补充说明。纯文本输入时不需要 `delegation_id`。
     */
    fun appendCommentary(content: String) {
        for (event in QwenClientEvents.contextNote(flavor, content)) {
            send(event)
        }
    }

    /**
     * 让 AI 先开口打招呼。
     *
     * 用 `role=system` 的**元指令**告诉模型「用户还没说话」，
     * 不是伪造用户说的话 —— 所以界面上不会多出一个用户气泡，
     * 模型也不会以为用户已经开口了。
     *
     * 两个端点的事件名不一样，实现在 [QwenClientEvents.greeting]。
     */
    fun requestGreeting(instruction: String) {
        for (event in QwenClientEvents.greeting(flavor, instruction)) {
            send(event)
        }
    }

    /** 结束会话（服务端会回 session.closed）。 */
    fun close() {
        sessionReady = false
        runCatching {
            send(mapOf("type" to "session.close", "event_id" to QwenClientEvents.newEventId()))
        }
        runCatching { transport.close() }
    }

    /** 发一条事件（序列化成 JSON 后交给传输层）。 */
    private fun send(event: Map<String, Any?>) {
        val text = runCatching { MiniJson.write(event) }.getOrNull() ?: return
        runCatching { transport.send(text) }
    }

    // ------------------------------------------------------------ 服务端事件

    /**
     * 收到一条服务端消息（**传输层调用**）。
     *
     * @param raw 原始 JSON 文本
     */
    fun onMessage(raw: String) {
        val event = QwenEventParser.parse(raw)
        if (event == null) {
            listener.onEvent(QwenSessionEvent.Error("收到无法解析的消息"))
            return
        }
        dispatch(event)
    }

    /** 会话被服务端关闭（**传输层调用**）。 */
    fun onTransportClosed(reason: String) {
        sessionReady = false
        listener.onEvent(QwenSessionEvent.Closed(reason))
    }

    /** 传输层出错（**传输层调用**）。 */
    fun onTransportError(message: String) {
        sessionReady = false
        listener.onEvent(QwenSessionEvent.Error(message))
    }

    /** 服务端事件 → 回调。 */
    private fun dispatch(event: QwenEvent) {
        when (event) {
            is QwenEvent.SessionCreated -> Unit

            is QwenEvent.SessionUpdated -> {
                sessionReady = true
                listener.onEvent(QwenSessionEvent.SessionReady())
            }

            is QwenEvent.Failure -> {
                // 配置被拒不一定致命 —— 如果是轮次检测的问题，退一档重试。
                if (tryNextTurnCandidate(event.message)) return
                listener.onEvent(QwenSessionEvent.Error(event.message))
            }

            is QwenEvent.Closed -> {
                sessionReady = false
                listener.onEvent(QwenSessionEvent.Closed(event.reason))
            }

            is QwenEvent.Usage -> listener.onEvent(QwenSessionEvent.Usage(event.seconds))

            // 用户转写：纯语音模式不用，解析但不发。
            is QwenEvent.InputTranscript -> Unit

            is QwenEvent.OutputTranscript ->
                listener.onEvent(QwenSessionEvent.OutputTranscript(event.delta))

            is QwenEvent.OutputAudio ->
                listener.onEvent(QwenSessionEvent.OutputAudio(event.bytes))

            is QwenEvent.OutputAudioDone ->
                listener.onEvent(QwenSessionEvent.OutputAudioDone())

            is QwenEvent.ResponseCreated ->
                listener.onEvent(QwenSessionEvent.ResponseCreated(event.responseId))

            is QwenEvent.ResponseDone ->
                listener.onEvent(QwenSessionEvent.ResponseDone(event.responseId))

            is QwenEvent.SpeechStarted ->
                listener.onEvent(QwenSessionEvent.SpeechStarted())

            is QwenEvent.SpeechStopped ->
                listener.onEvent(QwenSessionEvent.SpeechStopped())

            is QwenEvent.Other -> Unit
        }
    }

    /**
     * 换下一档 `turn_detection` 重试。
     *
     * @return true = 已经换档并重发（调用方不要再报错了）
     */
    private fun tryNextTurnCandidate(message: String): Boolean {
        if (turnIndex + 1 >= turnCandidates.size) return false
        turnIndex += 1
        sendSessionUpdate(turnCandidates[turnIndex])
        return true
    }
}
