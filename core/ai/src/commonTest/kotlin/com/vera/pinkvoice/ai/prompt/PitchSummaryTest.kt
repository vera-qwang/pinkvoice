package com.vera.pinkvoice.ai.prompt

import com.vera.pinkvoice.audio.PitchHistory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.Test

class PitchSummaryTest {

    private fun historyWith(vararg samples: Pair<Float, Float>): Pair<PitchHistory, Long> {
        val history = PitchHistory()
        var t = 0L
        for ((hz, clarity) in samples) {
            history.add(t, hz, clarity, 0.1f)
            t += 20_000_000L
        }
        return history to t
    }

    @Test
    fun summarisesStablePitch() {
        val samples = Array(10) { 220f to 0.9f }
        val (history, end) = historyWith(*samples)
        val summary = PitchSummary.summarize(history, 0L, end)
        assertNotNull(summary)
        summary!!
        assertEquals(220f, summary.avgHz!!, 1f)
        assertEquals(220f, summary.currentHz!!, 1f)
        // 中位数与分位数（论文口径）
        assertEquals(220f, summary.medianHz!!, 1f)
        assertEquals(220f, summary.p5Hz!!, 1f)
        assertEquals(220f, summary.p95Hz!!, 1f)
        assertEquals(0f, summary.rangeHz!!, 1f)
        assertTrue(summary.voicedRatio > 0.5f)
        assertEquals("女声参考区", summary.bandLabel)
        assertTrue(summary.displayText.contains("A3"))
        assertTrue(summary.toPromptText().contains("220 Hz"))
        assertTrue(summary.toPromptText().contains("音域"))
    }

    @Test
    fun unvoicedGivesSummaryWithoutPitch() {
        val samples = Array(10) { 0f to 0f }
        val (history, end) = historyWith(*samples)
        val summary = PitchSummary.summarize(history, 0L, end)!!
        assertNull(summary.avgHz)
        assertNull(summary.medianHz)
        assertNull(summary.p5Hz)
        assertNull(summary.p95Hz)
        assertNull(summary.rangeHz)
        assertTrue(summary.toPromptText().contains("没有检测到稳定音高"))
        assertEquals("无稳定音高", summary.bandLabel)
    }

    @Test
    fun noSamplesGivesNull() {
        val history = PitchHistory()
        assertNull(PitchSummary.summarize(history, 0L, 1_000_000_000L))
    }

    @Test
    fun lowPitchFallsInMaleReferenceBand() {
        val samples = Array(10) { 120f to 0.9f }
        val (history, end) = historyWith(*samples)
        val summary = PitchSummary.summarize(history, 0L, end)!!
        assertEquals("男声参考区", summary.bandLabel)
    }

    @Test
    fun midPitchFallsInTransitionReferenceBand() {
        val samples = Array(10) { 175f to 0.9f }
        val (history, end) = historyWith(*samples)
        val summary = PitchSummary.summarize(history, 0L, end)!!
        assertEquals("中性参考区", summary.bandLabel)
        val prompt = summary.toPromptText()
        assertTrue(prompt.contains("中性参考区"))
        assertTrue(prompt.contains("165–185 Hz 中性区"))
    }

    @Test
    fun bandBoundariesMatchSharedCore() {
        assertEquals("男声参考区", summaryAt(164f).bandLabel)
        assertEquals("中性参考区", summaryAt(165f).bandLabel)
        assertEquals("中性参考区", summaryAt(184f).bandLabel)
        assertEquals("女声参考区", summaryAt(185f).bandLabel)
    }

    private fun summaryAt(hz: Float): PitchSummary {
        val samples = Array(4) { hz to 0.9f }
        val (history, end) = historyWith(*samples)
        return PitchSummary.summarize(history, 0L, end)!!
    }
}
