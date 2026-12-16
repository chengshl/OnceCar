package io.github.shaonialife.cardeck.launcher

import org.junit.Assert.*
import org.junit.Test

class WindowFullscreenToggleTest {
    @Test fun landscapeWindowButtonIsInsideMapTileLowerLeft() {
        val bounds = WindowFullscreenToggle.bounds(1160, 540, 126, false, 463, 488, 16, 16, false)!!
        assertTrue(bounds.left >= 126f + 16f)
        assertTrue(bounds.top >= 16f)
        assertTrue(bounds.bottom < 540f)
        assertTrue(bounds.contains(bounds.left + 10, bounds.top + 10))
        assertFalse(bounds.contains(20f, 500f))
    }

    @Test fun maximizedButtonMovesToCanvasLowerLeft() {
        val bounds = WindowFullscreenToggle.bounds(1160, 540, 126, false, 463, 488, 16, 16, true)!!
        assertTrue(bounds.left < 126f)
        assertTrue(bounds.bottom <= 540f)
        assertTrue(bounds.contains(bounds.left + 2, bounds.bottom - 2))
    }

    @Test fun portraitWindowButtonFollowsBottomOfTile() {
        val bounds = WindowFullscreenToggle.bounds(540, 1160, 540, true, 508, 472, 16, 16, false)!!
        assertTrue(bounds.left >= 16f)
        assertTrue(bounds.top >= 16f)
        assertTrue(bounds.bottom < 16f + 472f)
    }

    @Test fun standaloneLandscapeWindowAndFullscreenUseCorrectAnchors() {
        val original = WindowFullscreenToggle.appBounds(1160, 540, 126, 0, 1034, 540, false)!!
        assertTrue(original.left > 126f)
        assertTrue(original.bottom <= 540f)
        val expanded = WindowFullscreenToggle.appBounds(1160, 540, 126, 0, 1034, 540, true)!!
        assertTrue(expanded.left < 126f)
        assertTrue(expanded.bottom <= 540f)
    }

    @Test fun standaloneSafeFitAndPortraitDockAreSupported() {
        val safe = WindowFullscreenToggle.appBounds(1160, 540, 170, 24, 850, 450, false)!!
        assertTrue(safe.left >= 170f)
        assertTrue(safe.bottom < 474f)
        val portrait = WindowFullscreenToggle.appBounds(540, 1160, 0, 0, 540, 1040, false)!!
        assertTrue(portrait.left > 0f)
        assertTrue(portrait.bottom < 1040f)
        assertTrue(portrait.top > 0f)
    }

    @Test fun dragClampsWithinSafeWindowAndKeepsDefaultAnchor() {
        val range = WindowFullscreenToggle.appRange(1160, 540, 170, 24, 850, 450, false)!!
        val initial = range.at(0f, 1f)
        assertEquals(WindowFullscreenToggle.appBounds(1160, 540, 170, 24, 850, 450, false), initial)
        val pos = range.position(5000f, -100f)
        assertEquals(1f, pos.first, 0f)
        assertEquals(0f, pos.second, 0f)
        val moved = range.at(pos.first, pos.second)
        assertTrue(moved.right < 1020f)
        assertTrue(moved.top > 24f)
        assertTrue(moved.contains(moved.left + 1f, moved.top + 1f))
        assertFalse(moved.contains(initial.left + 1f, initial.top + 1f))
    }

    @Test fun normalizedPositionSurvivesFullscreenAndPortraitResize() {
        val tile = WindowFullscreenToggle.range(1160, 540, 126, false, 463, 488, 16, 16, false)!!
        val expanded = WindowFullscreenToggle.range(1160, 540, 126, false, 463, 488, 16, 16, true)!!
        val portrait = WindowFullscreenToggle.range(540, 1160, 540, true, 508, 472, 16, 16, false)!!
        for (range in listOf(tile, expanded, portrait)) {
            val bounds = range.at(.75f, .25f)
            val position = range.position(bounds.left, bounds.top)
            assertEquals(.75f, position.first, .0001f)
            assertEquals(.25f, position.second, .0001f)
        }
    }

    @Test fun unavailableDisplayHidesControl() {
        assertNull(WindowFullscreenToggle.bounds(0, 540, 126, false, 463, 488, 16, 16, false))
    }
}
