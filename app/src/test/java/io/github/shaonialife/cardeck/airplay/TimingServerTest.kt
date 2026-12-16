package io.github.shaonialife.cardeck.airplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 计时服务：NTP 编码往返 + 请求应答构造（对照 catplay rtcp_timesync.rs 的线格式）。 */
class TimingServerTest {
    @Test
    fun ntpEncodingRoundTrips() {
        val values = listOf(0L, 123_456_789L, 999_999_999L, 1_000_000_000L, 12_345_678_901_234L)
        for (nanos in values) {
            val packed = ByteBuffer.wrap(TimingServer.ntpFromNanos(nanos)).long
            val secs = packed shr 32
            val fracNanos = ((packed and 0xFFFF_FFFFL) * 1_000_000_000L) shr 32
            val back = secs * 1_000_000_000L + fracNanos
            // 分数位定点化有截断：catplay 同款测试允许 ±1ns
            assertTrue("nanos=$nanos back=$back", Math.abs(back - nanos) <= 1)
        }
    }

    @Test
    fun respondsToTimesyncRequestEchoingT3() {
        val request = ByteArray(32)
        request[0] = (2 shl 6).toByte()
        request[1] = 0xD2.toByte()
        request[2] = 0
        request[3] = 7
        val clientNanos = 987_654_321L
        val packed = ByteBuffer.wrap(TimingServer.ntpFromNanos(clientNanos)).long
        for (index in 0 until 8) {
            request[24 + index] = (packed ushr (8 * (7 - index))).toByte()
        }

        val response = TimingServer.buildResponse(request, nowNanos = 5_000_000_000L)
        assertNotNull(response)
        response!!
        assertEquals(32, response.size)
        assertEquals((2 shl 6).toByte(), response[0])
        assertEquals(0xD3.toByte(), response[1])
        assertEquals(7, ((response[2].toInt() and 0xFF) shl 8) or (response[3].toInt() and 0xFF))
        // t1 = 回显请求的 t3
        assertArrayEquals(request.copyOfRange(24, 32), response.copyOfRange(8, 16))
        // t2 = t3 = 本地 5s 的 NTP 编码
        val expected = TimingServer.ntpFromNanos(5_000_000_000L)
        assertArrayEquals(expected, response.copyOfRange(16, 24))
        assertArrayEquals(expected, response.copyOfRange(24, 32))
    }

    @Test
    fun deniedNetworkBindingFallsBackToOrdinarySocketAndReportsRealReply() {
        val sent = CountDownLatch(1)
        val server = TimingServer { if (it.startsWith("TIMING: timesync sent")) sent.countDown() }
        try {
            assertTrue(server.start(bindNetwork = { throw SocketException("EPERM") }))
            assertTrue(server.diagnostic().contains("timingRoute=system-lan"))
            DatagramSocket().use { client ->
                client.soTimeout = 2_000
                val request = ByteArray(32).apply {
                    this[0] = 0x80.toByte()
                    this[1] = 0xD2.toByte()
                    this[3] = 7
                }
                client.send(DatagramPacket(request, request.size, InetAddress.getLoopbackAddress(), server.port))
                val reply = DatagramPacket(ByteArray(32), 32)
                client.receive(reply)
                assertEquals(0xD3.toByte(), reply.data[1])
                assertTrue(sent.await(2, TimeUnit.SECONDS))
                assertTrue(server.diagnostic().contains("timingRx=1 timingTx=1 timingSendFailures=0"))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun vpnHintOnlyAppliesToSelectedSourceFallbackWithoutDatagrams() {
        val received = CountDownLatch(1)
        val local = InetAddress.getLoopbackAddress()
        val server = TimingServer { if (it.contains("收到非 timesync 报文")) received.countDown() }
        try {
            assertTrue(server.start({ throw SocketException("EPERM") }, local, true))
            assertTrue(server.vpnTimingSuspect(true))
            assertTrue(!server.vpnTimingSuspect(false))
            DatagramSocket().use { client ->
                val packet = ByteArray(8)
                client.send(DatagramPacket(packet, packet.size, local, server.port))
                assertTrue(received.await(2, TimeUnit.SECONDS))
            }
            assertTrue(server.diagnostic().contains("timingDatagrams=1 timingUnexpected=1"))
            assertTrue(!server.vpnTimingSuspect(true))
        } finally {
            server.stop()
        }
    }

    @Test
    fun rejectsNonTimesyncPackets() {
        assertNull(TimingServer.buildResponse(ByteArray(8), 0))
        assertNull(TimingServer.buildResponse(ByteArray(32), 0)) // 全零：version=0

        val badVersion = ByteArray(32)
        badVersion[0] = (3 shl 6).toByte()
        badVersion[1] = 0xD2.toByte()
        assertNull(TimingServer.buildResponse(badVersion, 0))

        val responsePt = ByteArray(32)
        responsePt[0] = (2 shl 6).toByte()
        responsePt[1] = 0xD3.toByte() // 应答类型不该被再应答
        assertNull(TimingServer.buildResponse(responsePt, 0))
    }
}
