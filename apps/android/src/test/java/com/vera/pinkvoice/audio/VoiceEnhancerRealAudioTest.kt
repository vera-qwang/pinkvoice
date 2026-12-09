package com.vera.pinkvoice.audio

import java.io.File
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 人声增强在**真机录音**上的回归测试。
 *
 * ## 为什么要有这一组
 *
 * 真机录下来的电平是 **-45 dBFS 左右**（仓库根目录那 5 段录音就是证据）——
 * 这正是用户说「返听的声音很小」的根源。
 * 合成信号测不出这件事：正弦波的电平是自己定的，想多小有多小。
 *
 * 这一组测试盯三件事：
 *
 * 1. **人声确实变响了**（核心诉求）；
 * 2. **不破音**（增益不能把峰值推出满量程）；
 * 3. **音高不变**（增强只该改音色和音量，绝不能动基频——
 *    这是个练音准的 App，基频被改了就全错了）。
 */
class VoiceEnhancerRealAudioTest {

    private val rate = 48000

    /** 仓库根目录下的真机录音（48 kHz）。 */
    private val realRecordings = listOf("test.wav", "e.wav", "i.wav", "o.wav", "u.wav")

    @Test
    fun voiceGetsLouderOnRealRecordings() {
        var checked = 0
        val report = StringBuilder()
        for (name in realRecordings) {
            val wav = locate(name) ?: continue
            val input = decode48k(wav)
            val enhancer = VoiceEnhancer(rate).also { it.strength = 0.5f }
            val output = FloatArray(input.size)
            enhancer.process(input, input.size, output)

            val inDb = rmsDb(input)
            val outDb = rmsDb(output)
            report.append(
                "%s: %.1f dBFS → %.1f dBFS (+%.1f dB)\n".format(
                    name, inDb, outDb, outDb - inDb,
                ),
            )
            assertTrue(
                "人声应该明显变响（$name：$inDb → $outDb dBFS）",
                outDb > inDb + 4f,
            )
            checked++
        }
        assumeTrue("本地没有录音文件，跳过", checked > 0)
        println("[人声增强] 真实录音上的音量变化:\n$report")
    }

    @Test
    fun noClippingOnRealRecordings() {
        var checked = 0
        for (name in realRecordings) {
            val wav = locate(name) ?: continue
            val input = decode48k(wav)
            for (strength in listOf(0.5f, 1f)) {
                val enhancer = VoiceEnhancer(rate).also { it.strength = strength }
                val output = FloatArray(input.size)
                enhancer.process(input, input.size, output)
                var peak = 0f
                for (v in output) {
                    peak = maxOf(peak, abs(v))
                    assertTrue(
                        "$name（强度 $strength）：输出越界 $v",
                        v >= -1.0001f && v <= 1.0001f,
                    )
                }
                assertTrue("$name：峰值不能越界 $peak", peak <= 1.0001f)
            }
            checked++
        }
        assumeTrue("本地没有录音文件，跳过", checked > 0)
    }

    /**
     * 增强**不能改变音高**。
     *
     * 这是个练音准的 App：耳朵里听到的基频必须是真的，
     * 否则用户照着耳朵练，练出来的音准是错的。
     *
     * 增强器里的三样东西都不该动基频：
     * - 清晰度 EQ：3 kHz 的峰值，远离基频；
     * - 自动增益：纯线性；
     * - 软限幅：只在 0.8 以上才动手（真机录音的峰值远低于此）。
     */
    @Test
    fun pitchIsUnchangedOnRealRecordings() {
        var checked = 0
        val report = StringBuilder()
        for (name in realRecordings) {
            val wav = locate(name) ?: continue
            val input = decode48k(wav)
            val enhancer = VoiceEnhancer(rate).also { it.strength = 1f }
            val output = FloatArray(input.size)
            enhancer.process(input, input.size, output)

            val before = medianF0(input)
            val after = medianF0(output)
            report.append("$name: $before Hz → $after Hz\n")
            assertTrue(
                "$name：音高不该变（$before → $after Hz）",
                before > 0f && after > 0f && abs(after - before) < 1.0f,
            )
            checked++
        }
        assumeTrue("本地没有录音文件，跳过", checked > 0)
        println("[人声增强] 真实录音上的音高:\n$report")
    }

    /** 中位基频（Hz）。取不到就返回 0。 */
    private fun medianF0(samples: FloatArray): Float {
        // 48 kHz → 16 kHz：用 **App 自己的**抽取器，
        // 保证测的是真机上的那条链路。
        val dec = FirDecimator(decimation = 3, cutOffRatio = 6800.0 / 48000.0)
        val raw = FloatArray(samples.size / 3 + 16)
        val m = dec.process(samples, samples.size, raw)
        val analysis = raw.copyOf(m)

        val detector = YinPitchDetector(sampleRate = 16000)
        val hz = ArrayList<Float>()
        detector.process(analysis, analysis.size) { f, clarity, _ ->
            if (f > 0f && clarity >= 0.5f) hz.add(f)
        }
        if (hz.isEmpty()) return 0f
        hz.sort()
        return hz[hz.size / 2]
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

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun rmsDb(a: FloatArray): Float {
        var s = 0.0
        for (v in a) s += v.toDouble() * v
        val rms = sqrt(s / a.size).toFloat()
        return 20f * log10(rms.toDouble()).toFloat()
    }
}
