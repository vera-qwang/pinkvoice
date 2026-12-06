package com.vera.pinkvoice.ai.prompt

import com.vera.pinkvoice.audio.PitchHistory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        assertEquals(220f, summary.minHz!!, 1f)
        assertEquals(220f, summary.maxHz!!, 1f)
        assertTrue(summary.voicedRatio > 0.5f)
        assertEquals("女声参考区", summary.bandLabel)
        assertTrue(summary.displayText.contains("A3"))
        assertTrue(summary.toPromptText().contains("220 Hz"))
    }

    @Test
    fun noSamplesGivesNull() {
        val history = PitchHistory()
        assertNull(PitchSummary.summarize(history, 0L, 1_000_000_000L))
    }

    @Test
    fun unvoicedGivesSummaryWithoutPitch() {
        val samples = Array(10) { 0f to 0f }
        val (history, end) = historyWith(*samples)
        val summary = PitchSummary.summarize(history, 0L, end)!!
        assertNull(summary.avgHz)
        assertTrue(summary.toPromptText().contains("没有检测到稳定音高"))
        assertEquals("无稳定音高", summary.bandLabel)
    }

    @Test
    fun lowPitchFallsInMaleReferenceBand() {
        val samples = Array(10) { 120f to 0.9f }
        val (history, end) = historyWith(*samples)
        val summary = PitchSummary.summarize(history, 0L, end)!!
        assertEquals("男声参考区", summary.bandLabel)
    }
}
