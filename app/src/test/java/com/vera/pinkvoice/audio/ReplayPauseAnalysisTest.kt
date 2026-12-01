package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

/**
 * 回放期间**不做监测**。
 *
 * ## 要保证的两件事
 *
 * 1. **不产出结果** —— 回放期间不跑 LPC、不写频谱列、不写共振峰历史，
 *    界面冻结在回放开始的那一刻
 * 2. **流式状态不断** —— 重采样、缓冲、帧的推进照常，
 *    恢复后不会出现「回放前的尾音 + 回放后的新音」拼起来的坏帧
 */
class ReplayPauseAnalysisTest {

    /**
     * 一个单共振峰信号。
     *
     * 不同的 [f] 测出来的 F1 差得很开（实测 400 Hz → F1 580 Hz，
     * 1200 Hz → F1 1723 Hz），所以能分辨「这一帧是纯 A」还是「A 和 B 的混合」。
     */
    private fun tone(f: Int, n: Int = 2048, phase: Int = 0): FloatArray = FloatArray(n) { i ->
        val t = (i + phase) / 11000.0
        (0.3 * kotlin.math.sin(2 * Math.PI * f * t) +
            0.1 * kotlin.math.sin(2 * Math.PI * (f * 2) * t)).toFloat()
    }

    @Test
    fun analyzeFalseProducesNoResults() {
        val q = VoiceQualityAnalyzer(sampleRate = 16000)
        val sig = tone(700, 4096)

        // 先正常分析一段，让状态热起来
        q.process(sig, 4096, 1_000_000_000L)
        val before = q.formantHistory.count

        // 再来一段，但 analyze=false
        q.process(tone(700, 4096, 1000), 4096, 2_000_000_000L, analyze = false)

        assertEquals(
            "analyze=false 时不该写进共振峰历史",
            before,
            q.formantHistory.count,
        )
    }

    @Test
    fun analyzeFalseKeepsStreamingStateContinuous() {
        val q = VoiceQualityAnalyzer(sampleRate = 16000)

        q.process(tone(700, 4096), 4096, 1_000_000_000L)
        val before = q.formantHistory.count

        // 中间跳过一大段（相当于回放 10 秒）
        q.process(tone(700, 4096, 1000), 4096, 2_000_000_000L, analyze = false)

        // 恢复分析
        q.process(tone(700, 4096, 2000), 4096, 3_000_000_000L, analyze = true)

        assertTrue(
            "恢复后应该继续产出结果",
            q.formantHistory.count > before,
        )
    }

    @Test
    fun analyzeTrueStillWorksNormally() {
        val q = VoiceQualityAnalyzer(sampleRate = 16000)
        q.process(tone(700, 4096), 4096, 1_000_000_000L)
        assertTrue("正常分析应该产出结果", q.formantHistory.count > 0)
        assertTrue("应该测到 F1", q.formants.f1 > 0f)
        assertTrue("应该测到 F2", q.formants.f2 > 0f)
    }

    /**
     * 恢复后的**第一帧**必须纯粹是恢复后的信号。
     *
     * 这是这个测试最关键的一条 —— 它区分两种实现：
     *
     * - **对**：恢复时丢掉暂停期间攒下的半帧 → 第一帧是纯 B
     * - **错**：保留半帧 → 第一帧是「暂停期间的 A + 恢复后的 B」的混合
     *
     * 用两个差异明显的信号（400 Hz → F1 580，1200 Hz → F1 1723），
     * 混合值会落在中间，一眼就能看出来。
     */
    @Test
    fun firstFrameAfterResumeContainsOnlyTheNewSignal() {
        val q = VoiceQualityAnalyzer(sampleRate = 16000)

        // A：先稳定地分析一段 400 Hz
        for (i in 0 until 8) {
            q.process(tone(400, 2048, i * 2048), 2048, (i + 1) * 1_000_000_000L)
        }
        val f1A = q.formants.f1
        assertTrue("A 信号的 F1 应在 500~700 之间（实测 $f1A）", f1A > 450f && f1A < 750f)

        // 暂停之前记下原始帧的数量 ——
        // 暂停期间一帧都不记（processWindow 整个跳过），
        // 所以恢复后第 [framesBeforePause] 帧就是**恢复后的第一帧**。
        val pos = LongArray(4096)
        val rf1 = FloatArray(4096)
        val rf2 = FloatArray(4096)
        val rf3 = FloatArray(4096)
        val head = IntArray(4096 * 4)
        val framesBeforePause = q.copyRawFrames(pos, rf1, rf2, rf3, head)
        assertTrue("第一阶段应该有原始帧", framesBeforePause > 0)

        // 暂停分析（相当于回放），期间还是 A 信号
        for (i in 8 until 20) {
            q.process(tone(400, 2048, i * 2048), 2048, (i + 1) * 1_000_000_000L, analyze = false)
        }
        assertEquals(
            "暂停期间不该产生任何帧",
            framesBeforePause,
            q.copyRawFrames(pos, rf1, rf2, rf3, head),
        )

        // 恢复：换成 B 信号（1200 Hz），第一帧就该是 B
        q.process(tone(1200, 2048, 20 * 2048), 2048, 21_000_000_000L, analyze = true)

        // 看**原始帧值** —— `formants` 是平滑后的（25 帧中位数 + 跟踪器），
        // 恢复后要几百毫秒才跟得上，用它判断不了「第一帧是什么」。
        val n = q.copyRawFrames(pos, rf1, rf2, rf3, head)
        assertTrue("恢复后应该有原始帧", n > framesBeforePause)

        // **第一帧**（不是最后一帧！）必须已经是纯 B。
        //
        // 查最后一帧是没用的 —— 恢复那一块能产出好几帧，
        // 后面几帧都是纯 B，只有第一帧可能是拼接的。
        val firstAfterResume = rf1[framesBeforePause]
        assertTrue(
            "恢复后第一帧混进了暂停期间的信号（A 的 F1=$f1A，恢复后第一帧测到 $firstAfterResume）",
            firstAfterResume > 1200f,
        )
    }
}
