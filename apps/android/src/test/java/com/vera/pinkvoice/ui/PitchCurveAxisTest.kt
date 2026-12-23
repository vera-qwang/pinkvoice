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
        for (midi in listOf(43, 45, 48, 52, 57, 60, 62)) {
            assertEquals(
                "点 C 系列的音名应该得到它自己",
                midi,
                noteAtAxisY(yOf(midi), plotHeight, fMin, fMax),
            )
        }
    }

    /** 只有**自然音**有标签，也只有它们能点。 */
    @Test
    fun onlyNaturalNotesAreTappable() {
        // 升号的半音没有标签 —— 点在它自己的位置上，
        // 应该落到最近的那个自然音，而不是报一个没有采样的键。
        val sharp = noteAtAxisY(yOf(49), plotHeight, fMin, fMax)
        assertTrue("点 C#3 应该落到某个自然音上，实际 $sharp", sharp != null)
        assertTrue(
            "不该点到升号上：$sharp",
            sharp != null && sharp % 12 in intArrayOf(0, 2, 4, 5, 7, 9, 11),
        )
    }

    /** 点在两个音名之间的缝里 → 给出**最近**的那个，不是什么都不发生。 */
    @Test
    fun tappingBetweenLabelsGivesNearestNote() {
        val g3 = 55
        val a3 = 57
        val middle = (yOf(g3) + yOf(a3)) / 2f
        val got = noteAtAxisY(middle, plotHeight, fMin, fMax)
        assertTrue(
            "缝里应该给出 G3 或 A3，实际 $got",
            got == g3 || got == a3,
        )
    }

    /** 视野里一个音名都没有时 → null（不响）。 */
    @Test
    fun emptyRangeGivesNothing() {
        // 200–210 Hz 之间没有自然音（205 Hz 附近只有 A#3 / B3 的中间）。
        val got = noteAtAxisY(10f, plotHeight, 200f, 205f)
        assertNull("没有音名就不该有声音", got)
    }

    /** 点出来的音一定要**有采样** —— 否则点了没声音。 */
    @Test
    fun everyTappableNoteHasASample() {
        for (midi in 36..84) {
            val got = noteAtAxisY(yOf(midi), plotHeight, 40f, 1000f)
            if (got != null) {
                assertTrue(
                    "MIDI $got 没有钢琴采样",
                    PianoNotes.isAvailable(got),
                )
            }
        }
    }
}
