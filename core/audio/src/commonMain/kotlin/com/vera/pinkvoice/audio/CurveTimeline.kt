package com.vera.pinkvoice.audio

/**
 * 显示时间轴的「挂起后接续」计算。
 *
 * ## 场景
 *
 * 弹参考音、AI 说话时，App 会**冻结曲线**（不往历史里写帧）。
 * 画面停住不动 ✓。
 *
 * 但**墙钟还在走** —— 挂起 0.7 s，恢复后的新帧如果直接拿真实采集时刻打戳，
 * 就比冻结点晚了整整 0.7 s。曲线的右边界跟着 `latestTimeNs` 走，
 * 于是整个画面**往右跳一截**，中间还留一段空白 ——
 * 用户看着就是「没从停住的地方继续」。
 *
 * ## 怎么接
 *
 * 把挂起这段时间从**显示时间轴**里扣掉：
 *
 * ```
 * 显示时刻 = 墙钟 − 平移量
 * ```
 *
 * 恢复时把平移量设成「墙钟 − 冻结点的显示时刻」，
 * 恢复后的第一帧的显示时刻就正好等于冻结点 ✓，曲线从那儿接着滚。
 *
 * 回放结束用的是同一招（见各端的 `stopReplay`）。
 *
 * ## 为什么放在共享核心
 *
 * Android 和 iOS 各写一遍的话，两边迟早会跑偏 ——
 * 这个仓库里凡是「两端必须一致」的判定都放在这儿
 * （比如 `VoiceBands` 的三段分界）。
 */
object CurveTimeline {

    /**
     * 挂起结束后，把显示时间轴接回冻结点要用的平移量。
     *
     * @param wallClockNs 恢复那一刻的**墙钟**时刻（纳秒）。
     * @param frozenDisplayNs 冻结点的**显示**时刻（纳秒）——
     *   也就是最后一条写进历史的帧的时刻。
     * @return 新的平移量（纳秒）。加到已有的平移量上就是累加的效果。
     */
    fun resumeShiftNs(wallClockNs: Long, frozenDisplayNs: Long): Long =
        wallClockNs - frozenDisplayNs

    /**
     * 某个墙钟时刻在显示时间轴上的位置。
     *
     * @param wallClockNs 墙钟时刻（纳秒）。
     * @param shiftNs 当前累计的平移量（纳秒）。
     */
    fun displayNs(wallClockNs: Long, shiftNs: Long): Long = wallClockNs - shiftNs
}
