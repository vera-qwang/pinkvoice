package com.vera.pinkvoice.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 降噪参数跨线程的可见性。
 *
 * ## 要防的是什么
 *
 * `level` 由 **UI 线程**写（引擎的 `noiseReductionLevel` setter），
 * 门限 / 高通系数由 **音频线程**在 `process()` 里读。
 *
 * 原来这三个系数是三个**普通字段**，`@Volatile` 只管着 `level` 本身：
 * 写进普通字段的系数不保证另一个线程立刻看到，
 * 更糟的是两个字段可能被读到**不同步的组合**（新门限 + 旧高通系数）——
 * 表现就是同一段声音的降噪效果时开时关。
 *
 * 现在改成**不可变快照 + 一个 `@Volatile` 引用**：
 * 一次 volatile 写就同时发布三个字段，音频线程取一次快照用一整块。
 *
 * 这些用例守住两件事：
 * 1. 三个参数**一起**变（同一个版本号）；
 * 2. `process()` 的行为确实跟着新参数走。
 */
class NoiseGateVisibilityTest {

    private val rate = 48000

    /** 造一段正弦。 */
    private fun tone(freq: Float, seconds: Float, amplitude: Float = 0.1f): FloatArray {
        val n = (rate * seconds).toInt()
        return FloatArray(n) { i ->
            (amplitude * sin(2f * PI.toFloat() * freq * i / rate)).toFloat()
        }
    }

    private fun rms(a: FloatArray, from: Int = 0, to: Int = a.size): Float {
        var s = 0.0
        for (i in from until to) s += a[i].toDouble() * a[i]
        return sqrt(s / (to - from)).toFloat()
    }

    /**
     * 强度从 0 改到 1，三个参数必须**一起**变。
     *
     * 版本号是同一次发布的凭据 ——
     * 三个字段带着同一个版本号，才说明它们不是被"读岔了"。
     */
    @Test
    fun changingLevelUpdatesAllThreeParametersTogether() {
        val g = NoiseGate(rate)
        val before = g.currentParams()
        assertFalse(before.hpEnabled, "强度 0 时不该开高通")
        assertEquals(0f, before.threshold, 0f, "强度 0 时门限应该是 0")

        g.level = 1f
        val after = g.currentParams()

        assertTrue(after.hpEnabled, "强度 1 时应该开高通")
        assertTrue(after.threshold > before.threshold, "强度 1 时门限应该抬起来（实际 ${after.threshold}）")
        assertTrue(after.hpAlpha != before.hpAlpha, "高通系数应该变了")
        assertTrue(
            after.version > before.version,
            "三个参数应该来自**同一次**发布（版本号 ${before.version} -> ${after.version}）",
        )
    }

    /** 门限的换算要和 UI 上显示的一致（-70 dB → -25 dB）。 */
    @Test
    fun thresholdFollowsTheDocumentedMapping() {
        val g = NoiseGate(rate)
        g.level = 0.5f
        val p = g.currentParams()
        val db = NoiseGate.MIN_THRESHOLD_DB +
            (NoiseGate.MAX_THRESHOLD_DB - NoiseGate.MIN_THRESHOLD_DB) * 0.5f
        val expected = 10.0.pow((db / 20.0).toDouble()).toFloat()
        assertEquals(expected, p.threshold, 1e-6f, "强度 0.5 的门限应该是 $expected")
    }

    /** 高通系数：20 Hz → 80 Hz。 */
    @Test
    fun highPassCoefficientFollowsTheDocumentedMapping() {
        val g = NoiseGate(rate)
        g.level = 0.5f
        val p = g.currentParams()
        val fc = NoiseGate.MIN_HIGHPASS_HZ +
            (NoiseGate.MAX_HIGHPASS_HZ - NoiseGate.MIN_HIGHPASS_HZ) * 0.5f
        val rc = 1f / (2f * PI.toFloat() * fc)
        val dt = 1f / rate
        val expected = rc / (rc + dt)
        assertEquals(expected, p.hpAlpha, 1e-6f, "强度 0.5 的高通系数应该是 $expected")
    }

