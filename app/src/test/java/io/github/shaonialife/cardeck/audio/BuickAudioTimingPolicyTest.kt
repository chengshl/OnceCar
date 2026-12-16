package io.github.shaonialife.cardeck.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuickAudioTimingPolicyTest {
    private val aacMedia =
        AudioProfile(
            audioType = "media",
            formatBit = 1L shl 23,
            sampleRate = 48_000,
            latencyMs = 250L,
            streamType = 102L,
            codec = AudioCodec.AAC_LC,
        )

    @Test
    fun b233ModernAacMediaUsesPassiveRtcpMode() {
        assertTrue(BuickAudioTimingPolicy.useModernSenderTiming(true, aacMedia))
        assertTrue(BuickAudioTimingPolicy.useModernSenderTiming(true, aacMedia.copy(audioType = "MEDIA")))
    }

    @Test
    fun otherReceiversAndPcmKeepLegacySyncBehavior() {
        assertFalse(BuickAudioTimingPolicy.useModernSenderTiming(false, aacMedia))
        assertFalse(
            BuickAudioTimingPolicy.useModernSenderTiming(
                true,
                AudioProfile("media", 1L shl 15, 48_000, 250L, 100L, AudioCodec.PCM),
            ),
        )
        assertFalse(BuickAudioTimingPolicy.useModernSenderTiming(true, aacMedia.copy(audioType = "compatibility")))
    }

    @Test
    fun b233PrioritizesAac102BeforePcm100() {
        val pcmMedia = AudioProfile("media", 1L shl 15, 48_000, 250L, 100L, AudioCodec.PCM)
        val b233Order = BuickAudioTimingPolicy.orderCandidates(true, listOf(aacMedia), listOf(pcmMedia))
        org.junit.Assert.assertEquals(listOf(aacMedia, pcmMedia), b233Order)

        val otherOrder = BuickAudioTimingPolicy.orderCandidates(false, listOf(aacMedia), listOf(pcmMedia))
        org.junit.Assert.assertEquals(listOf(aacMedia, pcmMedia), otherOrder)
    }
}
