package com.vera.pinkvoice.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 窗口统计（平均音高 / 响度）的验证。
 *
 * [PitchHistory.statsIn] 与 `copyRange` 一样走反向扫描 + 提前退出，
 * 环形缓冲绕回时的重复取点问题在这里同样可能出现，所以要专门测。
 */
class PitchHistoryStatsTest {

    /** 写入一串记录，音高按 100 + i 编码，响度按 0.01 * i 编码。 */
    private fun fill(
        history: PitchHistory,
        count: Int,
        startNs: Long = 0L,
        stepNs: Long = 16_000_000L,
        voiced: Boolean = true,
    ) {
        for (i in 0 until count) {
            val hz = if (voiced) 100f + i else 0f
            history.add(startNs + i * stepNs, hz, if (voiced) 0.9f else 0.1f, 0.01f * i)
        }
    }

    @Test
    fun emptyHistoryYieldsEmptyStats() {
        val s = PitchHistory().statsIn(0, Long.MAX_VALUE)
        assertNull(s.avgHz)
        assertNull(s.medianHz)
        assertNull(s.p5Hz)
        assertNull(s.p95Hz)
        assertNull(s.rangeHz)
        assertEquals(0f, s.voicedRatio, 0f)
        assertEquals(0f, s.avgRms, 0f)
    }

    /**
     * 参考实现：从导出的记录里算分位数。
     *
     * 只做**一致性**对照（和规范值的对照在 [PitchStatsTest] 里）。
     */
    private fun referencePercentiles(
        history: PitchHistory,
        tMinNs: Long,
        tMaxNs: Long,
    ): Triple<Float, Float, Float> {
        val voiced = history.dump()
            .filter { it.first in tMinNs..tMaxNs }
            .map { it.second }
            .filter { it > 0f }
            .sorted()
        if (voiced.isEmpty()) return Triple(0f, 0f, 0f)
        fun q(p: Double): Float {
            val h = (voiced.size - 1) * p
            val lo = kotlin.math.floor(h).toInt()
            val hi = kotlin.math.ceil(h).toInt()
            return voiced[lo] + (voiced[hi] - voiced[lo]) * (h - lo).toFloat()
        }
        return Triple(q(0.05), q(0.5), q(0.95))
    }

    /**
     * 参考实现：直接读环形缓冲里的记录来算，验证 [PitchHistory.statsIn]。
     *
     * 注意这里比的是**跟踪后**的值（`hz[idx]` 就是曲线上画的那个），
     * 而不是喂进去的原始值——跟踪器有起音确认，首帧会输出上一候选值，
     * 所以两者不完全相等是正常的。
     */
    private fun referenceStats(
        history: PitchHistory,
        tMinNs: Long,
        tMaxNs: Long,
    ): Triple<Float?, Float, Float> {
        val all = history.dump()
        val inWindow = all.filter { it.first in tMinNs..tMaxNs }
        val voiced = inWindow.filter { it.second > 0f }
        return Triple(
            if (voiced.isEmpty()) null else voiced.map { it.second }.average().toFloat(),
            if (inWindow.isEmpty()) 0f else voiced.size.toFloat() / inWindow.size,
            if (inWindow.isEmpty()) 0f else inWindow.size.toFloat() / inWindow.size,
        )
    }

    @Test
    fun averageHzCoversOnlyVoicedFrames() {
        val h = PitchHistory()
        // 前 50 帧无声，后 50 帧有声
        for (i in 0 until 50) h.add(i * 16_000_000L, 0f, 0.1f, 0.01f * i)
        for (i in 50 until 100) h.add(i * 16_000_000L, 100f + i, 0.9f, 0.01f * i)

        val s = h.statsIn(0, Long.MAX_VALUE)
        val (refHz, refRatio, _) = referenceStats(h, 0, Long.MAX_VALUE)
        assertEquals(refHz!!, s.avgHz!!, 0.001f, "平均音高应等于有声帧的平均")
        assertEquals(refRatio, s.voicedRatio, 0.001f, "有声比例应等于有声帧占比")
        // 静音帧不能被算进音高：原始有声值 150..199 的平均是 174.5，
        // 若把静音帧的 0 也算进去会明显偏低
        assertTrue(s.avgHz!! > 170f, "平均音高应接近有声帧的平均")
    }

    @Test
    fun averageHzIsNullWhenNothingIsVoiced() {
        val h = PitchHistory()
        fill(h, 30, voiced = false)
        val s = h.statsIn(0, Long.MAX_VALUE)
        assertNull(s.avgHz, "没有有声帧时平均音高应为 null")
        assertEquals(0f, s.voicedRatio, 0.001f)
        // 响度仍然要有值——静音也是响度信息的一部分
        assertTrue(s.avgRms > 0f, "响度应统计全部帧")
    }

    @Test
    fun windowRestrictsTheAverage() {
        val h = PitchHistory()
        fill(h, 100)
        // 只取第 20–29 条
        val lo = 20L * 16_000_000L
        val hi = 29L * 16_000_000L
        val s = h.statsIn(lo, hi)
        val (refHz, refRatio, _) = referenceStats(h, lo, hi)
        assertEquals(refHz!!, s.avgHz!!, 0.001f)
        assertEquals(refRatio, s.voicedRatio, 0.001f)
        // 窗口外的帧不能混进来：全量平均约 149.5（音高 100..199），
        // 窗口内只有 120..129，平均约 124.5，必须明显更低
        val full = h.statsIn(0, Long.MAX_VALUE)
        assertTrue(s.avgHz!! < full.avgHz!! - 10f, "只统计窗口内的帧")
    }

