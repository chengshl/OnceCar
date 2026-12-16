package io.github.shaonialife.cardeck.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

class CarPlaySourceAddressTest {
    private fun ip(value: String) = InetAddress.getByName(value)

    @Test
    fun prefersMostSpecificWifiPrefix() {
        assertEquals(ip("198.18.50.20"), CarPlaySourceAddress.select(
            ip("198.18.50.1"),
            listOf(ip("198.18.1.2") to 16, ip("198.18.50.20") to 24, ip("fe80::2") to 64),
        ))
    }

    @Test
    fun neverUsesIpv4SourceForIpv6Peer() {
        assertNull(CarPlaySourceAddress.select(ip("fe80::1"), listOf(ip("198.18.50.20") to 24)))
    }

    @Test
    fun rejectsAmbiguousSourcesWithoutMatchingPrefix() {
        assertNull(CarPlaySourceAddress.select(
            ip("198.18.50.1"), listOf(ip("192.0.2.2") to 24, ip("203.0.113.2") to 24),
        ))
    }

    @Test
    fun selectsLinkLocalOnlyForLinkLocalPeer() {
        assertEquals(ip("fe80::2"), CarPlaySourceAddress.select(
            ip("fe80::1"), listOf(ip("2001:db8::2") to 64, ip("fe80::2") to 64),
        ))
    }
}
