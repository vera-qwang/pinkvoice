package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分析时序的共用常量。
 *
 * 分析层和界面层必须用**同一份**数字 ——
 * 两边各写一份，迟早对不上，而对不上的后果是
 * 时间轴标注错了（画面看着还挺正常，很难发现）。
 */
class AnalysisTimingTest {

    @Test
    fun columnsPerSecondMatchesTheActualFrameRate() {
        // 分析速率 11 kHz，跳距 177 个样本
        // → 11000 / 177 = 62.147 列/秒
        assertEquals(62.147, AnalysisTiming.COLUMNS_PER_SECOND, 0.001)
        assertEquals(177, AnalysisTiming.HOP_SAMPLES)
        assertEquals(11000, AnalysisTiming.LPC_RATE)
    }

    @Test
    fun columnsForSecondsIsRoundedUp() {
        // 向上取整 —— 宁可多留一点，别把最老的一列切掉
        assertEquals(622, AnalysisTiming.columnsFor(10))
        assertEquals(1243, AnalysisTiming.columnsFor(20))
        assertEquals(1865, AnalysisTiming.columnsFor(30))
    }

    @Test
    fun capacityFitsTheLongestWindow() {
        val cap = AnalysisTiming.capacityFor(AnalysisTiming.MAX_DISPLAY_SECONDS)
        assertTrue(
            "容量 $cap 必须装得下 30 秒的 ${AnalysisTiming.columnsFor(30)} 列",
            cap >= AnalysisTiming.columnsFor(30),
        )
    }

    @Test
    fun windowOptionsMatchTheReplayOptions() {
        // 图形显示区间和回放长度必须是同一组数字
        assertEquals(3, AnalysisTiming.WINDOW_OPTIONS.size)
        assertEquals(10, AnalysisTiming.WINDOW_OPTIONS[0])
        assertEquals(20, AnalysisTiming.WINDOW_OPTIONS[1])
        assertEquals(30, AnalysisTiming.WINDOW_OPTIONS[2])
        assertTrue(
            "默认窗口应该在档位里",
            AnalysisTiming.DEFAULT_DISPLAY_SECONDS in AnalysisTiming.WINDOW_OPTIONS.toList(),
        )
    }
}
