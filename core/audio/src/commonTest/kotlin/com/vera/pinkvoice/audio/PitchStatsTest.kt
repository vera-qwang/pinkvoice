package com.vera.pinkvoice.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 分位数 / 中位数 / 音域的验证。
 *
 * 这几个数是论文口径的 F0 指标，定义必须**锁死**：
 * 换一个插值方式，读数就会偏一点点，
 * 和参照工具的对照也就散了。
 */
class PitchStatsTest {

    @Test
    fun percentileFollowsTypeSeven() {
        val sorted = floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f, 10f)
        // h = (n − 1) × p = 9 × 0.05 = 0.45 → 1 + 0.45 × (2 − 1)
        assertEquals(1.45f, PitchStats.percentile(sorted, 10, 0.05), 1e-4f)
        // h = 4.5 → 5 + 0.5 × (6 − 5)
        assertEquals(5.5f, PitchStats.percentile(sorted, 10, 0.5), 1e-4f)
        // h = 8.55 → 9 + 0.55 × (10 − 9)
        assertEquals(9.55f, PitchStats.percentile(sorted, 10, 0.95), 1e-4f)
    }

    @Test
    fun percentileHandlesEdgeCases() {
        val one = floatArrayOf(220f)
        assertEquals(220f, PitchStats.percentile(one, 1, 0.05), 0f)
        assertEquals(220f, PitchStats.percentile(one, 1, 0.95), 0f)
        assertEquals(0f, PitchStats.percentile(one, 0, 0.5), 0f)
    }

    @Test
    fun medianHandlesEvenAndOddCounts() {
        val odd = floatArrayOf(3f, 1f, 2f)
        assertEquals(2f, PitchStats.median(odd, 3), 1e-4f)
        val even = floatArrayOf(4f, 1f, 3f, 2f)
        assertEquals(2.5f, PitchStats.median(even, 4), 1e-4f)
    }

    @Test
    fun sortingMatchesStandardSort() {
        val values = floatArrayOf(220f, 110f, 330f, 55f, 440f, 220.5f, 0.5f)
        val reference = values.copyOf()
        reference.sort()
        val subject = values.copyOf()
        PitchStats.distribution(subject, subject.size)
        for (i in subject.indices) {
            assertEquals(reference[i], subject[i], 0f, "第 $i 个值排序后应一致")
        }
    }

    @Test
    fun distributionMatchesHandCalculatedValues() {
        val values = floatArrayOf(100f, 200f, 300f, 400f, 500f)
        val d = PitchStats.distribution(values, 5)!!
        assertEquals(5, d.count)
        // h = 4 × 0.05 = 0.2 → 100 + 0.2 × (200 − 100)
        assertEquals(120f, d.p5Hz, 1e-3f)
        assertEquals(300f, d.medianHz, 1e-3f)
        // h = 4 × 0.95 = 3.8 → 400 + 0.8 × (500 − 400)
        assertEquals(480f, d.p95Hz, 1e-3f)
        assertEquals(360f, d.rangeHz, 1e-3f)
    }

    @Test
    fun rangeSemitonesCountsOctaves() {
        // 20 帧：一半 220 Hz，一半 440 Hz。
        // P5 = 220、P95 = 440 → 音域正好一个八度 = 12 半音。
        val values = FloatArray(20) { if (it < 10) 220f else 440f }
        val d = PitchStats.distribution(values, values.size)!!
        assertEquals(220f, d.p5Hz, 1e-3f)
        assertEquals(440f, d.p95Hz, 1e-3f)
        assertEquals(12f, d.rangeSemitones, 1e-3f)
    }

    /**
     * 一帧八度误判：平均会被拉走，中位和音域基本不动。
     *
     * 这就是为什么论文用中位数和 P5/P95，而不是平均和 max/min。
     */
    @Test
    fun oneOctaveGlitchMovesTheMeanButNotTheMedianOrRange() {
        val values = FloatArray(20) { 220f }
        values[10] = 110f
        val mean = values.average()
        val d = PitchStats.distribution(values, values.size)!!
        assertTrue(mean < 215f, "平均会被离群帧拉低（实际 $mean）")
        assertEquals(220f, d.medianHz, 1e-3f, "中位数不该动")
        assertTrue(d.p5Hz > 200f, "P5 只被轻微影响（实际 ${d.p5Hz}）")
        // max − min 会被拉成 110 Hz；P95 − P5 远小于此
        assertTrue(d.rangeHz < 20f, "音域不该被一帧拉宽一个八度（实际 ${d.rangeHz}）")
    }

    @Test
    fun voicedRejectsNonPositiveAndNaN() {
        assertTrue(PitchStats.isVoiced(220f, 0.9f))
        assertTrue(!PitchStats.isVoiced(0f, 0.9f), "0 Hz 是无声")
        assertTrue(!PitchStats.isVoiced(220f, 0.2f), "clarity 低于门槛不算有声")
        assertTrue(!PitchStats.isVoiced(Float.NaN, 0.9f), "NaN 不算有声")
        assertTrue(!PitchStats.isVoiced(220f, Float.NaN), "clarity 是 NaN 不算有声")
    }

    @Test
    fun ratioRangeDbMeasuresDynamicRange() {
        // 一半 0.01、一半 0.1 → P5 = 0.01、P95 = 0.1 → 20 dB
        val values = FloatArray(20) { if (it < 10) 0.01f else 0.1f }
        assertEquals(20f, PitchStats.ratioRangeDb(values, values.size)!!, 1e-3f)
    }

    @Test
    fun ratioRangeDbNeedsTwoNonNullValues() {
        assertNull(PitchStats.ratioRangeDb(FloatArray(4) { 0.1f }, 1), "一个值算不出范围")
        assertNull(PitchStats.ratioRangeDb(FloatArray(4), 4), "全 0 时没有比值")
    }

    @Test
    fun distributionOfNothingIsNull() {
        assertNull(PitchStats.distribution(FloatArray(4), 0))
    }
}
