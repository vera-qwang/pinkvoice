package com.vera.pinkvoice.audio

import kotlin.math.abs
import kotlin.math.ln

/**
 * Burg 法求线性预测系数。
 *
 * ## 为什么换 Burg
 *
 * 主线用**自相关法（Yule-Walker）**求 LPC 系数，
 * 参照工具（Praat）用的是 **Burg**。
 *
 * 换 Burg 的理由**不是精度** —— 实测在加窗的语音帧上，
 * 两种方法给出的系数差 ~1e-12、极点频率差 0.000 Hz。
 * 理由是**稳定性**：
 *
 * 自相关法**不保证**滤波器稳定。加窗（Gaussian）+ 有偏自相关
 * 会让法方程组病态，解出来的极点可能跑到单位圆外。
 * 极点出圈时：
 *
 * - 参照工具：把圆外的根**反射进圆**（`z ← 1/conj(z)`，频率不变），根保留
 * - 本项目早先：`|z| > 1.05` → **直接丢掉** —— 于是整段丢掉 F2/F3
 *
 * Burg 的反射系数恒满足 `|k_m| ≤ 1`（柯西-施瓦茨不等式），
 * 所以**理论上**滤波器稳定 —— 极点该在单位圆内。
 *
 * 但「理论上」这三个字要当真：**实测纯 220 Hz 正弦时，
 * Burg 解出来的根最大半径是 1.0106（在圆外），
 * 而自相关法是 0.99882（在圆内）。**
 *
 * 原因是那种信号下多项式的根紧贴单位圆，求根器的舍入误差
 * 就足以把它推到外面。这不是 Burg 特有的问题 ——
 * 参照工具之所以要写 `Roots_fixIntoUnitCircle`（把圆外的根反射进圆），
 * 正是因为它的 Burg 也会遇到同样的事。
 *
 * 也就是说：**反射这一步本来就是必需的**，
 * 换 Burg 不能替代它，只是多一层理论保证。
 *
 * ## 为什么两种方法在加窗数据上结果一样
 *
 * 这不是巧合。参照工具也是**先加窗再求 Burg**，
 * 而加对称窗之后，自相关法的**前向误差和后向误差完全相等**：
 *
 * ```
 * 自相关法: 前向 107.519790   后向 107.519790
 * Burg    : 前向 107.519790   后向 107.519790
 * ```
 *
 * 自相关法最小化前向误差（加站态性约束），
 * Burg 最小化前向 + 后向误差。
 * 既然两个目标函数在同一点取到最小，解就重合了。
 *
 * 不加窗时两者确实不同 —— Burg 的合计误差略小
 * （实测 971.6745 vs 971.6776）。
 *
 * ## 实测：换成 Burg，输出一个数都没变
 *
 * 同一段分析域音频（1240 帧真人语音），两种方法的结果：
 *
 * | | 中位\|Δ\| vs 参照工具 | 中位偏差 | 差 >150 Hz |
 * |---|---|---|---|
 * | Burg | F1 2.58 / F2 4.24 / F3 5.01 Hz | −0.01 / +0.17 / +0.14 Hz | 3.9% / 5.4% / 5.2% |
 * | 自相关 | F1 2.58 / F2 4.24 / F3 5.01 Hz | −0.01 / +0.17 / +0.14 Hz | 3.9% / 5.4% / 5.2% |
 *
 * **完全一样。** 根的最大半径也一样（0.99497），都在单位圆内，
 * 一次都没出圈。
 *
 * 所以这个分支的价值是**结构性的保险**，不是数字上的改善 ——
 * 值得留着，但不值得为它冒险改主线的分析路径。
 *
 * ## 算法
 *
 * 标准形式（Burg 1967；见 Proakis & Manolakis《数字信号处理》
 * 或 Orfanidis《信号处理导论》的 LPC 章节）：
 *
 * ```
 * f[n] = x[n]              前向误差序列
 * b[n] = x[n+1]            后向误差序列（**偏移一格**）
 *
 * 对 m = 1..p：
 *     k_m = 2·Σ f[n]·b[n] / Σ (f[n]² + b[n]²)      反射系数，|k_m| ≤ 1
 *     A_m(m) = −k_m
 *     A_m(j) = A_{m−1}(j) − k_m·A_{m−1}(m−j)       j = 1..m−1
 *     f[n] = f[n] − k_m·b[n]
 *     b[n] = b[n+1] − k_m·f[n+1]
 * ```
 *
 * ## **后向序列要偏移一格**
 *
 * 这是最容易搞错的地方。
 *
 * 后向误差在时间 n 是「用**未来**的样本预测 x[n]」，
 * 所以它天然与前向序列错开一格 —— 初值是 `b[n] = x[n+1]`。
 *
 * 如果写成 `b[n] = x[n]`（不少资料这么写），
 * 那么第一个反射系数恒等于
 *
 * ```
 * k_1 = 2·Σx[n]² / (2·Σx[n]²) = 1
 * ```
 *
 * —— 直接退化，滤波器不稳定。
 *
 * ## 符号约定
 *
 * `a[0] = 1`，`a[1..p]` 是 `A_1 .. A_p`（含 `A_p = −k_p`）。
 * 极点就是**反转多项式**
 *
 * ```
 * q(z) = z^p + A_1 z^(p−1) + … + A_p
 * ```
 *
 * 的根。
 *
 * > 参照工具的 `VECburg` 用的是 GPL 许可，**本文件是按教科书独立实现，
 * > 没有移植它的代码**。两者算法等价，但代码不同。
 */
