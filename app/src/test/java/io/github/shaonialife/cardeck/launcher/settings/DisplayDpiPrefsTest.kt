package io.github.shaonialife.cardeck.launcher.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayDpiPrefsTest {
    @Test fun priorityAndOrdinaryFallback() {
        assertEquals(140, DisplayPrefs.resolveDpi(140, 160, 180, true))
        assertEquals(160, DisplayPrefs.resolveDpi(0, 160, 180, true))
        assertEquals(180, DisplayPrefs.resolveDpi(0, 160, 180, false))
        assertEquals(0, DisplayPrefs.resolveDpi(0, 0, 0, true))
    }

    @Test fun validatesBoundsAndStep() {
        assertEquals(120, DisplayPrefs.normalizeDpi(120))
        assertEquals(320, DisplayPrefs.normalizeDpi(320))
        assertEquals(0, DisplayPrefs.normalizeDpi(110))
        assertEquals(0, DisplayPrefs.normalizeDpi(321))
        assertEquals(0, DisplayPrefs.normalizeDpi(155))
        assertEquals(180, DisplayPrefs.resolveDpi(-1, 999, 180, true))
    }
}
