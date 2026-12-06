package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.math.sin

/**
 * 求根实现的对拍 + 分配量。
 *
 * ## 为什么必须逐位一致
 *
 * LPC 的根就是极点，极点频率 = 辐角 × fs / 2π。
 * 求根过程里任何一点数值漂移，都会变成 F1/F2 上几赫兹的偏差 ——
 * 而这个 App 的 F1/F2 是**逐帧对过 Praat** 的（见 `RealRecordingFormantTest`）。
 *
 * 所以这里拿**老实现**当参考，逐个根比 `re`/`im`（不是比容差）。
 *
 * ## 老实现留在这儿是为了什么
 *
 * 它是这次改动的**唯一真值来源**。改完之后它就不该再被任何生产代码调用，
 * 但删掉之前必须先把对拍钉死 —— 这条测试就是那道钉子。
 */
class PolynomialRootsTest {

    // ------------------------------------------------------------------ 对拍

    @Test
    fun matchesTheReferenceImplementationOnRandomPolynomials() {
        val rng = java.util.Random(20240607)
        for (degree in 1..12) {
            for (round in 0 until 20) {
                val coeffs = DoubleArray(degree + 1) { rng.nextDouble() * 2.0 - 1.0 }
                compareRoots(coeffs, "degree=$degree round=$round")
            }
        }
    }

    @Test
    fun matchesTheReferenceImplementationOnLpcReversalPolynomials() {
        // 真实的 LPC 反转多项式 —— 也就是 App 里真正会拿去求根的那一类。
        val coeffs = DoubleArray(11)
        for (i in 0..10) coeffs[i] = if (i == 10) 1.0 else (i * 0.37 % 1.0) * 0.4 - 0.2
        compareRoots(coeffs, "手写的反转多项式")

        // 从真实分析链路里取：LPC 系数 → 反转多项式。
        val lpc = LpcAnalyzer(sampleRate = 11000, order = 10)
        val frame = 550
        lpc.prepare(frame)
        val sig = FloatArray(frame) { i ->
            (0.5 * sin(2.0 * Math.PI * 220.0 * i / 11000) +
                0.3 * sin(2.0 * Math.PI * 1300.0 * i / 11000)).toFloat()
        }
        assertTrue("这一帧应该算得出来", lpc.analyze(sig, frame))
        val a = lpc.coefficients()
        val rev = DoubleArray(11) { a[10 - it].toDouble() }
        compareRoots(rev, "真实 LPC 反转多项式")
    }

    @Test
    fun matchesTheReferenceImplementationOnDegenerateInputs() {
        // 全零
        compareRoots(DoubleArray(5), "全零")
        // 常数
        compareRoots(doubleArrayOf(2.0), "常数")
        // 末尾带零（降阶）
        compareRoots(doubleArrayOf(1.0, 2.0, 3.0, 0.0, 0.0), "末尾带零")
        // y² − 1（根是 ±1）
        compareRoots(doubleArrayOf(-1.0, 0.0, 1.0), "y²−1")
        // 重根
        compareRoots(doubleArrayOf(1.0, -2.0, 1.0), "重根 (y−1)²")
    }

    /**
     * 新旧两版逐个根对比。
     *
     * 逐位一致（`assertEquals(..., 0.0)` 走的是 `Double.compare`，不是「差不多」），
     * 没有任何容差 —— 数值漂了就该红。
     */
    private fun compareRoots(coeffs: DoubleArray, label: String) {
        val expected = referenceRoots(coeffs)
        val actual = PolynomialRoots().roots(coeffs)
        assertEquals("$label：根的个数", expected.size, actual.size)
        for (k in expected.indices) {
            // delta = 0.0 → 逐位比较（Double.compare），不是「差不多」。
            assertEquals("$label：第 $k 个根的实部", expected[k].re, actual[k].re, 0.0)
            assertEquals("$label：第 $k 个根的虚部", expected[k].im, actual[k].im, 0.0)
        }
    }

