package com.vera.pinkvoice.ai.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Pcm16Test {

    private fun shortAt(bytes: ByteArray, index: Int): Short {
        val lo = bytes[index * 2].toInt() and 0xFF
        val hi = bytes[index * 2 + 1].toInt()
        return ((hi shl 8) or lo).toShort()
    }

    @Test
    fun convertsAndClamps() {
        val samples = floatArrayOf(0f, 0.5f, -0.5f, 1.5f, -1.5f)
        val bytes = Pcm16.fromFloats(samples, samples.size)
        assertEquals(10, bytes.size)
        assertEquals(0, shortAt(bytes, 0).toInt())
        assertEquals(16383, shortAt(bytes, 1).toInt())
        assertEquals(-16383, shortAt(bytes, 2).toInt())
        assertEquals(32767, shortAt(bytes, 3).toInt())
        assertEquals(-32768, shortAt(bytes, 4).toInt())
    }

    @Test
    fun respectsCountAndIgnoresTail() {
        val samples = floatArrayOf(1f, 1f, 1f)
        val bytes = Pcm16.fromFloats(samples, 1)
        assertEquals(2, bytes.size)
        assertEquals(32767, shortAt(bytes, 0).toInt())
    }

    @Test
    fun handlesNaNAndEmpty() {
        val nan = Pcm16.fromFloats(floatArrayOf(Float.NaN), 1)
        assertEquals(0, shortAt(nan, 0).toInt())
        assertTrue(Pcm16.fromFloats(floatArrayOf(1f), 0).isEmpty())
    }
}