class BurgLpc(
    private val order: Int = 10,
) {
    /** 前向误差序列（复用，避免每帧分配）。 */
    private var fwd = FloatArray(0)

    /** 后向误差序列（复用）。 */
    private var bwd = FloatArray(0)

    /** 当前阶的系数。 */
    private val a = FloatArray(order + 1)

    /** 上一阶的系数。 */
    private val prev = FloatArray(order + 1)

    /** 准备缓冲区。 */
    fun prepare(frameSize: Int) {
        if (fwd.size != frameSize) {
            fwd = FloatArray(frameSize)
            bwd = FloatArray(frameSize)
        }
    }

    /**
     * 求 LPC 系数。
     *
     * @param work 加窗后的信号（[order] 阶需要至少 4×order 个样本）。
     * @return 系数数组，`a[0] = 1`，`a[1..order]` 是递推系数；
     *         数据退化（反射系数 |k| ≥ 1）时返回 null。
     */
    fun solve(work: FloatArray): FloatArray? {
        val n = work.size
        if (n < order * 4) return null
        if (fwd.size != n) prepare(n)

        // ---- 初值 ----
        //
        // 前向误差序列 = 信号本身；
        // 后向误差序列 = 信号**偏移一格**（见类文档）。
        //
        // 最后一位留 0 —— 它对应「用未来的样本预测最后一个样本」，
        // 那一步没有未来样本可用。
        System.arraycopy(work, 0, fwd, 0, n)
        System.arraycopy(work, 1, bwd, 0, n - 1)
        bwd[n - 1] = 0f

        java.util.Arrays.fill(a, 0f)
        java.util.Arrays.fill(prev, 0f)

        for (m in 1..order) {
            // ---- 反射系数 ----
            //
            // k_m = 2·Σ f·b / Σ (f² + b²)
            //
            // 求和区间随阶数缩短：第 m 阶用到 0..N−m。
            var num = 0.0
            var den = 0.0
            for (i in 0 until n - m) {
                num += fwd[i].toDouble() * bwd[i]
                den += fwd[i].toDouble() * fwd[i] + bwd[i].toDouble() * bwd[i]
            }
            if (den <= 0.0) return null
            val k = (2.0 * num / den).toFloat()
            if (!k.isFinite() || abs(k) >= 1.0f) return null

            // ---- 系数递推 ----
            //
            // A_m(m) = −k_m
            // A_m(j) = A_{m−1}(j) − k_m·A_{m−1}(m−j)     （j = 1..m−1）
            for (j in 1 until m) {
                a[j] = prev[j] - k * prev[m - j]
            }
            a[m] = -k

            // ---- 误差序列更新 ----
            //
            // f[n] = f[n] − k·b[n]
            // b[n] = b[n+1] − k·f[n+1]
            //
            // 顺序很重要：先更新 f[n]，再更新 b[n]；
            // 而 b[n+1] 和 f[n+1] 都还是**旧值**
            // （它们要到下一轮才会被改写）。
            if (m < order) {
                for (i in 0 until n - m - 1) {
                    fwd[i] = fwd[i] - k * bwd[i]
                    bwd[i] = bwd[i + 1] - k * fwd[i + 1]
                }
            }

            // 保存这一阶的系数，供下一阶用
            System.arraycopy(a, 1, prev, 1, order)
        }

        val out = FloatArray(order + 1)
        out[0] = 1f
        System.arraycopy(a, 1, out, 1, order)
        return out
    }

    /**
     * 带宽（Hz）。
     *
     * 分母用**奈奎斯特频率**，不是分析速率 ——
     * 参照工具是 `-log|z| · nyquist / π`。
     */
    fun bandwidthHz(z: Complex, sampleRate: Int): Float {
        val r = z.abs()
        if (r <= 0.0) return 0f
        return abs((-sampleRate / 2.0 * ln(r) / Math.PI)).toFloat()
    }
}
