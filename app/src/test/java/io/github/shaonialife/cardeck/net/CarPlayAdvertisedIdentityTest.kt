package io.github.shaonialife.cardeck.net

import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayAdvertisedIdentityTest {
    @Test fun preservesKnownReceiverCompatibility() {
        assertEquals("950.7.1", CarPlayCtrlAdvertiser.SENDER_SRCVERS)
        assertEquals("sender", CarPlayCtrlAdvertiser.SERVICE_NAME)
        assertEquals("_carplay-ctrl._tcp", CarPlayCtrlAdvertiser.SERVICE_TYPE)
    }
}
