package io.github.shaonialife.cardeck.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaArtRecheckPolicyTest {
    @Test
    fun metadataChangeAlwaysRechecksAndPollingRechecksOnlyWithinTenSecondWindow() {
        // 收到 onMetadataChanged 随时立即重读 Bitmap，打破 QQ音乐默认音符占位图锁死缓存
        assertTrue(
            MediaListenerService.shouldRecheckCachedBitmap(
                forceArtRecheck = true,
                elapsedSinceKeyChangeMs = 60_000L,
                elapsedSinceLastCheckMs = 0L,
            ),
        )
        // 切歌前 10 秒内：间隔不足 2 秒不重读，满 2 秒兜底重检一次
        assertFalse(
            MediaListenerService.shouldRecheckCachedBitmap(
                forceArtRecheck = false,
                elapsedSinceKeyChangeMs = 3_000L,
                elapsedSinceLastCheckMs = 1_000L,
            ),
        )
        assertTrue(
            MediaListenerService.shouldRecheckCachedBitmap(
                forceArtRecheck = false,
                elapsedSinceKeyChangeMs = 4_000L,
                elapsedSinceLastCheckMs = 2_000L,
            ),
        )
        // 切歌超过 10 秒后：定时轮询不再重读 Bitmap，零开销复用缓存
        assertFalse(
            MediaListenerService.shouldRecheckCachedBitmap(
                forceArtRecheck = false,
                elapsedSinceKeyChangeMs = 10_000L,
                elapsedSinceLastCheckMs = 5_000L,
            ),
        )
    }
}
