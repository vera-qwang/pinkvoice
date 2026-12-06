package com.vera.pinkvoice.ai.net

/**
 * 一个够用就好的 JSON 树。
 *
 * 为什么不用 `org.json`：JVM 单测里它是 android.jar 的桩，方法不可用；
 * 为什么不用 kotlinx.serialization / Gson：这个 App 的约定是**不引入新的
 * 运行时依赖**（CONTRIBUTING 里写死的）。请求体很小、响应结构固定，
 * 自己写一个严格的小解析器反而更好测、更好审计。
 */
sealed interface JsonValue {
    data class Obj(val fields: Map<String, JsonValue>) : JsonValue
    data class Arr(val items: List<JsonValue>) : JsonValue
    data class Str(val value: String) : JsonValue
    data class Num(val value: Double) : JsonValue
    data class Bool(val value: Boolean) : JsonValue
    data object Null : JsonValue
}

class JsonParseException(message: String) : Exception(message)

/** 从树里安全地取东西的小工具。 */
fun JsonValue.field(name: String): JsonValue? = (this as? JsonValue.Obj)?.fields?.get(name)

fun JsonValue.asStringOrNull(): String? = (this as? JsonValue.Str)?.value

fun JsonValue.asDoubleOrNull(): Double? = (this as? JsonValue.Num)?.value

fun JsonValue.asArrayOrNull(): List<JsonValue>? = (this as? JsonValue.Arr)?.items

object MiniJson {

    private const val MAX_DEPTH = 64

    /** 把一个 Map/List/String/Number/Boolean/null 写成 JSON。 */
    fun write(value: Any?): String {
        val sb = StringBuilder()
        writeValue(sb, value)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append(value.toString())
            is Float -> {
                val d = value.toDouble()
                if (!d.isFinite()) throw IllegalArgumentException("JSON 不支持 NaN/Infinity")
                sb.append(d.toString())
            }
            is Double -> {
                if (!value.isFinite()) throw IllegalArgumentException("JSON 不支持 NaN/Infinity")
                sb.append(value.toString())
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    val key = k?.toString() ?: continue
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, key)
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            is Array<*> -> writeValue(sb, value.toList())
            else -> throw IllegalArgumentException(
                "不能写成 JSON 的类型: ${value::class.simpleName ?: "未知"}",
            )
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch < ' ') {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    /**
     * 解析一个完整 JSON 值。
     *
     * @param maxChars 防止一个坏响应把内存吃光（调用方还会限制字节数）。
     */
    fun parse(text: String, maxChars: Int = 1_000_000): JsonValue {
        if (text.length > maxChars) {
            throw JsonParseException("JSON 太大（${text.length} 字符）")
        }
        val parser = Parser(text)
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd()) {
            throw JsonParseException("JSON 末尾有多余内容（位置 ${parser.position}）")
        }
        return value
    }

    private class Parser(private val text: String) {
        var position = 0
            private set

        fun atEnd(): Boolean = position >= text.length

        fun skipWhitespace() {
            while (position < text.length && text[position].isWhitespace()) position++
        }

        fun parseValue(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) throw JsonParseException("JSON 嵌套太深")
            skipWhitespace()
            if (atEnd()) throw JsonParseException("JSON 意外结束")
            return when (val ch = text[position]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> JsonValue.Str(parseString())
                't' -> {
                    expect("true")
                    JsonValue.Bool(true)
                }
                'f' -> {
                    expect("false")
                    JsonValue.Bool(false)
                }
                'n' -> {
                    expect("null")
                    JsonValue.Null
                }
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonParseException("非法字符 '$ch'（位置 $position）")
            }
        }

        private fun parseObject(depth: Int): JsonValue.Obj {
            expect('{')
            val map = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (peek() == '}') {
                position++
                return JsonValue.Obj(map)
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue(depth + 1)
                map[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        position++
                        continue
                    }
                    '}' -> {
                        position++
                        return JsonValue.Obj(map)
                    }
                    else -> throw JsonParseException("对象里缺少 ',' 或 '}'（位置 $position）")
                }
            }
        }

        private fun parseArray(depth: Int): JsonValue.Arr {
            expect('[')
            val items = ArrayList<JsonValue>()
            skipWhitespace()
            if (peek() == ']') {
                position++
                return JsonValue.Arr(items)
            }
            while (true) {
                items += parseValue(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        position++
                        continue
                    }
                    ']' -> {
                        position++
                        return JsonValue.Arr(items)
                    }
                    else -> throw JsonParseException("数组里缺少 ',' 或 ']'（位置 $position）")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw JsonParseException("字符串没有结束")
                val ch = text[position++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (atEnd()) throw JsonParseException("转义符没有结束")
                        when (val esc = text[position++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (position + 4 > text.length) {
                                    throw JsonParseException("\\u 转义不完整")
                                }
                                val hex = text.substring(position, position + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw JsonParseException("\\u 转义非法: $hex")
                                sb.append(code.toChar())
                                position += 4
                            }
                            else -> throw JsonParseException("未知转义 \\$esc")
                        }
                    }
                    else -> {
                        if (ch < ' ') throw JsonParseException("字符串里有控制字符")
                        sb.append(ch)
                    }
                }
            }
        }

        private fun parseNumber(): JsonValue.Num {
            val start = position
            if (peek() == '-') position++
            while (position < text.length && text[position].isDigit()) position++
            if (peek() == '.') {
                position++
                while (position < text.length && text[position].isDigit()) position++
            }
            if (peek() == 'e' || peek() == 'E') {
                position++
                if (peek() == '+' || peek() == '-') position++
                while (position < text.length && text[position].isDigit()) position++
            }
            val raw = text.substring(start, position)
            val d = raw.toDoubleOrNull() ?: throw JsonParseException("非法数字: $raw")
            if (!d.isFinite()) throw JsonParseException("数字溢出: $raw")
            return JsonValue.Num(d)
        }

        private fun expect(ch: Char) {
            skipWhitespace()
            if (atEnd() || text[position] != ch) {
                throw JsonParseException("期望 '$ch'（位置 $position）")
            }
            position++
        }

        private fun expect(literal: String) {
            skipWhitespace()
            if (!text.startsWith(literal, position)) {
                throw JsonParseException("期望 $literal（位置 $position）")
            }
            position += literal.length
        }

        private fun peek(): Char = if (atEnd()) '\u0000' else text[position]
    }
}
