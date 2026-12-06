package com.vera.pinkvoice.audio

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

/**
 * 回放时分析到的信号，必须和实时分析的是**同一个**。
 *
 * ## 为什么这件事这么重要
 *
 * 应用里降噪门限**默认是开着的**（强度 0.444，阈值 -50 dBFS）。
 * 门限会把安静段**整段清零** —— 不是压低，是乘 0。
 *
 * 如果录音存的是降噪后的信号，那么：
 *
 * - 实时分析看到的是**原始**麦克风信号 → 有声、有读数
 * - 回放分析看到的是**清零过**的录音 → 大段静音 → YIN 找不到周期
 *   → 共振峰分析被判无效 → 界面读数变成「—」
 *
 * 真机上就是这个现象：回放期间读数一直是「—」，
 * 只有轨迹图在动（轨迹走时间戳历史，不经过读数判定）。
 *
 * ## 这条测试要钉住的东西
 *
 * 降噪会把安静段清零 —— 所以**录音必须存原始信号**，
 * 降噪只能放在播放时做。
 */
class ReplaySignalConsistencyTest {

    /** 一段有声的信号（模拟人声）。 */
    private fun voiced(n: Int, f: Int = 220, phase: Int = 0): FloatArray = FloatArray(n) { i ->
        val t = (i + phase) / 48000.0
        (0.02 * sin(2 * Math.PI * f * t) +
            0.01 * sin(2 * Math.PI * (f * 3) * t)).toFloat()
    }

    /** 安静段（底噪）。 */
    private fun quiet(n: Int): FloatArray = FloatArray(n) { i ->
        (0.0001 * sin(2 * Math.PI * 37 * i / 48000.0)).toFloat()
    }

    /** 应用默认的降噪强度。 */
    private val defaultLevel = 0.444f

    /**
     * 降噪门限会把安静段**整段清零**。
     *
     * 不是压低，是乘 0 —— 实测安静段后半的能量是 8.5e-13（也就是没有）。
     *
     * 这就是「回放时读数变成『—』」的根源：
     * 录音如果存降噪后的信号，回放分析看到的就是一段段零，
     * 逐块的音高判定拿不到周期 → 共振峰分析被判无效 → 读数清空。
     */
    @Test
    fun noiseGateZeroesOutQuietSections() {
        val gate = NoiseGate(48000).also { it.level = defaultLevel }

        // 1 秒有声 + 1 秒安静
        val input = FloatArray(96000)
        System.arraycopy(voiced(48000), 0, input, 0, 48000)
        System.arraycopy(quiet(48000), 0, input, 48000, 48000)

        val output = FloatArray(96000)
        gate.process(input, 96000, output)

        // 安静段的后半（门限的释放时间过了）应该完全没有信号
        var quietEnergy = 0.0
        for (i in 72000 until 96000) quietEnergy += output[i] * output[i]
        assertTrue(
            "安静段应该被门限清零（实测能量 $quietEnergy）",
            quietEnergy < 1e-9,
        )

        // 有声段保留下来了
        var voicedEnergy = 0.0
        for (i in 0 until 48000) voicedEnergy += output[i] * output[i]
        assertTrue(
            "有声段应该保留（实测能量 $voicedEnergy）",
            voicedEnergy > 1.0,
        )
    }

    @Test
    fun levelZeroKeepsTheSignalUntouched() {
        val gate = NoiseGate(48000).also { it.level = 0f }
        val input = voiced(4800)
        val output = FloatArray(4800)
        gate.process(input, 4800, output)
        for (i in input.indices) {
            assertTrue("样本 $i 应该一模一样", input[i] == output[i])
        }
    }

    /**
     * 降噪强度 0 时门限器等于直通 —— 所以「降噪关掉时」两条路径天然一致。
     *
     * 真正要防的是**降噪开着**的情况：这时原始信号和降噪信号完全不同，
     * 录音必须存原始的那份。
     */
    @Test
    fun withLevelZeroBothPathsSeeTheSameSignal() {
        val gate = NoiseGate(48000).also { it.level = 0f }
        val input = FloatArray(96000)
        System.arraycopy(voiced(48000), 0, input, 0, 48000)
        System.arraycopy(quiet(48000), 0, input, 48000, 48000)

        val output = FloatArray(96000)
        gate.process(input, 96000, output)

        var maxDiff = 0f
        for (i in input.indices) {
            val d = kotlin.math.abs(input[i] - output[i])
            if (d > maxDiff) maxDiff = d
        }
        assertTrue("两条路径应该完全一致（最大差 $maxDiff）", maxDiff == 0f)
    }
}
