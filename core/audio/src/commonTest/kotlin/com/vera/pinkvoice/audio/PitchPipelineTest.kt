package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * `PitchPipeline` 端到端：**采集域进、分析域出**。
 *
 * ## 为什么单独测这个
 *
 * 核心里其他用例测的是「已经降到 16 kHz 之后」的算法
 * （`YinPitchDetector` / `FirDecimator` 各自有测试），
 * 但**串起来**这一步以前没有用例 —— 而它恰恰是最容易搞错的一步：
 *
 * 采集域是 48 kHz，要先过 `FirDecimator` 降到 16 kHz 再送 YIN。
 * 如果抽取比配错、或者调用方误以为 `submit` 收的是分析域数据，
 * 结果不是崩溃，而是**音高整体偏高偏低** —— 界面上看起来像「算法不准」。
 *
 * iOS 侧那个 Swift 冒烟测试就踩过这个坑：它用 11 kHz 造正弦波，
 * 却告诉桥「采集率 48000」，于是 220 Hz 被算成 480 Hz。
 * 把这条路径的断言放到共享核心里之后，两边都有保障。
 */
class PitchPipelineTest {

    /** 造一个纯音。采样率必须和送进 `PitchPipeline` 的那个一致。 */
    private fun tone(hz: Double, seconds: Double, sampleRate: Int): FloatArray {
        val n = (seconds * sampleRate).toInt()
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            (0.5 * sin(2.0 * PI * hz * t)).toFloat()
        }
    }

    /**
     * 采集域喂 48 kHz 的 220 Hz，分析域应该还是 220 Hz。
     *
     * 「还是」这两个字是关键：抽取只降采样率，不改变音高。
     * 如果这里算出 660（= 220 × 3），说明抽取被重复做了一次；
     * 算出 73 Hz 说明方向反了。
     */
    @Test
    fun decimationKeepsTheFundamental() {
        val pipeline = PitchPipeline(captureRate = 48000, analysisRate = 16000)
        val samples = tone(hz = 220.0, seconds = 1.0, sampleRate = 48000)

        // 按 20 ms 一块喂（960 个采集域样本），模拟真实的回调粒度。
        val block = 960
        var timeNs = 0L
        var lastHz = 0f
        var lastClarity = 0f
        var start = 0
        while (start < samples.size) {
            val end = minOf(start + block, samples.size)
            val piece = samples.copyOfRange(start, end)
            timeNs += piece.size.toLong() * 1_000_000_000L / 48_000L
            pipeline.process(piece, piece.size, timeNs)
            lastHz = pipeline.lastHz
            lastClarity = pipeline.lastClarity
            start = end
        }

        assertTrue(lastClarity > 0.5f, "应该是有把握的检测，clarity = $lastClarity")
        assertTrue(
            abs(lastHz - 220f) < 8f,
            "220 Hz 的输入应该检出 220 Hz 附近，实际 $lastHz",
        )
    }

    /**
     * 高一点、低一点的两个音也应该对。
     *
     * 只测一个频率的话，「整体偏移一个固定比例」这种错误测不出来 ——
     * 两头的偏差方向一致才能说明**只是比例错了**，而不是个别情况。
     */
    @Test
    fun decimationKeepsHighAndLowVoices() {
        for (expected in listOf(110.0, 330.0)) {
            val pipeline = PitchPipeline(captureRate = 48000, analysisRate = 16000)
            val samples = tone(hz = expected, seconds = 1.0, sampleRate = 48000)
            val block = 960
            var timeNs = 0L
            var lastHz = 0f
            var start = 0
            while (start < samples.size) {
                val end = minOf(start + block, samples.size)
                val piece = samples.copyOfRange(start, end)
                timeNs += piece.size.toLong() * 1_000_000_000L / 48_000L
                pipeline.process(piece, piece.size, timeNs)
                lastHz = pipeline.lastHz
                start = end
            }
            assertTrue(
                abs(lastHz - expected) < expected * 0.06,
                "$expected Hz 的输入应该检出 $expected Hz 附近，实际 $lastHz",
            )
        }
    }
}
