package com.vera.pinkvoice.ai.realtime

import com.vera.pinkvoice.ai.net.Base64Stream
import com.vera.pinkvoice.ai.net.MiniJson
import com.vera.pinkvoice.ai.net.asDoubleOrNull
import com.vera.pinkvoice.ai.net.asStringOrNull
import com.vera.pinkvoice.ai.net.field

/**
 * 百炼服务端事件。
 */
sealed interface QwenEvent {
    data object SessionCreated : QwenEvent
    data object SessionUpdated : QwenEvent

    /** 用户语音的转写增量。 */
    /**
     * 用户的实时转写。
     *
     * @param replace true = 这是**完整文本**，要替换掉之前累积的；
     *   false = 这是**增量**，要接在后面。
     *
     * 两个端点的语义不一样，所以要在解析层就统一好：
     * - live：`session.input_transcript.delta` 是增量；
     * - realtime：`conversation.item.input_audio_transcription.delta` 的
     *   `text` 字段是**累计**文本，而且经常是空的；真正可靠的是
     *   `...transcription.completed` 里的 `transcript`。
     *   （还有个 `stash` 字段是被混淆过的，不能直接显示。）
     */
    /**
     * 用户的实时转写。
     *
     * @param replace true = 这是**完整文本**，要替换掉之前累积的；
     *   false = 这是**增量**，要接在后面。
     * @param itemId realtime 端点给每次发言一个 id。同一段话的多个
     *   delta 和最后的 completed 共用它。**必须按它分桶** ——
     *   上一段话的完整转写可能晚两三秒才到，只用一个缓冲区的话
     *   会被后一段话冲掉，气泡顺序就乱了。
     * @param final true = 这是这一段话的最终文本（realtime 的 completed）。
     */
    data class InputTranscript(
        val text: String,
        val replace: Boolean,
        val itemId: String? = null,
        val final: Boolean = false,
    ) : QwenEvent

    /** AI 语音的字幕增量。 */
    data class OutputTranscript(val delta: String) : QwenEvent

    /** AI 语音的音频分片（24 kHz PCM16 单声道）。 */
    data class OutputAudio(val bytes: ByteArray) : QwenEvent

    /** AI 这一段音频放完了（麦克风可以恢复了）。 */
    data object OutputAudioDone : QwenEvent

    /**
     * 服务端开始生成一次回复。
     *
     * @param responseId 回复的 id。后面这一轮的所有字幕/音频都带着它 ——
     *   靠它把 AI 的回复配对到**用户的那一轮**。没有它的话，
     *   用户插话导致回复乱序时，界面就分不清哪句是答哪句的。
     */
    data class ResponseCreated(val responseId: String) : QwenEvent

    /** 一次回复彻底结束。 */
    data class ResponseDone(val responseId: String?) : QwenEvent

    data object SpeechStarted : QwenEvent
    data object SpeechStopped : QwenEvent

    /** 本次会话已计费时长（秒）。 */
    data class Usage(val seconds: Double) : QwenEvent

    data class Closed(val reason: String) : QwenEvent

    data class Failure(val message: String) : QwenEvent

    /** 认识类型但暂时用不到的事件。 */
    data class Other(val type: String) : QwenEvent
}

/**
 * 把服务端发来的 JSON 解析成 [QwenEvent]。
 *
 * 单独抽出来是为了能在 JVM 单测里覆盖（不用连服务器）。
 *
 * 百炼有两族模型，事件名不一样，这里都认：
 * - live：`session.input_transcript.delta` / `session.output_audio.delta`
 * - realtime：`conversation.item.input_audio_transcription.delta` / `response.audio.delta`
 */
object QwenEventParser {

    /** 解析失败时返回 null（调用方记一条错误）。 */
    fun parse(raw: String): QwenEvent? {
        val json = try {
            MiniJson.parse(raw, MAX_CHARS)
        } catch (e: Exception) {
            return null
        }
        val type = json.field("type")?.asStringOrNull() ?: return null
        return when (type) {
            "session.created" -> QwenEvent.SessionCreated
            "session.updated" -> QwenEvent.SessionUpdated

            "error" -> {
                val error = json.field("error")
                val message = error?.field("message")?.asStringOrNull()
                    ?: error?.field("code")?.asStringOrNull()
                    ?: "服务端返回错误"
                QwenEvent.Failure(message)
            }

            "session.closed" -> QwenEvent.Closed(
                json.field("reason")?.asStringOrNull() ?: "会话结束",
            )

            "session.usage.updated" -> {
                val seconds = json.field("usage")?.field("seconds")?.asDoubleOrNull()
                if (seconds == null) QwenEvent.Other(type) else QwenEvent.Usage(seconds)
            }

            // ---- 用户这边说的 ----
            // live：增量。
            "session.input_transcript.delta" -> {
                val delta = json.field("delta")?.asStringOrNull()
                if (delta.isNullOrEmpty()) QwenEvent.Other(type)
                else QwenEvent.InputTranscript(delta, replace = false)
            }

            // live：整句说完。
            "session.input_transcript.done" -> {
                val text = json.field("transcript")?.asStringOrNull() ?: return QwenEvent.Other(type)
                QwenEvent.InputTranscript(text, replace = true)
            }

            // realtime：`text` 是**累计**文本（经常是空的），
            // `stash` 是混淆过的，不能用。
            //
            // 即使 text 为空也要发出去 —— 这是「这一轮用户开始说话了」
            // 的信号，App 靠它记住用户气泡该插在什么位置。
            "conversation.item.input_audio_transcription.delta" -> {
                val text = json.field("text")?.asStringOrNull() ?: ""
                val itemId = json.field("item_id")?.asStringOrNull()
                QwenEvent.InputTranscript(text, replace = true, itemId = itemId)
            }

            // realtime：整句说完，这是唯一可靠的完整文本。
            "conversation.item.input_audio_transcription.completed" -> {
                val text = json.field("transcript")?.asStringOrNull() ?: return QwenEvent.Other(type)
                val itemId = json.field("item_id")?.asStringOrNull()
                QwenEvent.InputTranscript(text, replace = true, itemId = itemId, final = true)
            }

            // ---- AI 这边说的 ----
            "session.output_transcript.delta",
            "response.audio_transcript.delta",
            "response.text.delta",
            -> {
                val delta = json.field("delta")?.asStringOrNull() ?: return QwenEvent.Other(type)
                QwenEvent.OutputTranscript(delta)
            }

            "session.output_audio.delta",
            "response.audio.delta",
            -> {
                val b64 = json.field("delta")?.asStringOrNull() ?: return QwenEvent.Other(type)
                val bytes = Base64Stream.decode(b64)
                if (bytes.isEmpty()) QwenEvent.Other(type) else QwenEvent.OutputAudio(bytes)
            }

            // realtime：AI 这一段音频放完了。
            "response.audio.done" -> QwenEvent.OutputAudioDone

            // realtime：一次回复开始 / 结束。
            "response.created" -> {
                val id = json.field("response_id")?.asStringOrNull()
                    ?: return QwenEvent.Other(type)
                QwenEvent.ResponseCreated(id)
            }
            "response.done" -> QwenEvent.ResponseDone(
                json.field("response_id")?.asStringOrNull(),
            )

            "input_audio_buffer.speech_started",
            "session.input_audio.speech_started",
            -> QwenEvent.SpeechStarted

            "input_audio_buffer.speech_stopped",
            "session.input_audio.speech_stopped",
            -> QwenEvent.SpeechStopped

            else -> QwenEvent.Other(type)
        }
    }

    private const val MAX_CHARS = 4_000_000
}