    @Test
    fun loudnessAveragesAllFramesAndTracksPeak() {
        val h = PitchHistory()
        fill(h, 10)
        val s = h.statsIn(0, Long.MAX_VALUE)
        // rms 依次为 0.00, 0.01, ... 0.09，平均 0.045
        assertEquals(0.045f, s.avgRms, 0.0001f)
        assertEquals(0.09f, s.peakRms, 0.0001f)
    }

    @Test
    fun statsAfterRingBufferWrapAround() {
        val capacity = 64
        val h = PitchHistory(capacity = capacity)
        fill(h, capacity * 3)
        val s = h.statsIn(0, Long.MAX_VALUE)
        val (refHz, refRatio, _) = referenceStats(h, 0, Long.MAX_VALUE)
        assertEquals(refHz!!, s.avgHz!!, 0.001f, "绕回后平均音高应等于保留段的平均")
        assertEquals(refRatio, s.voicedRatio, 0.001f)
    }

    @Test
    fun wrappedWindowMatchesUnwrappedWindow() {
        val capacity = 64
        val h = PitchHistory(capacity = capacity)
        fill(h, capacity * 2)
        val lo = (capacity + 10L) * 16_000_000L
        val hi = (capacity + 30L) * 16_000_000L
        val s = h.statsIn(lo, hi)
        val (refHz, refRatio, _) = referenceStats(h, lo, hi)
        assertEquals(refHz!!, s.avgHz!!, 0.001f)
        assertEquals(refRatio, s.voicedRatio, 0.001f)
    }

    @Test
    fun emptyWindowYieldsEmptyStats() {
        val h = PitchHistory()
        fill(h, 50)
        // 窗口在所有数据之前
        val s = h.statsIn(-1_000_000_000L, -1L)
        assertNull(s.avgHz)
        assertEquals(0f, s.voicedRatio, 0f)
    }

    /**
     * 中位数与分位数必须和平均数取自**同一批**有声帧。
     *
     * 参考实现用的是导出记录里 `hz > 0` 的那些帧 ——
     * 和 `statsIn` 的有声判定一致（`fill` 里 clarity 高的才算有声）。
     */
    @Test
    fun percentilesAndMedianComeFromTheSameVoicedFrames() {
        val h = PitchHistory()
        fill(h, 100)
        val s = h.statsIn(0, Long.MAX_VALUE)
        val (p5, med, p95) = referencePercentiles(h, 0, Long.MAX_VALUE)
        assertEquals(med, s.medianHz!!, 0.001f, "中位数应等于有声帧的中位数")
        assertEquals(p5, s.p5Hz!!, 0.001f, "P5 应等于有声帧的 5 百分位")
        assertEquals(p95, s.p95Hz!!, 0.001f, "P95 应等于有声帧的 95 百分位")
        assertEquals(p95 - p5, s.rangeHz!!, 0.001f, "音域 = P95 − P5")
    }

    @Test
    fun constantPitchGivesZeroRange() {
        val h = PitchHistory()
        for (i in 0 until 30) h.add(i * 16_000_000L, 220f, 0.9f, 0.1f)
        val s = h.statsIn(0, Long.MAX_VALUE)
        assertEquals(220f, s.medianHz!!, 0.001f)
        assertEquals(220f, s.p5Hz!!, 0.001f)
        assertEquals(220f, s.p95Hz!!, 0.001f)
        assertEquals(0f, s.rangeHz!!, 0.001f, "音高不变时音域应为 0")
    }

    /**
     * 环境响度 = **YIN 没找到周期**的那些帧的 RMS 中位数。
     *
     * 用中位数而不是平均：一声咳嗽就能把平均值拉高好几 dB。
     */
    @Test
    fun ambientLevelComesFromUnvoicedFrames() {
        val h = PitchHistory()
        // 前 10 帧是环境噪声（没检出音高，响度 0.01）
        for (i in 0 until 10) h.add(i * 16_000_000L, 0f, 0.1f, 0.01f)
        // 后 10 帧是说话（响度 1.0）
        for (i in 10 until 20) h.add(i * 16_000_000L, 220f, 0.9f, 1.0f)
        val s = h.statsIn(0, Long.MAX_VALUE)
        assertEquals(0.01f, s.ambientRms, 0.0001f, "环境响度应只算无声帧")
        // 人声帧不能混进环境响度
        assertTrue(s.ambientRms < 0.1f, "人声帧不该算进环境响度")
    }

    /**
     * 响度范围只算**有声帧**。
     *
     * 把静音也算进去的话，范围会变成"从底噪到最响"（这里约 40 dB），
     * 而那不是"说话时的动态"。
     */
    @Test
    fun loudnessRangeComesFromVoicedFrames() {
        val h = PitchHistory()
        // 20 帧有声，响度在 0.01 / 0.1 之间交替（≈20 dB 的动态）
        for (i in 0 until 20) {
            h.add(i * 16_000_000L, 220f, 0.9f, if (i % 2 == 0) 0.01f else 0.1f)
        }
        // 10 帧静音，响度只有 0.001（≈-60 dB）
        for (i in 20 until 30) {
            h.add(i * 16_000_000L, 0f, 0.1f, 0.001f)
        }
        val s = h.statsIn(0, Long.MAX_VALUE)
        val range = s.loudnessRangeDb!!
        assertTrue(range > 19f && range < 21f, "应约等于 20 dB，实际 $range")
    }

    @Test
    fun loudnessRangeIsNullWithoutVoicedFrames() {
        val h = PitchHistory()
        fill(h, 30, voiced = false)
        assertNull(h.statsIn(0, Long.MAX_VALUE).loudnessRangeDb)
    }
}
