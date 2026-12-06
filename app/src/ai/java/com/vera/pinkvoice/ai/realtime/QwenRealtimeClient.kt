package com.vera.pinkvoice.ai.realtime

import com.vera.pinkvoice.BuildConfig
import com.vera.pinkvoice.ai.net.Base64Stream
import com.vera.pinkvoice.ai.net.asStringOrNull
import com.vera.pinkvoice.ai.net.MiniJson
import java.net.URI
import android.util.Log
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ServerHandshake

/**
 * 百炼实时语音（Qwen-Audio）的 WebSocket 客户端。
 *
 * ## 协议要点（官方文档）
 *
 * - 连接：`wss://{业务空间ID}.{地域}.maas.aliyuncs.com/api-ws/v1/live?model=qwen-audio-3.1-live`，
 *   握手头带 `Authorization: Bearer <API Key>`。
 * - 建连后先发 `session.update` 配置会话，服务端回 `session.updated` 才算就绪。
 * - 上行音频：`session.input_audio.append`，base64 的 **16 kHz / 16 bit / 单声道 PCM**。
 * - 下行音频：`session.output_audio.delta`，base64 的 **24 kHz / 16 bit / 单声道 PCM**（没有 WAV 头）。
 * - 字幕：`session.input_transcript.delta`（用户说的）、`session.output_transcript.delta`（AI 说的）。
 * - 收尾：发 `session.close`，服务端回 `session.closed`。
 *
 * ## 两套事件名
 *
 * 百炼有两族实时模型，事件名不一样：
 * - **live**（`qwen-audio-3.1-live`，按秒计费）：`session.input_audio.append` / `session.output_audio.delta`；
 * - **realtime**（`qwen-audio-3.1-realtime-flash` 等，按 token 计费）：
 *   `input_audio_buffer.append` / `response.audio.delta`。
 *
 * 这里两种都支持，按地址里有没有 `/live` 自动判断 —— 用户换个模型不用改代码。
 */
