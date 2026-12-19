package com.vera.pinkvoice.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 滑块的值 ↔ 位置换算。
 *
 * 滑块是自己画的（`PinkSlider.kt`），轨道和圆钮用的是同一个 `fraction`，
 * 所以这两个换算必须**严丝合缝**：
 * - 圆钮画的位置要跟拖动算出来的值对得上；
 * - 档位要吸附到整 10 Hz，倒置或者差一档都会让用户以为没生效。
 */
class PinkSliderTest {

    /** 频率滑块的范围：40–400 Hz，每档 10 Hz（= M3 的 steps 语义：35 段）。 */
    private val freqRange = 40f..400f

    /** 频率滑块的档位数。 */
    private val freqSteps = 35

    /** 连续滑块（返听音量 0–200%）。 */
    private val volumeRange = 0f..2f

    // ---------------- fraction ----------------

    /** 中间值 → 一半。 */
    @Test
    fun fractionOfMiddle() {
        assertEquals(0.5f, sliderFraction(220f, freqRange), 0.001f)
    }

    /** 两端 → 0 和 1。 */
    @Test
    fun fractionOfEnds() {
        assertEquals(0f, sliderFraction(40f, freqRange), 0.001f)
        assertEquals(1f, sliderFraction(400f, freqRange), 0.001f)
    }

    /** 超出范围的值要夹住 —— 不能画到轨道外面去。 */
    @Test
    fun fractionIsClamped() {
        assertEquals(0f, sliderFraction(-100f, freqRange), 0.001f)
        assertEquals(1f, sliderFraction(9999f, freqRange), 0.001f)
    }

    /** 范围退化成一点（起止相同）时不能除零。 */
    @Test
    fun fractionOfDegenerateRange() {
        assertEquals(0f, sliderFraction(5f, 5f..5f), 0.001f)
    }

    // ---------------- snap ----------------

    /** 连续滑块不吸附。 */
    @Test
    fun snapIsIdentityWhenContinuous() {
        assertEquals(123.4f, sliderSnap(123.4f, freqRange, 0), 0.001f)
    }

    /** 频率滑块吸附到 10 Hz 一档。 */
    @Test
    fun snapToFrequencySteps() {
        assertEquals(200f, sliderSnap(203f, freqRange, freqSteps), 0.001f)
        assertEquals(210f, sliderSnap(207f, freqRange, freqSteps), 0.001f)
        assertEquals(190f, sliderSnap(193f, freqRange, freqSteps), 0.001f)
    }

    /** 吸附后不能跑出范围。 */
    @Test
    fun snapStaysInRange() {
        assertEquals(40f, sliderSnap(-999f, freqRange, freqSteps), 0.001f)
        assertEquals(400f, sliderSnap(9999f, freqRange, freqSteps), 0.001f)
    }

    /** 档位数为 0（连续）时，超范围的值也要夹住。 */
    @Test
    fun snapClampsContinuous() {
        assertEquals(0f, sliderSnap(-5f, volumeRange, 0), 0.001f)
        assertEquals(2f, sliderSnap(5f, volumeRange, 0), 0.001f)
    }

    // ---------------- x → value ----------------

    /**
     * 轨道两端各留半个圆钮的宽度 —— 圆钮最左时整颗都在轨道里。
     */
    @Test
    fun valueAtTrackEnds() {
        val width = 1000f
        val knob = 20f
        assertEquals(40f, sliderValueFromX(knob, width, knob, freqRange, freqSteps), 0.01f)
        assertEquals(
            400f,
            sliderValueFromX(width - knob, width, knob, freqRange, freqSteps),
            0.01f,
        )
    }

    /** 正中间 → 范围的中点。 */
    @Test
    fun valueAtTrackMiddle() {
        val width = 1000f
        val knob = 20f
        assertEquals(
            220f,
            sliderValueFromX(width / 2f, width, knob, freqRange, freqSteps),
            0.01f,
        )
    }

    /** 拖到轨道外面不能跑出范围。 */
    @Test
    fun valueOutsideTrackIsClamped() {
        val width = 1000f
        val knob = 20f
        assertEquals(40f, sliderValueFromX(-500f, width, knob, freqRange, freqSteps), 0.01f)
        assertEquals(
            400f,
            sliderValueFromX(9999f, width, knob, freqRange, freqSteps),
            0.01f,
        )
    }

    /** 拖出来的值要落在整档上（频率是 10 Hz 一档）。 */
    @Test
    fun valueFromXSnapsToSteps() {
        val width = 1000f
        val knob = 20f
        val v = sliderValueFromX(500f, width, knob, freqRange, freqSteps)
        assertTrue("不是整档：$v", Math.abs(v % 10f) < 0.001f)
    }

    /** 轨道太窄（宽度还不到一个圆钮）时不能崩，也不能除零。 */
    @Test
    fun valueOnTooNarrowTrack() {
        assertEquals(40f, sliderValueFromX(10f, 20f, 20f, freqRange, freqSteps), 0.01f)
    }
}
