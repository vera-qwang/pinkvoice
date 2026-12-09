package com.vera.pinkvoice.audio

import java.io.File
import kotlin.math.ln
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 低音区的基频检测（**真实人声**降速得到）。
 *
 * ## 为什么用「真实录音降速」而不是合成正弦
 *
 * 合成正弦只有一个频率，没有谐波、没有颤音、没有气声 ——
 * 检测器在它面前表现好，不代表在真人嗓子面前表现好。
 *
 * 把仓库里那 5 段真机录音**按比例放慢**（线性重采样），
 * 基频就跟着降下来，而音色、谐波结构、颤音全都还在。
 * 这是能离线复现「低音区人声」的最真实办法。
 *
 * ## 钉住的是什么
 *
 * 用户的反馈：「D2 及以下的音阶似乎无法正确识别，在画面上会导致曲线变乱」。
 *
 * 根因在检测器的下限：原来是 75 Hz，而 D2（73.42 Hz）的周期是
 * 218 个采样点，搜索范围只到 `16000 / 75 = 213` —— 差 5 个点。
 * 于是检测器只能在范围边缘凑合，曲线钉在 75 Hz 不动。
 */
class LowVoiceDetectionTest {

    private val analysisRate = 16000

    /** 仓库根目录下的真机录音（48 kHz）。 */
    private val realRecordings = listOf("test.wav", "e.wav", "i.wav", "o.wav", "u.wav")

    /**
     * 降速后的基频必须**准确**（±30 cent），不能是"贴着下限的错值"。
     *
     * 降速 2.1 倍时基频落在 65–80 Hz —— 那正是原来坏的区间。
     */
    @Test
    fun slowedDownRealVoicesKeepTheirPitch() {
        var checked = 0
        val report = StringBuilder()
        for (name in realRecordings) {
            val wav = locate(name) ?: continue
            val base = to16k(decode48k(wav))
            val f0 = medianF0(base) ?: continue
            // 降速倍率：让基频落到低音区
            for (ratio in listOf(1.9, 2.1)) {
                val slowed = resample(base, 1.0 / ratio)
                val expect = f0 / ratio
                val got = medianF0(slowed) ?: 0f
                val cents = if (got > 0f) 1200 * ln((got / expect).toDouble()) / ln(2.0) else 0.0
                report.append(
                    "$name 基频${f0.toInt()}Hz 降${ratio}x：期望${expect.toInt()}Hz，" +
                        "实测${got.toInt()}Hz（${cents.toInt()} cent）\n",
                )
                assertTrue(
                    "$name 降速 $ratio 倍后基高应该准确（期望 ${expect.toInt()} Hz，" +
                        "实测 ${got.toInt()} Hz，偏差 ${cents.toInt()} cent）",
                    got > 0f && kotlin.math.abs(cents) < 30.0,
                )
            }
            checked++
        }
        assumeTrue("本地没有录音文件，跳过", checked > 0)
        println("[低音检测] 真实录音降速后的基频:\n$report")
    }

    /**
     * 原来的下限（75 Hz）会把低音**钉在 75 Hz**。
     *
     * 这条用例把那个症状直接写下来：降速到 72 Hz 附近时，
     * 检测结果必须跟着降下去，而不是卡在 75 Hz。
     */
    @Test
    fun lowNotesAreNotClampedAtTheOldLimit() {
        val wav = locate("test.wav") ?: return
        val base = to16k(decode48k(wav))
        val f0 = medianF0(base) ?: return
        // 降到 ~72 Hz（D2 附近）
        val slowed = resample(base, 1.0 / (f0 / 72f))
        val got = medianF0(slowed) ?: 0f
        assertTrue(
            "低音应该跟着降下去，不能钉在旧下限 75 Hz（实测 ${got.toInt()} Hz）",
            got > 0f && got < 74f,
        )
    }

    /** 中位基频（Hz）。取不到返回 null。 */
    private fun medianF0(samples: FloatArray): Float? {
        val detector = YinPitchDetector(sampleRate = analysisRate)
        val hz = ArrayList<Float>()
        detector.process(samples, samples.size) { f, clarity, _ ->
            if (f > 0f && clarity >= 0.5f) hz.add(f)
        }
        if (hz.isEmpty()) return null
        hz.sort()
        return hz[hz.size / 2]
    }

    /**
     * 线性重采样：`step > 1` 变慢（基频变低），`step < 1` 变快。
     *
     * 输出第 i 个点取源的第 `i * step` 个点。
     */
    private fun resample(samples: FloatArray, step: Double): FloatArray {
        val n = (samples.size / step).toInt()
        val out = FloatArray(n)
        for (i in 0 until n) {
            val x = i * step
            val i0 = x.toInt()
            val i1 = minOf(i0 + 1, samples.size - 1)
            val f = (x - i0).toFloat()
            out[i] = samples[i0] * (1f - f) + samples[i1] * f
        }
        return out
    }

    /** 降到 16 kHz 分析域（用 App 自己的抽取器）。 */
    private fun to16k(samples: FloatArray): FloatArray {
        val dec = FirDecimator(decimation = 3, cutOffRatio = 6800.0 / 48000.0)
        val out = FloatArray(samples.size / 3 + 16)
        val m = dec.process(samples, samples.size, out)
        return out.copyOf(m)
    }

    private fun locate(name: String): File? {
        var dir: File? = File(".").absoluteFile
        repeat(4) {
            val d = dir ?: return null
            val f = File(d, name)
            if (f.exists()) return f
            dir = d.parentFile
        }
        return null
    }

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    /** 读 48 kHz 的 16-bit PCM WAV。 */
    private fun decode48k(file: File): FloatArray {
        val bytes = file.readBytes()
        require(bytes.size > 44) { "WAV 太短" }
        var pos = 12
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val sz = le32(bytes, pos + 4)
            if (id == "data") {
                dataOff = pos + 8
                dataLen = sz
                break
            }
            pos += 8 + sz + (sz and 1)
        }
        require(dataOff > 0) { "WAV 里没有 data 块" }
        val n = minOf(dataLen, bytes.size - dataOff) / 2
        val raw = FloatArray(n)
        for (i in 0 until n) {
            val lo = bytes[dataOff + i * 2].toInt() and 0xFF
            val hi = bytes[dataOff + i * 2 + 1].toInt()
            raw[i] = ((hi shl 8) or lo).toShort() / 32768f
        }
        return raw
    }
}
