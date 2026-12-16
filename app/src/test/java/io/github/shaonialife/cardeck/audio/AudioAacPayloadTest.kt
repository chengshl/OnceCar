package io.github.shaonialife.cardeck.audio

import io.github.shaonialife.cardeck.airplay.AirPlayCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** AAC-LC 裸帧封装、PCM 大端换序、首包 Marker 位与 0xD4 同步包回归测试。 */
class AudioAacPayloadTest {
    private val key = ByteArray(32) { (it * 11 + 3).toByte() }

    private fun sender(codec: AudioCodec) =
        AudioSender(
            host = "127.0.0.1",
            dataPort = 5000,
            streamKey = key,
            log = {},
            codec = codec,
            streamType = if (codec == AudioCodec.AAC_LC) 102L else 100L,
        )

    @Test
    fun aacFrameGoesOnTheWireByteForByte() {
        val frame = ByteArray(557) { index -> ((index * 37 + 0x21) and 0xFF).toByte() }
        val wire = sender(AudioCodec.AAC_LC).sealPacket(frame, 0, 0, 0)
        val decrypted =
            AirPlayCrypto.chachaOpen(
                key,
                ByteArray(12).also { wire.copyOfRange(wire.size - 8, wire.size).copyInto(it, 4) },
                wire.copyOfRange(12, wire.size - 8),
                wire.copyOfRange(4, 12),
            )
        assertArrayEquals(frame, decrypted)
    }

    @Test
    fun pcmIsStillByteSwapped() {
        val pcm = byteArrayOf(0x34, 0x12, 0x78, 0x56)
        val wire = sender(AudioCodec.PCM).sealPacket(pcm, 0, 0, 0)
        val decrypted =
            AirPlayCrypto.chachaOpen(
                key,
                ByteArray(12).also { wire.copyOfRange(wire.size - 8, wire.size).copyInto(it, 4) },
                wire.copyOfRange(12, wire.size - 8),
                wire.copyOfRange(4, 12),
            )
        assertArrayEquals(byteArrayOf(0x12, 0x34, 0x56, 0x78), decrypted)
    }

    @Test
    fun firstPacketCarriesMarkerBit() {
        val frame = ByteArray(16)
        val first = sender(AudioCodec.AAC_LC).sealPacket(frame, 0, 0, 0, marker = true)
        val second = sender(AudioCodec.AAC_LC).sealPacket(frame, 1, 1024, 1, marker = false)
        assertEquals(0x80 or 102, first[1].toInt() and 0xFF)
        assertEquals(102, second[1].toInt() and 0xFF)
    }

    @Test
    fun audioSpecificConfigMatchesMpeg4AacLc() {
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), AacLcEncoder.audioSpecificConfig(48_000, 2))
        assertArrayEquals(byteArrayOf(0x12, 0x10), AacLcEncoder.audioSpecificConfig(44_100, 2))
    }
}

class AudioSyncPacketTest {
    private val ntp = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

    @Test
    fun layoutMatchesSpecification() {
        val packet = AudioSyncPacket.build(0x0102, 48_000L, 49_024L, ntp, first = false)
        assertEquals(AudioSyncPacket.SIZE, packet.size)
        assertEquals(0x80, packet[0].toInt() and 0xFF)
        assertEquals(0xD4, packet[1].toInt() and 0xFF)
        assertEquals(0x01, packet[2].toInt() and 0xFF)
        assertEquals(0x02, packet[3].toInt() and 0xFF)
        assertArrayEquals(ntp, packet.copyOfRange(8, 16))
    }

    @Test
    fun firstSyncSetsExtensionBit() {
        val packet = AudioSyncPacket.build(0, 0, 1024, ntp, first = true)
        assertEquals(0x90, packet[0].toInt() and 0xFF)
    }

    @Test
    fun rejectsWrongNtpLength() {
        var failed = false
        try {
            AudioSyncPacket.build(0, 0, 0, ByteArray(4), first = false)
        } catch (_: IllegalArgumentException) {
            failed = true
        }
        assertTrue(failed)
    }
}
