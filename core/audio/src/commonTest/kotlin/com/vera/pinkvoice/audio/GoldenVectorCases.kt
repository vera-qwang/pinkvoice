package com.vera.pinkvoice.audio

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 黄金向量的**计算**（生成器与测试共用这一份）。
 *
 * ## 为什么生成器和测试要共用同一段计算
 *
 * 否则两边各写一份，改了一边忘了改另一边，
 * 测试就会拿「新算法」去对「旧算法的期望值」—— 变成自证。
 *
 * 期望值存在 [GoldenVectorData] 里（由 JVM 生成），
 * 计算在这里，测试在 `GoldenVectorTest`。
 */
object GoldenVectorCases {

    /** 用例名。 */
    const val PITCH_220 = "pitch_220hz"
    const val PITCH_131 = "pitch_131hz"
    const val LPC_VOWEL_A = "lpc_vowel_a"
    const val FORMANTS_VOWEL_A = "formants_vowel_a"
    const val ROOTS_VOWEL_A = "roots_vowel_a"
    const val FFT_1KHZ = "fft_1khz"
    const val SPECTRUM_1KHZ = "spectrum_1khz"
    const val RESAMPLER = "resampler_16k_11k"

    /**
     * 全部用例的期望值。
     *
     * 键是用例名，值是**按顺序**的数值列表（每个用例自己说明每个数是什么）。
     */
    fun compute(): Map<String, DoubleArray> = linkedMapOf(
        PITCH_220 to computePitch(220.0),
        PITCH_131 to computePitch(131.0),
        LPC_VOWEL_A to computeLpc(),
        FORMANTS_VOWEL_A to computeFormants(),
        ROOTS_VOWEL_A to computeRoots(),
        FFT_1KHZ to computeFft(),
        SPECTRUM_1KHZ to computeSpectrum(),
        RESAMPLER to computeResampler(),
    )

    /**
     * 每个用例的**绝对容差**。
     *
     * ## 怎么定的
     *
     * 底层差异是 `kotlin.math` 的 1 ulp（≈1e-16 相对）。
     * 但它会经过几层放大：
     *
     * - LPC 的 10×10 Toeplitz 求解**接近奇异** → 条件数大，误差被放大；
     * - Durand-Kerner 求根是**迭代**的 → 每轮的 1 ulp 会累积；
     * - 抛物线插值（YIN 的峰值定位）会放大相邻两点的微小差异。
     *
     * 所以容差不能是 1 ulp，也不能大到失去意义。
     * 取值原则：「**比现有单测的容差紧一个数量级以上**，
     * 但给得出 1 ulp 的传播留够空间」。
     *
     * | 用例 | 容差 | 参照 |
     * |---|---|---|
     * | 音高 | 1e-3 Hz（≈0.003 cent） | 现有单测是 30 cent —— 紧 10000 倍 |
     * | LPC 系数 | 1e-6 | 现有单测是 0.01 |
     * | 共振峰 | 0.05 Hz | 对 Praat 的标定误差是 1.4 / 2.3 Hz —— 紧 30 倍 |
     * | 多项式根 | 0.5 Hz | 求根是迭代的，容差必须宽一些 |
     * | FFT 幅度 | 1e-6 | |
     * | 频谱 dB | 0.01 dB | |
     * | 重采样 | 1e-6 | |
     *
     * **CI 上 macos runner 跑 `iosSimulatorArm64Test` 时，
     * 这些容差就是「两端差多少」的第一手数据。**
     * 如果实测差异比容差小很多，就把容差收紧 —— 收紧的依据是实测，不是猜。
     */
    fun toleranceFor(name: String): Double = when (name) {
        PITCH_220, PITCH_131 -> 1e-3
        LPC_VOWEL_A -> 1e-6
        FORMANTS_VOWEL_A -> 0.05
        ROOTS_VOWEL_A -> 0.5
        FFT_1KHZ -> 1e-6
        SPECTRUM_1KHZ -> 0.01
        RESAMPLER -> 1e-6
        else -> 1e-6
    }

    /** 每个用例的**数值含义**（写进生成的注释里，免得以后看不懂）。 */
    fun describe(name: String): String = when (name) {
        PITCH_220 -> "YIN 在 220 Hz 纯音上的检出频率（Hz）"
        PITCH_131 -> "YIN 在 131 Hz 纯音上的检出频率（Hz）"
        LPC_VOWEL_A -> "元音 /a/ 那一帧的 LPC 系数（order=10 → 11 个）"
        FORMANTS_VOWEL_A -> "同一帧的 F1 / F2 / F3（Hz）"
        ROOTS_VOWEL_A -> "同一帧的前 5 个根：频率 Hz 与带宽 Hz 交替"
        FFT_1KHZ -> "1 kHz 纯音的 FFT 峰值幅度"
        SPECTRUM_1KHZ -> "1 kHz 纯音在频谱图上的 dB"
        RESAMPLER -> "16 kHz → 11 kHz 重采样：输出样本数 + RMS"
        else -> ""
    }

    // ---------------------------------------------------------------- 各用例

    /** 纯音的检出频率（Hz）。 */
    private fun computePitch(hz: Double): DoubleArray {
        val detector = YinPitchDetector(sampleRate = GoldenVectorSpec.ANALYSIS_RATE)
        val input = GoldenVectorSpec.tone(hz, 0.5)
        var sum = 0.0
        var count = 0
        detector.process(input, input.size) { f0, clarity, _ ->
            if (f0 > 0f && clarity > 0.5f) {
                sum += f0.toDouble()
                count++
            }
        }
        return doubleArrayOf(if (count == 0) -1.0 else sum / count)
    }

