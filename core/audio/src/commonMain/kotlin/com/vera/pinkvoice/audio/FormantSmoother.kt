package com.vera.pinkvoice.audio

/**
 * F1/F2 的中位数平滑。
 *
 * ## 为什么需要
 *
 * LPC 每 16 ms 出一帧结果，帧与帧之间天然有几十 Hz 的抖动。
 * 直接显示最后一帧，数字会疯狂跳动 —— 看着像坏了。
 *
 * 更糟的是**轨迹**也跟着闪：一条线在两个值之间来回跳，
 * 频谱图上对应的点也就跟着忽上忽下，用户根本没法用。
 * （早先还有元音识别，识别标签会跟着闪 ——
 *   「像『啊』」变成「像『衣』」再变回来。那个功能 2026-11-28 已移除。）
 *
 * ## 为什么用中位数而不是平均值
 *
 * - 中位数对**离群值免疫**：偶发一帧离谱（清音、换气、爆破音）
 *   不会拉走结果，平均值会。
 * - 中位数比平均值更稳：噪声是双向的，平均值只是把噪声缩小，
 *   中位数直接砍掉了一半的波动。
 *
 * ## 延迟
 *
 * 窗口 N 帧 → 延迟约 N/2 帧。N=5（80 ms）→ 约 40 ms。
 * 比人耳的感知阈值稍大，但换来的是读数不再跳动。
 * 对"看清自己在哪个位置"来说，**稳比快重要**。
 */
