package com.vera.pinkvoice.ai.speech

/** 16 kHz 浮点 PCM -> 小端 PCM16。百炼实时语音上行要的就是这个格式。 */
object Pcm16 {

    fun fromFloats(samples: FloatArray, count: Int): ByteArray =
        fromFloats(samples, count, 1.0f)

    /**
     * 带增益的转换。
     *
     * 增益用来压低**回声**：AI 正在说话时，它的声音会被麦克风收回去，
     * 模型听见自己就会不停打断自己（还会把这段回声当成用户的话）。
     * 所以 AI 说话期间把上行音量压到很低，用户自己的声音（更近更响）
     * 依然能被听见 —— 插话照样能打断 AI。
     *
     * @param gain 0.0 ~ 1.0
     */
    fun fromFloats(samples: FloatArray, count: Int, gain: Float): ByteArray {
        val n = count.coerceIn(0, samples.size)
        val g = gain.coerceIn(0f, 1f)
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (samples[i] * g * 32767f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }
}
