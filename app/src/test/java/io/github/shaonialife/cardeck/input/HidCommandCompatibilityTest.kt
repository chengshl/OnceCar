package io.github.shaonialife.cardeck.input

import org.junit.Assert.*
import org.junit.Test

class HidCommandCompatibilityTest {
    @Test fun acceptsRootAndParamsWithRootPriority() {
        val report = byteArrayOf(4)
        val nested = mapOf("params" to mapOf("uuid" to "1", "hidReport" to report))
        assertEquals("1", AirPlayHidCommand.parse(nested).uuid)
        assertArrayEquals(report, AirPlayHidCommand.parse(nested).report)
        val root = nested + mapOf("uuid" to "2", "hidReport" to byteArrayOf(1))
        assertEquals("2", AirPlayHidCommand.parse(root).uuid)
        assertArrayEquals(byteArrayOf(1), AirPlayHidCommand.parse(root).report)
        assertNull(AirPlayHidCommand.parse(mapOf("data" to report)).report)
    }
    @Test fun bitmapUsesDescriptorOrderAndIgnoresPadding() {
        val desc = byteArrayOf(0x05, 0x0c, 0x09, 1, 0xa1.toByte(), 1,
            0x75, 1, 0x95.toByte(), 3, 0x09, 0xb0.toByte(), 0x09, 0xb5.toByte(), 0x09, 0xb6.toByte(),
            0x81.toByte(), 2, 0x75, 5, 0x95.toByte(), 1, 0x81.toByte(), 3, 0xc0.toByte())
        val map = ConsumerKeys.parseDescriptor(desc)!!
        assertFalse(map.isArray)
        assertEquals(listOf(0xb5, 0xb6), map.usagesFor(byteArrayOf(6)))
        assertTrue(map.usagesFor(byteArrayOf(0)).isEmpty())
        val array = ConsumerKeys.KeyMap(listOf(0, 0xb5, 0xb6), true)
        assertEquals(listOf(0xb6), array.usagesFor(byteArrayOf(2)))
    }
}
