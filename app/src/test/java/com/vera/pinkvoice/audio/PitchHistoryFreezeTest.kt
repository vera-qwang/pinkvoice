package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「AI 说话时 F0 曲线冻结」的契约。
 *
 * ## 冻结是怎么做到的
 *
 * 曲线画的是 `history` 里**最近一个时间窗**的数据，而窗口的右端是
 * `history.latestTimeNs`（不是墙上时钟）。
 *
 * 所以 AI 说话期间只要**不往 history 里写**，`latestTimeNs` 就不动，
 * 窗口不动，画面就冻在原地 —— 而不是「继续滚动、留下一段空白」。
 *
 * 这条测试锁住那个前提：`latestTimeNs` 只由 `add()` 推进。
 * 哪天有人改成用墙上时钟画横轴，冻结就失效了（画面会一直往左滚）。
 */
class PitchHistoryFreezeTest {

    private fun history() = PitchHistory()

    @Test
    fun latestTimeOnlyMovesWhenDataIsAdded() {
        val h = history()
        h.add(1_000_000_000L, 200f, 0.9f, 0.1f)
        val afterFirst = h.latestTimeNs
        h.add(2_000_000_000L, 210f, 0.9f, 0.1f)
        val afterSecond = h.latestTimeNs

        assertTrue(afterSecond > afterFirst)
    }

    @Test
    fun windowDoesNotMoveWhileNothingIsWritten() {
        // 模拟 AI 说话期间：分析暂停 → 什么都不写。
        val h = history()
        h.add(1_000_000_000L, 200f, 0.9f, 0.1f)
        val frozenAt = h.latestTimeNs

        // 这段时间里引擎一直在跑，但每一块都因为「暂停分析」被丢掉。
        repeat(100) {
            // 故意不调用 add()
        }

        assertEquals(frozenAt, h.latestTimeNs)
    }

    @Test
    fun gapLeftBySuspendedAnalysisIsEmpty() {
        // AI 说话前后的两段数据之间有一段空档（AI 说话时被暂停了）。
        val h = history()
        // 窗口要**跨过**两段数据才看得到中间的断口。
        val windowMs = 2_500L
        val outTime = LongArray(256)
        val outHz = FloatArray(256)
        val outClarity = FloatArray(256)
        val outRms = FloatArray(256)

        // 第一段：0–1.0 秒
        var t = 0L
        while (t <= 1_000_000_000L) {
            h.add(t, 200f, 0.9f, 0.1f)
            t += 20_000_000L
        }
        // AI 说话：1.0–2.0 秒不写
        // 第二段：2.0–3.0 秒
        t = 2_000_000_000L
        while (t <= 3_000_000_000L) {
            h.add(t, 220f, 0.9f, 0.1f)
            t += 20_000_000L
        }

        val endNs = h.latestTimeNs
        val startNs = endNs - windowMs * 1_000_000L
        val n = h.copyRange(startNs, endNs, outTime, outHz, outClarity, outRms)

        // 窗口里有两段数据（0.5–1.0 秒那段和 2.0–3.0 秒那段），
        // 但**中间是空的** —— 画出来就是一道断口，而不是一条平滑的连线。
        assertTrue("窗口里应该有一些数据", n > 1)
        var sawGap = false
        for (i in 1 until n) {
            // copyRange 是**从新往旧**扫的，时间是递减的。
            val delta = kotlin.math.abs(outTime[i] - outTime[i - 1])
            if (delta > 400_000_000L) {
                sawGap = true
                break
            }
        }
        assertTrue("暂停期间应该留下一个空档", sawGap)
    }
}
