package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * 黄金向量的**输入规格**。
 *
 * ## 这套东西要解决什么
 *
 * 共享核心在 Android（JVM）和 iOS（Kotlin/Native）上跑的是**同一份源码**，
 * 但 `kotlin.math.exp/log/sin/cos/atan2/pow` 在两边落到**不同的 libm**：
 * JVM 是 `java.lang.Math`，Native 是 Apple libm。两者都**不是正确舍入**，
 * 所以预期有 **1 ulp** 的差异。
 *
 * 而这个项目的 DSP 核心是按「与参照工具（Praat）**逐位一致**」写的
 * （见 `LpcAnalyzer`、`PolynomialRoots` 的注释），
 * 近奇异的 10×10 Toeplitz 求解还可能把 1 ulp 放大。
 *
 * 所以必须有一把尺子，量一量「两端到底差多少」，
 * 然后把结论写进文档 —— 而不是靠嘴说「应该差不多」。
 *
 * ## 三件套
 *
 * | 文件 | 谁写 | 内容 |
 * |---|---|---|
 * | `GoldenVectorSpec.kt` | 手写 | **输入规格**（怎么合成信号、用什么参数） |
 * | `GoldenVectorData.kt` | **生成** | 期望值（由 JVM 跑出来） |
 * | `GoldenVectorTest.kt` | 手写 | 在**两个平台**上重算，与期望值比对 |
 *
 * 生成器在 `core/audio/src/androidUnitTest/`（JVM 专属）。
 *
 * ## 速率要和生产一致
 *
 * 生产链路的**分析域是 11 kHz**（采集 48 kHz → 16 kHz → 11 kHz，
 * 见 `AnalysisTiming.LPC_RATE`）。所以黄金向量也用 11 kHz ——
 * 用别的速率测出来的数，和用户实际看到的读数对不上，就失去意义了。
 *
 * ## 为什么输入也用 `sin` 合成
 *
 * 输入信号是用 `sin` 合成的 —— 而 `sin` 在两个平台上也有 1 ulp 差异，
 * 所以**输入本身**就略有不同。这样测的才是**整条链**的真实差异，
 * 而不是「同样的输入、同样的输出」这种理想情况。
 *
 * 差异极小（1 ulp ≈ 1e-16 相对），远小于下面各项的容差。
 */
object GoldenVectorSpec {

    /** 采集速率（原始麦克风数据）。 */
    const val CAPTURE_RATE = 48000

    /** 分析速率（**生产链路用的就是这个**）。 */
    const val ANALYSIS_RATE = 11000

    /** 重采样的输入速率（16 kHz → 11 kHz）。 */
    const val RESAMPLER_INPUT_RATE = 16000

    /** LPC 帧长（= 分析速率 / 20 = 550，与生产一致）。 */
    const val LPC_FRAME = 550

    /** 一个纯音（带一点点二次谐波，模拟真实人声）。 */
    fun tone(hz: Double, seconds: Double, sampleRate: Int = ANALYSIS_RATE): FloatArray {
        val n = (seconds * sampleRate).toInt()
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            (0.5 * sin(2.0 * PI * hz * t) + 0.1 * sin(4.0 * PI * hz * t)).toFloat()
        }
    }

    /**
     * 一个「像元音 /a/」的信号：**声门脉冲串激励三个共振器**。
     *
     * 共振峰中心频率取成人声里常见的值：
     * F1 = 730 Hz、F2 = 1090 Hz、F3 = 2440 Hz。
     *
     * ## 为什么要用脉冲串，而不是三个衰减正弦直接相加
     *
     * 共振器的冲激响应是 `exp(-π·bw·t)·sin(2π·f·t)` ——
     * 带宽 80 Hz 的话，衰减时间常数只有 `1/(π·80) ≈ 4 ms`，
     * 几十毫秒后信号就没了。而 LPC 的分析窗是 50 ms ——
     * 窗里全是静音，算不出任何东西（`analyze` 会因为能量为 0 直接失败）。
     *
     * 真实的元音是**每 10 ms（基频 100 Hz）重新激励一次**共振器，
     * 所以信号是持续的。这里就是这么合成的：
     * 每个共振器累加最近几次脉冲的响应。
     */
    fun vowelA(seconds: Double, sampleRate: Int = ANALYSIS_RATE): FloatArray {
        val n = (seconds * sampleRate).toInt()
        val formants = doubleArrayOf(730.0, 1090.0, 2440.0)
        val gains = doubleArrayOf(1.0, 0.6, 0.35)
        val bandwidths = doubleArrayOf(80.0, 100.0, 140.0)
        // 基频 100 Hz → 每 10 ms 一次脉冲
        val period = 1.0 / 100.0
        // 衰减很快，只需要最近几次脉冲的贡献
        val taps = 6
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            val pulsesSince = (t / period).toInt()
            var v = 0.0
            for (k in formants.indices) {
                for (p in 0..minOf(pulsesSince, taps - 1)) {
                    val dt = t - (pulsesSince - p) * period
                    if (dt >= 0.0) {
                        v += gains[k] *
                            exp(-PI * bandwidths[k] * dt) *
                            sin(2.0 * PI * formants[k] * dt)
                    }
                }
            }
            v.toFloat()
        }
    }

    /** 白噪声（用 TestRandom，两个平台逐位一致）。 */
    fun noise(seconds: Double, seed: Long, sampleRate: Int = ANALYSIS_RATE): FloatArray {
        val n = (seconds * sampleRate).toInt()
        val rnd = TestRandom(seed)
        return FloatArray(n) { rnd.nextFloat() * 2f - 1f }
    }
}
