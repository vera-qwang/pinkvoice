package com.vera.pinkvoice.ai.net

import java.util.Base64

/**
 * base64 的编码/解码。
 *
 * 用 `java.util.Base64`（API 26+ 有；本项目的 AI 版最低就是 26）。
 * 不用 `android.util.Base64`：它在单元测试里是打桩的（返回默认值），
 * 测不了。
 *
 * [Decoder] 处理「服务端把 base64 切成任意片段」的情况 ——
 * 每一块单独解不开（长度不是 4 的倍数），要攒够一组再解。
 */
object Base64Stream {

    fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    /** 解一整段 base64（服务端一次给全的那种）。 */
    fun decode(text: String): ByteArray = try {
        Base64.getDecoder().decode(text.trim())
    } catch (_: IllegalArgumentException) {
        ByteArray(0)
    }

    /** 增量解码器。 */
    class Decoder {
        private val pending = StringBuilder()

        /**
         * 喂进来一段 base64 文本，返回这次能解出来的字节。
         *
         * 攒不够 4 个字符时返回空数组（等下一块）。
         */
        fun feed(chunk: String): ByteArray {
            if (chunk.isEmpty()) return ByteArray(0)
            for (ch in chunk) {
                if (ch == '\n' || ch == '\r' || ch == ' ' || ch == '\t') continue
                pending.append(ch)
            }
            val usable = pending.length - (pending.length % 4)
            if (usable == 0) return ByteArray(0)
            val block = pending.substring(0, usable)
            pending.delete(0, usable)
            return decodeOrEmpty(block)
        }

        /** 流结束时把剩下的解开（补齐 `=`）。 */
        fun flush(): ByteArray {
            if (pending.isEmpty()) return ByteArray(0)
            val rest = pending.toString()
            pending.setLength(0)
            var padded = rest
            while (padded.length % 4 != 0) padded += "="
            return decodeOrEmpty(padded)
        }

        private fun decodeOrEmpty(s: String): ByteArray = try {
            Base64.getDecoder().decode(s)
        } catch (_: IllegalArgumentException) {
            ByteArray(0)
        }
    }
}
