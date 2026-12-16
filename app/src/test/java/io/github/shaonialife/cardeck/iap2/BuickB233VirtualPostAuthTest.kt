package io.github.shaonialife.cardeck.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuickB233VirtualPostAuthTest {
    @Test
    fun capabilityListUsesNetworkOrderU16() {
        val ids = BuickB233VirtualPostAuth.receiveIds(
            byteArrayOf(0x4e, 0x0c, 0xa1.toByte(), 0x00, 0x50, 0x01),
        )
        assertEquals(setOf(0x4E0C, 0xA100, 0x5001), ids)
    }

    @Test
    fun burstOnlyContainsAdvertisedMessages() {
        val selected = BuickB233VirtualPostAuth.burst(
            setOf(0x4E0C, 0x4E0A, 0x5001),
            atMillis = 1_700_000_000_000L,
            sessionId = "TEST-SESSION",
        )
        assertEquals(listOf(0x4E0C, 0x4E0A), selected.map { it.first })
        assertEquals("TEST-SESSION", Iap2Csm.parseParams(selected[0].second)[0].value.decodeToString())
        assertTrue(selected.all { Iap2Csm.encode(it.first, it.second).size >= Iap2Csm.HEADER_BYTES })
    }

    @Test
    fun subscriptionsAreReactiveAndUseValidIdleFrames() {
        val requests = mapOf(0x5000 to 0x5001, 0x4157 to 0x4158, 0x4154 to 0x4155, 0x4170 to 0x4171)
        for ((request, reply) in requests) {
            val actual = BuickB233VirtualPostAuth.replyToSubscription(request)
            assertEquals(reply, actual?.first)
            assertTrue((actual?.second?.size ?: 0) > 0)
        }
        assertEquals(null, BuickB233VirtualPostAuth.replyToSubscription(0xA101))
    }

    @Test
    fun missingOrMalformedCapabilityListDoesNotGenerateUnsolicitedMessages() {
        assertTrue(BuickB233VirtualPostAuth.receiveIds(null).isEmpty())
        assertTrue(BuickB233VirtualPostAuth.receiveIds(byteArrayOf(0x4e)).isEmpty())
        assertFalse(BuickB233VirtualPostAuth.burst(setOf(0x5001)).isNotEmpty())
    }

    @Test
    fun optionalB233NotificationsUseBestEffortAck() {
        assertFalse(BuickB233VirtualPostAuth.shouldAwaitVirtualCsmAck(true, 0x5001))
        assertFalse(BuickB233VirtualPostAuth.shouldAwaitVirtualCsmAck(true, 0x4171))
        assertTrue(BuickB233VirtualPostAuth.shouldAwaitVirtualCsmAck(true, 0x1D00))
        assertTrue(BuickB233VirtualPostAuth.shouldAwaitVirtualCsmAck(true, 0xAA05))
        assertTrue(BuickB233VirtualPostAuth.shouldAwaitVirtualCsmAck(false, 0x5001))
        assertTrue(BuickB233VirtualPostAuth.shouldAwaitVirtualCsmAck(false, 0x4171))
    }

    @Test
    fun nowPlayingUpdateEncodesPlayingMetadataAndFallsBackToIdle() {
        val idle = BuickB233VirtualPostAuth.encodeNowPlayingUpdate(null, null, playing = false)
        assertTrue(idle.contentEquals(BuickB233VirtualPostAuth.replyToSubscription(0x5000)!!.second))

        val body =
            BuickB233VirtualPostAuth.encodeNowPlayingUpdate(
                title = "往事随风",
                artist = "齐秦",
                playing = true,
                durationMs = 265_000L,
                positionMs = 12_345L,
                appName = BuickB233VirtualPostAuth.displayAppName("com.tencent.qqmusic"),
                bundleId = "com.tencent.qqmusic",
                artworkFileTransferId = 0x82,
            )
        val groups = Iap2Csm.parseParams(body).associateBy { it.id }
        val itemParams = Iap2Csm.parseParams(groups[0]!!.value).associateBy { it.id }
        val playParams = Iap2Csm.parseParams(groups[1]!!.value).associateBy { it.id }

        assertEquals("往事随风", itemParams[1]!!.asString())
        assertEquals("齐秦", itemParams[12]!!.asString())
        assertEquals(8, itemParams[0]!!.value.size)
        assertEquals(0x82, itemParams[26]!!.value[0].toInt() and 0xFF)
        assertEquals(1, playParams[0]!!.value[0].toInt() and 0xFF) // Playing
        assertEquals("QQ音乐", playParams[7]!!.asString())
        assertEquals("com.tencent.qqmusic", playParams[16]!!.asString())

        val withoutArt =
            BuickB233VirtualPostAuth.encodeNowPlayingUpdate(
                title = "天亮了",
                artist = "韩红",
                playing = true,
                artworkFileTransferId = null,
            )
        val noArtItemParams =
            Iap2Csm.parseParams(Iap2Csm.parseParams(withoutArt).first { it.id == 0 }.value).associateBy { it.id }
        assertFalse(noArtItemParams.containsKey(26))
    }
}
