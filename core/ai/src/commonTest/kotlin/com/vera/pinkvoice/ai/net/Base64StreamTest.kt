package com.vera.pinkvoice.ai.net

import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.Test

class Base64StreamTest {

    @Test
    fun encodesToStandardBase64() {
        assertEquals("aGVsbG8=", Base64Stream.encode("hello".encodeToByteArray()))
    }

    @Test
    fun decodesWholeChunk() {
        val decoder = Base64Stream.Decoder()
        assertContentEquals("hello".encodeToByteArray(), decoder.feed("aGVsbG8="))
    }

    @Test
    fun decodesChunkSplitAtArbitraryPoint() {
        val full = Base64Stream.encode(ByteArray(100) { it.toByte() })
        val decoder = Base64Stream.Decoder()
        // `java.io.ByteArrayOutputStream` 在 commonMain 里没有 ——
        // 自己攒一个可增长的列表。
        val out = ArrayList<Byte>()
        // 一段一段喂，每段都切在 4 的倍数之外，逼着解码器自己攒。
        var i = 0
        for (size in listOf(3, 7, 1, 11, 5)) {
            if (i >= full.length) break
            val end = minOf(i + size, full.length)
            out.addAll(decoder.feed(full.substring(i, end)).toList())
            i = end
        }
        if (i < full.length) out.addAll(decoder.feed(full.substring(i)).toList())
        out.addAll(decoder.flush().toList())
        val expected = ByteArray(100) { it.toByte() }
        assertContentEquals(expected, out.toByteArray())
    }

    @Test
    fun flushPadsRemainder() {
        val decoder = Base64Stream.Decoder()
        // 6 个字符：feed 解掉前 4 个（"aGVs" -> "hel"），剩下 2 个等 flush 补齐。
        assertContentEquals("hel".encodeToByteArray(), decoder.feed("aGVsbG"))
        // 剩下 "bG" 两个字符：补 "==" 后解出的是 "l"（最后一个字节要等
        // 服务端把 "bG8=" 整组发过来才有）。
        assertContentEquals("l".encodeToByteArray(), decoder.flush())
    }

    /**
     * 剩下 3 个字符时，解出**两个**完整字节。
     *
     * 3 个字符 = 18 位 = 2 个完整字节（16 位）+ 2 位冗余。
     * 那 2 位凑不成第三个字节，必须丢掉。
     */
    @Test
    fun flushRecoversTwoBytesFromThreeChars() {
        val decoder = Base64Stream.Decoder()
        // "aGVsbG8" → 先吃掉 "aGVs"（"hel"），剩 "bG8"。
        assertContentEquals("hel".encodeToByteArray(), decoder.feed("aGVsbG8"))
        // "bG8" → "lo"（2 个字节）。真正完整的那组是 "bG8="（3 字节 "lo?"），
        // 但流被截断了，最后那半个字节拿不到 —— 丢掉是对的。
        assertContentEquals("lo".encodeToByteArray(), decoder.flush())
    }

    /** 只剩 1 个字符时解不出完整字节（6 位不够 1 字节）。 */
    @Test
    fun flushDropsIncompleteByte() {
        val decoder = Base64Stream.Decoder()
        // "aGVsb" → 吃掉 "aGVs"（"hel"），剩 "b"。
        assertContentEquals("hel".encodeToByteArray(), decoder.feed("aGVsb"))
        assertContentEquals(ByteArray(0), decoder.flush())
    }

    /**
     * 截断的尾组要能恢复出**完整**的字节。
     *
     * 这条测试守着 [Base64Stream.Decoder.flush] 为什么要自己算字节数 ——
     * `kotlin.io.encoding.Base64` 对「填充位不是零」是**严格**的
     * （"bG==" 会报 "The pad bits must be zeros"），
     * 而原来 Android 用的 `java.util.Base64` 是**宽容**的。
     *
     * 换成标准库时行为会变，所以要有测试盯着 ——
     * 不然哪天有人「简化」成直接补 "="，这条就会红。
     */
    @Test
    fun flushRecoversCompleteBytesFromTruncatedGroup() {
        val decoder = Base64Stream.Decoder()
        decoder.feed("aGVsbG")
        // 严格解码器解不了 "bG=="，但那 1 个字节本来就在流里 ——
        // 丢掉它是数据损失，不是「正确的丢弃」。
        assertContentEquals("l".encodeToByteArray(), decoder.flush())
    }

    @Test
    fun ignoresWhitespace() {
        val decoder = Base64Stream.Decoder()
        val out = decoder.feed("aGVs\nbG8=")
        assertContentEquals("hello".encodeToByteArray(), out)
    }
}
