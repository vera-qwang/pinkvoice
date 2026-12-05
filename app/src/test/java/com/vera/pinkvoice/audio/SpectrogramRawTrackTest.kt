package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

/**
 * 频谱图上的 F1/F2 轨迹必须是**原始逐帧值**。
 *
 * ## 为什么要钉住
 *
 * 频谱图的核心卖点是「点落在谱的**峰**上，说明读数可信」。
 *
 * 以前写进频谱历史的是**平滑后**的值 ——
 * 跟踪器 + 25 帧中位数（≈ 400 ms 窗，延迟约 12 帧 ≈ 190 ms），
 * 而频谱列本身**没有任何滞后**。
 *
 * 结果：换音时轨迹点落在谱的**前面**约 190 ms，
 * 也就是落在**错误的那一列 / 那一个峰**上 ——
 * 用户看到的「点不在峰上」根本不是算法坏了，是画错了。
 */
class SpectrogramRawTrackTest {

    /**
     * 历史缓冲本身：原始值和平滑值必须**分开存**。
     */
    @Test
    fun theHistoryKeepsTheRawAndTheSmoothedValuesApart() {
        val h = SpectrogramHistory(capacity = 16, bins = 4)
        h.add(
            timeNs = 1_000L,
            grayColumn = ByteArray(4),
            f1RawHz = 700f,
            f2RawHz = 1200f,
            f3RawHz = 2400f,
            f1SmoothHz = 690f,
            f2SmoothHz = 1180f,
        )
        val gray = ByteArray(4)
        val f1 = FloatArray(1)
        val f2 = FloatArray(1)
        val f3 = FloatArray(1)
        val s1 = FloatArray(1)
        val s2 = FloatArray(1)
        val t = LongArray(1)

        val n = h.copyLast(1, gray, f1, f2, f3, s1, s2, t)
        assertEquals(1, n)
        assertEquals("轨迹值必须是原始的", 700f, f1[0])
        assertEquals("轨迹值必须是原始的", 1200f, f2[0])
        assertEquals("F3 也是原始的", 2400f, f3[0])
        assertEquals("平滑值单独存", 690f, s1[0])
        assertEquals("平滑值单独存", 1180f, s2[0])
    }

    /**
     * 端到端：分析器写进频谱历史的必须是**原始逐帧值**。
     */
    @Test
    fun theAnalyzerWritesTheRawValuesIntoTheSpectrogramHistory() {
        val analyzer = VoiceQualityAnalyzer(sampleRate = 16000)
        analyzer.voiced = true

        // 两段元音：前半 700 Hz 的 F1，后半 1200 Hz 的 F1 ——
        // 换音处平滑值会明显滞后，原始值不会。
        val rate = 16000
        val n = rate * 2
        val sig = FloatArray(n) { i ->
            val t = i.toDouble() / rate
            val f1 = if (t < 1.0) 700.0 else 1200.0
            val v = 0.5 * sin(2 * Math.PI * 140.0 * t) +
                0.4 * sin(2 * Math.PI * f1 * t) +
                0.2 * sin(2 * Math.PI * 2600.0 * t)
            v.toFloat()
        }

        var blockEnd = 0L
        val block = 1024
        var i = 0
        while (i < sig.size) {
            val len = minOf(block, sig.size - i)
            blockEnd += len * 1_000_000_000L / rate
            analyzer.process(sig.copyOfRange(i, i + len), len, blockEnd)
            i += len
        }

        // ---- 频谱历史里的轨迹值 ----
        val h = analyzer.spectrogramHistory
        val cols = h.totalColumns.toInt().coerceAtLeast(1)
        val gray = ByteArray(cols * h.bins)
        val f1 = FloatArray(cols)
        val f2 = FloatArray(cols)
        val f3 = FloatArray(cols)
        val s1 = FloatArray(cols)
        val s2 = FloatArray(cols)
        val times = LongArray(cols)
        val nCols = h.copyLast(cols, gray, f1, f2, f3, s1, s2, times)
        assertTrue("应该有列", nCols > 10)

        // ---- 分析器的原始逐帧读数 ----
        val cap = 4096
        val pos = LongArray(cap)
        val rawF1 = FloatArray(cap)
        val rawF2 = FloatArray(cap)
        val rawF3 = FloatArray(cap)
        val head = IntArray(cap * 4)
        val nRaw = analyzer.copyRawFrames(pos, rawF1, rawF2, rawF3, head)
        assertTrue("应该有原始帧", nRaw > 10)

        // ---- 两边必须逐个吻合（都是有效帧）----
        val histF1 = (0 until nCols).filter { f1[it] > 0f }.map { f1[it] }
        val rawValidF1 = (0 until nRaw).filter { rawF1[it] > 0f }.map { rawF1[it] }
        assertEquals(
            "有效帧的个数应该一致（历史 ${histF1.size}，原始 ${rawValidF1.size}）",
            rawValidF1.size,
            histF1.size,
        )
        for (k in histF1.indices) {
            assertEquals(
                "第 $k 个有效帧：频谱历史里必须是**原始**值",
                rawValidF1[k],
                histF1[k],
            )
        }

        // ---- 而且原始值和平滑值确实不是一回事 ----
        //
        // 不然这个测试就只是在证明「存了某个数」，证明不了是原始值。
        var differs = 0
        for (k in 0 until nCols) {
            if (f1[k] > 0f && s1[k] > 0f && f1[k] != s1[k]) differs++
        }
        assertTrue(
            "原始值和平滑值必须不同（换音处差得最多），实际有 $differs 处不同",
            differs > 0,
        )
    }
}
