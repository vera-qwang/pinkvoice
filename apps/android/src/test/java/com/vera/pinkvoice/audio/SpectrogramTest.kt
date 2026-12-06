package com.vera.pinkvoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * FFT 和频谱图。
 */
class SpectrogramTest {

    // ---------- FFT ----------

    @Test
    fun fftFindsTheFrequencyOfAPureTone() {
        val n = 256
        val rate = 11000
        // 频点 k = 20 → 20 × 11000/256 = 859.4 Hz
        val k = 20
        val f0 = k.toDouble() * rate / n
        val re = FloatArray(n)
        val im = FloatArray(n)
        for (i in 0 until n) re[i] = sin(2 * PI * f0 * i / rate).toFloat()

        val fft = Fft(n)
        fft.forward(re, im)

        val mags = FloatArray(n / 2 + 1)
        fft.magnitudes(re, im, mags)

        var peak = 0
        for (i in 1 until mags.size) if (mags[i] > mags[peak]) peak = i
        assertEquals("峰值应该在第 $k 个频点", k, peak)

        // 峰值应该远大于其他所有频点
        val second = mags.filterIndexed { i, v -> i != peak }.max()
        assertTrue("主峰应比次峰大 100 倍以上", mags[peak] > second * 100)
    }

    @Test
    fun fftPreservesTotalEnergy() {
        // Parseval 定理：sum|x|² == (1/N) · sum|X|²
        val n = 128
        val rng = java.util.Random(42)
        val re = FloatArray(n) { rng.nextFloat() * 2 - 1 }
        val im = FloatArray(n)
        val before = re.sumOf { (it * it).toDouble() }

        Fft(n).forward(re, im)
        val after = (0 until n).sumOf { (re[it] * re[it] + im[it] * im[it]).toDouble() } / n
        assertEquals("能量应守恒", before, after, before * 1e-4)
    }

    @Test
    fun fftOfConstantSignalHasAllEnergyInDc() {
        val n = 64
        val re = FloatArray(n) { 1f }
        val im = FloatArray(n)
        Fft(n).forward(re, im)
        assertEquals("直流分量 = N × 幅度", (n).toDouble(), re[0].toDouble(), 1e-3)
        for (k in 1 until n / 2) {
            assertTrue("第 $k 个频点应该接近 0", abs(re[k]) < 1e-3 && abs(im[k]) < 1e-3)
        }
    }

    @Test
    fun fftRejectsNonPowerOfTwo() {
        var threw = false
        try {
            Fft(100)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue("非 2 的幂应该报错", threw)
    }

    // ---------- 频谱 ----------

    @Test
    fun spectrogramLocatesToneInTheRightBin() {
        val rate = 11000
        val size = 256
        val sp = Spectrogram(sampleRate = rate, fftSize = size, maxHz = 5000f)

        // 1000 Hz 落在第 round(1000 × 256/11000) = 23 个频点
        val f0 = 1000.0
        val samples = FloatArray(size) { sin(2 * PI * f0 * it / rate).toFloat() }

        val db = sp.analyze(samples, offset = size / 2, count = samples.size)
        var peak = 0
        for (k in 1 until db.size) if (db[k] > db[peak]) peak = k
        assertEquals("峰值应该在 1000 Hz 对应的频点", 23, peak)

        // 频率换算回去
        val hz = peak * rate.toDouble() / size
        assertEquals("峰值频率应接近 1000 Hz", 1000.0, hz, 60.0)
    }

    @Test
    fun spectrogramIsSilentForZeroInput() {
        val sp = Spectrogram(sampleRate = 11000, fftSize = 256, maxHz = 5000f)
        val db = sp.analyze(FloatArray(256), offset = 128, count = 256)
        assertTrue("全零输入应该全是 -120 dB", db.all { it <= -119f })
    }

    @Test
    fun grayMappingIsMonotonic() {
        val rate = 11000
        val size = 256
        val sp = Spectrogram(sampleRate = rate, fftSize = size, maxHz = 5000f)

        // 先喂一个信号，让全局峰值建立起来
        val tone = FloatArray(size) { sin(2 * PI * 1000.0 * it / rate).toFloat() }
        sp.analyze(tone, offset = size / 2, count = size)
        val peak = sp.currentPeak

        // 从「比峰值低 70 dB」到「峰值」铺一遍
        val db = FloatArray(sp.bins) { peak - 70f + it.toFloat() }
        val out = IntArray(sp.bins)
        sp.toGray(db, out)
        for (i in 1 until out.size) {
            assertTrue("灰度应随 dB 单调增加", out[i] >= out[i - 1])
        }
        assertEquals("最低应该是 0", 0, out[0])
        assertEquals("最高应该是 255", 255, out[out.size - 1])
    }

    @Test
    fun spectrogramHandlesWindowOutOfRange() {
        val sp = Spectrogram(sampleRate = 11000, fftSize = 256, maxHz = 5000f)
        // 中心太靠前，窗放不下
        val db = sp.analyze(FloatArray(256), offset = 10, count = 256)
        assertTrue("放不下就该返回静音", db.all { it <= -119f })
    }
}
