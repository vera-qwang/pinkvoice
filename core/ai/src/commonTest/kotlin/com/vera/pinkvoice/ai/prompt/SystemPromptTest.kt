package com.vera.pinkvoice.ai.prompt

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test

class SystemPromptTest {

    private fun summary(avg: Float? = 220f) = PitchSummary(
        avgHz = avg,
        medianHz = 220f,
        p5Hz = 196f,
        p95Hz = 247f,
        currentHz = 220f,
        voicedRatio = 0.62f,
        sampleCount = 100,
        durationSec = 3.2f,
    )

    @Test
    fun containsSafetyBoundaries() {
        val prompt = SystemPrompt.build(summary(), includePitch = true)
        assertTrue(prompt.contains("医疗"))
        assertTrue(prompt.contains("自伤"))
        assertTrue(prompt.contains("不是真人"))
        assertTrue(prompt.contains("Markdown"))
    }

    @Test
    fun includesPitchWhenEnabled() {
        val prompt = SystemPrompt.build(summary(), includePitch = true)
        assertTrue(prompt.contains("A3"))
        assertTrue(prompt.contains("220 Hz"))
        assertTrue(prompt.contains("女声参考区"))
        assertTrue(prompt.contains("165–185 Hz 中性区"))
        assertTrue(prompt.contains("不是目标"))
    }

    @Test
    fun saysNoPitchWhenDisabled() {
        val prompt = SystemPrompt.build(summary(), includePitch = false)
        assertFalse(prompt.contains("220 Hz"))
        assertTrue(prompt.contains("关闭了音高参考"))
    }

    @Test
    fun saysNoDataWhenSummaryMissing() {
        val prompt = SystemPrompt.build(null, includePitch = true)
        assertTrue(prompt.contains("还没有音高数据"))
    }

    @Test
    fun saysNoStablePitchWhenOnlyUnvoiced() {
        val unvoiced = summary(avg = null).copy(
            currentHz = null,
            medianHz = null,
            p5Hz = null,
            p95Hz = null,
            voicedRatio = 0f,
        )
        val prompt = SystemPrompt.build(unvoiced, includePitch = true)
        assertTrue(prompt.contains("没有检测到稳定音高"))
    }

    @Test
    fun asksModelToStartTopicsOnItsOwn() {
        val prompt = SystemPrompt.build(summary(), includePitch = true)
        assertTrue(prompt.contains("主动找话题"))
        assertTrue(prompt.contains("主动抛一个新话题或问题"))
        // 要具体的问题，不要空泛问候
        assertTrue(prompt.contains("具体"))
    }

    @Test
    fun allowsOverallVoiceImpressionButForbidsPassFailVerdict() {
        val prompt = SystemPrompt.build(summary(), includePitch = true)
        // 允许描述整体听感
        assertTrue(prompt.contains("偏女性"))
        assertTrue(prompt.contains("偏中性"))
        assertTrue(prompt.contains("偏男性"))
        // 但必须说清那是听感，不是评级
        assertTrue(prompt.contains("不是结论"))
        assertTrue(prompt.contains("更不是「过没过」"))
        // 不能给必须达到的音高线
        assertTrue(prompt.contains("不要给必须达到的音高线"))
    }

    @Test
    fun doesNotForbidVoiceFeedbackEntirely() {
        // 旧版本是「别评像不像女生」；现在允许描述听感，只是不能当评级。
        val prompt = SystemPrompt.build(summary(), includePitch = true)
        assertFalse(prompt.contains("别评「像不像女生」"))
    }

    @Test
    fun commentaryCarriesPitchAndOptionalVoiceComment() {
        val withComment = SystemPrompt.buildPitchCommentary(summary(), allowVoiceComment = true)
        assertTrue(withComment.contains("220 Hz"))
        assertTrue(withComment.contains("整体听感"))
        assertTrue(withComment.contains("偏女性"))

        val withoutComment = SystemPrompt.buildPitchCommentary(summary(), allowVoiceComment = false)
        assertTrue(withoutComment.contains("220 Hz"))
        assertFalse(withoutComment.contains("整体听感"))
    }

    @Test
    fun commentaryMarksPitchAsPreviousTurnOnly() {
        val comment = SystemPrompt.buildPitchCommentary(summary(), allowVoiceComment = false)
        assertTrue(comment.contains("刚才那一轮"))
        assertTrue(comment.contains("不要当成他此刻的状态"))
    }

    @Test
    fun tellsModelToGreetWhenUserHasNotSpokenYet() {
        // 这条规则只能写在**初次**的提示词里 ——
        // 会话建立之后服务端不再接受改 session.instructions。
        val prompt = SystemPrompt.build(summary(), includePitch = true)
        assertTrue(prompt.contains("开口时机"))
        assertTrue(prompt.contains("先开口打个招呼"))
        // 打招呼时别提音高 —— 用户还没开口，没有任何数据。
        assertTrue(prompt.contains("别提音高数据"))
    }

    @Test
    fun greetingInstructionAsksForAGreetingWithoutFakingUserSpeech() {
        val instruction = SystemPrompt.buildGreetingInstruction()
        assertTrue(instruction.contains("还没有说话"))
        assertTrue(instruction.contains("打个招呼"))
        assertTrue(instruction.contains("今天想聊点什么"))
        // 不要提音高数据，也不要假装听到了用户说话。
        assertTrue(instruction.contains("不要提音高数据"))
        assertTrue(instruction.contains("不要假装听到了他说话"))
    }
}