    /** 取出用于 LPC 分析的那一帧（跳过起音的过渡段）。 */
    private fun vowelFrame(): FloatArray {
        val signal = GoldenVectorSpec.vowelA(0.5)
        // 取 1/4 秒之后的一帧：起音的瞬态已经过去了。
        val offset = minOf(
            GoldenVectorSpec.ANALYSIS_RATE / 4,
            signal.size - GoldenVectorSpec.LPC_FRAME,
        )
        return signal.copyOfRange(offset, offset + GoldenVectorSpec.LPC_FRAME)
    }

    /** LPC 系数（order=10 → 11 个）。 */
    private fun computeLpc(): DoubleArray {
        val lpc = LpcAnalyzer(sampleRate = GoldenVectorSpec.ANALYSIS_RATE)
        lpc.prepare(GoldenVectorSpec.LPC_FRAME)
        val frame = vowelFrame()
        lpc.analyze(frame, frame.size)
        return lpc.coefficients().map { it.toDouble() }.toDoubleArray()
    }

    /** 从同一帧提取的 F1 / F2 / F3（Hz）。 */
    private fun computeFormants(): DoubleArray {
        val lpc = LpcAnalyzer(sampleRate = GoldenVectorSpec.ANALYSIS_RATE)
        lpc.prepare(GoldenVectorSpec.LPC_FRAME)
        val frame = vowelFrame()
        lpc.analyze(frame, frame.size)
        val f = lpc.extractFormants()
        return doubleArrayOf(f.f1.toDouble(), f.f2.toDouble(), f.f3.toDouble())
    }

    /** 多项式根（按频率升序：频率 Hz 与带宽 Hz 交替）。 */
    private fun computeRoots(): DoubleArray {
        val lpc = LpcAnalyzer(sampleRate = GoldenVectorSpec.ANALYSIS_RATE)
        lpc.prepare(GoldenVectorSpec.LPC_FRAME)
        val frame = vowelFrame()
        lpc.analyze(frame, frame.size)
        val roots = lpc.extractFormantsByRoots()
        val out = DoubleArray(10)
        for (i in 0 until minOf(5, roots.size)) {
            out[i * 2] = roots[i].hz.toDouble()
            out[i * 2 + 1] = roots[i].bandwidthHz.toDouble()
        }
        return out
    }

    /** 1 kHz 纯音的 FFT 峰值幅度。 */
    private fun computeFft(): DoubleArray {
        val n = 512
        // 直接按样本数合成（按秒数算会差一个样本 —— 浮点误差）
        val re = FloatArray(n) { i ->
            val t = i.toDouble() / GoldenVectorSpec.ANALYSIS_RATE
            (0.5 * kotlin.math.sin(2.0 * kotlin.math.PI * 1000.0 * t)).toFloat()
        }
        val im = FloatArray(n)
        Fft(n).forward(re, im)
        var peak = 0.0
        for (k in 0 until n / 2) {
            val mag = sqrt((re[k] * re[k] + im[k] * im[k]).toDouble())
            if (mag > peak) peak = mag
        }
        return doubleArrayOf(peak)
    }

    /** 1 kHz 纯音在频谱图上的 dB（取 1 kHz 最近的 bin）。 */
    private fun computeSpectrum(): DoubleArray {
        val spec = Spectrogram(
            sampleRate = GoldenVectorSpec.ANALYSIS_RATE,
            fftSize = 256,
        )
        val input = GoldenVectorSpec.tone(1000.0, 0.2)
        // 窗的中心对齐到 offset —— offset 太小的话窗放不下，整列都是 -120
        val db = spec.analyze(input, 256 / 2, input.size)
        // bin 宽 = 11000/256 = 42.97 Hz → 1 kHz 在第 23 个 bin
        val bin = (1000.0 / (GoldenVectorSpec.ANALYSIS_RATE.toDouble() / 256.0)).toInt()
        return doubleArrayOf(db[bin].toDouble())
    }

    /** 16 kHz → 11 kHz 重采样：输出长度 + RMS。 */
    private fun computeResampler(): DoubleArray {
        val resampler = Resampler16kTo11k()
        val input = GoldenVectorSpec.tone(300.0, 0.5, GoldenVectorSpec.RESAMPLER_INPUT_RATE)
        val out = FloatArray(input.size)
        val n = resampler.process(input, input.size, out)
        var sumSq = 0.0
        for (i in 0 until n) sumSq += out[i] * out[i]
        return doubleArrayOf(n.toDouble(), sqrt(sumSq / maxOf(1, n)))
    }

    /** 两个数值的绝对差（给测试用）。 */
    fun absDiff(a: Double, b: Double): Double = abs(a - b)

    /** 供生成器写文件：把一个 double 写成 Kotlin 字面量（保证逐位可复现）。 */
    fun literal(v: Double): String = when {
        v.isNaN() -> "Double.NaN"
        v == Double.POSITIVE_INFINITY -> "Double.POSITIVE_INFINITY"
        v == Double.NEGATIVE_INFINITY -> "Double.NEGATIVE_INFINITY"
        else -> v.toString()
    }

    /** 供生成器打印：把一个用例的数值列表格式化成可读形式。 */
    fun format(values: DoubleArray): String =
        values.joinToString(", ") { it.toString() }
}
