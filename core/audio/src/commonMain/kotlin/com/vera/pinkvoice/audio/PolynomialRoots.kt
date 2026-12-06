package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 复数。够用就好，不追求性能。 */
data class Complex(val re: Double, val im: Double) {

    operator fun plus(o: Complex) = Complex(re + o.re, im + o.im)

    operator fun minus(o: Complex) = Complex(re - o.re, im - o.im)

    operator fun times(o: Complex) =
        Complex(re * o.re - im * o.im, re * o.im + im * o.re)

    operator fun div(o: Complex): Complex {
        val d = o.re * o.re + o.im * o.im
        if (d == 0.0) return Complex(Double.MAX_VALUE, 0.0)
        return Complex(
            (re * o.re + im * o.im) / d,
            (im * o.re - re * o.im) / d,
        )
    }

    fun abs(): Double = sqrt(re * re + im * im)

    fun arg(): Double = kotlin.math.atan2(im, re)

    companion object {
        fun of(re: Double, im: Double) = Complex(re, im)

        /** 极坐标。 */
        fun polar(r: Double, theta: Double) = Complex(r * cos(theta), r * sin(theta))

        val ZERO = Complex(0.0, 0.0)
    }
}

/**
 * 求多项式的根（Durand-Kerner / Weierstrass 法）。
 *
 * ## 为什么用它
 *
 * LPC 求根是提取共振峰的**标准做法**（Praat 就是这么做的）。
 * 相比从包络上"挑峰"，求根有两个决定性优势：
 *
 * 1. **不受浅峰影响**。周期声源的梳状结构会让包络上出现很多
 *    几乎一样高的起伏（实测 /a/ 的 F2 就是个只有零点几 dB 的小凸起，
 *    按"最高峰"选就会跳过它选到 F3）。
 *    而每个**根**就是一个独立的共振候选，不需要比较高度。
 *
 * 2. **顺序天然明确**。根按频率排好序，F1/F2/F3 的归属是确定的，
 *    不会因为两个峰挨得近就搞混。
 *
 * ## 算法
 *
 * Durand-Kerner 是牛顿法在复平面上的推广：同时迭代所有根，
 * 每个根朝"多项式在这个点为零"的方向修正。
 *
 * ```
 * z_k ← z_k − p(z_k) / Π_{j≠k}(z_k − z_j)
 * ```
 *
 * 初始值取单位圆上均匀分布的点。这个方法对良态多项式很稳。
 *
 * ## 为什么是原始数组
 *
 * 以前每轮迭代都要新建一批 [Complex]：`eval` 每个系数 3 个、
 * `den` 每根 1 个、`delta`/`nk` 每根各 1 个，外加一个 `ArrayList`
 * —— **一轮迭代约 350 个临时对象**，最多 500 轮。
 *
 * 60 帧/秒 × 20 轮 × 350 ≈ **每秒 40 万个短命对象**，
 * 采集线程因此持续触发 GC（TODO 里「CPU 从 65% 往下压」的直接原因之一）。
 *
 * 现在迭代在 `DoubleArray` 上原地跑（实部/虚部分开存），
 * **一次 `rootsInto()` 调用零分配**（工作区是每线程一份、复用的）。
 * 数值结果与老实现**逐位一致** —— 见 `PolynomialRootsTest`。
 */
class PolynomialRoots {

