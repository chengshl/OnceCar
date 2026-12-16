package io.github.shaonialife.cardeck.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoSenderPackTest {
    @Test
    fun packsMixed3And4ByteAnnexBStartCodes() {
        val annexB =
            byteArrayOf(
                0, 0, 0, 1, 0x65, 0x11, 0x22,
                0, 0, 1, 0x41, 0x33,
            )
        val packed = VideoSender.packAnnexBToAvcc(annexB)
        assertArrayEquals(
            byteArrayOf(
                0, 0, 0, 3, 0x65, 0x11, 0x22,
                0, 0, 0, 2, 0x41, 0x33,
            ),
            packed,
        )
    }

    @Test
    fun packsRawBytesWithoutStartCodeAsSingleNal() {
        val raw = byteArrayOf(0x65, 0x01, 0x02, 0x03)
        val packed = VideoSender.packAnnexBToAvcc(raw)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 4, 0x65, 0x01, 0x02, 0x03),
            packed,
        )
    }

    @Test
    fun handlesEmptyAndManyNalUnits() {
        assertEquals(0, VideoSender.packAnnexBToAvcc(ByteArray(0)).size)
        val chunks = ByteArray(10 * 5)
        for (i in 0 until 10) {
            chunks[i * 5 + 3] = 1
            chunks[i * 5 + 4] = (i + 1).toByte()
        }
        val packed = VideoSender.packAnnexBToAvcc(chunks)
        assertEquals(10 * 5, packed.size)
        for (i in 0 until 10) {
            assertEquals(1, packed[i * 5 + 3].toInt())
            assertEquals(i + 1, packed[i * 5 + 4].toInt())
        }
    }
}
