package com.vera.pinkvoice.ai.prompt

import com.vera.pinkvoice.audio.PitchHistory
import com.vera.pinkvoice.audio.PitchMath
import com.vera.pinkvoice.audio.VoiceBands
import com.vera.pinkvoice.audio.formatFixed
import kotlin.math.roundToInt

/**
 * 用户说完一轮后、从本机音高历史里算出来的摘要。
 *
 * 只把这份**文字**发给 LLM，音频和原始 PCM 不出设备。
 * 摘要里的「参考区」用 App 现有的 164.81 Hz 分界，不是身份判定。
 */
data class PitchSummary(
    val avgHz: Float?,
    val minHz: Float?,
    val maxHz: Float?,
    val currentHz: Float?,
    val voicedRatio: Float,
    val sampleCount: Int,
    val durationSec: Float,
) {
    val hasPitch: Boolean get() = avgHz != null

    private val referenceHz: Float? get() = avgHz ?: currentHz

    val bandLabel: String
        get() {
            val hz = referenceHz ?: return "无稳定音高"
            return if (hz > VoiceBands.BOUNDARY_HZ) "女声参考区" else "男声参考区"
        }

    private fun note(hz: Float?): String =
        if (hz == null) "—" else PitchMath.hzToNoteName(hz.toDouble())

    private fun hzText(hz: Float?): String =
        if (hz == null) "—" else "${hz.roundToInt()} Hz"

    private fun centsText(hz: Float?): String {
        if (hz == null) return "—"
        val c = PitchMath.centsOffNearest(hz.toDouble()).roundToInt()
        return when {
            c > 0 -> "+${c}¢"
            c < 0 -> "${c}¢"
            else -> "0¢"
        }
    }

    /** UI 顶部的一行读数。 */
    val displayText: String
        get() {
            val hz = avgHz ?: currentHz
            if (hz == null) return "无稳定音高"
            val range = if (minHz != null && maxHz != null) {
                " · ${note(minHz)}–${note(maxHz)}"
            } else {
                ""
            }
            return "${note(hz)} · ${hzText(hz)} · ${centsText(hz)}$range"
        }

    /** 放进 system 消息的那段文字。 */
    fun toPromptText(): String {
        if (sampleCount == 0) {
            return "本轮没有音高数据（可能没有开始监测，或没有收到音频）。不要编造，也不要提音高。"
        }
        if (!hasPitch) {
            return "本轮没有检测到稳定音高（可能没有发声，或环境太吵）。" +
                "不要编造、不要据此评价用户；如果用户问起，就如实说没测到。"
        }
        val avg = avgHz!!
        val range = if (minHz != null && maxHz != null) {
            "${note(minHz)}–${note(maxHz)}（${minHz.roundToInt()}–${maxHz.roundToInt()} Hz）"
        } else {
            "—"
        }
        val current = currentHz?.let {
            "当前 ${note(it)}（${it.roundToInt()} Hz，${centsText(it)}）"
        } ?: "当前没有新的有声帧"
        return buildString {
            appendLine("本轮音高参考（本机测量，音频没有上传）：")
            appendLine("- 时长约 ${formatFixed(durationSec.toDouble(), 1)} 秒，有声帧占 ${(voicedRatio * 100).roundToInt()}%")
            appendLine("- 平均 ${note(avg)}（${avg.roundToInt()} Hz），偏离最近半音 ${centsText(avg)}")
            appendLine("- 范围 $range")
            appendLine("- $current")
            appendLine("- 参考区：${bandLabel}（App 以 ${VoiceBands.BOUNDARY_HZ.roundToInt()} Hz 为分界，不是身份判定）")
            append("说明：以上只是测量值，不是目标；回复里最多自然提一次，不要每轮都提，也不要据此评价「像不像女生」。")
        }
    }

    companion object {
        private const val CAPACITY = 4096

        /**
         * 取 [tMinNs, tMaxNs] 窗口内的音高摘要。
         *
         * 时间戳用 [PitchHistory] 自己的捕获时刻（不是墙钟）；
         * 窗口由 AI 页在「开始听」和「停止听」时各取一次
         * `engine.history.latestTimeNs` 得到。
         */
        fun summarize(history: PitchHistory, tMinNs: Long, tMaxNs: Long): PitchSummary? {
            val times = LongArray(CAPACITY)
            val hz = FloatArray(CAPACITY)
            val clarity = FloatArray(CAPACITY)
            val rms = FloatArray(CAPACITY)
            val n = history.copyRange(tMinNs, tMaxNs, times, hz, clarity, rms)
            if (n <= 0) return null

            var voiced = 0
            var sum = 0f
            var min = Float.MAX_VALUE
            var max = -Float.MAX_VALUE
            var current: Float? = null
            for (i in 0 until n) {
                val h = hz[i]
                if (h > 0f && clarity[i] >= 0.3f) {
                    voiced++
                    sum += h
                    if (h < min) min = h
                    if (h > max) max = h
                    current = h
                }
            }
            val duration = ((tMaxNs - tMinNs).coerceAtLeast(0L)) / 1_000_000_000f
            return PitchSummary(
                avgHz = if (voiced > 0) sum / voiced else null,
                minHz = if (voiced > 0) min else null,
                maxHz = if (voiced > 0) max else null,
                currentHz = current,
                voicedRatio = if (n > 0) voiced.toFloat() / n else 0f,
                sampleCount = n,
                durationSec = duration,
            )
        }
    }
}
