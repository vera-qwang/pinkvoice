package com.vera.pinkvoice.ai.net

import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.test.Test

class MiniJsonTest {

    @Test
    fun writesEscapedStringsAndNestedStructures() {
        val text = MiniJson.write(
            mapOf(
                "model" to "a\"b\\c\n",
                "messages" to listOf(
                    mapOf("role" to "user", "content" to "你好\u0001"),
                ),
                "stream" to true,
                "temperature" to 0.7,
                "max_tokens" to 300,
                "nothing" to null,
            ),
        )
        assertTrue(text.contains("\\\"b\\\\c\\n"))
        assertTrue(text.contains("你好\\u0001"))
        assertTrue(text.contains("\"stream\":true"))
        assertTrue(text.contains("\"max_tokens\":300"))
        assertTrue(text.contains("\"nothing\":null"))
    }

    @Test
    fun parsesNestedJson() {
        val value = MiniJson.parse(
            """{"choices":[{"message":{"content":"你好\n世界"},"index":0}],"usage":{"total_tokens":12}}""",
        )
        val choice = value.field("choices")?.asArrayOrNull()?.first()
        assertEquals("你好\n世界", choice?.field("message")?.field("content")?.asStringOrNull())
        assertEquals(12.0, value.field("usage")?.field("total_tokens")?.asDoubleOrNull())
    }

    @Test
    fun handlesUnicodeEscapesAndSurrogates() {
        val value = MiniJson.parse("""{"s":"\u4f60\u597d\ud83d\ude00"}""")
        assertEquals("你好😀", value.field("s")?.asStringOrNull())
    }

    @Test
    fun rejectsTrailingGarbage() {
        assertFailsWith<JsonParseException> {
            MiniJson.parse("""{"a":1}xyz""")
        }
    }

    @Test
    fun rejectsUnterminatedString() {
        assertFailsWith<JsonParseException> {
            MiniJson.parse("""{"a":"b""")
        }
    }

    @Test
    fun rejectsTooDeepNesting() {
        assertFailsWith<JsonParseException> {
            val text = "[".repeat(80) + "]".repeat(80)
            MiniJson.parse(text)
        }
    }

    @Test
    fun parsesLiterals() {
        assertEquals(JsonValue.Null, MiniJson.parse("null"))
        assertEquals(JsonValue.Bool(true), MiniJson.parse("true"))
        assertEquals(JsonValue.Num(-1.5e3), MiniJson.parse("-1.5e3"))
        assertNull(MiniJson.parse("[]").field("x"))
    }
}
