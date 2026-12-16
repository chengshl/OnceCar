package io.github.shaonialife.cardeck.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayLinkHealthTest {
    @Test
    fun transientTimeoutRecoversButThreeFailuresDegrade() {
        val health = AirPlayLinkHealth()
        assertTrue(health.startFeedback())
        assertFalse(health.startFeedback())
        repeat(2) { health.feedbackResult(false) }
        assertNull(health.warning())
        health.feedbackResult(false)
        assertNotNull(health.warning())
        health.feedbackResult(true)
        assertNull(health.warning())
        health.stopFeedback()
        assertNotNull(health.warning())
    }

    @Test
    fun eventLossIsIndependentAndRetiredGenerationCannotAffectNewHealth() {
        val old = AirPlayLinkHealth()
        val current = AirPlayLinkHealth()
        old.eventLost()
        assertNotNull(old.warning())
        assertNull(current.warning())
        current.eventLost()
        current.eventConnected()
        assertNull(current.warning())
    }

    @Test
    fun actualSendCountAndGapAreMeasuredNotAssumed() {
        val health = AirPlayLinkHealth()
        health.feedbackSent(100L)
        health.feedbackSent(1_700L)
        assertEquals(2L, health.snapshot().feedbackSent)
        assertEquals(1_600L, health.snapshot().lastGapMs)
    }
}
