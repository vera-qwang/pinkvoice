package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 100 Hz 陷波：去掉工频嗡声，但不能影响正常音高检测。
 *
 * 背景见 `PitchPipeline.humNotch` —— iOS 每句话开头闪 G2 的根因就是
 * 那 100 Hz 嗡声（Android 的采集源自带高通，没这个问题）。
 */
class HumNotchTest {

    private val rate = 48_000

    private fun tone(hz: Double, seconds: Double, amp: Float = 0.3f): FloatArray {
        val n = (rate * seconds).toInt()
        return FloatArray(n) { i ->
            (amp * sin(2 * PI * hz * i / rate)).toFloat()
        }
    }

    /** 纯 100 Hz 嗡声应该被明显压低（至少 10 dB）。 */
    @Test
    fun notchAttenuatesMainsHum() {
        val buf = tone(100.0, 0.5)
        val before = rms(buf, buf.size)
        val notch = BiquadNotch(rate, centerHz = 100.0, q = 8.0)
        notch.process(buf, buf.size)
        // 跳过前 100 ms 的滤波器收敛段。
        val after = rms(buf.copyOfRange(rate / 10, buf.size), buf.size - rate / 10)
        val db = 20 * kotlin.math.log10((after / before).toDouble())
        assertTrue(db < -10, "100 Hz 应被压低至少 10 dB，实测 $db dB")
    }

    /** 400 Hz（远离陷波）几乎不受影响。 */
    @Test
    fun notchLeavesOtherFrequenciesAlone() {
        val buf = tone(400.0, 0.5)
        val before = rms(buf.copyOfRange(rate / 10, buf.size), buf.size - rate / 10)
        BiquadNotch(rate, centerHz = 100.0, q = 8.0).process(buf, buf.size)
        val after = rms(buf.copyOfRange(rate / 10, buf.size), buf.size - rate / 10)
        val db = 20 * kotlin.math.log10((after / before).toDouble())
        assertTrue(db > -0.5, "400 Hz 不该被削，实测 $db dB")
    }

    /**
     * 带谐波的人声（98 Hz 基频 + 2/3/4 次谐波）经陷波后，
     * **基频周期仍然能被检出**。
     */
    @Test
    fun voiceWithHarmonicsIsStillDetected() {
        val n = rate
        val f0 = 98.0
        val buf = FloatArray(n) { i ->
            val t = i.toDouble() / rate
            (0.2 * sin(2 * PI * f0 * t) +
                0.15 * sin(2 * PI * f0 * 2 * t) +
                0.1 * sin(2 * PI * f0 * 3 * t) +
                0.05 * sin(2 * PI * f0 * 4 * t)).toFloat()
        }
        BiquadNotch(rate, centerHz = 100.0, q = 8.0).process(buf, n)

        val decimator = FirDecimator(decimation = 3, cutOffRatio = 6800.0 / rate)
        val analysis = FloatArray(rate / 3)
        val m = decimator.process(buf, n, analysis)
        val detector = YinPitchDetector(sampleRate = 16_000)
        var lastHz = 0f
        var lastClarity = 0f
        detector.process(analysis, m) { hz, clarity, _ ->
            if (hz > 0f) { lastHz = hz; lastClarity = clarity }
        }
        assertTrue(
            kotlin.math.abs(lastHz - 98f) < 3f,
            "陷波后仍应检出 98 Hz 基频，实测 $lastHz"
        )
        assertTrue(lastClarity >= 0.3f, "清晰度应仍可用，实测 $lastClarity")
    }

    private fun rms(buf: FloatArray, count: Int): Float {
        var sum = 0.0
        for (i in 0 until count) sum += buf[i].toDouble() * buf[i]
        return kotlin.math.sqrt(sum / count).toFloat()
    }
}
