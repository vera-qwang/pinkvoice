package com.vera.pinkvoice.ai.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对话状态机的不变量测试。
 *
 * 核心不变量：**气泡顺序由轮次决定，迟到的文本只改内容、不动位置。**
 */
class ChatReducerTest {

    private fun idle() = ChatState()

    @Test
    fun turnRendersUserThenAssistant() {
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t0", "你好"))
        s = ChatReducer.reduce(s, ChatEvent.AssistantDelta("t0", "你好呀"))
        assertEquals(2, s.messages.size)
        assertEquals(ChatRole.USER, s.messages[0].role)
        assertEquals("你好", s.messages[0].content)
        assertEquals(ChatRole.ASSISTANT, s.messages[1].role)
        assertEquals("你好呀", s.messages[1].content)
    }

    @Test
    fun turnsAlternateUserAssistant() {
        var s = idle()
        s = ChatReducer.reduce(s, ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t0", "第一句"))
        s = ChatReducer.reduce(s, ChatEvent.AssistantDelta("t0", "答第一句"))
        s = ChatReducer.reduce(s, ChatEvent.BeginTurn("t1", null))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t1", "第二句"))
        s = ChatReducer.reduce(s, ChatEvent.AssistantDelta("t1", "答第二句"))

        val roles = s.messages.map { it.role }
        assertEquals(
            listOf(ChatRole.USER, ChatRole.ASSISTANT, ChatRole.USER, ChatRole.ASSISTANT),
            roles,
        )
        assertEquals("第一句", s.messages[0].content)
        assertEquals("答第一句", s.messages[1].content)
        assertEquals("第二句", s.messages[2].content)
        assertEquals("答第二句", s.messages[3].content)
    }

    /**
     * 最关键的一条：realtime 端点的**用户完整转写比 AI 的回复晚**。
     * 晚到的文本只能改内容，位置和气泡数量都不能变。
     */
    @Test
    fun lateFinalTextDoesNotMoveTheBubble() {
        var s = idle()
        s = ChatReducer.reduce(s, ChatEvent.BeginTurn("t0", "item_1"))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t0", "你好"))
        s = ChatReducer.reduce(s, ChatEvent.AssistantDelta("t0", "你好呀"))
        val before = s.messages

        // 两秒后完整转写才到。
        s = ChatReducer.reduce(s, ChatEvent.UserFinal("t0", "你好呀，今天怎么样？"))

        assertEquals(before.size, s.messages.size)
        assertEquals(ChatRole.USER, s.messages[0].role)
        assertEquals("你好呀，今天怎么样？", s.messages[0].content)
        assertEquals(ChatRole.ASSISTANT, s.messages[1].role)
        assertEquals("你好呀", s.messages[1].content)
    }

    @Test
    fun finalTextOnlyUpdatesItsOwnTurn() {
        var s = idle()
        s = ChatReducer.reduce(s, ChatEvent.BeginTurn("t0", "item_1"))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t0", "第一句"))
        s = ChatReducer.reduce(s, ChatEvent.BeginTurn("t1", "item_2"))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t1", "第二句"))

        // t0 的完整转写晚到 —— 不能改到 t1 头上。
        s = ChatReducer.reduce(s, ChatEvent.UserFinal("t0", "第一句的完整版"))
        assertEquals("第一句的完整版", s.messages[0].content)
        assertEquals("第二句", s.messages[1].content)
    }

    @Test
    fun userPartialIsNotFinal() {
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t0", "还在说"))
        assertFalse(s.messages[0].complete)
        s = ChatReducer.reduce(s, ChatEvent.UserFinal("t0", "说完了"))
        assertTrue(s.messages[0].complete)
    }

    @Test
    fun sameItemIdDoesNotOpenTwoTurns() {
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", "item_1"))
        s = ChatReducer.reduce(s, ChatEvent.BeginTurn("t1", "item_1"))
        assertEquals(1, s.turns.size)
    }

    @Test
    fun unknownTurnIsIgnored() {
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t0", "你好"))
        val before = s.messages.size
        // 不存在的轮次 —— 绝不能凭空多出气泡。
        s = ChatReducer.reduce(s, ChatEvent.UserFinal("不存在的轮次", "迟到的文本"))
        assertEquals(before, s.messages.size)
    }

    @Test
    fun clearedConversationIgnoresLateEvents() {
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", "item_1"))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t0", "你好"))
        s = ChatReducer.reduce(s, ChatEvent.ClearMessages)
        assertTrue(s.messages.isEmpty())

        // 清空之后迟到的完整转写不能凭空多出气泡。
        s = ChatReducer.reduce(s, ChatEvent.UserFinal("t0", "你好"))
        assertTrue(s.messages.isEmpty())
    }

    @Test
    fun assistantDoneMarksTheTurnComplete() {
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.AssistantDelta("t0", "说完了"))
        assertFalse(s.messages[0].complete)
        s = ChatReducer.reduce(s, ChatEvent.AssistantDone("t0"))
        assertTrue(s.messages[0].complete)
    }

    @Test
    fun localMessagesComeFirstAndAreNotTurns() {
        val welcome = ChatMessage(ChatRole.ASSISTANT, "你好", local = true)
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.UserPartial("t0", "你好"))
        s = s.copy(localMessages = listOf(welcome))
        assertEquals(2, s.messages.size)
        assertTrue(s.messages[0].local)
        assertEquals("你好", s.messages[1].content)
    }

    @Test
    fun greetingPendingClearsWhenAiSpeaks() {
        var s = idle().copy(greetingPending = true)
        s = ChatReducer.reduce(s, ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.AssistantDelta("t0", "你好呀"))
        assertFalse(s.greetingPending)
    }

    @Test
    fun greetingPendingClearsWhenSessionEnds() {
        var s = idle().copy(greetingPending = true)
        s = ChatReducer.reduce(s, ChatEvent.SetPhase(ChatPhase.Idle))
        assertFalse(s.greetingPending)
    }

    @Test
    fun greetingOnlyProducesAssistantBubble() {
        // 开场问候不能凭空多出用户气泡。
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.AssistantDelta("t0", "你好呀，想聊点什么？"))
        assertEquals(1, s.messages.size)
        assertEquals(ChatRole.ASSISTANT, s.messages[0].role)
    }

    @Test
    fun errorsAndNoticesAreIndependent() {
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.SetError("boom"))
        assertEquals("boom", s.error)
        s = ChatReducer.reduce(s, ChatEvent.SetNotice("小提示"))
        assertEquals("小提示", s.notice)
        assertEquals("boom", s.error)
    }

    @Test
    fun clearResetsEverything() {
        var s = ChatReducer.reduce(idle(), ChatEvent.BeginTurn("t0", null))
        s = ChatReducer.reduce(s, ChatEvent.AssistantDelta("t0", "yo"))
        s = ChatReducer.reduce(s, ChatEvent.SetPitch(null))
        s = ChatReducer.reduce(s, ChatEvent.ClearMessages)
        assertTrue(s.messages.isEmpty())
        assertEquals(ChatPhase.Idle, s.phase)
        assertFalse(s.aiSpeaking)
    }
}
