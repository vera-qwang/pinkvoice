package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 人声增强（清晰度 EQ + 自动增益 + 软限幅）。
 *
 * 这些用例对应真机上的真实抱怨：**返听里的声音太小、听着发闷**。
 */
class VoiceEnhancerTest {

    private val rate = 48000

    /** 造一段正弦。 */
    private fun tone(freq: Float, seconds: Float, amplitude: Float = 0.1f): FloatArray {
        val n = (rate * seconds).toInt()
        val out = FloatArray(n)
        for (i in 0 until n) {
            val t = i.toFloat() / rate
            out[i] = amplitude * sin(2f * PI.toFloat() * freq * t)
        }
        return out
    }

    /** 一段 RMS（dBFS）。 */
    private fun rmsDb(a: FloatArray, from: Int = 0, to: Int = a.size): Float {
        var s = 0.0
        for (i in from until to) s += a[i].toDouble() * a[i]
        val rms = sqrt(s / (to - from)).toFloat()
        return 20f * log10(rms.toDouble()).toFloat()
    }

    /** 跑一遍处理，返回输出。 */
    private fun run(e: VoiceEnhancer, input: FloatArray): FloatArray {
        val out = FloatArray(input.size)
        e.process(input, input.size, out)
        return out
    }

    /**
     * 刚开监听时，增益要**快追**到目标。
     *
     * 增益从 1 起步，目标可能是好几倍。按平时的慢速度追，
     * 用户开口的第一个字就是小的 —— 而用户往往正好在这时候唱。
     */
    @Test
    fun gainAcquiresQuicklyAfterStart() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        // -40 dBFS 的安静人声：目标增益在 5 倍以上
        run(e, tone(200f, 0.2f, amplitude = 0.01f))
        assertTrue(
            e.currentGain() > 2.5f,
            "200 ms 内增益应该已经追上来，实际 ${e.currentGain()}",
        )
    }

    /** 但「平常」的跟踪仍然要慢 —— 不然增益会跟着音节抽动。 */
    @Test
    fun gainTracksSlowlyOnceAcquired() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        // 先让它追上目标
        run(e, tone(200f, 1f, amplitude = 0.01f))
        val acquired = e.currentGain()
        // 电平只变一点点（-40 → -42 dBFS），增益不该跟着大跳
        run(e, tone(200f, 0.05f, amplitude = 0.008f))
        val drift = kotlin.math.abs(e.currentGain() - acquired)
        assertTrue(
            drift < acquired * 0.15f,
            "电平只变一点点时增益不该大跳：$acquired → ${e.currentGain()}",
        )
    }

    /** 强度 0 时必须完全透明——一个样本都不许改。 */
    @Test
    fun strengthZeroIsTransparent() {
        val e = VoiceEnhancer(rate)
        val input = tone(200f, 0.1f, amplitude = 0.05f)
        val out = run(e, input)
        for (i in input.indices) {
            assertEquals(input[i], out[i], 1e-6f, "第 $i 个样本应该原样通过")
        }
    }

    /** 强度 0 时即使信号很大也不能改（旁路必须是真的旁路）。 */
    @Test
    fun strengthZeroIsTransparentEvenForLoudSignal() {
        val e = VoiceEnhancer(rate)
        val input = tone(200f, 0.1f, amplitude = 0.9f)
        val out = run(e, input)
        for (i in input.indices) {
            assertEquals(input[i], out[i], 1e-6f, "第 $i 个样本应该原样通过")
        }
    }

    /**
     * **核心诉求**：安静的人声要被自动提起来。
     *
     * 真机上的典型电平是 -40 dBFS 左右 —— 耳朵里几乎听不见。
     * 增强之后应该明显变响。
     */
    @Test
    fun quietVoiceGetsLouder() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        // -40 dBFS 的正弦（幅度 0.01）
        val input = tone(200f, 1.0f, amplitude = 0.01f)
        val out = run(e, input)
        val inDb = rmsDb(input, rate / 10)
        val outDb = rmsDb(out, rate / 10)
        assertTrue(
            outDb > inDb + 6f,
            "安静的人声应该被自动提起来：输入 ${inDb}dB → 输出 ${outDb}dB",
        )
    }

    /**
     * 响的声音**不能**被压小。
     *
     * 返听是"听见自己"——把已经够大的声音压下去会让人以为设备坏了。
     */
    @Test
    fun loudVoiceIsNotAttenuated() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        val input = tone(200f, 0.5f, amplitude = 0.5f)
        val out = run(e, input)
        val inDb = rmsDb(input, rate / 10)
        val outDb = rmsDb(out, rate / 10)
        assertTrue(
            outDb > inDb - 1.5f,
            "大信号不应该被压小：输入 ${inDb}dB → 输出 ${outDb}dB",
        )
    }

    /** 自动增益只补不降——增益倍数永远 ≥ 1。 */
    @Test
    fun gainNeverGoesBelowOne() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        // 先来一段很响的，再来一段很轻的
        run(e, tone(200f, 0.5f, amplitude = 0.8f))
        assertTrue(e.currentGain() >= 1f, "增益不能小于 1：${e.currentGain()}")
        run(e, tone(200f, 0.5f, amplitude = 0.01f))
        assertTrue(e.currentGain() >= 1f, "增益不能小于 1：${e.currentGain()}")
    }

    /**
     * 静音时增益**冻结**——不能自己爬上去。
     *
     * 这是 AGC 最典型的抽动：一段停顿里增益爬到上限，
     * 下一个字进来就"炸"一下。练歌的时候这种"哒"最烦人。
     */
    @Test
    fun silenceDoesNotPumpUpTheGain() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        run(e, FloatArray(rate))   // 1 秒静音
        assertTrue(
            e.currentGain() < 1.05f,
            "静音时增益应该保持不动，实际 ${e.currentGain()}",
        )
    }

    /**
     * 清晰度 EQ：3 kHz 要被抬起来，200 Hz 不受影响。
     *
     * 用**够响**的信号测 —— 响了自动增益就不介入了，
     * 这样量到的差异才是 EQ 本身造成的。
     */
    @Test
    fun presenceBandIsBoosted() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        val amp = 0.2f
        val high = run(e, tone(3000f, 0.5f, amplitude = amp))
        val low = run(e, tone(200f, 0.5f, amplitude = amp))
        val skip = rate / 10
        val boostDb = rmsDb(high, skip) - rmsDb(low, skip)
        assertTrue(
            boostDb > 4f && boostDb < 8f,
            "3 kHz 应该比 200 Hz 高 6 dB 左右，实际 $boostDb dB",
        )
    }

    /** EQ 的提升量要跟着强度走：强度 0.5 → 约 3 dB。 */
    @Test
    fun presenceBoostScalesWithStrength() {
        val e = VoiceEnhancer(rate)
        e.strength = 0.5f
        val amp = 0.2f
        val high = run(e, tone(3000f, 0.5f, amplitude = amp))
        val low = run(e, tone(200f, 0.5f, amplitude = amp))
        val skip = rate / 10
        val boostDb = rmsDb(high, skip) - rmsDb(low, skip)
        assertTrue(
            boostDb > 1.5f && boostDb < 5f,
            "强度 0.5 时 3 kHz 应该比 200 Hz 高约 3 dB，实际 $boostDb dB",
        )
    }

    /** 输出不能越界——软限幅必须把峰值压在 ±1 以内。 */
    @Test
    fun outputStaysInRange() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        // 满量程方波：最狠的输入
        val input = FloatArray(rate) { if (it % 2 == 0) 1f else -1f }
        val out = run(e, input)
        var peak = 0f
        for (v in out) {
            peak = maxOf(peak, abs(v))
            assertTrue(v >= -1.0001f && v <= 1.0001f, "输出越界：$v")
        }
        assertTrue(peak <= 1.0001f, "峰值越界：$peak")
    }

    /** 满量程也不许出现"折返"（正数翻成负数那种硬削波的破音）。 */
    @Test
    fun limiterDoesNotWrapAround() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        val input = FloatArray(rate) { if (it % 2 == 0) 1f else -1f }
        val out = run(e, input)
        // 限幅之后波形仍然要保持原来的正负号
        for (i in input.indices) {
            if (input[i] > 0f) {
                assertTrue(out[i] >= 0f, "第 $i 个样本翻成了负数：${out[i]}")
            } else if (input[i] < 0f) {
                assertTrue(out[i] <= 0f, "第 $i 个样本翻成了正数：${out[i]}")
            }
        }
    }

    /** 软限幅必须是连续的——不能出现硬削波那种"平台 + 折角"。 */
    @Test
    fun limiterIsMonotonicAndSmooth() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        // 斜坡：0 → 1.5，限幅之后必须仍然单调不减
        val n = rate / 10
        val input = FloatArray(n) { (it.toFloat() / n) * 1.5f }
        val out = run(e, input)
        for (i in 1 until n) {
            assertTrue(
                out[i] >= out[i - 1] - 1e-5f,
                "限幅之后必须还是单调的：第 $i 个样本 ${out[i]} < ${out[i - 1]}",
            )
        }
    }

    /** 强度变化要立刻生效（UI 拖滑块时不能有延迟）。 */
    @Test
    fun strengthChangeTakesEffectImmediately() {
        val e = VoiceEnhancer(rate)
        e.strength = 0f
        assertEquals(false, e.currentParams().enabled)
        e.strength = 0.5f
        val p = e.currentParams()
        assertEquals(true, p.enabled)
        assertEquals(
            VoiceEnhancer.MAX_PRESENCE_DB * 0.5f, p.presenceDb, 0.01f,
        )
        // 最大提升量也要跟着强度走
        assertEquals(
            VoiceEnhancer.dbToLinear(VoiceEnhancer.MAX_BOOST_DB * 0.5f),
            p.maxGain,
            0.01f,
        )
    }

    /** 强度被夹在 0..1（UI 传了越界的值也不能出事）。 */
    @Test
    fun strengthIsClamped() {
        val e = VoiceEnhancer(rate)
        e.strength = 5f
        assertEquals(1f, e.strength, 1e-6f)
        e.strength = -1f
        assertEquals(0f, e.strength, 1e-6f)
    }

    /** 停止监听后重新开始，上一段的残留不能影响下一段。 */
    @Test
    fun resetClearsState() {
        val e = VoiceEnhancer(rate)
        e.strength = 1f
        run(e, tone(200f, 0.5f, amplitude = 0.01f))
        assertTrue(e.currentGain() > 1.5f, "处理安静信号之后增益应该上去了")
        e.reset()
        assertEquals(1f, e.currentGain(), 1e-6f, "reset 之后增益应该回到 1")
    }

    /** 原地处理（input === output）必须和分开处理结果一样。 */
    @Test
    fun inPlaceProcessingMatchesCopy() {
        val e1 = VoiceEnhancer(rate)
        val e2 = VoiceEnhancer(rate)
        e1.strength = 1f
        e2.strength = 1f
        val input = tone(300f, 0.3f, amplitude = 0.05f)
        val copied = run(e1, input)
        val inPlace = input.copyOf()
        e2.process(inPlace, inPlace.size, inPlace)
        for (i in copied.indices) {
            assertEquals(copied[i], inPlace[i], 1e-6f, "第 $i 个样本不一致")
        }
    }
}
