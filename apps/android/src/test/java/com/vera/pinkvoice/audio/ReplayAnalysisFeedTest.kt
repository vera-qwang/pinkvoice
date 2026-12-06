package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回放音频 → 分析支路的交接带。
 *
 * 播放线程写、采集线程读。它要保证：
 * - 读到的字节顺序和写进去的一致（否则分析的是乱码）
 * - 满了要丢最老的（不能无限增长）
 */
class ReplayAnalysisFeedTest {

    private fun bytesOf(n: Int, start: Int = 0): ByteArray =
        ByteArray(n) { ((start + it) % 256).toByte() }

    @Test
    fun writeThenReadReturnsTheSameBytes() {
        val feed = ReplayAnalysisFeed(4096)
        val src = bytesOf(100)
        feed.write(src, 100)

        val dst = ByteArray(100)
        assertEquals(100, feed.read(dst, 100))
        assertTrue("内容应该一模一样", src.contentEquals(dst))
    }

    @Test
    fun readIsFifo() {
        val feed = ReplayAnalysisFeed(4096)
        feed.write(bytesOf(10, 0), 10)
        feed.write(bytesOf(10, 10), 10)

        val dst = ByteArray(20)
        assertEquals(20, feed.read(dst, 20))
        // 应该是 0..19，一字节不差
        for (i in 0 until 20) {
            assertEquals("第 $i 字节", (i % 256).toByte(), dst[i])
        }
    }

    @Test
    fun readReturnsZeroWhenEmpty() {
        val feed = ReplayAnalysisFeed(4096)
        assertEquals(0, feed.read(ByteArray(10), 10))
    }

    @Test
    fun readOnlyTakesWhatIsAskedFor() {
        val feed = ReplayAnalysisFeed(4096)
        feed.write(bytesOf(100), 100)

        val dst = ByteArray(30)
        assertEquals(30, feed.read(dst, 30))
        // 剩下的还在
        assertEquals(70, feed.read(ByteArray(70), 70))
        assertEquals(0, feed.read(ByteArray(10), 10))
    }

    @Test
    fun overflowDropsTheOldestData() {
        val feed = ReplayAnalysisFeed(2048)
        // 先写满
        feed.write(bytesOf(2048, 0), 2048)
        // 再写一段 → 溢出，最老的要被丢掉
        feed.write(bytesOf(1000, 100), 1000)

        val dst = ByteArray(2048)
        val n = feed.read(dst, 2048)
        assertTrue("应该还能读出数据，实际 $n", n > 0)
        assertTrue("应该记录了丢弃的字节", feed.totalDropped > 0)
    }

    @Test
    fun oversizedWriteKeepsTheNewestData() {
        val feed = ReplayAnalysisFeed(2048)
        // 一次写 3000 字节（缓冲只有 2048）→ 只留最新的 2048 个
        feed.write(bytesOf(3000, 0), 3000)

        val dst = ByteArray(2048)
        assertEquals(2048, feed.read(dst, 2048))
        // 最新的 2048 字节 = 序号 952..2999
        for (i in 0 until 2048) {
            assertEquals("第 $i 字节", ((952 + i) % 256).toByte(), dst[i])
        }
        assertTrue("超出缓冲的部分算丢弃", feed.totalDropped >= 952)
    }

    @Test
    fun writeHandlesWrappingAroundTheBuffer() {
        val feed = ReplayAnalysisFeed(4096)
        // 写 3000 字节（不满），读掉 2000，再写 3000 → 绕回
        feed.write(bytesOf(3000, 0), 3000)
        feed.read(ByteArray(2000), 2000)
        feed.write(bytesOf(3000, 500), 3000)

        val dst = ByteArray(4000)
        val n = feed.read(dst, 4000)
        assertEquals("剩下 1000 + 新的 3000 = 4000", 4000, n)
        // 后写入的 3000 字节应该完整保留
        for (i in 0 until 3000) {
            assertEquals("第 $i 字节", ((500 + i) % 256).toByte(), dst[1000 + i])
        }
    }

    @Test
    fun clearEmptiesTheBuffer() {
        val feed = ReplayAnalysisFeed(4096)
        feed.write(bytesOf(100), 100)
        feed.clear()
        assertEquals(0, feed.read(ByteArray(10), 10))
        assertEquals(0, feed.pending)
    }
}