    /**
     * 求根用的工作区。
     *
     * ## 为什么是**实例**字段而不是 `ThreadLocal`
     *
     * 以前这里是 `object : ThreadLocal<Scratch>()`，每个线程一份。
     * 但 `java.lang.ThreadLocal` 是 **JVM 专有**的，commonMain 里没有 ——
     * 而 Kotlin/Native 那一支的 `kotlin.native.concurrent.ThreadLocal`
     * 属于 freezing 时代的东西（freezing API 自 Kotlin 2.1 起是 **error**），
     * 不能拿来顶替。
     *
     * 改成实例字段之后，**谁调用谁持有**：
     * - 生产路径：[LpcAnalyzer] 持有一个实例，而分析器是**单线程**的
     *   （采集线程一路用到底），所以工作区天然不会被别人踩；
     * - 并发路径：每个调用方各建一个实例，互不干扰 ——
     *   这正是 `ThreadLocal` 当初想解决的事，只是现在用「实例」而不是
     *   「线程」来划界，语义更直白，也不依赖任何平台原语。
     *
     * 零分配的性质不变：工作区复用，只有第一次（或阶数变大时）才真的分配。
     */
    private class Scratch {
        var coeff = DoubleArray(0)
        var zRe = DoubleArray(0)
        var zIm = DoubleArray(0)
        var nextRe = DoubleArray(0)
        var nextIm = DoubleArray(0)

        /**
         * 保证工作区够大。
         *
         * **必须把新数组写回字段** —— 否则每次调用都会重新分配，
         * 「零分配」就成了空话（这坑踩过一次：5 个数组 = 488 字节/次）。
         *
         * 只有第一次（或者阶数变大时）才会真的分配。
         */
        fun prepare(roots: Int, coeffs: Int) {
            if (coeff.size < coeffs) coeff = DoubleArray(coeffs)
            if (zRe.size < roots) {
                zRe = DoubleArray(roots)
                zIm = DoubleArray(roots)
            }
            if (nextRe.size < roots) {
                nextRe = DoubleArray(roots)
                nextIm = DoubleArray(roots)
            }
        }
    }

    /** 工作区（复用，零分配）。见 [Scratch] 的说明。 */
    private val scratch = Scratch()

    /**
     * 取工作区。
     *
     * 现在是**实例**字段，直接给就行 —— 不再需要「按线程取」那套。
     */
    private fun work(): Scratch = scratch

    /**
     * 去掉末尾的 0 系数之后的有效长度。
     *
     * 降阶（去掉高次的零系数）不改变根集，但能少迭代几个根。
     */
    private fun trimmedSize(coeffs: DoubleArray): Int {
        var m = coeffs.size
        while (m > 1 && coeffs[m - 1] == 0.0) m--
        return m
    }

    /**
     * 求根。
     *
     * @param coeffs 系数，**升幂**排列：coeffs[0] + coeffs[1]·y + coeffs[2]·y² + …
     * @return 所有根（复数）
     */
    fun roots(coeffs: DoubleArray, maxIterations: Int = 500): List<Complex> {
        val m = trimmedSize(coeffs)
        val n = m - 1
        if (n <= 0) return emptyList()

        val s = work()
        s.prepare(n, m)
        computeRoots(coeffs, m, n, s.zRe, s.zIm, maxIterations, s)

        val out = ArrayList<Complex>(n)
        for (k in 0 until n) out.add(Complex(s.zRe[k], s.zIm[k]))
        return out
    }

    /**
     * 求根，**结果写进调用方的数组**（不分配任何对象）。
     *
     * 这是给热路径用的：调用方（例如 LPC 分析器）自己准备好缓冲区，
     * 一次调用下来一个对象都不新建。
     *
     * @param outRe 实部输出（长度 ≥ 根的个数）
     * @param outIm 虚部输出（长度 ≥ 根的个数）
     * @return 根的个数
     */
    fun rootsInto(
        coeffs: DoubleArray,
        outRe: DoubleArray,
        outIm: DoubleArray,
        maxIterations: Int = 500,
    ): Int {
        val m = trimmedSize(coeffs)
        val n = m - 1
        if (n <= 0) return 0

        val s = work()
        s.prepare(n, m)
        computeRoots(coeffs, m, n, s.zRe, s.zIm, maxIterations, s)

        val count = minOf(n, minOf(outRe.size, outIm.size))
        copyArray(s.zRe, 0, outRe, 0, count)
        copyArray(s.zIm, 0, outIm, 0, count)
        return count
    }

