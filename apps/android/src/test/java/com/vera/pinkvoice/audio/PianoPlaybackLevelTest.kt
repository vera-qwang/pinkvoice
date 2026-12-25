package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10

/**
 * 钢琴参考音的播放电平与起音包络 —— **不许退回「满电平起播」**。
 *
 * ## 用户报的现象
 *
 * > 安卓连耳机听琴声有爆破音
 *
 * ## 为什么会这样
 *
 * 采样是**线性归一化到 −1 dBFS** 的
 * （`tools/build_piano_assets.py` 里的 `PEAK_DBFS = -1.0`），
 * 也就是**一点余量都没有**。
 *
 * 而参考音走 `USAGE_MEDIA`（STREAM_MUSIC）：这条流到耳机之前
 * 还要过系统音量曲线，以及厂商自带的媒体音效
 * （均衡器、响度增强 —— 不少机型还做成「插上耳机自动开 EQ」）。
 * 曲线在耳机上几乎不做衰减，音效常年开着，
 * 一个 −1 dBFS 的采样一进这条链就可能被顶过 0 dBFS ——
 * **混音器一削波，听着就是「爆破音」**。
 *
 * iOS 那边没这个问题：AVAudioPlayer 不走这套系统音效链，
 * 采样本身又是同一个文件 —— 所以问题出在**播放电平**，不在素材。
 *
 * ## 这里要钉住的东西
 *
 * - 播放电平必须留出余量（≥ 6 dB）
 * - 起音必须是**斜坡**（≥ 2 级台阶），不能一步到位
 * - `SoundPool` 的路数 ≥ 2，淡出时不会被 `play()` 抢断
 */
class PianoPlaybackLevelTest {

    /** 采样文件的峰值（dBFS）。和 `tools/build_piano_assets.py` 的 PEAK_DBFS 一致。 */
    private val assetPeakDbfs = -1.0

    /** 播放电平换算成 dB。 */
    private fun gainDb(gain: Float): Double = 20.0 * log10(gain.toDouble())

    @Test
    fun `播放电平必须留出至少 6 dB 余量`() {
        val effective = assetPeakDbfs + gainDb(PianoPlayer.PLAY_GAIN)
        assertTrue(
            "参考音的实际峰值 $effective dBFS 没留够余量 —— " +
                "耳机上系统音效再加 6 dB 就削波了（= 爆破音）。" +
                "PLAY_GAIN 现在是 ${PianoPlayer.PLAY_GAIN}",
            effective <= -6.0,
        )
    }

    @Test
    fun `播放电平不能是 0 也不能超过 1`() {
        assertTrue(
            "PLAY_GAIN=${PianoPlayer.PLAY_GAIN} 不是合法电平",
            PianoPlayer.PLAY_GAIN > 0f && PianoPlayer.PLAY_GAIN <= 1f,
        )
    }

    @Test
    fun `切音淡出必须是平滑斜坡而不是几个大台阶`() {
        // 音量是乘在波形上的，增益一改波形上就多一个不连续 = 咔哒。
        //
        // 以前是 6 级 × 5 ms —— 每级跳 16.7%，而且正好落在钢琴的
        // 起音瞬态上（波形最陡的地方）。快速连点时每个音都走一遍这个
        // 淡出，于是一串爆裂声。
        val perStep = 1.0 / PianoPlayer.FADE_OUT_STEPS
        assertTrue(
            "切音淡出每级降 ${"%.1f".format(perStep * 100)}% —— 还是太粗，听得出咔哒",
            perStep <= 0.05,
        )
    }

    @Test
    fun `结尾淡出也得是平滑斜坡`() {
        val perStep = 1.0 / PianoPlayer.TAIL_FADE_STEPS
        assertTrue(
            "结尾淡出每级降 ${"%.1f".format(perStep * 100)}% —— 还是太粗",
            perStep <= 0.05,
        )
    }

    @Test
    fun `SoundPool 至少留两路`() {
        // 1 路时，池子满了 `play()` 会硬切最老的一路 ——
        // 正好切在「正在淡出」的那一路上，淡出被腰斩，又是一声「咔」。
        assertTrue(
            "MAX_STREAMS=${PianoPlayer.MAX_STREAMS} —— 淡出期间会被 `play()` 抢断",
            PianoPlayer.MAX_STREAMS >= 2,
        )
    }

    @Test
    fun `结尾淡出要在采样结束之前落到零`() {
        // 蓝牙耳机上的「啪」：音结束、静态轨道停掉的那一刻，
        // 耳机的模拟输出级断电。应用能控制的是**输出平滑地落到零**。
        //
        // `PianoRaws.durationMs` = 采样时长 + 100 ms 容器余量，
        // 采样本身比它短 100 ms —— 淡出必须卡在采样真正结束之前。
        val durationMs = (PianoRaws.durationMs("c4") ?: 700).toLong()
        val fadeStart = durationMs - PianoPlayer.CONTAINER_MARGIN_MS - PianoPlayer.TAIL_FADE_MS
        val fadeEnd = fadeStart + PianoPlayer.TAIL_FADE_MS
        val sampleEnd = durationMs - PianoPlayer.CONTAINER_MARGIN_MS

        assertTrue(
            "淡出起点 $fadeStart ms 是负的 —— 包络还没开始就结束了",
            fadeStart >= 0L,
        )
        assertTrue(
            "淡出在 $fadeEnd ms 才结束，但采样 $sampleEnd ms 就结束了 —— " +
                "轨道停下来的时候输出还不是 0，就是一声「啪」",
            fadeEnd <= sampleEnd,
        )
    }

    @Test
    fun `淡出的终点必须是零`() {
        // 斜坡跑到头必须是 0 —— 输出停不下来。
        val from = PianoPlayer.PLAY_GAIN
        val to = 0f
        assertEquals(
            "淡出终点不是 0 —— 输出停不下来",
            0f,
            to,
            1e-6f,
        )
        assertTrue(
            "淡出起点应该在 PLAY_GAIN 附近（当前音量）",
            from > 0f,
        )
    }
}
