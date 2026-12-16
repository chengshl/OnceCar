package io.github.shaonialife.cardeck.airplay

import org.junit.Assert.*
import org.junit.Test

class BinaryPlistBoundsTest {
    private fun fixture(obj: ByteArray): ByteArray {
        val trailer = ByteArray(32)
        trailer[6] = 1; trailer[7] = 1
        trailer[15] = 1
        trailer[31] = (8 + obj.size).toByte()
        return "bplist00".toByteArray() + obj + byteArrayOf(8) + trailer
    }
    @Test fun preservesSignedIntegersAndReadsUidWidth() {
        assertEquals(-1L, BinaryPlist.parse(BinaryPlist.encode(-1L)))
        assertEquals(0x1234L, BinaryPlist.parse(fixture(byteArrayOf(0x81.toByte(), 0x12, 0x34))))
        assertEquals("é", BinaryPlist.parse(fixture(byteArrayOf(0x72, 0xc3.toByte(), 0xa9.toByte()))))
    }
    @Test fun rejectsCyclesBadRefsAndHugeObjectTable() {
        assertThrows(IllegalArgumentException::class.java) { BinaryPlist.parse(fixture(byteArrayOf(0xa1.toByte(), 0))) }
        assertThrows(IllegalArgumentException::class.java) { BinaryPlist.parse(fixture(byteArrayOf(0xa1.toByte(), 1))) }
        val malformed = BinaryPlist.encode("ok")
        malformed[malformed.size - 24] = 0x7f
        assertThrows(IllegalArgumentException::class.java) { BinaryPlist.parse(malformed) }
    }
    @Test fun rejectsOverreadIntoOffsetTable() {
        assertThrows(IllegalArgumentException::class.java) { BinaryPlist.parse(fixture(byteArrayOf(0x45, 1))) }
    }
}
