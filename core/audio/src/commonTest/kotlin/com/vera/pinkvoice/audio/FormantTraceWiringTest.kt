package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 分析器 → 历史缓冲的接线。
 *
 * 界面上的轨迹图靠这个历史画线。接线断了的话界面就是一条空线，
 * 而分析本身还是好的 —— 单元测试覆盖不到，得专门测。
 */
class FormantTraceWiringTest {

    @Test
    fun analyzerFillsTheHistoryWithTimestamps() {
        val analyzer = VoiceQualityAnalyzer(sampleRate = 16000)
        val sig = FloatArray(16000) { i ->
            (0.4 * kotlin.math.sin(2 * PI * 200.0 * i / 16000)).toFloat()
        }
        analyzer.voiced = true

        // 分块喂，模拟真实的数据流；每块给一个递增的时间戳
        var t = 1_000_000_000L
        val block = 1024
        var i = 0
        while (i < sig.size) {
            val n = minOf(block, sig.size - i)
            t += n * 1_000_000_000L / 16000
            analyzer.process(sig.copyOfRange(i, i + n), n, t)
            i += n
        }

        val hist = analyzer.formantHistory
        assertTrue(hist.latestTimeNs > 0L, "历史里应该有帧")

        val times = LongArray(1024)
        val f1 = FloatArray(1024)
        val f2 = FloatArray(1024)
        val count = hist.copyRange(0L, Long.MAX_VALUE, times, f1, f2)
        assertTrue(count > 5, "应取到帧（实际 $count）")

        // 时间戳升序
        assertTrue((1 until count).all { times[it] > times[it - 1] }, "时间戳应升序")
        // 时间戳在给定块结束时刻附近（允许几帧的偏差）
        assertTrue(
            times[count - 1] <= t && t - times[count - 1] < 500_000_000L,
            "时间戳应接近块结束时刻（最后 ${times[count - 1]}，块末 $t）",
        )
        // 值是有效的共振峰
        assertTrue(f1[count - 1] > 100f && f1[count - 1] < 1200f, "F1 应该是合理值")

        // F2 只查「是个正数」——
        //
        // 这个测试的信号是**纯 200 Hz 正弦**，本来就没有真的 F2。
        // 现在按参照工具的规则取「第 2 个根」，于是 F2 会紧挨着 F1
        // （实测 187 / 222 Hz）—— 这**不是 bug**，正是新规则该有的样子。
        //
        // 早先这里断言 F2 ∈ (400, 3000)，那是旧规则
        // （「F2 必须比 F1 高 200 Hz」）留下的残留。
        // 共振峰的**准确度**由 [RealRecordingFormantTest] 用真实录音守着。
        assertTrue(f2[count - 1] > 0f && f2[count - 1].isFinite(), "F2 应该是个正数")
        assertTrue(f2[count - 1] >= f1[count - 1], "F2 不该低于 F1")
    }

    @Test
    fun framesAreRoughlySixteenMillisecondsApart() {
        val analyzer = VoiceQualityAnalyzer(sampleRate = 16000)
        val sig = FloatArray(16000) {
            (0.4 * kotlin.math.sin(2 * PI * 200.0 * it / 16000)).toFloat()
        }
        analyzer.voiced = true
        var t = 0L
        val block = 1024
        var i = 0
        while (i < sig.size) {
            val n = minOf(block, sig.size - i)
            t += n * 1_000_000_000L / 16000
            analyzer.process(sig.copyOfRange(i, i + n), n, t)
            i += n
        }
        val hist = analyzer.formantHistory
        val times = LongArray(1024)
        val f1 = FloatArray(1024)
        val f2 = FloatArray(1024)
        val count = hist.copyRange(0L, Long.MAX_VALUE, times, f1, f2)
        assertTrue(count > 5)
        // 跳帧 = 11 kHz 域的 177 点 ≈ 16 ms
        val gap = (times[count - 1] - times[0]) / (count - 1)
        assertEquals(16_000_000.0, gap.toDouble(), 2_000_000.0, "帧间隔应约 16 ms")
    }
}