    /**
     * Durand-Kerner 迭代本体。
     *
     * ## 数值必须和老的 [Complex] 版本逐位一致
     *
     * 所以这里的四则运算顺序、乃至「加上 0.0」这种看着多余的写法，
     * 都和 [Complex] 的实现一一对应 —— 改一处就可能让 F1/F2 漂零点几赫兹，
     * 而这个 App 的 F1/F2 是**逐帧对过 Praat** 的，漂了就要重标定。
     */
    private fun computeRoots(
        coeffs: DoubleArray,
        m: Int,
        n: Int,
        zRe: DoubleArray,
        zIm: DoubleArray,
        maxIterations: Int,
        s: Scratch,
    ) {
        // ---- 归一化（常数项为 1 的多项式，值的大小差异不影响根，但有助于数值稳定）----
        val c = s.coeff
        val lead = coeffs[m - 1]
        if (lead != 0.0) {
            for (i in 0 until m) c[i] = coeffs[i] / lead
        } else {
            for (i in 0 until m) c[i] = coeffs[i]
        }

        // ---- 初始值：均匀分布在一个圆上 ----
        //
        // 半径按多项式的性质选：LPC 的**反转**多项式的根是极点，
        // 都在单位圆内，所以初值取 0.8 半径更合适（在根附近收敛更快）。
        val nextRe = s.nextRe
        val nextIm = s.nextIm
        for (k in 0 until n) {
            val theta = 2.0 * PI * k / n + 0.4
            zRe[k] = 0.8 * cos(theta)
            zIm[k] = 0.8 * sin(theta)
        }

        for (iter in 0 until maxIterations) {
            var maxDelta = 0.0
            for (k in 0 until n) {
                val zkr = zRe[k]
                val zki = zIm[k]

                // ---- num = eval(zk) ----
                //
                // Horner：acc = acc · y + c[i]。
                // 「+ 0.0」不能省 —— 老实现在虚部上做的是 `acc.im + 0.0`，
                // 而 −0.0 + 0.0 = +0.0，去掉这一步结果可能差一个符号零。
                var ar = 0.0
                var ai = 0.0
                for (i in m - 1 downTo 0) {
                    val nr = ar * zkr - ai * zki
                    val ni = ar * zki + ai * zkr
                    ar = nr + c[i]
                    ai = ni + 0.0
                }
                val numRe = ar
                val numIm = ai

                // ---- den = Π_{j≠k} (z_k − z_j) ----
                var dr = 1.0
                var di = 0.0
                for (j in 0 until n) {
                    if (j == k) continue
                    val sr = zkr - zRe[j]
                    val si = zki - zIm[j]
                    val tr = dr * sr - di * si
                    val ti = dr * si + di * sr
                    dr = tr
                    di = ti
                }
                if (sqrt(dr * dr + di * di) < 1e-300) {
                    // 分母近零 → 这一轮不动它（保护，和老实现一致）。
                    nextRe[k] = zkr
                    nextIm[k] = zki
                    continue
                }

                // ---- delta = num / den ----
                val dd = dr * dr + di * di
                val deltaRe: Double
                val deltaIm: Double
                if (dd == 0.0) {
                    deltaRe = Double.MAX_VALUE
                    deltaIm = 0.0
                } else {
                    deltaRe = (numRe * dr + numIm * di) / dd
                    deltaIm = (numIm * dr - numRe * di) / dd
                }

                // ---- n_k = z_k − delta ----
                nextRe[k] = zkr - deltaRe
                nextIm[k] = zki - deltaIm

                val dabs = sqrt(deltaRe * deltaRe + deltaIm * deltaIm)
                if (dabs > maxDelta) maxDelta = dabs
            }
            // 整轮算完再整体更新 —— Durand-Kerner 是**同时**迭代所有根。
            copyArray(nextRe, 0, zRe, 0, n)
            copyArray(nextIm, 0, zIm, 0, n)
            if (maxDelta < 1e-12) break
        }
    }
}
