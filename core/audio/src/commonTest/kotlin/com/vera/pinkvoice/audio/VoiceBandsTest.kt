package com.vera.pinkvoice.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VoiceBandsTest {

    @Test
    fun boundariesAre165And185() {
        assertEquals(165.0, VoiceBands.TRANSITION_START_HZ)
        assertEquals(185.0, VoiceBands.FEMALE_START_HZ)
    }

    @Test
    fun gradientRangeIsSlightlyWiderThanJudgementBoundaries() {
        assertEquals(160.0, VoiceBands.TRANSITION_GRADIENT_START_HZ)
        assertEquals(190.0, VoiceBands.TRANSITION_GRADIENT_END_HZ)
        assertTrue(VoiceBands.TRANSITION_GRADIENT_START_HZ < VoiceBands.TRANSITION_START_HZ)
        assertTrue(VoiceBands.TRANSITION_GRADIENT_END_HZ > VoiceBands.FEMALE_START_HZ)
    }

    @Test
    fun boundariesBelongToUpperBand() {
        assertEquals(VoiceBand.Male, VoiceBands.bandOf(164.99))
        assertEquals(VoiceBand.Transition, VoiceBands.bandOf(165.0))
        assertEquals(VoiceBand.Transition, VoiceBands.bandOf(184.99))
        assertEquals(VoiceBand.Female, VoiceBands.bandOf(185.0))
    }

    @Test
    fun bandsCoverLowAndHighFrequencies() {
        assertEquals(VoiceBand.Male, VoiceBands.bandOf(41.2))
        assertEquals(VoiceBand.Male, VoiceBands.bandOf(164.81))
        assertEquals(VoiceBand.Transition, VoiceBands.bandOf(174.61))
        assertEquals(VoiceBand.Female, VoiceBands.bandOf(220.0))
        assertEquals(VoiceBand.Female, VoiceBands.bandOf(880.0))
    }

    @Test
    fun femaleBandIsOnlyAbove185() {
        assertFalse(VoiceBands.isFemaleBand(164.99))
        assertFalse(VoiceBands.isFemaleBand(165.0))
        assertFalse(VoiceBands.isFemaleBand(184.99))
        assertTrue(VoiceBands.isFemaleBand(185.0))
    }
}
