package io.github.shaonialife.cardeck.launcher

import org.junit.Assert.*
import org.junit.Test
import io.github.shaonialife.cardeck.render.DASH_GAP_PX

class PinnedCardTest {
    @Test fun selectedAppOnlyAndMissingAppFallback() {
        assertEquals("qq", resolveDashCard("app", "qq") { it })
        assertNull(resolveDashCard<String>("music", "qq") { error("music must not resolve app") })
        assertNull(resolveDashCard<String>("app", "qq") { null })
    }
    @Test fun landscapeSafeAreaAndDockExclusion() {
        val r = pinnedCardRect(false, 1000, 540, 120, 620f, 30, 40)!!
        assertEquals((620f + DASH_GAP_PX / 2f).toInt(), r.left)
        assertEquals(30, r.top)
        assertEquals(500, r.bottom)
        assertNull(r.point(50, 250, r.width, r.height, false))
        assertEquals(0 to 0, r.point(r.left, r.top, r.width, r.height, false))
        assertEquals((r.width-1) to (r.height-1), r.point(r.right, r.bottom, r.width, r.height, true))
    }
    @Test fun landscapePinnedCardRespectsReceiverRightInset() {
        val baseline = pinnedCardRect(false, 1000, 540, 120, 620f, 30, 40)!!
        val inset = 90
        val r = pinnedCardRect(false, 1000, 540, 120, 620f, 30, 40, inset)!!
        assertEquals(baseline.right - inset, r.right)
        assertEquals(baseline.width - inset, r.width)
        assertEquals(baseline.left, r.left)
        assertEquals(baseline.top, r.top)
        assertEquals(baseline.bottom, r.bottom)
        assertNull(r.point(r.right, r.top, r.width, r.height, false))
        assertEquals((r.width - 1) to 0, r.point(r.right - 1, r.top, r.width, r.height, false))
        assertNull(pinnedCardRect(false, 1000, 540, 120, 620f, 30, 40, 600))
    }
    @Test fun portraitCardIsBelowMapAndAboveDock() {
        val r = pinnedCardRect(true, 540, 1000, 0, 500f, 16, 16)!!
        assertEquals((500f + DASH_GAP_PX / 2f).toInt(), r.top)
        assertTrue(r.bottom < 1000)
        assertNull(r.point(270, 1001, r.width, r.height, false))
        assertNull(r.point(270, 100, r.width, r.height, false))
    }
}
