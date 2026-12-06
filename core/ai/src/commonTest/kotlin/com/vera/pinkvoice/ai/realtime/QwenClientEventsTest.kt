package com.vera.pinkvoice.ai.realtime

import com.vera.pinkvoice.ai.realtime.QwenFlavor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test

/**
 * 开场问候的协议事件。
 *
 * 两族实时模型的事件名不通用，这些用例守住「别把两个端点搞混」。
 */
class QwenClientEventsTest {

    private val instruction = "用户刚打开对话，还没有说话。请先打个招呼。"

    @Test
    fun realtimeInjectsAnItemAndTriggersAResponse() {
        val events = QwenClientEvents.greeting(QwenFlavor.REALTIME, instruction)
        assertEquals(2, events.size)

        val item = events[0]
        assertEquals("conversation.item.create", item["type"])
        val payload = item["item"] as Map<*, *>
        assertEquals("message", payload["type"])
        val content = payload["content"] as List<*>
        val first = content.first() as Map<*, *>
        assertEquals("input_text", first["type"])
        assertEquals(instruction, first["text"])

        // smart_turn_v2 是「用户说完才回」，必须显式触发一次生成。
        assertEquals("response.create", events[1]["type"])
    }

    @Test
    fun realtimeGreetingUsesUserRoleBecauseTheServerRequiresIt() {
        // 真机实测：`role=system` 之后发 response.create，服务端回
        // 「Cannot create response: conversation has no messages or no user message.」
        // —— 这个端点要求对话里至少有一条 user 消息才生成回复。
        val events = QwenClientEvents.greeting(QwenFlavor.REALTIME, instruction)
        val payload = events[0]["item"] as Map<*, *>
        assertEquals("user", payload["role"])
    }

    @Test
    fun liveGreetingNeverUsesTheUserRole() {
        // live 端点的旁注没有 role 字段 —— 它是「补上下文」，
        // 不是往对话里塞一条用户发言。
        val events = QwenClientEvents.greeting(QwenFlavor.LIVE, instruction)
        assertEquals(1, events.size)
        assertEquals("session.commentary.append", events[0]["type"])
        assertFalse(events[0].containsKey("item"))
    }

    @Test
    fun liveUsesCommentaryAppend() {
        val events = QwenClientEvents.greeting(QwenFlavor.LIVE, instruction)
        assertEquals(1, events.size)
        assertEquals("session.commentary.append", events[0]["type"])
        assertEquals(instruction, events[0]["content"])
    }

    @Test
    fun liveNeverUsesTheRealtimeEventNames() {
        val events = QwenClientEvents.greeting(QwenFlavor.LIVE, instruction)
        val types = events.map { it["type"] }
        assertFalse(types.contains("conversation.item.create"))
        assertFalse(types.contains("response.create"))
    }

    @Test
    fun realtimeNeverUsesTheLiveEventNames() {
        val events = QwenClientEvents.greeting(QwenFlavor.REALTIME, instruction)
        val types = events.map { it["type"] }
        assertFalse(types.contains("session.commentary.append"))
    }

    @Test
    fun greetingTextIsAnInstructionNotSpokenWords() {
        // 送出去的文案必须是「对模型说的指令」，不能伪装成用户说的话 ——
        // 否则模型会把指令原样念出来。
        val events = QwenClientEvents.greeting(QwenFlavor.REALTIME, instruction)
        val payload = events[0]["item"] as Map<*, *>
        val content = payload["content"] as List<*>
        val text = (content.first() as Map<*, *>)["text"] as String
        assertTrue(text.contains("还没有说话"))
    }

    @Test
    fun blankInstructionSendsNothing() {
        for (flavor in QwenFlavor.entries) {
            assertTrue(QwenClientEvents.greeting(flavor, "   ").isEmpty())
        }
    }

    @Test
    fun contextNoteUsesSystemRoleWhileGreetingUsesUserRole() {
        // 两条路不一样，不能混：
        // - 音高摘要走 role=system（纯补上下文，不需要触发生成）；
        // - 问候走 role=user（端点要求有 user 消息才肯生成回复）。
        val note = QwenClientEvents.contextNote(QwenFlavor.REALTIME, "音高摘要")
        assertEquals("conversation.item.create", note.single()["type"])
        val notePayload = note.single()["item"] as Map<*, *>
        assertEquals("system", notePayload["role"])

        val greeting = QwenClientEvents.greeting(QwenFlavor.REALTIME, "音高摘要")
        val greetingPayload = greeting.first()["item"] as Map<*, *>
        assertEquals("user", greetingPayload["role"])
    }
}
