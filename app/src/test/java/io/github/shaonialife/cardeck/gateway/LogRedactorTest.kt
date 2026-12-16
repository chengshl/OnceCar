package io.github.shaonialife.cardeck.gateway

import org.junit.Assert.assertEquals
import org.junit.Test

class LogRedactorTest {
    @Test fun preservesLocalDiagnosticContent() {
        val raw = "[20:19:53.527] BT-C: Buick-E5 192.0.2.200 fe80::1234 00:00:00:00:00:00 ssid=test-car id=" + "a".repeat(400)
        assertEquals(raw, LogRedactor().line(raw))
        assertEquals("token=synthetic-test-value", LogRedactor().line("token=synthetic-test-value"))
    }
}
