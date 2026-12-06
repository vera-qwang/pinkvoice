package com.vera.pinkvoice.audio

/**
 * 黄金向量的期望值 —— **自动生成，不要手改**。
 *
 * 生成器：`core/audio/src/androidUnitTest/.../GoldenVectorGenerator.kt`
 * 用法见那个文件的注释。
 *
 * 这些值是 **JVM** 上算出来的；iOS 侧跑 `GoldenVectorTest` 时
 * 会重算一遍并与它们比对（容差见 `GoldenVectorCases.toleranceFor`）。
 */
object GoldenVectorData {

    /** 用例名 -> 期望值（按顺序）。 */
    val values: Map<String, DoubleArray> = mapOf(
        // YIN 在 220 Hz 纯音上的检出频率（Hz）
        "pitch_220hz" to doubleArrayOf(
            220.0437675924862,
        ),
        // YIN 在 131 Hz 纯音上的检出频率（Hz）
        "pitch_131hz" to doubleArrayOf(
            131.00915078555838,
        ),
        // 元音 /a/ 那一帧的 LPC 系数（order=10 → 11 个）
        "lpc_vowel_a" to doubleArrayOf(
            1.0,
            -0.6569818258285522,
            0.3164826035499573,
            -0.04649626463651657,
            -0.0065691787749528885,
            0.19537289440631866,
            0.24894754588603973,
            0.12434409558773041,
            -0.034362148493528366,
            -0.1688423752784729,
            0.24620069563388824,
        ),
        // 同一帧的 F1 / F2 / F3（Hz）
        "formants_vowel_a" to doubleArrayOf(
            830.2565307617188,
            1206.836669921875,
            2543.408935546875,
        ),
        // 同一帧的前 5 个根：频率 Hz 与带宽 Hz 交替
        "roots_vowel_a" to doubleArrayOf(
            830.2565307617188,
            132.54701232910156,
            1206.836669921875,
            425.9850769042969,
            2543.408935546875,
            66.98143768310547,
            3678.121337890625,
            282.3402404785156,
            4895.71533203125,
            319.04705810546875,
        ),
        // 1 kHz 纯音的 FFT 峰值幅度
        "fft_1khz" to doubleArrayOf(
            88.28663423846358,
        ),
        // 1 kHz 纯音在频谱图上的 dB
        "spectrum_1khz" to doubleArrayOf(
            -51.651832580566406,
        ),
        // 16 kHz → 11 kHz 重采样：输出样本数 + RMS
        "resampler_16k_11k" to doubleArrayOf(
            5500.0,
            0.36024964627353373,
        ),
    )
}
