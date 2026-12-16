package io.github.shaonialife.cardeck.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException

class CarPlayUdpSocketTest {
    @Test
    fun deniedBindingDiscardsFailedSocketAndUsesFreshOrdinarySocket() {
        var failed: DatagramSocket? = null
        val opened = CarPlayUdpSocket.open({
            failed = it
            throw SocketException("EPERM")
        }, "test", {})
        opened.socket.use { socket ->
            assertTrue(failed!!.isClosed)
            assertNotSame(failed, socket)
            assertTrue(socket.isBound)
            assertFalse(socket.isClosed)
            assertEquals("system-lan", opened.route)
        }
    }

    @Test
    fun acceptedBindingPreservesDescriptor() {
        var selected: DatagramSocket? = null
        val opened = CarPlayUdpSocket.open({ selected = it }, "test", {})
        opened.socket.use { socket ->
            assertTrue(socket === selected)
            assertTrue(socket.isBound)
            assertEquals("physical-wifi", opened.route)
        }
    }

    @Test
    fun permissionRefusalPreservesSelectedLocalSource() {
        val local = InetAddress.getLoopbackAddress()
        val opened = CarPlayUdpSocket.open({ throw SocketException("EPERM") }, "test", {}, local, true)
        opened.socket.use {
            assertEquals(local, it.localAddress)
            assertEquals("wifi-source", opened.route)
        }
    }

    @Test(expected = java.io.IOException::class)
    fun requiredMissingSourceDoesNotCreateWildcardSocket() {
        CarPlayUdpSocket.open({ throw SocketException("EPERM") }, "test", {}, null, true)
    }

    @Test
    fun ordinaryRouteNeedsNoNetworkBinding() {
        val opened = CarPlayUdpSocket.open(null, "test", {})
        opened.socket.use {
            assertTrue(it.isBound)
            assertEquals("system-lan", opened.route)
        }
    }
}
