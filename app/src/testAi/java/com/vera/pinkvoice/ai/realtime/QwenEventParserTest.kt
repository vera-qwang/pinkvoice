package com.vera.pinkvoice.ai.realtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 服务端事件的解析。
 *
 * 百炼有两族模型，事件名不一样，这里都要认。
 */
class QwenEventParserTest {

    @Test
    fun parsesSessionLifecycle() {
        assertEquals(
            QwenEvent.SessionCreated,
            QwenEventParser.parse("""{"type":"session.created","event_id":"e1"}"""),
        )
        assertEquals(
            QwenEvent.SessionUpdated,
            QwenEventParser.parse("""{"type":"session.updated","event_id":"e2"}"""),
        )
    }

    @Test
    fun parsesLiveInputTranscript() {
        val event = QwenEventParser.parse(
            """{"type":"session.input_transcript.delta","delta":"你好","start_ms":1,"end_ms":2}""",
        )
        // live 的 delta 是增量：要接在后面。
        assertEquals(QwenEvent.InputTranscript("你好", replace = false), event)
    }

    @Test
    fun parsesLiveInputTranscriptDone() {
        val event = QwenEventParser.parse(
            """{"type":"session.input_transcript.done","transcript":"你好呀"}""",
        )
        assertEquals(QwenEvent.InputTranscript("你好呀", replace = true), event)
    }

    @Test
    fun parsesRealtimeInputTranscript() {
        // realtime 的字段是 text（累计），不是 delta；stash 是混淆过的不能用。
        val event = QwenEventParser.parse(
            """{"type":"conversation.item.input_audio_transcription.delta",
               |"text":"在的","stash":"X","obfuscation":"abc","item_id":"item_1"}""".trimMargin(),
        )
        assertEquals(
            QwenEvent.InputTranscript("在的", replace = true, itemId = "item_1"),
            event,
        )
    }

    @Test
    fun realtimeInputTranscriptDeltaWithEmptyTextStillSignals() {
        // text 为空时只有混淆过的 stash —— stash 绝不能显示（会显示乱码）。
        // 但这个事件仍然要发出去：它是「这一轮用户开始说话了」的信号，
        // App 靠它记住用户气泡该插在什么位置。
        val event = QwenEventParser.parse(
            """{"type":"conversation.item.input_audio_transcription.delta",
               |"text":"","stash":"う","obfuscation":"abc","item_id":"item_1"}""".trimMargin(),
        )
        assertEquals(
            QwenEvent.InputTranscript("", replace = true, itemId = "item_1"),
            event,
        )
    }

    @Test
    fun parsesRealtimeInputTranscriptCompleted() {
        // realtime 唯一可靠的完整文本。
        val event = QwenEventParser.parse(
            """{"type":"conversation.item.input_audio_transcription.completed",
               |"transcript":"嗯，你好呀。","item_id":"item_1"}""".trimMargin(),
        )
        assertEquals(
            QwenEvent.InputTranscript("嗯，你好呀。", replace = true, itemId = "item_1", final = true),
            event,
        )
    }

    @Test
    fun realtimeTranscriptKeepsItemIdSoTurnsDoNotMix() {
        // 两段话的转写各有各的 item_id —— 必须能分开，
        // 否则前一段的完整转写会被后一段冲掉，气泡顺序就乱了。
        val first = QwenEventParser.parse(
            """{"type":"conversation.item.input_audio_transcription.delta",
               |"text":"你好","item_id":"item_A"}""".trimMargin(),
        )
        val second = QwenEventParser.parse(
            """{"type":"conversation.item.input_audio_transcription.delta",
               |"text":"在的","item_id":"item_B"}""".trimMargin(),
        )
        assertEquals("item_A", (first as QwenEvent.InputTranscript).itemId)
        assertEquals("item_B", (second as QwenEvent.InputTranscript).itemId)
    }

    @Test
    fun parsesOutputAudioDone() {
        val event = QwenEventParser.parse(
            """{"type":"response.audio.done","response_id":"resp_1"}""",
        )
        assertEquals(QwenEvent.OutputAudioDone, event)
    }

    @Test
    fun parsesOutputTranscript() {
        val event = QwenEventParser.parse(
            """{"type":"session.output_transcript.delta","delta":"收到"}""",
        )
        assertEquals(QwenEvent.OutputTranscript("收到"), event)
    }

    @Test
    fun parsesOutputAudio() {
        // "AAE=" = 0x00 0x01
        val event = QwenEventParser.parse(
            """{"type":"session.output_audio.delta","delta":"AAE=","start_ms":0,"end_ms":20}""",
        )
        assertTrue(event is QwenEvent.OutputAudio)
        assertArrayEquals(byteArrayOf(0x00, 0x01), (event as QwenEvent.OutputAudio).bytes)
    }

    @Test
    fun parsesRealtimeOutputAudio() {
        val event = QwenEventParser.parse("""{"type":"response.audio.delta","delta":"AAE="}""")
        assertTrue(event is QwenEvent.OutputAudio)
    }

    @Test
    fun parsesUsage() {
        val event = QwenEventParser.parse("""{"type":"session.usage.updated","usage":{"seconds":12.5}}""")
        assertEquals(QwenEvent.Usage(12.5), event)
    }

    @Test
    fun parsesError() {
        val event = QwenEventParser.parse(
            """{"type":"error","error":{"type":"invalid_request_error","code":"x","message":"模型不存在"}}""",
        )
        assertEquals(QwenEvent.Failure("模型不存在"), event)
    }

    @Test
    fun parsesClosed() {
        val event = QwenEventParser.parse("""{"type":"session.closed","reason":"close_requested"}""")
        assertEquals(QwenEvent.Closed("close_requested"), event)
    }

    @Test
    fun parsesSpeechEvents() {
        assertEquals(
            QwenEvent.SpeechStarted,
            QwenEventParser.parse("""{"type":"input_audio_buffer.speech_started"}"""),
        )
        assertEquals(
            QwenEvent.SpeechStopped,
            QwenEventParser.parse("""{"type":"input_audio_buffer.speech_stopped"}"""),
        )
    }

    @Test
    fun unknownEventIsNotAnError() {
        val event = QwenEventParser.parse("""{"type":"session.delegation.created","delegation_id":"d1"}""")
        assertEquals(QwenEvent.Other("session.delegation.created"), event)
    }

    @Test
    fun brokenJsonReturnsNull() {
        assertNull(QwenEventParser.parse("not json at all"))
    }
}
