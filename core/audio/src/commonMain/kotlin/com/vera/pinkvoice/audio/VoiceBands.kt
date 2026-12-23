package com.vera.pinkvoice.audio

/**
 * 音高在参考区里的位置。
 *
 * 参考区只是曲线上色带的语义，不是身份判定：
 * - [Male]：165 Hz 以下，蓝色；
 * - [Transition]：165 Hz（含）到 185 Hz（不含），蓝 → 粉渐变（中性区）；
 * - [Female]：185 Hz 及以上，粉色。
 */
enum class VoiceBand {
    Male,
    Transition,
    Female,
}

/**
 * 男女声参考区的**分界**。
 *
 * 165–185 Hz 是中性区：它既不该被强行涂成男声蓝，也不该被算作女声粉。
 * 两端的数字是**画图用的参考线**，不是身份判定：
 * - 变声期的歌手可能落在任何一段；
 * - 声部划分有多种流派说法，没有唯一标准；
 * - 同一个人的音域可以横跨三段。
 *
 * ## 为什么放在共享核心
 *
 * 这两个数字同时出现在三个地方：
 * 1. Android 的曲线绘制；
 * 2. iOS 的曲线绘制；
 * 3. 发给 LLM 的音高摘要（`PitchSummary`）。
 *
 * 三处必须是**同一个数** —— 不然「图上画的」和「AI 说的」会打架。
 */
object VoiceBands {

    /** 中性区的下界（Hz，含）。165 Hz 以下仍是男声参考区。 */
    const val TRANSITION_START_HZ: Double = 165.0

    /** 女声区的下界（Hz，含）。185 Hz 及以上是女声参考区。 */
    const val FEMALE_START_HZ: Double = 185.0

    /**
     * 背景渐变的可见范围（Hz）：160–190。
     *
     * 比颜色的判定边界 165 / 185 各外扩 5 Hz —— 渐变看起来更宽、更柔和。
     * 判定（音名颜色、AI 摘要）仍按 [TRANSITION_START_HZ] / [FEMALE_START_HZ]；
     * 这里只影响曲线上那块背景的颜色范围。
     */
    const val TRANSITION_GRADIENT_START_HZ: Double = 160.0

    /** 背景渐变的上端（Hz）。 */
    const val TRANSITION_GRADIENT_END_HZ: Double = 190.0

    /**
     * 判断一个频率落在哪一段。
     *
     * 边界归上面的区：正好 165 Hz 起算中性区，正好 185 Hz 起算女声区。
     * 这样三段首尾相接，没有缝隙，也不会重叠。
     */
    fun bandOf(hz: Double): VoiceBand = when {
        hz < TRANSITION_START_HZ -> VoiceBand.Male
        hz < FEMALE_START_HZ -> VoiceBand.Transition
        else -> VoiceBand.Female
    }

    /**
     * 判断一个频率是不是落在女声参考区。
     *
     * 中性区不算女声区 —— 它有自己的颜色和语义。
     */
    fun isFemaleBand(hz: Double): Boolean = bandOf(hz) == VoiceBand.Female
}
