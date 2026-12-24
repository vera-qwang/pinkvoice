package com.vera.pinkvoice.ai.prompt

import com.vera.pinkvoice.audio.PitchHistory
import com.vera.pinkvoice.audio.PitchMath
import com.vera.pinkvoice.audio.PitchStats
import com.vera.pinkvoice.audio.VoiceBand
import com.vera.pinkvoice.audio.VoiceBands
import com.vera.pinkvoice.audio.formatFixed
import kotlin.math.roundToInt

/**
 * 用户说完一轮后、从本机音高历史里算出来的摘要。
 *
 * 只把这份**文字**发给 LLM，音频和原始 PCM 不出设备。
 * 摘要里的「参考区」和 App 的色带同源（165 Hz / 185 Hz 两处分界），不是身份判定。
 */
data class PitchSummary(
    /** 有声帧的**算术平均**音高（Hz）。 */
    val avgHz: Float?,
    /** 有声帧的**中位**音高（Hz）—— 论文口径。 */
    val medianHz: Float?,
    /** 有声帧的 5 百分位（Hz）。 */
    val p5Hz: Float?,
    /** 有声帧的 95 百分位（Hz）。 */
    val p95Hz: Float?,
    val currentHz: Float?,
    val voicedRatio: Float,
    val sampleCount: Int,
    val durationSec: Float,
) {
    val hasPitch: Boolean get() = avgHz != null

    /**
     * **F0 音域** = P95 − P5（Hz）。
     *
     * 论文口径：音域由分位数决定，不由 max/min 决定 ——
     * 后者会被一次八度误判拉宽整整一个八度。
     */
    val rangeHz: Float?
        get() = if (p5Hz != null && p95Hz != null) p95Hz - p5Hz else null

    private val referenceHz: Float? get() = avgHz ?: currentHz

    val bandLabel: String
        get() {
            val hz = referenceHz ?: return "无稳定音高"
            return when (VoiceBands.bandOf(hz.toDouble())) {
                VoiceBand.Male -> "男声参考区"
                VoiceBand.Transition -> "中性参考区"
                VoiceBand.Female -> "女声参考区"
            }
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
            val range = if (p5Hz != null && p95Hz != null) {
                " · ${note(p5Hz)}–${note(p95Hz)}"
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
        val median = medianHz
        val range = if (p5Hz != null && p95Hz != null) {
            "${note(p5Hz)}–${note(p95Hz)}（${p5Hz.roundToInt()}–${p95Hz.roundToInt()} Hz）"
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
            appendLine(
                if (median != null) {
                    "- 中位 ${note(median)}（${median.roundToInt()} Hz）"
                } else {
                    "- 中位 —"
                }
            )
            appendLine("- 音域（P5–P95）$range")
            appendLine("- $current")
            appendLine(
                "- 参考区：${bandLabel}（App 参考区：165 Hz 以下男声区，" +
                    "165–185 Hz 中性区，185 Hz 及以上女声区；不是身份判定）"
            )
            append("说明：以上只是测量值，不是目标；回复里最多自然提一次，不要每轮都提，也不要据此评价「像不像女生」。")
        }
    }

    companion object {
        private const val CAPACITY = 4096

        /**
         * 取 [tMinNs, tMaxNs] 窗口内的音高摘要。
         *
         * 时间戳用 [PitchHistory] 自己的捕获时刻（不是墙钟）；
         * 窗口由 AI 会话在「开始听」和「停止听」时各取一次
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
            var voicedN = 0
            var current: Float? = null
            // 本地暂存区，不放 companion：那是**共享状态**，
            // 两个线程同时 summarize 就会互相踩。整轮只调一次，这点分配不算什么。
            val scratch = FloatArray(CAPACITY)
            for (i in 0 until n) {
                val h = hz[i]
                // 与实时窗口统计（PitchHistory.statsIn）共用带电平门限的判据，
                // 避免 -68 dBFS 的环境工频嗡声被算进发给 AI 的音高摘要。
                if (PitchStats.isAudible(h, clarity[i], rms[i])) {
                    voiced++
                    sum += h
                    if (voicedN < scratch.size) scratch[voicedN++] = h
                    current = h
                }
            }
            val dist = PitchStats.distribution(scratch, voicedN)
            val duration = ((tMaxNs - tMinNs).coerceAtLeast(0L)) / 1_000_000_000f
            return PitchSummary(
                avgHz = if (voiced > 0) sum / voiced else null,
                medianHz = dist?.medianHz,
                p5Hz = dist?.p5Hz,
                p95Hz = dist?.p95Hz,
                currentHz = current,
                voicedRatio = if (n > 0) voiced.toFloat() / n else 0f,
                sampleCount = n,
                durationSec = duration,
            )
        }
    }
}
