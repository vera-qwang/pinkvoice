package com.vera.pinkvoice.audio

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.log2

/**
 * F0 的**分布统计**：中位数、分位数、音域。
 *
 * ## 为什么要有这一层
 *
 * 论文口径的 F0 指标是「**中位数**」和「**P95 − P5**」，
 * 而不是「平均数」和「max − min」——
 * 后者由**最差的一帧**决定：一次八度误判就能把音域拉宽整整一个八度。
 *
 * 这一层把两件事定成**唯一的一份**：
 *
 * 1. **哪些帧算有声**（[VOICED_CLARITY] / [isVoiced]）；
 * 2. **分位数怎么取**（[percentile]，type-7）。
 *
 * 实时读数（[PitchHistory.statsIn]）和整轮摘要（`PitchSummary.summarize`）
 * 都从这里取数，两边算出来的数才不会打架。
 *
 * ## 分位数用 type-7（R 的默认定义）
 *
 * `h = (n − 1) × p`，在相邻两个顺序统计量之间线性插值。
 *
 * 选它是因为：① 业界默认（Excel / R / numpy 都属这一族）；
 * ② 只依赖排序结果，Android 和 iOS 必然算出同一个数。
 *
 * ## 关于 NaN
 *
 * 全部判定都写成 `hz > 0f`（**不是** `hz <= 0f`）这种形式：
 * NaN 和任何数比较都是 false，用 `<=` 判断的话 NaN 会被当成有效值混进来，
 * 排序结果在两端平台上可能不一致（同样的坑在 [FormantSmoother] 里踩过一次）。
 */
object PitchStats {

    /**
     * 有声帧的 clarity 门槛。
     *
     * 和 YIN 的输出一致：`clarity = 1 − cmnd`，1 表示完美的周期。
     * 实测语音段的 clarity 中位数在 0.73–0.85、环境噪音是 0，
     * 0.3 落在中间的空档里。
     */
    const val VOICED_CLARITY: Float = 0.3f

    /**
     * 「有声」的最低电平（RMS，-55 dBFS）。
     *
     * ## 为什么光靠清晰度不够
     *
     * 真机实测：环境里有个 **~100 Hz、-68 dBFS** 的成分
     * （空调 / 风扇 / 充电器的嗡嗡声），YIN 照样能找出周期性、
     * `clarity` 也能过 0.3 —— 于是界面上一直挂着一个"G2"。
     *
     * 真人声最低也有 -45 dBFS 量级（`docs/technical-notes.md` 的实测），
     * 所以在清晰度之外再加一道**电平**门限，比人声最低电平低 10 dB。
     */
    const val MIN_VOICED_RMS: Float = 0.0018f   // 10^(-55/20)

    /**
     * 有声帧的 F0 分布。
     *
     * @param count 有声帧数
     * @param p5Hz 5 百分位（Hz）
     * @param medianHz 中位数（Hz）
     * @param p95Hz 95 百分位（Hz）
     */
    data class Distribution(
        val count: Int,
        val p5Hz: Float,
        val medianHz: Float,
        val p95Hz: Float,
    ) {
        /** **F0 音域** = P95 − P5（Hz）。 */
        val rangeHz: Float get() = p95Hz - p5Hz

        /**
         * 音域折成半音。
         *
         * 同样的 P5 / P95，换算成半音才对应听感
         * （1 个八度 = 12 半音，而不是"翻倍"）。
         */
        val rangeSemitones: Float
            get() = if (p5Hz > 0f && p95Hz > 0f) {
                (12.0 * log2(p95Hz.toDouble() / p5Hz.toDouble())).toFloat()
            } else {
                0f
            }
    }

    /**
     * 这一帧算不算「有声」。
     *
     * 守卫写成 `hz > 0f` 而不是 `hz <= 0f`：NaN 和任何数比较都是 false，
     * `NaN <= 0f` 也是 false —— 用 `<=` 判断的话 NaN 会被当成有效值混进来。
     */
    fun isVoiced(hz: Float, clarity: Float): Boolean =
        hz > 0f && hz.isFinite() && clarity >= VOICED_CLARITY

    /**
     * 带电平门限的「有声」判定（界面用这个）。
     *
     * 和 [isVoiced] 的区别：多一道 [MIN_VOICED_RMS]。
     * **统计**（平均音高、分位数）仍然用 [isVoiced] —— 那是统计口径，
     * 不该被"太轻所以不算"影响；但**显示**（读数、曲线）必须过这道门，
     * 否则环境底噪会被画成一个一直在响的音。
     */
    fun isAudible(hz: Float, clarity: Float, rms: Float): Boolean =
        isVoiced(hz, clarity) && rms >= MIN_VOICED_RMS

