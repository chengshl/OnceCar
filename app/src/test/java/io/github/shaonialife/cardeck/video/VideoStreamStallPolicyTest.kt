package io.github.shaonialife.cardeck.video

import org.junit.Assert.*
import org.junit.Test

class VideoStreamStallPolicyTest {
    @Test fun checksOnlyRunningStreamWithMonotonicProgress() {
        assertFalse(VideoStreamStallPolicy.isStalled(20_999, 1_000, 20_000, true))
        assertTrue(VideoStreamStallPolicy.isStalled(21_000, 1_000, 20_000, true))
        assertFalse(VideoStreamStallPolicy.isStalled(21_000, 1_000, 20_000, false))
        assertFalse(VideoStreamStallPolicy.isStalled(21_000, 0, 20_000, true))
        assertFalse(VideoStreamStallPolicy.isStalled(500, 1_000, 20_000, true))
        assertFalse(VideoStreamStallPolicy.isStalled(21_000, 1_000, 0, true))
    }
}
