package com.vera.pinkvoice.ai

import com.vera.pinkvoice.ai.chat.ChatPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 监测页上那一行 AI 状态的措辞。
 *
 * 监测页的控件栏在 `src/main`，只认 [com.vera.pinkvoice.ui.AiUiState]；
 * 具体措辞是 AI 版的事，所以在这里单独守住。
 */
class AiUiStateMapperTest {

    @Test
    fun idleMeansNotConnected() {
        val s = aiUiState(ChatPhase.Idle, false)
        assertEquals("未连接", s.statusText)
        assertFalse(s.active)
    }

    @Test
    fun connectingIsActive() {
        val s = aiUiState(ChatPhase.Connecting, false)
        assertEquals("连接中…", s.statusText)
        assertTrue(s.active)
    }

    @Test
    fun liveWithoutAiSpeakingShowsInCall() {
        val s = aiUiState(ChatPhase.Live, false)
        assertEquals("通话中", s.statusText)
        assertTrue(s.active)
    }

    @Test
    fun liveWithAiSpeakingSaysSo() {
        // AI 说话时状态要变 —— 顺带也是「F0 曲线暂停」的信号。
        val s = aiUiState(ChatPhase.Live, true)
        assertEquals("AI 在说话…", s.statusText)
        assertTrue(s.active)
    }

    @Test
    fun idleNeverReportsAiSpeaking() {
        // AI 不在说话（会话都没开）时，不能显示「AI 在说话」。
        val s = aiUiState(ChatPhase.Idle, true)
        assertEquals("未连接", s.statusText)
        assertFalse(s.active)
    }
}
