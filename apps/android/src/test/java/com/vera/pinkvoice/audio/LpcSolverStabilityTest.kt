package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.math.sin

/**
 * LPC 求解的数值不变性 + 分配量。
 *
 * ## 为什么必须逐位一致
 *
 * LPC 系数直接决定极点频率（极点频率 = 辐角 × fs / 2π）。
 * 求解过程里任何一点数值漂移，都会变成 F1/F2 上几赫兹的偏差 ——
 * 而这个 App 的 F1/F2 是**逐帧对过 Praat** 的（真机按样本位置对齐复测：
 * F1 1.4 Hz、F2 2.3 Hz、F3 3.6 Hz）。
 *
 * 这次改动只是把「每帧新建数组」换成「预分配、帧间复用」，
 * **算术一个字都没动** —— 所以结果必须逐位相同。
 *
 * ## 参考实现怎么来的
 *
 * 直接用反射读出分析器自己的加窗工作区（`work`），
 * 再在测试里跑一遍**原来的**高斯消元 ——
 * 这样比的是「同一份输入 + 同一套算术」，谁也不占便宜。
 */
class LpcSolverStabilityTest {

    /** 一帧有语音特征的信号（两个共振峰 + 基频）。 */
    private fun frame(count: Int, seed: Int = 7): FloatArray {
        val rng = java.util.Random(seed.toLong())
        return FloatArray(count) { i ->
            val t = i / 11000.0
            val v = 0.45 * sin(2 * Math.PI * 140.0 * t) +
                0.30 * sin(2 * Math.PI * 700.0 * t) +
                0.18 * sin(2 * Math.PI * 2200.0 * t) +
                0.02 * (rng.nextFloat() - 0.5f)
            v.toFloat()
        }
    }

    /** 用反射拿到分析器的加窗工作区。 */
    private fun windowedSignal(lpc: LpcAnalyzer): FloatArray {
        val f = LpcAnalyzer::class.java.getDeclaredField("work")
        f.isAccessible = true
        return (f.get(lpc) as FloatArray).copyOf()
    }

    /**
     * 原来的 [LpcAnalyzer.solveYuleWalker]（照抄改之前的实现）。
     *
     * 只用于对拍 —— 生产代码不调用它。
     */
    private fun referenceSolve(
        work: FloatArray,
        count: Int,
        order: Int,
    ): DoubleArray? {
        var r0 = 0.0
        for (i in 0 until count) r0 += work[i].toDouble() * work[i]
        if (r0 <= 1e-12) return null

        val r = DoubleArray(order + 1)
        r[0] = r0
        for (k in 1..order) {
            if (k >= count) break
            var acc = 0.0
            for (i in 0 until count - k) {
                acc += work[i].toDouble() * work[i + k]
            }
            r[k] = acc
        }

        val m = order
        val mat = Array(m) { DoubleArray(m + 1) }
        for (i in 0 until m) {
            for (j in 0 until m) mat[i][j] = r[Math.abs(i - j)]
            mat[i][m] = -r[i + 1]
        }

        for (col in 0 until m) {
            var pivot = col
            var best = Math.abs(mat[col][col])
            for (row in col + 1 until m) {
                val v = Math.abs(mat[row][col])
                if (v > best) {
                    best = v
                    pivot = row
                }
            }
            if (best < 1e-300) return null
            if (pivot != col) {
                val tmp = mat[col]
                mat[col] = mat[pivot]
                mat[pivot] = tmp
            }
            val p = mat[col][col]
            for (row in col + 1 until m) {
                val factor = mat[row][col] / p
                if (factor == 0.0) continue
                for (c in col until m + 1) {
                    mat[row][c] -= factor * mat[col][c]
                }
            }
        }

        val sol = DoubleArray(m)
        for (row in m - 1 downTo 0) {
            var acc = mat[row][m]
            for (c in row + 1 until m) acc -= mat[row][c] * sol[c]
            sol[row] = acc / mat[row][row]
            if (!sol[row].isFinite()) return null
        }
        return sol
    }