    @Test
    fun rootsIntoAgreesWithRoots() {
        val rng = java.util.Random(99)
        for (degree in 1..12) {
            val coeffs = DoubleArray(degree + 1) { rng.nextDouble() * 2.0 - 1.0 }
            val list = PolynomialRoots().roots(coeffs)
            val re = DoubleArray(32)
            val im = DoubleArray(32)
            val n = PolynomialRoots().rootsInto(coeffs, re, im)
            assertEquals(degree, n)
            for (k in 0 until n) {
                assertEquals(list[k].re, re[k], 0.0)
                assertEquals(list[k].im, im[k], 0.0)
            }
        }
    }

    // ------------------------------------------------------------------ 分配量

    @Test
    fun theIterationDoesNotAllocate() {
        val counter = AllocCounter.create()
        assumeTrue("这台 JVM 不支持分配计数", counter != null)
        val measure = counter!!
        // measure 是计数器对象，不是 lambda
        val coeffs = DoubleArray(11) { it * 0.1 - 0.5 }
        val re = DoubleArray(16)
        val im = DoubleArray(16)

        // 复用同一个实例：工作区挂在实例上，跨调用复用（零分配的前提）。
        // 以前是 `ThreadLocal`，每个线程一份 —— 现在改成实例字段，
        // 「谁调用谁持有」，语义更直白，也不依赖 JVM 专有的 ThreadLocal。
        val solver = PolynomialRoots()

        // 预热：第一次调用要分配工作区。
        repeat(20) { solver.rootsInto(coeffs, re, im) }

        val before = measure.count()
        val rounds = 2000
        for (i in 0 until rounds) {
            solver.rootsInto(coeffs, re, im)
        }
        val after = measure.count()
        val perCall = (after - before).toDouble() / rounds
        assertTrue(
            "一次求根的分配量应该是 0 字节，实际 $perCall",
            perCall < 8.0,
        )
    }

    @Test
    fun theReferenceImplementationAllocatesThousandsOfObjectsPerCall() {
        val counter = AllocCounter.create()
        assumeTrue("这台 JVM 不支持分配计数", counter != null)
        val measure = counter!!
        // measure 是计数器对象，不是 lambda
        val coeffs = DoubleArray(11) { it * 0.1 - 0.5 }
        // 预热
        repeat(20) { referenceRoots(coeffs) }

        val before = measure.count()
        val rounds = 200
        for (i in 0 until rounds) {
            referenceRoots(coeffs)
        }
        val after = measure.count()
        val perCall = (after - before).toDouble() / rounds
        // 老实现一轮迭代约 350 个对象、十几轮迭代 → 每次调用几 KB。
        assertTrue(
            "老实现的分配量应该远大于新实现（实际 $perCall 字节/次）",
            perCall > 2000.0,
        )
    }

    // ------------------------------------------------------------------ 参考实现

    /**
     * 老实现（原样照抄改之前的 `PolynomialRoots.roots`）。
     *
     * 只用于对拍 —— 生产代码不调用它。
     */
    private fun referenceRoots(coeffs: DoubleArray, maxIterations: Int = 500): List<Complex> {
        var c = coeffs
        while (c.size > 1 && c[c.size - 1] == 0.0) c = c.copyOf(c.size - 1)
        val n = c.size - 1
        if (n <= 0) return emptyList()

        val lead = c[n]
        if (lead != 0.0) c = DoubleArray(c.size) { c[it] / lead }

        val z = ArrayList<Complex>(n)
        val radius = 0.8
        for (k in 0 until n) {
            val theta = 2.0 * Math.PI * k / n + 0.4
            z += Complex.polar(radius, theta)
        }

        fun eval(y: Complex): Complex {
            var acc = Complex.ZERO
            for (i in c.indices.reversed()) acc = acc * y + Complex(c[i], 0.0)
            return acc
        }

        for (iter in 0 until maxIterations) {
            var maxDelta = 0.0
            val next = ArrayList<Complex>(n)
            for (k in 0 until n) {
                val zk = z[k]
                var num = eval(zk)
                var den = Complex(1.0, 0.0)
                for (j in 0 until n) {
                    if (j == k) continue
                    den = den * (zk - z[j])
                }
                if (den.abs() < 1e-300) {
                    next += zk
                    continue
                }
                val delta = num / den
                val nk = zk - delta
                next += nk
                if (delta.abs() > maxDelta) maxDelta = delta.abs()
            }
            z.clear()
            z.addAll(next)
            if (maxDelta < 1e-12) break
        }
        return z
    }

}