class QwenRealtimeClient(
    private val endpoint: String,
    private val apiKey: String,
    private val listener: Listener,
) {

    interface Listener {
        /** WebSocket 已连接（还没配置会话）。 */
        fun onOpen()

        /** 服务端确认了会话配置，可以开始发音频。 */
        fun onSessionReady()

        /** 用户语音的转写增量。 */
        /**
         * 服务端下发的用户转写。
         *
         * @param replace true = 完整文本（要替换之前的），false = 增量（接在后面）。
         * @param itemId realtime 端点的发言 id（live 没有）。
         * @param final true = 这一段话的最终文本。
         */
        fun onInputTranscript(text: String, replace: Boolean, itemId: String?, final: Boolean)

        /** AI 语音的字幕增量。 */
        fun onOutputTranscript(delta: String)

        /** AI 语音的音频分片（24 kHz PCM16 单声道）。 */
        fun onOutputAudio(bytes: ByteArray)

        /** AI 这一段音频放完了（麦克风可以恢复了）。 */
        fun onOutputAudioDone()

        /** 服务端开始生成一次回复（[responseId] 用来配对轮次）。 */
        fun onResponseCreated(responseId: String)

        /** 一次回复彻底结束。 */
        fun onResponseDone(responseId: String?)

        /** 检测到用户开始说话。 */
        fun onSpeechStarted()

        /** 检测到用户说完。 */
        fun onSpeechStopped()

        /** 本次会话已计费时长（秒）。 */
        fun onUsage(seconds: Double)

        /** 会话结束。 */
        fun onClosed(reason: String)

        /** 出错。 */
        fun onError(message: String)
    }

    /** 协议方言。 */
    enum class Flavor {
        /** `/api-ws/v1/live` —— qwen-audio-3.1-live。 */
        LIVE,

        /** `/api-ws/v1/realtime` —— qwen-audio-3.1-realtime-* 系列。 */
        REALTIME,
        ;

        companion object {
            fun of(endpoint: String): Flavor =
                if (endpoint.contains("/live")) LIVE else REALTIME
        }
    }

    private val flavor = Flavor.of(endpoint)

    /**
     * 描述一条服务端消息的结构（给日志用）。
     *
     * 只说「有哪些字段、哪个字段是事件类型、字符串有多长」，
     * **不打印内容** —— 对话正文不能进日志。
     */
    private fun describe(raw: String): String {
        return try {
            val json = com.vera.pinkvoice.ai.net.MiniJson.parse(raw, MAX_CHARS)
            val obj = json as? com.vera.pinkvoice.ai.net.JsonValue.Obj ?: return "非对象"
            val parts = obj.fields.map { (key, value) ->
                when (value) {
                    is com.vera.pinkvoice.ai.net.JsonValue.Str ->
                        // type / code / message 这类字段直接打值（不是隐私内容），
                        // 其它字符串只打长度（可能是对话正文）。
                        if (key == "type" || key == "code" || key == "message") {
                            "$key=${value.value}"
                        } else {
                            "$key=字符串(${value.value.length})"
                        }
                    is com.vera.pinkvoice.ai.net.JsonValue.Obj ->
                        "$key={${value.fields.keys.joinToString(",")}}"
                    is com.vera.pinkvoice.ai.net.JsonValue.Arr -> {
                        // 数组里如果是短字符串（modalities / voice / turn_detection.type）
                        // 就直接打出来 —— 这些是配置不是隐私内容。
                        val strings = value.items.mapNotNull {
                            (it as? com.vera.pinkvoice.ai.net.JsonValue.Str)?.value
                        }
                        if (strings.size == value.items.size && strings.isNotEmpty()) {
                            "$key=${strings.joinToString(",")}"
                        } else {
                            "$key=[${value.items.size} 项]"
                        }
                    }
                    is com.vera.pinkvoice.ai.net.JsonValue.Num ->
                        "$key=${value.value}"
                    else -> "$key=${value::class.java.simpleName}"
                }
            }
            parts.joinToString(", ")
        } catch (e: Exception) {
            "解析失败：${e.javaClass.simpleName}"
        }
    }

    /**
     * 把 `session.updated` 里的关键配置挑出来（给日志用）。
     *
     * 只取 modalities / turn_detection / voice / tts —— 都是配置，不是隐私内容。
     */
    private fun describeSessionConfig(raw: String): String? {
        return try {
            val json = com.vera.pinkvoice.ai.net.MiniJson.parse(raw, MAX_CHARS)
            val obj = json as? com.vera.pinkvoice.ai.net.JsonValue.Obj ?: return null
            if (obj.fields["type"]?.asStringOrNull() !in
                setOf("session.updated", "session.created")
            ) {
                return null
            }
            val session = obj.fields["session"] as? com.vera.pinkvoice.ai.net.JsonValue.Obj
                ?: return null
            val modalities = (session.fields["modalities"] as? com.vera.pinkvoice.ai.net.JsonValue.Arr)
                ?.items?.mapNotNull { (it as? com.vera.pinkvoice.ai.net.JsonValue.Str)?.value }
            val turn = session.fields["turn_detection"] as? com.vera.pinkvoice.ai.net.JsonValue.Obj
            val turnType = turn?.fields?.get("type")?.asStringOrNull()
            val voice = session.fields["voice"]?.asStringOrNull()
            val model = session.fields["model"]?.asStringOrNull()
            val tts = session.fields["tts"] as? com.vera.pinkvoice.ai.net.JsonValue.Obj
            buildString {
                append("model=$model ")
                append("modalities=${modalities?.joinToString(",")} ")
                append("turn=$turnType ")
                append("voice=$voice ")
                if (tts != null) append("tts={${tts.fields.keys.joinToString(",")}} ")
            }.trim()
        } catch (_: Exception) {
            null
        }
    }

    /** 取顶层 `type` 字段。 */
    private fun topLevelType(raw: String): String? {
        return try {
            val json = com.vera.pinkvoice.ai.net.MiniJson.parse(raw, MAX_CHARS)
            val obj = json as? com.vera.pinkvoice.ai.net.JsonValue.Obj ?: return null
            obj.fields["type"]?.asStringOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 配置被拒时退到下一档 `turn_detection`。
     *
     * @return true = 已经用下一档重试了（调用方不要再上报错误）
     */
    private fun tryNextTurnCandidate(errorMessage: String): Boolean {
        // 只有当错误**确实跟轮次检测有关**时才退档。
        // 别的错误（比如音色不对）退档也没用 —— 换个 turn_detection
        // 照样被拒，只会连着报好几次错。
        val mentionsTurn = errorMessage.contains("turn", ignoreCase = true) ||
            errorMessage.contains("vad", ignoreCase = true) ||
            errorMessage.contains("duplex", ignoreCase = true) ||
            errorMessage.contains("轮次", ignoreCase = true)
        if (!mentionsTurn) return false
        val next = turnIndex + 1
        if (next >= turnCandidates.size) return false
        turnIndex = next
        if (BuildConfig.DEBUG) {
            Log.i(TAG, "配置被拒，退到第 ${next + 1} 档：${turnCandidates[next]?.toString() ?: "null"}")
        }
        sendSessionUpdate(turnCandidates[next])
        return true
    }

    /** 把错误事件里的 code 和 message 摘出来。 */
    private fun describeError(raw: String): String {
        return try {
            val json = com.vera.pinkvoice.ai.net.MiniJson.parse(raw, MAX_CHARS)
            val obj = json as? com.vera.pinkvoice.ai.net.JsonValue.Obj ?: return "解析失败"
            val err = obj.fields["error"] as? com.vera.pinkvoice.ai.net.JsonValue.Obj
                ?: return "没有 error 字段"
            val code = err.fields["code"]?.asStringOrNull()
            val msg = err.fields["message"]?.asStringOrNull()
            "code=$code message=$msg"
        } catch (e: Exception) {
            "解析失败：${e.javaClass.simpleName}"
        }
    }

    private companion object {
        const val TAG = "QwenRealtime"
        const val MAX_CHARS = 4_000_000

        /** 从原始 JSON 里抠出事件类型（只用于日志）。 */
        val EVENT_TYPES = Regex("\"type\"\\s*:\\s*\"([^\"]+)\"")

        /** 已经打过日志的事件类型（避免刷屏）。 */
        val loggedTypes = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    }
    private var socket: WebSocketClient? = null
    private var closed = false

    /** 会话的基础配置（模型 / 音色 / 提示词）。 */
    private var sessionBase: SessionBase? = null

    // 诊断：下行音频到达节奏。
    private var lastAudioAtMs = 0L
    private var maxAudioGapMs = 0L
    private var audioGaps = 0
    private var audioBlocks = 0
    private var totalAudioGapMs = 0L

    /** `turn_detection` 的候选（从最理想到保底）。 */
    private var turnCandidates: List<Map<String, Any?>?> = listOf(null)

    /** 当前试到第几档。 */
    private var turnIndex = 0

    private data class SessionBase(
        val frontModel: String,
        val voice: String,
        val instructions: String,
    )

    /** 会话是否已经配置好（收到 session.updated）。 */
    @Volatile
    var sessionReady: Boolean = false
        private set

    // ------------------------------------------------------------ 连接

    fun connect() {
        closed = false
        val uri = try {
            URI(endpoint)
        } catch (e: Exception) {
            listener.onError("服务地址不合法：${e.message}")
            return
        }
        val headers = HashMap<String, String>()
        if (apiKey.isNotBlank()) {
            headers["Authorization"] = "Bearer $apiKey"
        }
        // 不用自己指定 SocketFactory：库看到 wss 会自己套 SSLSocketFactory。
        val client = object : WebSocketClient(uri, Draft_6455(), headers) {
            override fun onOpen(handshakedata: ServerHandshake) {
                if (BuildConfig.DEBUG) Log.i(TAG, "WebSocket 已连接：$endpoint")
                listener.onOpen()
            }

            override fun onMessage(message: String) {
                // 诊断：下行音频**在接收线程上**的到达间隔。
                // 如果这里也是 ~480ms 的空档 → 服务端就是一阵一阵发的；
                // 如果这里是连续的 → 问题在我们的管线里。
                if (BuildConfig.DEBUG) {
                    val rawType = topLevelType(message)
                    if (rawType != null && rawType.contains("audio.delta")) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (lastAudioAtMs > 0) {
                            val gap = now - lastAudioAtMs
                            if (gap > maxAudioGapMs) maxAudioGapMs = gap
                            if (gap > 120) audioGaps++
                            totalAudioGapMs += gap
                            audioBlocks++
                            // 每 10 块汇总一次（逐块打太吵）。
                            // 这个数用来区分「服务端一阵一阵发」和「我们播放器卡了」：
                            // 网络侧连续、播放侧有间隔 → 问题在播放侧。
                            if (audioBlocks % 10 == 0) {
                                Log.i(
                                    TAG,
                                    "下行音频 $audioBlocks 块 · 平均间隔 " +
                                        "${totalAudioGapMs / audioBlocks}ms · " +
                                        "最大 ${maxAudioGapMs}ms",
                                )
                            }
                        }
                        lastAudioAtMs = now
                    }
                }
                // 只在 debug 版打日志，而且同一类型只打第一次 ——
                // 实时会话每秒几十条事件，刷屏既没意义又拖慢排查。
                if (BuildConfig.DEBUG) {
                    // 注意：必须解析 JSON 取**顶层** type。
                    // 正则会先撞上 error 事件里内层的 type（比如
                    // "invalid_request_error"），那就取错了。
                    val type = topLevelType(message)
                    if (type != null && loggedTypes.add(type)) {
                        Log.i(TAG, "收到事件：${describe(message)}")
                        val cfg = describeSessionConfig(message)
                        if (cfg != null) Log.i(TAG, "会话配置：$cfg")
                    }
                    // 错误要把 code 和 message 打出来 —— 它们是配置问题，
                    // 不是隐私内容。而 error 事件每次都要打，不能被去重吃掉。
                    if (type == "error") {
                        Log.w(TAG, "服务端错误：${describeError(message)}")
                    }
                }
                handleMessage(message)
            }

            override fun onClose(code: Int, reason: String?, remote: Boolean) {
                Log.i(TAG, "WebSocket 关闭：code=$code reason=$reason")
                sessionReady = false
                listener.onClosed(reason ?: "连接已关闭")
            }

            override fun onError(ex: Exception) {
                Log.w(TAG, "WebSocket 出错：${ex.javaClass.simpleName}: ${ex.message}")
                sessionReady = false
                listener.onError(ex.message ?: "连接出错")
            }
        }
        socket = client
        try {
            client.connect()
        } catch (e: Exception) {
            listener.onError("连接失败：${e.message}")
        }
    }

    // ------------------------------------------------------------ 客户端事件

    /**
     * 配置会话。
     *
     * @param frontModel 前台语音模型。live 双工用 `qwen-audio-4.0-realtime-preview`；
     *   realtime 系列用 `qwen-audio-3.1-realtime-flash` 这类。
     * @param voice 音色（yunshu / xiaoman / wanfeng / qingyou / poxiao / maiya / wulong / xuesong）
     * @param instructions 系统提示词
     * @param turnDetection `session.turn_detection` 的内容：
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
                mapOf("type" to "server_vad", "silence_duration_ms" to (preferred["silence_duration_ms"] ?: 1200)),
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
        if (flavor == Flavor.LIVE) {
            // live 的 session.update 要求指明前台模型和任务模式。
            session["model"] = base.frontModel
            session["delegation"] = mapOf("type" to "client")
        }
        if (BuildConfig.DEBUG) {
            Log.i(TAG, "配置会话：turn_detection=${turnDetection?.toString() ?: "null"}")
        }
        send(
            mapOf(
                "type" to "session.update",
                "event_id" to newEventId(),
                "session" to session,
            ),
        )
    }

    /** 上行一帧音频（16 kHz PCM16 单声道）。 */
    fun appendInputAudio(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val type = if (flavor == Flavor.LIVE) {
            "session.input_audio.append"
        } else {
            "input_audio_buffer.append"
        }
        send(
            mapOf(
                "type" to type,
                "event_id" to newEventId(),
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

    /** 发送一条文字消息（键盘兜底）。 */
    fun sendText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (flavor == Flavor.LIVE) {
            send(
                mapOf(
                    "type" to "session.item.create",
                    "event_id" to newEventId(),
                    "item" to mapOf(
                        "type" to "message",
                        "role" to "user",
                        "content" to listOf(
                            mapOf("type" to "input_text", "text" to trimmed),
                        ),
                    ),
                ),
            )
        } else {
            send(
                mapOf(
                    "type" to "conversation.item.create",
                    "event_id" to newEventId(),
                    "item" to mapOf(
                        "type" to "message",
                        "role" to "user",
                        "content" to listOf(
                            mapOf("type" to "input_text", "text" to trimmed),
                        ),
                    ),
                ),
            )
        }
    }

    /** 结束会话（服务端会回 session.closed）。 */
    fun close() {
        if (closed) return
        closed = true
        sessionReady = false
        runCatching {
            send(mapOf("type" to "session.close", "event_id" to newEventId()))
        }
        runCatching { socket?.close() }
        socket = null
    }

    private fun newEventId(): String = QwenClientEvents.newEventId()

    private fun send(event: Map<String, Any?>) {
        val client = socket ?: return
        if (!client.isOpen) return
        val type = event["type"] as? String ?: "?"
        // 音频是每秒几十条，只记非音频事件。
        if (BuildConfig.DEBUG && !type.contains("audio")) {
            Log.i(TAG, "发送事件：$type")
        }
        runCatching { client.send(MiniJson.write(event)) }
            .onFailure { if (BuildConfig.DEBUG) Log.w(TAG, "发送失败 $type：${it.message}") }
    }

    // ------------------------------------------------------------ 服务端事件

    private fun handleMessage(raw: String) {
        val event = QwenEventParser.parse(raw)
        if (event == null) {
            listener.onError("收到无法解析的消息")
            return
        }
        dispatch(event)
    }

    private fun dispatch(event: QwenEvent) {
        when (event) {
            is QwenEvent.SessionCreated -> Unit

            is QwenEvent.SessionUpdated -> {
                sessionReady = true
                listener.onSessionReady()
            }

            is QwenEvent.Failure -> {
                // 配置被拒不一定致命 —— 如果是轮次检测的问题，退一档重试。
                if (tryNextTurnCandidate(event.message)) return
                listener.onError(event.message)
            }

            is QwenEvent.Closed -> {
                sessionReady = false
                listener.onClosed(event.reason)
            }

            is QwenEvent.Usage -> listener.onUsage(event.seconds)

            is QwenEvent.InputTranscript ->
                listener.onInputTranscript(
                    event.text,
                    event.replace,
                    event.itemId,
                    event.final,
                )

            is QwenEvent.OutputTranscript -> listener.onOutputTranscript(event.delta)

            is QwenEvent.OutputAudio -> listener.onOutputAudio(event.bytes)

            is QwenEvent.OutputAudioDone -> listener.onOutputAudioDone()

            is QwenEvent.ResponseCreated -> listener.onResponseCreated(event.responseId)

            is QwenEvent.ResponseDone -> listener.onResponseDone(event.responseId)

            is QwenEvent.SpeechStarted -> listener.onSpeechStarted()

            is QwenEvent.SpeechStopped -> listener.onSpeechStopped()

            is QwenEvent.Other -> Unit
        }
    }

}