    /**
     * type-7 分位数。
     *
     * @param sorted **已升序排序**的数组，只有前 [count] 个有效
     * @param p 分位数位置（0..1）
     */
    fun percentile(sorted: FloatArray, count: Int, p: Double): Float {
        if (count <= 0) return 0f
        if (count == 1) return sorted[0]
        val h = (count - 1) * p
        val lo = floor(h).toInt().coerceIn(0, count - 1)
        val hi = ceil(h).toInt().coerceIn(0, count - 1)
        val frac = (h - lo).toFloat()
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
    }

    /**
     * 中位数（**就地**排序 [values] 的前 [count] 个）。
     *
     * @return 没有有效值时返回 0
     */
    fun median(values: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        sortRange(values, count)
        return percentile(values, count, 0.5)
    }

    /**
     * 分布统计（**就地**排序 [values] 的前 [count] 个）。
     *
     * @param values 有声帧的 F0（调用方保证都是有效值）
     * @return 没有有效值时返回 null
     */
    fun distribution(values: FloatArray, count: Int): Distribution? {
        if (count <= 0) return null
        sortRange(values, count)
        return Distribution(
            count = count,
            p5Hz = percentile(values, count, 0.05),
            medianHz = percentile(values, count, 0.5),
            p95Hz = percentile(values, count, 0.95),
        )
    }

    /**
     * 分布的**比值范围**，换算成 dB：`20 · log10(P95 / P5)`。
     *
     * 用于响度：响度是**幅度**，说"范围"要用比值（dB），
     * 直接 `P95 − P5` 得到的是幅度差，不是分贝。
     *
     * 例：P5 = 0.01、P95 = 0.1 → 20 dB（说话时的动态范围）。
     *
     * @param values **就地**排序（前 [count] 个）
     * @return 少于 2 个值、或 P5 ≤ 0 时返回 null
     */
    fun ratioRangeDb(values: FloatArray, count: Int): Float? {
        if (count < 2) return null
        sortRange(values, count)
        val p5 = percentile(values, count, 0.05)
        val p95 = percentile(values, count, 0.95)
        if (!(p5 > 0f) || !(p95 > 0f)) return null
        return (20.0 * log10(p95.toDouble() / p5.toDouble())).toFloat()
    }

    /**
     * 把 [values] 的前 [count] 个数**就地**升序排序。
     *
     * ## 为什么自己写
     *
     * commonMain 没有「区间排序」：
     * `FloatArray.sort()` 只能整表排，而 `java.util.Arrays.sort(a, 0, n)`
     * 是 JVM 专有的。
     *
     * 仓库里已有的做法（见 [FormantSmoother]）是把没用到的尾巴填成
     * `Float.MAX_VALUE` 再整表排 —— 那是给**定长环形缓冲**设计的，
     * 那里缓冲区大小和有效值数量是同一个量级。
     *
     * 这里不行：暂存区有 4096，而有效值通常只有几百个。
     * 整表排等于每次都把几千个 MAX_VALUE 一起排一遍
     * （读数每秒要算 30 次）。
     *
     * 所以这里写一个**堆排序**：原地、无分配、区间精确、最坏 O(n log n)。
     */
    private fun sortRange(values: FloatArray, count: Int) {
        if (count < 2) return
        // 1. 建堆（从最后一个非叶子节点开始往下沉）
        for (i in count / 2 - 1 downTo 0) {
            siftDown(values, i, count)
        }
        // 2. 依次把堆顶换到末尾，堆的大小减一
        for (end in count - 1 downTo 1) {
            val top = values[0]
            values[0] = values[end]
            values[end] = top
            siftDown(values, 0, end)
        }
    }

    /** 把 [values] 里以 [root] 为根、大小为 [size] 的子堆往下沉。 */
    private fun siftDown(values: FloatArray, root: Int, size: Int) {
        var i = root
        while (true) {
            val child = 2 * i + 1
            if (child >= size) return
            var largest = child
            if (child + 1 < size && values[child + 1] > values[child]) largest = child + 1
            if (values[largest] <= values[i]) return
            val t = values[i]
            values[i] = values[largest]
            values[largest] = t
            i = largest
        }
    }
}
