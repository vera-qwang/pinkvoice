package com.vera.pinkvoice.ai.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class Base64StreamTest {

    @Test
    fun encodesToStandardBase64() {
        assertEquals("aGVsbG8=", Base64Stream.encode("hello".toByteArray()))
    }

    @Test
    fun decodesWholeChunk() {
        val decoder = Base64Stream.Decoder()
        assertArrayEquals("hello".toByteArray(), decoder.feed("aGVsbG8="))
    }

    @Test
    fun decodesChunkSplitAtArbitraryPoint() {
        val full = Base64Stream.encode(ByteArray(100) { it.toByte() })
        val decoder = Base64Stream.Decoder()
        val out = java.io.ByteArrayOutputStream()
        // 一段一段喂，每段都切在 4 的倍数之外，逼着解码器自己攒。
        var i = 0
        for (size in listOf(3, 7, 1, 11, 5)) {
            if (i >= full.length) break
            val end = minOf(i + size, full.length)
            out.write(decoder.feed(full.substring(i, end)))
            i = end
        }
        if (i < full.length) out.write(decoder.feed(full.substring(i)))
        out.write(decoder.flush())
        val expected = ByteArray(100) { it.toByte() }
        assertArrayEquals(expected, out.toByteArray())
    }

    @Test
    fun flushPadsRemainder() {
        val decoder = Base64Stream.Decoder()
        // 6 个字符：feed 解掉前 4 个（"aGVs" -> "hel"），剩下 2 个等 flush 补齐。
        assertArrayEquals("hel".toByteArray(), decoder.feed("aGVsbG"))
        // 剩下 "bG" 两个字符：补 "==" 后解出的是 "l"（最后一个字节要等
        // 服务端把 "bG8=" 整组发过来才有）。
        assertArrayEquals("l".toByteArray(), decoder.flush())
    }

    @Test
    fun ignoresWhitespace() {
        val decoder = Base64Stream.Decoder()
        val out = decoder.feed("aGVs\nbG8=")
        assertArrayEquals("hello".toByteArray(), out)
    }
}
