package io.github.shaonialife.cardeck.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashMediaLayoutMetricsTest {
    @Test
    fun e5FullHeightCardUsesCenteredHeroLayoutWithLargeCover() {
        val m = DashMediaLayoutMetrics.compute(widthDp = 360f, heightDp = 370f)
        assertTrue(m.stacked)
        assertTrue(m.showCover)
        assertTrue("cover=${m.coverSizeDp}", m.coverSizeDp in 130f..156f)
        assertTrue("title=${m.titleSp}", m.titleSp >= 19f)
        assertTrue("play=${m.playButtonDp}", m.playButtonDp >= 56f)
        assertTrue("gap=${m.buttonGapDp}", m.buttonGapDp >= 24f)
    }

    @Test
    fun narrowCardScalesDownGracefullyWithoutHidingStackedCover() {
        val m = DashMediaLayoutMetrics.compute(widthDp = 200f, heightDp = 370f)
        assertTrue(m.stacked)
        assertTrue(m.showCover)
        assertTrue("cover=${m.coverSizeDp}", m.coverSizeDp in 76f..115f)
        assertTrue("play=${m.playButtonDp}", m.playButtonDp == 48f)
    }

    @Test
    fun wideShortCardSwitchesToHorizontalHeroLayout() {
        val m = DashMediaLayoutMetrics.compute(widthDp = 480f, heightDp = 220f)
        assertFalse(m.stacked)
        assertTrue(m.showCover)
        assertTrue("cover=${m.coverSizeDp}", m.coverSizeDp in 80f..120f)
    }
}
