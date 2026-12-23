package com.vera.pinkvoice.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PianoNotesTest {

    @Test
    fun rangeCoversE1ToC6() {
        assertEquals(28, PianoNotes.MIN_MIDI)
        assertEquals(84, PianoNotes.MAX_MIDI)
        // 两端都必须是自然音 —— 曲线上只标自然音。
        assertEquals("E1", PianoNotes.noteName(PianoNotes.MIN_MIDI))
        assertEquals("C6", PianoNotes.noteName(PianoNotes.MAX_MIDI))
    }

    @Test
    fun onlyNaturalNotesAreAvailable() {
        // 曲线上只给自然音标音名，能点的也只有它们。
        assertTrue(PianoNotes.isAvailable(28))   // E1
        assertTrue(PianoNotes.isAvailable(36))   // C2
        assertFalse(PianoNotes.isAvailable(37))  // C#2 —— 曲线上没有它的标签
        assertTrue(PianoNotes.isAvailable(60))   // C4
        assertFalse(PianoNotes.isAvailable(61))  // C#4
        assertTrue(PianoNotes.isAvailable(84))   // C6
    }

    @Test
    fun availabilityRespectsRange() {
        assertFalse(PianoNotes.isAvailable(27))  // D1 —— 音域外
        assertFalse(PianoNotes.isAvailable(85))  // D6 —— 音域外
    }

    @Test
    fun availableMidiIs34NaturalNotes() {
        val midis = PianoNotes.availableMidi()
        // E1–B1 五个 + 四个整八度各七个 + 最上面的 C6。
        assertEquals(34, midis.size)
        assertEquals(28, midis.first())
        assertEquals(84, midis.last())
        assertEquals(midis.size, midis.toSet().size)
        // 全部都是自然音。
        for (midi in midis) {
            assertTrue(PianoNotes.isAvailable(midi), "MIDI $midi 不该有采样")
        }
    }

    @Test
    fun assetKeyUsesSForSharp() {
        // 升号用 s：Android 的 res/raw 文件名不允许 '#'。
        assertEquals("c4", PianoNotes.assetKey(60))
        assertEquals("cs4", PianoNotes.assetKey(61))
        assertEquals("d4", PianoNotes.assetKey(62))
        assertEquals("ds4", PianoNotes.assetKey(63))
        assertEquals("e4", PianoNotes.assetKey(64))
        assertEquals("f4", PianoNotes.assetKey(65))
        assertEquals("fs4", PianoNotes.assetKey(66))
        assertEquals("g4", PianoNotes.assetKey(67))
        assertEquals("gs4", PianoNotes.assetKey(68))
        assertEquals("a4", PianoNotes.assetKey(69))
        assertEquals("as4", PianoNotes.assetKey(70))
        assertEquals("b4", PianoNotes.assetKey(71))
    }

    @Test
    fun assetKeyCoversBothEndsOfRange() {
        assertEquals("e1", PianoNotes.assetKey(PianoNotes.MIN_MIDI))
        assertEquals("c6", PianoNotes.assetKey(PianoNotes.MAX_MIDI))
    }

    @Test
    fun assetKeyIsAlwaysAValidResourceName() {
        // Android 的 res/raw 只认 [a-z0-9_] —— 一个不合法的名字
        // 会在打包时炸掉（资源名非法）。
        for (midi in PianoNotes.availableMidi()) {
            val key = PianoNotes.assetKey(midi)
            assertTrue(
                key.all { it in 'a'..'z' || it in '0'..'9' || it == '_' },
                "键名不合法：$key",
            )
        }
    }

    @Test
    fun assetKeyIsUniquePerMidi() {
        val keys = PianoNotes.availableMidi().map { PianoNotes.assetKey(it) }
        assertEquals(keys.size, keys.toSet().size, "键名撞车了：$keys")
    }

    @Test
    fun noteNameMatchesPitchMath() {
        // 音名必须和曲线上的音名一致 —— 走同一个 PitchMath。
        for (midi in PianoNotes.availableMidi()) {
            assertEquals(PitchMath.midiToName(midi), PianoNotes.noteName(midi))
        }
    }
}
