package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 频谱历史的「取最后 N 列」。
 *
 * 显示窗口改了以后，滚动缓冲要**从历史重建** ——
 * 不重建的话屏幕会黑一片，直到新数据一列一列填满（30 秒）。
 */
class SpectrogramHistoryWindowTest {

    private fun historyWith(columns: Int): SpectrogramHistory {
        val h = SpectrogramHistory(capacity = columns + 8, bins = 4)
        for (i in 0 until columns) {
            val gray = ByteArray(4) { (i % 256).toByte() }
            h.add(timeNs = i * 16_000_000L, grayColumn = gray, f1Hz = 100f + i, f2Hz = 200f + i)
        }
        return h
    }

    @Test
    fun copyLastReturnsTheNewestColumnsInTimeOrder() {
        val h = historyWith(10)
        val gray = ByteArray(10 * 4)
        val f1 = FloatArray(10)
        val f2 = FloatArray(10)
        val t = LongArray(10)

        val n = h.copyLast(4, gray, f1, f2, t)

        assertEquals("应该取到 4 列", 4, n)
        // 最新的是第 9 列（0-based）
        assertEquals(109f, f1[3], 0.01f)
        assertEquals(209f, f2[3], 0.01f)
        // 升序：最早的在前
        assertEquals(106f, f1[0], 0.01f)
        assertTrue("时间应升序", t[0] < t[3])
    }

    @Test
    fun copyLastHandlesAskingForMoreThanAvailable() {
        val h = historyWith(5)
        val gray = ByteArray(20 * 4)
        val f1 = FloatArray(20)
        val f2 = FloatArray(20)
        val t = LongArray(20)

        val n = h.copyLast(20, gray, f1, f2, t)

        assertEquals("只有 5 列可取", 5, n)
    }

    @Test
    fun copyLastDoesNotAdvanceTheCursor() {
        val h = historyWith(10)
        val gray = ByteArray(10 * 4)
        val f1 = FloatArray(10)
        val f2 = FloatArray(10)
        val t = LongArray(10)

        // 先用增量取数把游标推到底
        assertEquals("增量应该取到全部 10 列", 10, h.copyNew(0L, gray, f1, f2, t))
        val before = h.lastColumn

        h.copyLast(4, gray, f1, f2, t)
        assertEquals("copyLast 不该推进游标", before, h.lastColumn)

        // 增量取数还是从原来的位置继续 —— 没有新列可取
        val n = h.copyNew(before, gray, f1, f2, t)
        assertEquals("增量应该取不到新列", 0, n)
    }

    @Test
    fun ringBufferHoldsMoreThanThirtySeconds() {
        // 30 秒要 1865 列，旧的 512 列缓冲装不下
        val cap = AnalysisTiming.capacityFor(AnalysisTiming.MAX_DISPLAY_SECONDS)
        assertTrue("容量要够 30 秒", cap >= 1865)

        val h = SpectrogramHistory(capacity = cap, bins = 4)
        val columns = AnalysisTiming.columnsFor(30)
        for (i in 0 until columns) {
            h.add(i * 16_000_000L, ByteArray(4), 100f, 200f)
        }
        val gray = ByteArray(columns * 4)
        val f1 = FloatArray(columns)
        val f2 = FloatArray(columns)
        val t = LongArray(columns)
        val n = h.copyLast(columns, gray, f1, f2, t)
        assertEquals("应该取满 30 秒", columns, n)
    }
}
