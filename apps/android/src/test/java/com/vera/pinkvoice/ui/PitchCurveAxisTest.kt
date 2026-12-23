package com.vera.pinkvoice.ui

import com.vera.pinkvoice.audio.PianoNotes
import com.vera.pinkvoice.audio.PitchMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 左轴音名的点选逻辑。
 *
 * 这套判据 iOS 那边也有一份（`PitchCurveView.swift` 的 `noteAtAxisY`），
 * 两端必须一致 —— 不然同一个位置在两个手机上会点出不同的音。
 */
class PitchCurveAxisTest {

    /** 绘图区高度（像素）。和真机上的量级差不多。 */
    private val plotHeight = 600f

    /** 默认视野：90–300 Hz。 */
    private val fMin = 90f
    private val fMax = 300f

    /** 某个音名在左轴上的 y（和画的时候用同一个公式）。 */
    private fun yOf(midi: Int): Float {
        val hz = PitchMath.midiToHz(midi).toFloat()
        return yFor(hz, plotHeight, fMin, fMax)
    }

    /** 点在音名的**正中间** → 就是那个音。 */
    @Test
    fun tappingLabelGivesThatNote() {
        for (midi in listOf(43, 45, 48, 49, 52, 54, 57, 60, 61, 62)) {
            assertEquals(
                "点音名应该得到它自己",
                midi,
                noteAtAxisY(yOf(midi), plotHeight, fMin, fMax),
            )
        }
    }

    /** 升号（比如 F#3）现在也能点，而且点的就是它自己。 */
    @Test
    fun sharpNotesAreTappable() {
        for (midi in listOf(49, 54, 61)) { // C#3, F#3, C#4
            assertEquals(
                "升号 $midi 应该能点出来",
                midi,
                noteAtAxisY(yOf(midi), plotHeight, fMin, fMax),
            )
        }
    }

    /** 点在两个半音之间的缝里 → 给出**最近**的那个，不是什么都不发生。 */
    @Test
    fun tappingBetweenLabelsGivesNearestNote() {
        val g3 = 55
        val a3 = 57
        val middle = (yOf(g3) + yOf(a3)) / 2f
        val got = noteAtAxisY(middle, plotHeight, fMin, fMax)
        assertEquals("G3 和 A3 中间就是 G#3", 56, got)
    }

    /** 视野里一个音名都没有时 → null（不响）。 */
    @Test
    fun emptyRangeGivesNothing() {
        // 200–205 Hz 之间没有半音。
        val got = noteAtAxisY(10f, plotHeight, 200f, 205f)
        assertNull("没有音名就不该有声音", got)
    }

    /** 点出来的音一定要**有采样** —— 否则点了没声音。 */
    @Test
    fun everyTappableNoteHasASample() {
        for (midi in 28..83) { // 40–1000 Hz 里能显示的 E1–B5
            val y = yFor(
                PitchMath.midiToHz(midi).toFloat(), plotHeight, 40f, 1000f,
            )
            val got = noteAtAxisY(y, plotHeight, 40f, 1000f)
            assertEquals("这个半音应该能点出来：$midi", midi, got)
            assertTrue("MIDI $got 没有钢琴采样", PianoNotes.isAvailable(got!!))
        }
    }
}