    @Test
    fun theCoefficientsAreBitIdenticalToTheReferenceSolver() {
        val count = 550
        val lpc = LpcAnalyzer(sampleRate = 11000, order = 10)
        lpc.prepare(count)
        val sig = frame(count)
        assertTrue("这一帧应该算得出来", lpc.analyze(sig, count))

        val expected = referenceSolve(windowedSignal(lpc), count, 10)
        assertTrue("参考实现应该算得出来", expected != null)

        val got = lpc.coefficients()
        assertEquals("a[0] 恒为 1", 1f, got[0])
        for (i in 0 until 10) {
            assertEquals(
                "a[${i + 1}] 必须逐位一致",
                expected!![i].toFloat(),
                got[i + 1],
            )
        }
    }

    @Test
    fun consecutiveFramesDoNotContaminateEachOther() {
        // 缓冲复用最怕的就是「上一帧的残留漏到这一帧」。
        // 交替喂两段完全不同的信号，看每一帧的结果是否各自独立且正确。
        val count = 550
        val lpc = LpcAnalyzer(sampleRate = 11000, order = 10)
        lpc.prepare(count)
        val a = frame(count, seed = 1)
        val b = frame(count, seed = 99)

        for (round in 0 until 3) {
            for ((sig, label) in listOf(a to "A", b to "B")) {
                assertTrue("$label 应该算得出来", lpc.analyze(sig, count))
                val expected = referenceSolve(windowedSignal(lpc), count, 10)!!
                val got = lpc.coefficients()
                for (i in 0 until 10) {
                    assertEquals(
                        "第 $round 轮 $label 的 a[${i + 1}] 必须逐位一致",
                        expected[i].toFloat(),
                        got[i + 1],
                    )
                }
            }
        }
    }

    @Test
    fun analyzingAFrameDoesNotAllocate() {
        val counter = AllocCounter.create()
        assumeTrue("这台 JVM 不支持分配计数", counter != null)
        val measure = counter!!
        // measure 是计数器对象，不是 lambda

        val count = 550
        val lpc = LpcAnalyzer(sampleRate = 11000, order = 10)
        lpc.prepare(count)
        val sig = frame(count)

        // 预热（第一次会分配 work/fwd/bwd）
        repeat(20) { lpc.analyze(sig, count) }

        val before = measure.count()
        val rounds = 500
        for (i in 0 until rounds) lpc.analyze(sig, count)
        val after = measure.count()
        val perCall = (after - before).toDouble() / rounds
        assertTrue("一帧分析的分配量应该是 0 字节，实际 $perCall", perCall < 8.0)
    }
}

/**
 * 线程分配计数（用反射拿，避免依赖 Android SDK 里没有的 `java.lang.management`）。
 */
internal class AllocCounter private constructor(
    private val bean: Any,
    private val getBytes: java.lang.reflect.Method,
) {
    fun count(): Long = getBytes.invoke(bean, Thread.currentThread().id) as Long

    companion object {
        fun create(): AllocCounter? {
            val mf = runCatching {
                Class.forName("java.lang.management.ManagementFactory")
                    .getMethod("getThreadMXBean")
                    .invoke(null)
            }.getOrNull() ?: return null
            // 方法要从**接口**上拿 —— 实现类（sun.management.internal.*）
            // 不在 JDK 的导出包里，直接 invoke 会 IllegalAccessException。
            val iface = runCatching {
                Class.forName("com.sun.management.ThreadMXBean")
            }.getOrNull() ?: return null
            val getBytes = runCatching {
                iface.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
            }.getOrNull() ?: return null
            // 有些 JVM 默认关着这个计数，先打开。
            runCatching {
                iface.getMethod("isThreadAllocatedMemoryEnabled", java.lang.Boolean.TYPE)
                    .invoke(mf, true)
            }
            return AllocCounter(mf, getBytes)
        }
    }
}