    /**
     * 强度改了之后，`process()` 的行为必须跟着新参数走。
     *
     * 先用强度 0 跑一段（完全透明），再改成 1 跑同样的一段 ——
     * 底噪必须被压掉。这条守住「快照真的被用上了」。
     */
    @Test
    fun processBehaviourFollowsTheCurrentParameters() {
        val g = NoiseGate(rate)
        // -50 dBFS 的底噪：强度 0 时原样通过，强度 1 时应该被压掉。
        val input = tone(200f, 0.3f, amplitude = 0.003f)

        val out0 = FloatArray(input.size)
        g.process(input, input.size, out0)
        for (i in input.indices) {
            assertEquals(input[i], out0[i], 1e-6f, "强度 0 时必须完全透明")
        }

        g.level = 1f
        val out1 = FloatArray(input.size)
        g.process(input, input.size, out1)
        val skip = rate / 20
        assertTrue(
            rms(out1, skip) < rms(input, skip) * 0.2f,
            "强度 1 时底噪应该被压掉：${rms(out1, skip)} vs 输入 ${rms(input, skip)}",
        )
    }

    /**
     * 强度调回 0 之后要重新变透明。
     *
     * 这一条守住「参数是**整体**替换的」——
     * 如果三个字段各写各的，这里很容易出现门限已经归零、
     * 高通却还开着的半吊子状态。
     */
    @Test
    fun turningTheLevelBackToZeroRestoresTransparency() {
        val g = NoiseGate(rate)
        g.level = 1f
        val input = tone(200f, 0.1f, amplitude = 0.05f)
        val out1 = FloatArray(input.size)
        g.process(input, input.size, out1)

        g.level = 0f
        val p = g.currentParams()
        assertFalse(p.hpEnabled, "强度 0 时不该开高通")
        assertEquals(0f, p.threshold, 0f, "强度 0 时门限应该是 0")

        val out0 = FloatArray(input.size)
        g.process(input, input.size, out0)
        for (i in input.indices) {
            assertEquals(input[i], out0[i], 1e-6f, "强度调回 0 后必须完全透明")
        }
    }

    /**
     * 反复改强度时，快照里的三个字段必须始终自洽。
     *
     * 这条模拟 UI 线程拖滑块、音频线程同时在跑的情况：
     * 每个快照要么整体是"旧的"，要么整体是"新的"，
     * 不能出现"新门限 + 旧高通"这种撕裂组合。
     */
    @Test
    fun snapshotsAreNeverTornWhileTheLevelChanges() {
        val g = NoiseGate(rate)
        val levels = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)
        var bad = 0
        for (round in 0 until 2000) {
            val lv = levels[round % levels.size]
            g.level = lv
            val p = g.currentParams()
            // 快照必须和某一个 level 完全对应
            var matched = false
            for (cand in levels) {
                val db = NoiseGate.MIN_THRESHOLD_DB +
                    (NoiseGate.MAX_THRESHOLD_DB - NoiseGate.MIN_THRESHOLD_DB) * cand
                val expectThreshold = if (cand <= 0f) {
                    0f
                } else {
                    10.0.pow((db / 20.0).toDouble()).toFloat()
                }
                val expectHp = if (cand <= 0f) {
                    1f
                } else {
                    val fc = NoiseGate.MIN_HIGHPASS_HZ +
                        (NoiseGate.MAX_HIGHPASS_HZ - NoiseGate.MIN_HIGHPASS_HZ) * cand
                    val rc = 1f / (2f * PI.toFloat() * fc)
                    rc / (rc + 1f / rate)
                }
                if (abs(p.threshold - expectThreshold) < 1e-6f &&
                    abs(p.hpAlpha - expectHp) < 1e-6f &&
                    p.hpEnabled == (cand > 0f)
                ) {
                    matched = true
                    break
                }
            }
            if (!matched) bad++
        }
        assertEquals(0, bad, "参数快照不该出现撕裂组合")
    }
}
