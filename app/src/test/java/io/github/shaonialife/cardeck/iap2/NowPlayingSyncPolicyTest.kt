package io.github.shaonialife.cardeck.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NowPlayingSyncPolicyTest {
    @Test
    fun trackChangeWithoutArtworkSendsZeroByteSetupToClearCarCacheOnce() {
        val policy = NowPlayingArtworkPolicy()
        val sender = Iap2FileTransferSender()
        val songAArt = ByteArray(128) { (it + 1).toByte() }

        val d1 =
            policy.decide(
                trackKey = "以父之名|周杰伦",
                artBytes = songAArt,
                forceArtwork = false,
                hasFileTransfer = true,
                fileTransferVersion = 2,
                nowMs = 1_000L,
                sender = sender,
            )
        assertEquals(0x80, d1.ftIdForUpdate)
        assertNotNull(d1.setupPacket)
        assertFalse(d1.isClearCache)

        // 切到新歌但新图未就绪：必须发 size=0 Setup（新 ftId）清车机旧封面缓存，并取消上一笔挂起传输
        val d2 =
            policy.decide(
                trackKey = "只爱你一个人|任贤齐",
                artBytes = null,
                forceArtwork = false,
                hasFileTransfer = true,
                fileTransferVersion = 2,
                nowMs = 2_000L,
                sender = sender,
            )
        assertEquals(0x81, d2.ftIdForUpdate)
        assertTrue(d2.isClearCache)
        assertNotNull(d2.cancelPreviousPacket)
        val clearSetup = d2.setupPacket!!
        assertEquals(12, clearSetup.size)
        assertEquals(0x81, clearSetup[0].toInt() and 0xFF)
        assertEquals(0x04, clearSetup[1].toInt() and 0xFF)
        assertTrue(clearSetup.copyOfRange(2, 10).all { it == 0.toByte() })
        assertEquals(0x02, clearSetup[11].toInt() and 0xFF)
        assertNull(sender.activeFtId) // 0 字节清缓存不占活动传输槽

        // 同一首无图歌再次刷新状态（playing=false -> true）：复用 0x81，不再重复发清缓存 Setup
        val d3 =
            policy.decide(
                trackKey = "只爱你一个人|任贤齐",
                artBytes = null,
                forceArtwork = false,
                hasFileTransfer = true,
                fileTransferVersion = 2,
                nowMs = 2_300L,
                sender = sender,
            )
        assertEquals(0x81, d3.ftIdForUpdate)
        assertNull(d3.setupPacket)
    }

    @Test
    fun stalePreviousArtworkIsSuppressedDuringTrackSwitchThenAllowedAfterWindow() {
        val policy = NowPlayingArtworkPolicy(staleArtGuardMs = 2_500L)
        val sender = Iap2FileTransferSender()
        val albumArt = ByteArray(200) { (it * 5 + 3).toByte() }
        val newArt = ByteArray(200) { (it * 9 + 7).toByte() }

        val song1 =
            policy.decide(
                trackKey = "以父之名|周杰伦",
                artBytes = albumArt,
                forceArtwork = false,
                hasFileTransfer = true,
                fileTransferVersion = 2,
                nowMs = 1_000L,
                sender = sender,
            )
        assertEquals(0x80, song1.ftIdForUpdate)
        assertNotNull(song1.setupPacket)

        // 切歌瞬间（+0ms）播放器仍残留上一首相同封面：抑制旧图并先清车机缓存
        val stale =
            policy.decide(
                trackKey = "晴天|周杰伦",
                artBytes = albumArt,
                forceArtwork = false,
                hasFileTransfer = true,
                fileTransferVersion = 2,
                nowMs = 5_000L,
                sender = sender,
            )
        assertTrue(stale.suppressedStaleArt)
        assertTrue(stale.isClearCache)
        assertEquals(0x81, stale.ftIdForUpdate)
        assertNotNull(stale.setupPacket)

        // 若 2.5 秒后仍为同一封面（同专辑连播确为同图）：自动放行并分配新 ftId 传输
        val sameAlbumAllowed =
            policy.decide(
                trackKey = "晴天|周杰伦",
                artBytes = albumArt,
                forceArtwork = false,
                hasFileTransfer = true,
                fileTransferVersion = 2,
                nowMs = 7_600L,
                sender = sender,
            )
        assertFalse(sameAlbumAllowed.suppressedStaleArt)
        assertFalse(sameAlbumAllowed.isClearCache)
        assertEquals(0x82, sameAlbumAllowed.ftIdForUpdate)
        assertNotNull(sameAlbumAllowed.setupPacket)

        // 同歌进度心跳：复用 0x82，绝不重复发 Setup
        val heartbeat =
            policy.decide(
                trackKey = "晴天|周杰伦",
                artBytes = albumArt,
                forceArtwork = false,
                hasFileTransfer = true,
                fileTransferVersion = 2,
                nowMs = 10_600L,
                sender = sender,
            )
        assertEquals(0x82, heartbeat.ftIdForUpdate)
        assertNull(heartbeat.setupPacket)

        // 切歌瞬间立刻拿到全新封面：无需等待，立即发送新 ftId
        val freshSong =
            policy.decide(
                trackKey = "只爱你一个人|任贤齐",
                artBytes = newArt,
                forceArtwork = false,
                hasFileTransfer = true,
                fileTransferVersion = 2,
                nowMs = 12_000L,
                sender = sender,
            )
        assertFalse(freshSong.suppressedStaleArt)
        assertFalse(freshSong.isClearCache)
        assertNotEquals(0x82, freshSong.ftIdForUpdate)
        assertNotNull(freshSong.setupPacket)
    }

    @Test
    fun progressGateTriggersOnMetadataSeekAndThreeSecondHeartbeatOnlyWhilePlaying() {
        val gate = NowPlayingProgressGate(seekThresholdMs = 1_500L, progressHeartbeatMs = 3_000L)
        val digest = "只爱你一个人|任贤齐|true|240000|com.tencent.qqmusic|123"

        assertEquals(
            NowPlayingProgressGate.Reason.METADATA_OR_STATE,
            gate.evaluate(digest, playing = true, positionMs = 0L, nowElapsedMs = 10_000L),
        )
        // 1 秒后正常走到 1000ms：未满 3 秒且无 Seek -> 不发
        assertEquals(
            NowPlayingProgressGate.Reason.NONE,
            gate.evaluate(digest, playing = true, positionMs = 1_000L, nowElapsedMs = 11_000L),
        )
        // 3 秒后正常走到 3000ms：触发周期进度心跳
        assertEquals(
            NowPlayingProgressGate.Reason.PERIODIC_PROGRESS,
            gate.evaluate(digest, playing = true, positionMs = 3_000L, nowElapsedMs = 13_000L),
        )
        // 1 秒后用户拖动进度条跳到 45000ms：立即触发 SEEK
        assertEquals(
            NowPlayingProgressGate.Reason.SEEK,
            gate.evaluate(digest, playing = true, positionMs = 45_000L, nowElapsedMs = 14_000L),
        )
        // 暂停后不再发周期心跳
        val pausedDigest = "只爱你一个人|任贤齐|false|240000|com.tencent.qqmusic|123"
        assertEquals(
            NowPlayingProgressGate.Reason.METADATA_OR_STATE,
            gate.evaluate(pausedDigest, playing = false, positionMs = 45_000L, nowElapsedMs = 15_000L),
        )
        assertEquals(
            NowPlayingProgressGate.Reason.NONE,
            gate.evaluate(pausedDigest, playing = false, positionMs = 45_000L, nowElapsedMs = 25_000L),
        )
    }
}
