package com.vera.pinkvoice.ui

import androidx.compose.ui.graphics.Color
import com.vera.pinkvoice.audio.PitchMath
import com.vera.pinkvoice.audio.VoiceBand
import com.vera.pinkvoice.audio.VoiceBands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 测试用的调色板：颜色值本身不重要，重要的只是**三个区域的音名颜色互不相同**
 * （女声粉 / 中性粉 / 男声蓝），这样才能断言“染成了哪个颜色”。
 */
private val VoicePaletteForTest = VoicePalette(
    maleBand = Color(0xFFBBDEFB),
    femaleBand = Color(0xFFF8BBD0),
    transitionBandStops = listOf(Color(0xFFF2EFF4), Color(0xFFD8F3FE)),
    trace = Color(0xFFDB5480),
    traceSecondary = Color(0xFF2A8FC4),
    grid = Color(0xFF0F1115),
    axisLabel = Color(0xFF6C6F72),
    inTune = Color(0xFF0E9F5E),
    nearTune = Color(0xFFC2410C),
    offTune = Color(0xFFE5484D),
    meterTrack = Color(0xFFE9ECF3),
    meterFill = Color(0xFF2A8FC4),
    needleInner = Color.White,
    cardBorder = Color(0xFF0F1115),
    primaryInk = Color(0xFF2A8FC4),
    transitionInk = Color(0xFFC13869),
    backgroundTop = Color.White,
    backgroundBottom = Color.White,
)

/**
 * 音高参考区的三段划分。
 *
 * 分界是 165 Hz 和 185 Hz，直接来自共享核心的 `VoiceBands` ——
 * 曲线色带、刻度文字、读数卡、AI 摘要都吃同一个判定。
 */
class BandBoundaryTest {

    @Test
    fun sharedBoundariesAre165And185() {
        assertEquals(165.0, VoiceBands.TRANSITION_START_HZ, 0.0)
        assertEquals(185.0, VoiceBands.FEMALE_START_HZ, 0.0)
    }

    @Test
    fun boundariesBelongToUpperBand() {
        assertEquals(VoiceBand.Male, VoiceBands.bandOf(164.99))
        assertEquals(VoiceBand.Transition, VoiceBands.bandOf(165.0))
        assertEquals(VoiceBand.Transition, VoiceBands.bandOf(184.99))
        assertEquals(VoiceBand.Female, VoiceBands.bandOf(185.0))
    }

    /**
     * 每一个音都要有颜色：女声粉、中性粉、男声蓝。
     *
     * 早先 82–255 Hz 之外是中性灰，C4 往上的音名灰着却画在粉色带上；
     * 后来改成单一分界（蓝 / 粉），现在在中间加了 165–185 Hz 中性区。
     * 无论哪一版，都不该再出现“带外灰色”。
     */
    @Test
    fun everyNoteGetsItsBandColor() {
        val palette = VoicePaletteForTest
        val notes = listOf(41, 45, 50, 52, 53, 54, 55, 59, 62, 64, 67, 72, 76, 84)
        for (midi in notes) {
            val hz = PitchMath.midiToHz(midi).toFloat()
            val expected = when (VoiceBands.bandOf(hz.toDouble())) {
                VoiceBand.Male -> palette.primaryInk
                VoiceBand.Transition -> palette.transitionInk
                VoiceBand.Female -> palette.trace
            }
            val color = bandColorOf(hz, palette)
            assertEquals("MIDI $midi 的颜色应该按所在参考区判", expected, color)
            assertNotEquals(
                "MIDI $midi 不该是中性灰（灰色是'不知道在哪个区'的意思）",
                palette.axisLabel,
                color,
            )
        }
    }

    /** 165–185 Hz 的音名用粉色，不沿用男声的蓝、也不用灰。 */
    @Test
    fun transitionBandGetsItsOwnColor() {
        val palette = VoicePaletteForTest
        for (hz in listOf(165f, 174.61f, 184.99f)) {
            assertEquals(
                "$hz Hz 的中性区音名应该是粉色",
                palette.transitionInk,
                bandColorOf(hz, palette),
            )
        }
        assertEquals(
            "边界以下仍是男声蓝色",
            palette.primaryInk,
            bandColorOf(164.99f, palette),
        )
        assertEquals(
            "185 Hz 起是女声粉色",
            palette.trace,
            bandColorOf(185f, palette),
        )
    }

    /** C4（261.6 Hz）必须已经是女声区的粉色。 */
    @Test
    fun c4IsFemaleBandColor() {
        val palette = VoicePaletteForTest
        val c4 = PitchMath.midiToHz(60).toFloat()
        assertEquals(VoiceBand.Female, VoiceBands.bandOf(c4.toDouble()))
        assertEquals(
            "C4 应该是粉色",
            palette.trace,
            bandColorOf(c4, palette),
        )
    }

    /** 82 Hz 以下（E2 以下）也必须有颜色 —— 色带在那里同样是蓝的。 */
    @Test
    fun veryLowNotesAreMaleBandColor() {
        val palette = VoicePaletteForTest
        val e1 = PitchMath.midiToHz(28).toFloat()
        assertEquals(
            "E1 应该还是男声区的蓝色",
            palette.primaryInk,
            bandColorOf(e1, palette),
        )
    }
}
