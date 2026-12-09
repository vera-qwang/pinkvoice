package com.vera.pinkvoice.ui

import androidx.compose.ui.graphics.Color
import com.vera.pinkvoice.audio.PitchMath
import com.vera.pinkvoice.audio.VoiceBands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 测试用的调色板：颜色值本身不重要，重要的只是**三个颜色互不相同**
 * （女声色 / 男声色 / 中性灰），这样才能断言"染成了哪个颜色"。
 */
private val VoicePaletteForTest = VoicePalette(
    maleBand = Color(0xFFBBDEFB),
    femaleBand = Color(0xFFF8BBD0),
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
    backgroundTop = Color.White,
    backgroundBottom = Color.White,
)

/**
 * 男女声音域的分界。
 *
 * 分界点定在 **E3**，而不是随手取个整数——它同时是：
 * - 音域语义的分界（男声区到此为止）
 * - 色带的分界（画布上的换色位置）
 *
 * 这两条必须用**同一个常量**，否则标签和色带会错位。
 */
class BandBoundaryTest {

    /** 分界线必须正好落在 E3 这个整音上。 */
    @Test
    fun boundaryIsExactlyE3() {
        assertEquals(
            "分界应该是 E3 = 164.81 Hz",
            164.81,
            BandBoundaryHz,
            0.01,
        )
        // E3 的 MIDI 号是 52
        assertEquals(
            "E3 的 MIDI 号",
            52,
            PitchMath.hzToMidiInt(BandBoundaryHz),
        )
        // 顺带确认落在整音上：不能是 D#3 和 E3 之间的某个位置
        assertEquals(
            "分界线应该正好落在 E3，不能在两个半音之间",
            0.5f,
            PitchMath.hzToMidi(BandBoundaryHz).toFloat() - 51.5f,
            0.01f,
        )
    }

    /**
     * 界面用的分界线必须和共享核心的**同一个数**。
     *
     * 共享核心那个数同时喂给：曲线的色带、读数的颜色、
     * 以及发给 LLM 的音高摘要。三处必须是同一个，
     * 否则「图上画的」和「AI 说的」会打架。
     */
    @Test
    fun boundaryMatchesSharedCore() {
        assertEquals(
            "界面分界线应等于共享核心的 VoiceBands.BOUNDARY_HZ",
            VoiceBands.BOUNDARY_HZ,
            BandBoundaryHz,
            0.0,
        )
    }

    /** 分界线本身归女声区（和共享核心的判定一致）。 */
    @Test
    fun boundaryItselfIsFemaleBand() {
        assertTrue(
            "分界线本身应算女声区",
            VoiceBands.isFemaleBand(BandBoundaryHz),
        )
    }

    /**
     * **颜色只按分界线判** —— 没有"灰色"这一档。
     *
     * 早先还有"只在 82–255 Hz 之间算有音域"的规矩，
     * 于是 C4（261.6 Hz）往上的音名是灰色的，**却画在粉色带上**。
     * 用户反馈"B3 以上的音阶不是粉色而是灰色"。
     *
     * 现在：分界线以上全是女声色，以下全是男声色。
     */
    @Test
    fun everyNoteGetsABandColor() {
        val palette = VoicePaletteForTest
        // 覆盖从低音到高音的一整串整音
        val notes = listOf(41, 45, 50, 52, 55, 59, 62, 64, 67, 72, 76, 84)
        for (midi in notes) {
            val hz = PitchMath.midiToHz(midi).toFloat()
            val color = bandColorOf(hz, palette)
            val expected = if (VoiceBands.isFemaleBand(hz.toDouble())) {
                palette.trace
            } else {
                palette.primaryInk
            }
            assertEquals("MIDI $midi 的颜色应该按分界线判", expected, color)
            assertNotEquals(
                "MIDI $midi 不该是中性灰（灰色是'不知道在哪个区'的意思）",
                palette.axisLabel,
                color,
            )
        }
    }

    /** C4（261.6 Hz）必须已经是女声区的粉色 —— 这正是用户报的那个问题。 */
    @Test
    fun c4IsFemaleBandColor() {
        val palette = VoicePaletteForTest
        val c4 = PitchMath.midiToHz(60).toFloat()   // C4 = 261.63 Hz
        assertTrue("C4 应该在分界线以上", VoiceBands.isFemaleBand(c4.toDouble()))
        assertEquals(
            "C4 应该是粉色（用户报的就是这个）",
            palette.trace,
            bandColorOf(c4, palette),
        )
    }

    /** 82 Hz 以下（E2 以下）也必须有颜色 —— 色带在那里同样是蓝的。 */
    @Test
    fun veryLowNotesAreMaleBandColor() {
        val palette = VoicePaletteForTest
        // E1 = 41.2 Hz，远低于旧的 82 Hz 下界
        val e1 = PitchMath.midiToHz(28).toFloat()
        assertEquals(
            "E1 应该还是男声区的蓝色",
            palette.primaryInk,
            bandColorOf(e1, palette),
        )
    }
}
