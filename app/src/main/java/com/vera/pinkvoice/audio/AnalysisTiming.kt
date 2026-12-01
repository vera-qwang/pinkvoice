package com.vera.pinkvoice.audio

import kotlin.math.ceil

/**
 * 分析时序 —— **分析层和界面层必须用同一份数字**。
 *
 * ## 为什么单独抽出来
 *
 * 频谱图的每一列对应**一个分析帧**，帧的节奏由
 * 「分析速率 ÷ 跳距」决定。界面要知道「一列代表多长时间」，
 * 才能把「N 秒」换算成「N 秒该有多少列」。
 *
 * 两边各写一份数字，迟早会对不上 ——
 * 一旦对不上，时间轴的标注就是错的，
 * 而且很难发现（画面看着还挺正常）。
 *
 * ## 数字从哪来
 *
 * - 分析速率：[VoiceQualityAnalyzer] 的 `LPC_RATE` = 11 kHz
 * - 跳距：`LPC_RATE / 62` = 177 个样本
 *
 * 所以列速率 = 11000 / 177 = **62.147 列/秒**。
 */
object AnalysisTiming {
    /** 分析速率（Hz）。 */
    const val LPC_RATE: Int = 11000

    /**
     * 分析帧的跳距（样本数）。
     *
     * 和 `VoiceQualityAnalyzer` 里的算法一致：`LPC_RATE / 62` = 177。
     */
    const val HOP_SAMPLES: Int = LPC_RATE / 62

    /** 每秒产生多少列（频谱列 / 共振峰帧）。 */
    const val COLUMNS_PER_SECOND: Double = LPC_RATE.toDouble() / HOP_SAMPLES

    /**
     * 一段 [seconds] 秒的音频有多少列。
     *
     * 向上取整 —— 宁可多留一点，别把最老的一列切掉。
     */
    fun columnsFor(seconds: Int): Int =
        ceil(seconds * COLUMNS_PER_SECOND).toInt()

    /**
     * 环形缓冲要留多少列才够装 [maxSeconds] 秒。
     *
     * 留一点余量（分析帧偶尔会丢一帧，比如切页时引擎暂停）。
     */
    fun capacityFor(maxSeconds: Int): Int =
        columnsFor(maxSeconds) + 64

    /**
     * 时间窗口的档位（秒）。
     *
     * **回放长度和图形显示区间用的是同一组数字** ——
     * 图形上看到的，就是回放会播出来的。
     */
    val WINDOW_OPTIONS: IntArray = intArrayOf(10, 20, 30)

    /** 最长的窗口（秒）。环形缓冲按它算容量。 */
    const val MAX_DISPLAY_SECONDS: Int = 30

    /** 默认窗口（秒）。 */
    const val DEFAULT_DISPLAY_SECONDS: Int = 10
}
