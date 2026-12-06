package com.vera.pinkvoice.ai.net

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * base64 的编码/解码。
 *
 * ## 为什么用 `kotlin.io.encoding.Base64`
 *
 * 原来在 Android 那边用的是 `java.util.Base64` ——
 * 那个类在 Kotlin/Native 上**不存在**，而且 `java.util` 整个包在
 * commonMain 里都不可用。
 *
 * `kotlin.io.encoding.Base64` 是 Kotlin 标准库里的（Kotlin 2.0 起），
 * JVM 和 Native 都有同一份实现 —— 这正是共享核心要的东西。
 *
 * 不用 `android.util.Base64`：它在单元测试里是打桩的（返回默认值），
 * 测不了。
 *
 * [Decoder] 处理「服务端把 base64 切成任意片段」的情况 ——
 * 每一块单独解不开（长度不是 4 的倍数），要攒够一组再解。
 */
@OptIn(ExperimentalEncodingApi::class)
object Base64Stream {

    /** 标准 base64（字母表 + padding）。 */
    private val codec = Base64.Default

    fun encode(bytes: ByteArray): String =
        codec.encode(bytes)

    /** 解一整段 base64（服务端一次给全的那种）。 */
    fun decode(text: String): ByteArray = try {
        codec.decode(text.trim())
    } catch (_: IllegalArgumentException) {
        ByteArray(0)
    }

    /** 增量解码器。 */
    class Decoder {
        private var pending = StringBuilder()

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
            // `StringBuilder.delete` 是 java.lang 的 API，commonMain 里没有 ——
            // 用「剩下的部分重建一个」代替。
            pending = StringBuilder(pending.substring(usable))
            return decodeOrEmpty(block)
        }

        /** 流结束时把剩下的解开（补齐 `=`）。 */
        fun flush(): ByteArray {
            if (pending.isEmpty()) return ByteArray(0)
            val rest = pending.toString()
            pending.setLength(0)

            // 剩下 1–3 个字符（凑不满一组）。
            //
            // ## 为什么不直接补 "=" 就行
            //
            // 原来的 Android 实现用的是 `java.util.Base64`，
            // 它对「填充位不是零」是**宽容**的 ——
            // "bG==" 能解出 "l"（丢掉最后 4 个冗余位）。
            //
            // 而 `kotlin.io.encoding.Base64` 是**严格**的：
            // "bG==" 会报 "The pad bits must be zeros"。
            //
            // 所以不能靠补 "=" —— 得自己算清楚能解出几个完整字节：
            //
            // | 剩几个字符 | 位数 | 完整字节数 |
            // |---|---|---|
            // | 1 | 6 | 0 |
            // | 2 | 12 | 1 |
            // | 3 | 18 | 2 |
            //
            // 补 'A'（值 0，全零位）凑够 4 个字符，
            // 这样严格解码器也满意（填充位是零）。
            // 解完只取前面那��个**完整**字节 ——
            // 凑出来的最后一个字节是假的，必须丢掉。
            //
            // 这样两端（Android / iOS）的行为完全一致，
            // 而且丢掉的是「本来就不完整的字节」，不是「本来完好的字节」。
            val chars = rest.length
            if (chars >= 4) {
                // 理论上 feed 已经吃掉了所有完整组，落到这里不该发生。
                // 真发生了就直接按原样解一次，解不出来就返回空。
                return decodeOrEmpty(rest)
            }
            val completeBytes = chars * 6 / 8
            if (completeBytes == 0) return ByteArray(0)

            val padded = StringBuilder(rest)
            while (padded.length < 4) padded.append('A')

            val decoded = decodeOrEmpty(padded.toString())
            if (decoded.size < completeBytes) return ByteArray(0)
            return decoded.copyOf(completeBytes)
        }

        private fun decodeOrEmpty(s: String): ByteArray = try {
            codec.decode(s)
        } catch (_: IllegalArgumentException) {
            ByteArray(0)
        }
    }
}