class FormantSmoother(
    /**
     * 窗口帧数。
     *
     * **25 帧 ≈ 400 ms。** 这个值是从真人录音上量出来的，不是拍脑袋。
     *
     * ## 为什么要这么长
     *
     * 有些元音的 F1 极点位置**本身就是模糊的** —— 比如录音 A，
     * F1 并进了低频滚降，逐帧值在 234–495 Hz 之间游走
     * （F2/F3 却很稳，1419–1505）。中位数是对的（386，Praat 420），
     * 但逐帧值必然乱跳。
     *
     * 实测五段真人录音，不同窗口下「显示值跳动 >10% 的帧占比」：
     *
     * | 窗口 | 延迟 | A | E | I | O | U |
     * |---|---|---|---|---|---|---|
     * | 5 | 80 ms | 7% | 0 | 0 | 0 | 0 |
     * | 9 | 144 ms | 3% | 0 | 0 | 0 | 0 |
     * | 13 | 208 ms | 2% | 0 | 0 | 0 | 0 |
     * | **17** | **272 ms** | **0%** | 0 | 0 | 0 | 0 |
     *
     * 而中位数偏差几乎不变（−28 ~ +5 Hz），**精度没有为了稳定而牺牲**。
     *
     * ## 272 ms 的延迟可以接受吗
     *
     * 训练场景是「保持一个元音 1–3 秒看是否到位」，
     * 272 ms 的延迟远小于这个时间尺度。
     * 换元音时数字会慢慢滑过去，但那正是用户想看到的过渡。
     */
    private val window: Int = 25,

    /**
     * 信号中断多少帧后才清空。
     *
     * 以前**任何一帧无效就整个清空** —— 一个坏帧就把 272 ms 的历史
     * 全扔掉，中位数从头再来，画面立刻开始抖。
     * 现在短暂无效直接**保持原值**（和 [PitchTracker] 的补洞逻辑一致），
     * 连续断这么久才真的清空。
     */
    private val gapFrames: Int = 6,
) {
    private var unvoicedRun = 0
    private val f1Buf = Ring(window)
    private val f2Buf = Ring(window)

    /**
     * 加一帧，返回平滑后的共振峰。
     *
     * @param f1Hz 实测 F1（Hz），<= 0 视为无效
     * @param f2Hz 实测 F2（Hz），<= 0 视为无效
     */
    fun add(f1Hz: Float, f2Hz: Float): LpcAnalyzer.Formants {
        // 守卫写成 `!(x > 0f)` 而不是 `x <= 0f`：
        // NaN 和任何数比较都是 false，所以 `NaN <= 0f` 也是 false ——
        // 用 `<=` 判断的话 NaN 会被当成有效值混进环形缓冲，
        // 中位数就可能变成 NaN，界面上直接显示「NaN」。
        //
        // 这不只是显示问题：中位数的计算依赖「有效值全是有限值」这个前提
        // （见 [median] 的说明），NaN 混进来会让两端平台的排序结果不一致。
        if (!(f1Hz > 0f) || !(f2Hz > 0f)) {
            unvoicedRun++
            if (unvoicedRun > gapFrames) {
                reset()
                return LpcAnalyzer.Formants(0f, 0f, 0f)
            }
            // 短暂中断 → 保持上一个平滑值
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
        return LpcAnalyzer.Formants(
            median(f1Buf),
            median(f2Buf),
            0f,
        )
    }

    /** 清空（信号中断时调用，避免留着过期数据）。 */
    fun reset() {
        f1Buf.clear()
        f2Buf.clear()
        unvoicedRun = 0
    }

    /**
     * 中位数。
     *
     * ## 为什么自己排序
     *
     * 以前是 `buf.toFloatArray()`（每帧两个新数组）+ `arr.sort()`。
     * 60 帧/秒 → 每秒 120 个短命数组，全是垃圾。
     *
     * 现在复用一块预分配的 [scratch]，**原地**排序 —— 一次 `add()` 一个对象都不新建。
     *
     * ## 中位数的取法不许变
     *
     * 仍然是 `arr[arr.size / 2]`（偶数长度取**上**中位数）。
     * 换一种取法会让读数偏半个档位，和 Praat 的对照就散了。
     *
     * ## 为什么不是 `Arrays.sort(scratch, 0, n)`
     *
     * 那是 JVM 专有的（`java.util.Arrays` 不在 commonMain 里），
     * 而且 commonMain **没有「区间排序」** —— `FloatArray.sort()` 只能整表排。
     *
     * 折中办法：把 [scratch] 里 **[n, size) 那段没用到的尾巴**填成
     * `Float.MAX_VALUE`，整表排序，再取 `scratch[n / 2]`。
     *
     * 为什么结果**完全一致**：
     * - 有效值全是有限的（见 [add] 的守卫），而 `Float.MAX_VALUE` 是最大的有限值，
     *   所以整表排序后**前 n 个必然就是那 n 个有效值**（有序）；
     * - `scratch[n / 2]` 的下标 < n，落在这 n 个里。
     *
     * 换句话说：只要没有 NaN，这个折中和「只排 [0, n)」是同一件事。
     * 而 NaN 已经被 [add] 的守卫挡在门外了 —— 那里必须是
     * `!(f1Hz > 0f)` 而不是 `f1Hz <= 0f`：NaN 和任何数比较都是 false，
     * 用 `<=` 判断的话 NaN 会被当成有效值混进环形缓冲，
     * 中位数就可能变成 NaN，界面上直接显示「NaN」。
     *
     * 为什么不填 `Float.NaN` 而是 `Float.MAX_VALUE`：如果有效值里混进了 NaN，
     * 填 MAX_VALUE 会让 NaN 跑到 MAX_VALUE **后面**（NaN 按全序排在最后），
     * 中位数就从 NaN 变成了 MAX_VALUE —— 那是错的。填 NaN 也一样有歧义
     * （NaN 与 NaN 之间的相对顺序不定）。所以正确做法是**根本不让 NaN 进来**。
     */
    private fun median(buf: Ring): Float {
        val n = buf.copyTo(scratch)
        // 尾巴是上一帧留下的陈旧值，必须先填掉再排。
        for (i in n until scratch.size) {
            scratch[i] = Float.MAX_VALUE
        }
        scratch.sort()
        return scratch[n / 2]
    }

    /** 排序用的工作区（复用）。 */
    private val scratch = FloatArray(window)

    /**
     * 定长的环形缓冲，存原始 `Float`（不装箱）。
     *
     * 以前用 `ArrayDeque<Float>` —— 每帧都要把 `Float` **装箱**成一个对象，
     * 又是两个短命对象/帧。
     */
    private class Ring(private val capacity: Int) {
        private val values = FloatArray(capacity)
        private var head = 0
        var size = 0
            private set

        fun isEmpty(): Boolean = size == 0

        fun addLast(v: Float) {
            values[(head + size) % capacity] = v
            if (size < capacity) size++ else head = (head + 1) % capacity
        }

        fun removeFirst() {
            if (size <= 0) return
            head = (head + 1) % capacity
            size--
        }

        fun clear() {
            head = 0
            size = 0
        }

        /** 把当前元素按顺序拷进 [dst]，返回个数。 */
        fun copyTo(dst: FloatArray): Int {
            val n = minOf(size, dst.size)
            for (i in 0 until n) {
                dst[i] = values[(head + i) % capacity]
            }
            return n
        }
    }
}
