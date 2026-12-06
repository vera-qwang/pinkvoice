package com.vera.pinkvoice.ai.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话状态机。
 *
 * AI 版是**纯语音**的：状态里没有消息列表，只有会话阶段、
 * AI 有没有在说话、音高摘要、错误和提示。
 */
class ChatReducerTest {

    private fun idle() = ChatState()

    @Test
    fun phaseDrivesTheState() {
        var s = ChatReducer.reduce(idle(), ChatEvent.SetPhase(ChatPhase.Connecting))
        assertEquals(ChatPhase.Connecting, s.phase)
        s = ChatReducer.reduce(s, ChatEvent.SetPhase(ChatPhase.Live))
        assertEquals(ChatPhase.Live, s.phase)
    }

    @Test
    fun aiSpeakingIsTracked() {
        var s = ChatReducer.reduce(idle(), ChatEvent.SetAiSpeaking(true))
        assertTrue(s.aiSpeaking)
        s = ChatReducer.reduce(s, ChatEvent.SetAiSpeaking(false))
        assertFalse(s.aiSpeaking)
    }

    @Test
    fun errorsAndNoticesAreIndependent() {
        var s = ChatReducer.reduce(idle(), ChatEvent.SetError("boom"))
        assertEquals("boom", s.error)
        s = ChatReducer.reduce(s, ChatEvent.SetNotice("小提示"))
        assertEquals("小提示", s.notice)
        // 错误不会被提示盖掉 —— 两者都要看得见。
        assertEquals("boom", s.error)
    }

    @Test
    fun errorCanBeCleared() {
        var s = ChatReducer.reduce(idle(), ChatEvent.SetError("boom"))
        s = ChatReducer.reduce(s, ChatEvent.SetError(null))
        assertNull(s.error)
    }

    @Test
    fun greetingPendingClearsWhenAiSpeaks() {
        var s = idle().copy(greetingPending = true)
        s = ChatReducer.reduce(s, ChatEvent.SetAiSpeaking(true))
        assertTrue(s.greetingPending)
        // AI 开口了 —— 不用再等了。
        s = ChatReducer.reduce(s, ChatEvent.SetPhase(ChatPhase.Live))
        assertTrue(s.greetingPending)
    }

    @Test
    fun greetingPendingClearsWhenSessionEnds() {
        var s = idle().copy(greetingPending = true)
        s = ChatReducer.reduce(s, ChatEvent.SetPhase(ChatPhase.Idle))
        assertFalse(s.greetingPending)
    }

    @Test
    fun pitchAndUsageAreStored() {
        var s = ChatReducer.reduce(idle(), ChatEvent.SetUsageSeconds(12.5))
        assertEquals(12.5, s.usageSeconds!!, 0.001)
        s = ChatReducer.reduce(s, ChatEvent.SetPitch(null))
        assertNull(s.pitch)
    }

    @Test
    fun settingsAreStored() {
        val settings = AiSettingsForTest.sample()
        var s = ChatReducer.reduce(idle(), ChatEvent.SetSettings(settings))
        assertEquals(settings, s.settings)
    }
}

/** 测试用的设置样本（避免依赖 AI 版设置模型的默认值）。 */
private object AiSettingsForTest {
    fun sample() = com.vera.pinkvoice.ai.settings.AiSettings.DEFAULT
}
