package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 中位数平滑的数值不变性 + 分配量。
 *
 * ## 数值不许变
 *
 * 中位数的**取法**必须和以前一模一样：偶数长度取**上**中位数
 * （`arr[arr.size / 2]`）。换一种取法会让读数偏半个档位，
 * 和 Praat 的对照就散了 —— 而这个 App 的 F1/F2 是逐帧对过 Praat 的。
 */
class FormantSmootherTest {

    /**
     * 老实现（照抄改之前的 `median`）。
     *
     * 只用于对拍 —— 生产代码不调用它。
     */
    private fun referenceMedian(values: FloatArray): Float {
        val arr = values.copyOf()
        arr.sort()
        return arr[arr.size / 2]
    }

    @Test
    fun theMedianMatchesTheReferenceImplementation() {
        val rng = java.util.Random(4242)
        for (window in listOf(5, 9, 17, 25)) {
            val smoother = FormantSmoother(window = window)
            val history = ArrayList<FloatArray>()
            repeat(60) {
                val f1 = rng.nextFloat() * 800f + 200f
                val f2 = rng.nextFloat() * 1500f + 800f
                val got = smoother.add(f1, f2)
                history.add(floatArrayOf(f1, f2))
                // 参考实现：同样的窗口、同样取中位数
                val win1 = history.takeLast(window).map { it[0] }.toFloatArray()
                val win2 = history.takeLast(window).map { it[1] }.toFloatArray()
                assertEquals(
                    "窗口 $window 的 F1 中位数",
                    referenceMedian(win1),
                    got.f1,
                )
                assertEquals(
                    "窗口 $window 的 F2 中位数",
                    referenceMedian(win2),
                    got.f2,
                )
            }
        }
    }

    @Test
    fun theUpperMedianIsUsedForEvenLengths() {
        // 4 个值 → 取 arr[2]（上中位数），不是 arr[1]
        val smoother = FormantSmoother(window = 4)
        smoother.add(100f, 200f)
        smoother.add(200f, 300f)
        smoother.add(300f, 400f)
        val got = smoother.add(400f, 500f)
        assertEquals("偶数长度取上中位数", 300f, got.f1, 0.001f)
        assertEquals("偶数长度取上中位数", 400f, got.f2, 0.001f)
    }

    @Test
    fun aShortGapKeepsTheLastValue() {
        val smoother = FormantSmoother(window = 5, gapFrames = 6)
        smoother.add(500f, 1500f)
        val got = smoother.add(0f, 0f)
        assertEquals("短暂中断保持原值", 500f, got.f1, 0.001f)
        assertEquals("短暂中断保持原值", 1500f, got.f2, 0.001f)
    }

    @Test
    fun aLongGapClearsEverything() {
        val smoother = FormantSmoother(window = 5, gapFrames = 2)
        smoother.add(500f, 1500f)
        var got = smoother.add(0f, 0f)
        got = smoother.add(0f, 0f)
        got = smoother.add(0f, 0f)
        assertEquals("断够久就清空", 0f, got.f1, 0.001f)
        assertEquals("断够久就清空", 0f, got.f2, 0.001f)
    }

    @Test
    fun smoothingDoesNotAllocate() {
        val counter = AllocCounter.create()
        assumeTrue("这台 JVM 不支持分配计数", counter != null)
        val measure = counter!!
        // measure 是计数器对象，不是 lambda

        val smoother = FormantSmoother()
        val sig = FloatArray(16) { 400f + it }

        // 预热
        repeat(50) { smoother.add(sig[it % 16], sig[it % 16] * 3f) }

        val before = measure.count()
        val rounds = 2000
        for (i in 0 until rounds) {
            smoother.add(sig[i % 16], sig[i % 16] * 3f)
        }
        val after = measure.count()
        val perCall = (after - before).toDouble() / rounds

        // 现在**只剩返回的那个 Formants 对象**（约 24 字节）。
        // 中位数计算本身一个对象都不新建。
        assertTrue("一次平滑的分配量应该只剩返回值，实际 $perCall", perCall < 32.0)

        // 老实现（每帧两个 toFloatArray + 两个装箱的 Float）要贵一个数量级。
        val old = ReferenceSmoother()
        repeat(50) { old.add(sig[it % 16], sig[it % 16] * 3f) }
        val oldBefore = measure.count()
        for (i in 0 until rounds) {
            old.add(sig[i % 16], sig[i % 16] * 3f)
        }
        val oldAfter = measure.count()
        val oldPerCall = (oldAfter - oldBefore).toDouble() / rounds
        assertTrue(
            "老实现的分配量应该大一个数量级（实际 $oldPerCall 字节/次）",
            oldPerCall > perCall * 5,
        )
    }

    /**
     * 老实现（照抄改之前的 `FormantSmoother`）。
     *
     * 只用于对拍和分配量对照 —— 生产代码不调用它。
     */
    private class ReferenceSmoother(
        private val window: Int = 25,
        private val gapFrames: Int = 6,
    ) {
        private var unvoicedRun = 0
        private val f1Buf = ArrayDeque<Float>(window)
        private val f2Buf = ArrayDeque<Float>(window)

        fun add(f1Hz: Float, f2Hz: Float): LpcAnalyzer.Formants {
            if (f1Hz <= 0f || f2Hz <= 0f) {
                unvoicedRun++
                if (unvoicedRun > gapFrames) {
                    reset()
                    return LpcAnalyzer.Formants(0f, 0f, 0f)
                }
                return if (f1Buf.isEmpty()) {
                    LpcAnalyzer.Formants(0f, 0f, 0f)
                } else {
                    LpcAnalyzer.Formants(median(f1Buf), median(f2Buf), 0f)
                }
            }
            unvoicedRun = 0
            f1Buf.addLast(f1Hz)
            f2Buf.addLast(f2Hz)
            while (f1Buf.size > window) {
                f1Buf.removeFirst()
                f2Buf.removeFirst()
            }
            return LpcAnalyzer.Formants(median(f1Buf), median(f2Buf), 0f)
        }

        fun reset() {
            f1Buf.clear()
            f2Buf.clear()
            unvoicedRun = 0
        }

        private fun median(buf: ArrayDeque<Float>): Float {
            val arr = buf.toFloatArray()
            arr.sort()
            return arr[arr.size / 2]
        }
    }
}
