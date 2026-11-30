package com.vera.pinkvoice.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 频谱图滚动缓冲。
 *
 * 这里有一个**曾经把 App 弄崩过**的边界情况，
 * 所以单独把滚动逻辑抽出来测。
 */
class SpectrogramScrollTest {

    private fun grayOf(columns: Int, bins: Int, value: Int = 200): ByteArray {
        val buf = ByteArray(columns * bins)
        for (i in buf.indices) buf[i] = value.toByte()
        return buf
    }

    @Test
    fun pushMovesColumnsLeftAndKeepsTheNewestOnTheRight() {
        val s = SpectrogramScroll(visibleColumns = 4, bins = 2)
        // 每列一个不同的 F1，方便看它挪到哪儿
        s.push(grayOf(1, 2), floatArrayOf(100f), floatArrayOf(200f), 1)
        s.push(grayOf(1, 2), floatArrayOf(110f), floatArrayOf(210f), 1)
        s.push(grayOf(1, 2), floatArrayOf(120f), floatArrayOf(220f), 1)
        s.push(grayOf(1, 2), floatArrayOf(130f), floatArrayOf(230f), 1)

        // 4 列的槽位推 4 次，最老的（100）还在最左边
        assertEquals(100f, s.f1Track[0], 0.01f)
        assertEquals(110f, s.f1Track[1], 0.01f)
        assertEquals(120f, s.f1Track[2], 0.01f)
        assertEquals(130f, s.f1Track[3], 0.01f)
        assertEquals(130f, s.currentF1, 0.01f)

        // 再推一次，最老的被挤出去
        s.push(grayOf(1, 2), floatArrayOf(140f), floatArrayOf(240f), 1)
        assertEquals(110f, s.f1Track[0], 0.01f)
        assertEquals(140f, s.f1Track[3], 0.01f)
    }

    /**
     * 回归测试：**一次推进的列数超过屏幕容量时不能崩**。
     *
     * UI 线程被卡住（切后台、切页面、GC）之后，
     * 环形缓冲里会攒下几百列 —— 一次拉出来超过屏幕能放的列数，
     * 写到负下标上就会崩（实测下标是 −32）。
     */
    @Test
    fun pushingMoreColumnsThanTheScreenHoldsDoesNotCrash() {
        val visible = 480
        val bins = 117
        val s = SpectrogramScroll(visibleColumns = visible, bins = bins)

        // 环形缓冲满了 = 512 列（比屏幕的 480 多 32）
        val n = 512
        val gray = grayOf(n, bins)
        val f1 = FloatArray(n) { it.toFloat() }
        val f2 = FloatArray(n) { it.toFloat() }

        val taken = s.push(gray, f1, f2, n)

        assertEquals("只应该取屏幕放得下的列数", visible, taken)
        // 最新的那一列必须在最右边
        assertEquals(n - 1f, s.currentF1, 0.01f)
        assertEquals((n - 1).toFloat(), s.f1Track[visible - 1], 0.01f)
        // 不能有负下标 —— 全部像素都得写得到
        for (i in s.pixels.indices) {
            assertTrue("像素 $i 没被写过", s.pixels[i] != 0)
        }
    }

    @Test
    fun pushingExactlyTheScreenCapacityWorks() {
        val visible = 8
        val bins = 3
        val s = SpectrogramScroll(visibleColumns = visible, bins = bins)
        val n = visible
        s.push(grayOf(n, bins), FloatArray(n) { it.toFloat() }, FloatArray(n) { 0f }, n)
        assertEquals(n - 1f, s.f1Track[visible - 1], 0.01f)
        assertEquals(n - 1f, s.currentF1, 0.01f)
    }

    @Test
    fun pushingMoreThanTwiceTheScreenStillWorks() {
        val visible = 8
        val bins = 3
        val s = SpectrogramScroll(visibleColumns = visible, bins = bins)
        val n = visible * 5
        s.push(grayOf(n, bins), FloatArray(n) { it.toFloat() }, FloatArray(n) { 0f }, n)
        assertEquals(n - 1f, s.currentF1, 0.01f)
        assertEquals((n - 1).toFloat(), s.f1Track[visible - 1], 0.01f)
    }

    @Test
    fun pushingNothingIsANoOp() {
        val s = SpectrogramScroll(visibleColumns = 4, bins = 2)
        assertEquals(0, s.push(ByteArray(0), FloatArray(0), FloatArray(0), 0))
    }

    @Test
    fun pixelLayoutIsRowMajorAndFlipped() {
        val visible = 2
        val bins = 3
        val s = SpectrogramScroll(visibleColumns = visible, bins = bins)
        // 一列，频点 0、1、2 的灰度分别是 10、20、30
        val gray = byteArrayOf(10, 20, 30)
        s.push(gray, floatArrayOf(0f), floatArrayOf(0f), 1)

        // 频点 0（最低频）应该在最后一行（第 bins-1 行）
        val lastRow = (bins - 1) * visible
        assertEquals(10, s.pixels[lastRow + 1] and 0xFF)
        // 频点 2（最高频）应该在第 0 行
        assertEquals(30, s.pixels[0 + 1] and 0xFF)
        // 中间
        assertEquals(20, s.pixels[1 * visible + 1] and 0xFF)
    }
}
