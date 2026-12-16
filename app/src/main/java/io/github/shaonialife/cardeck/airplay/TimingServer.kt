package io.github.shaonialife.cardeck.airplay

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import io.github.shaonialife.cardeck.net.CarPlayUdpSocket
import java.util.concurrent.atomic.AtomicLong

/**
 * AirPlay 计时服务（NTP over RTCP，对照 catplay clock/timing_server.rs + rtcp_timesync.rs）。
 *
 * 初始 SETUP 通告本端口（timingPort）；车机（媒体时钟主）向它发 32 字节 timesync 请求，
 * 我们按 NTP 语义应答：t1=回显请求 t3（客户端发送时刻）、t2=本地接收时刻、t3=本地发送时刻。
 * 缺失时序：此前通告 timingPort=0，车机无法与我们同步媒体时钟——屏幕流 SETUP 被 400 的
 * 头号嫌疑（catplay 真车实现始终绑定真实端口）。
 *
 * 线格式（大端）：[0x80][pt][length=7][rtp_ts=0][t1(8)][t2(8)][t3(8)]，
 * pt：0xD2 请求 / 0xD3 应答；时间 = NTP 64 位（秒<<32 | 2^32 分数），取自单调时钟。
 */
class TimingServer(
    private val log: (String) -> Unit = {},
) {
    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    private var running = false

    private class Counters(val route: String) {
        val requests = AtomicLong()
        val replies = AtomicLong()
        val failures = AtomicLong()
        val datagrams = AtomicLong()
        val unexpected = AtomicLong()
        val receiveFailures = AtomicLong()
        var lastSyncLogAt = 0L
    }

    @Volatile
    private var counters = Counters("not-started")

    val port: Int get() = socket?.localPort?.coerceAtLeast(0) ?: 0

    fun diagnostic(): String {
        val c = counters
        return "timingRoute=${c.route} timingRx=${c.requests.get()} timingTx=${c.replies.get()} timingSendFailures=${c.failures.get()}" +
            " timingDatagrams=${c.datagrams.get()} timingUnexpected=${c.unexpected.get()} timingReceiveFailures=${c.receiveFailures.get()}"
    }

    /** Evidence only: a selected-source fallback with no incoming packets is not proof of a VPN block. */
    internal fun vpnTimingSuspect(vpnActive: Boolean): Boolean {
        val c = counters
        return vpnActive && c.route == "wifi-source" && c.datagrams.get() == 0L &&
            c.receiveFailures.get() == 0L
    }

    @Synchronized
    fun start(bindNetwork: ((DatagramSocket) -> Unit)? = null, sourceAddress: InetAddress? = null, requireSource: Boolean = false): Boolean {
        if (port != 0 && running) return true
        var opening: DatagramSocket? = null
        return try {
            val opened = CarPlayUdpSocket.open(bindNetwork, "timing", log, sourceAddress, requireSource)
            val active = opened.socket
            opening = active
            val route = opened.route
            val stats = Counters(route)
            counters = stats
            socket = active
            running = true
            log("TIMING: started port=${active.localPort} route=$route")
            Thread({ loop(active, stats) }, "airplay-timing").apply {
                isDaemon = true
                start()
            }
            true
        } catch (error: Exception) {
            opening?.close()
            socket = null
            running = false
            log("TIMING: 启动失败 - ${error.message}")
            false
        }
    }

    @Synchronized
    fun stop() {
        running = false
        socket?.close()
        socket = null
    }

    private fun loop(s: DatagramSocket, stats: Counters) {
        val buffer = ByteArray(256)
        while (running && socket === s) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                s.receive(packet)
            } catch (error: Exception) {
                if (running && socket === s) {
                    stats.receiveFailures.incrementAndGet()
                    log("TIMING: receive failed - ${error.message}")
                }
                return
            }
            if (!running || socket !== s) return
            stats.datagrams.incrementAndGet()
            val request = buffer.copyOfRange(0, packet.length)
            val response = buildResponse(request, System.nanoTime())
            if (response == null) {
                val unexpected = stats.unexpected.incrementAndGet()
                if (unexpected <= 5) {
                    log("TIMING: 收到非 timesync 报文 ${request.size}B（累计 $unexpected）")
                }
                continue
            }
            stats.requests.incrementAndGet()
            try {
                s.send(DatagramPacket(response, response.size, packet.address, packet.port))
                val sent = stats.replies.incrementAndGet()
                val now = System.currentTimeMillis()
                if (sent <= 3 || now - stats.lastSyncLogAt >= 30_000L) {
                    stats.lastSyncLogAt = now
                    log("TIMING: timesync sent #$sent route=${stats.route}")
                }
            } catch (error: Exception) {
                if (running && socket === s) {
                    val failed = stats.failures.incrementAndGet()
                    if (failed <= 3 || failed % 30 == 0L) log("TIMING: timesync send failed #$failed - ${error.message}")
                }
            }
        }
    }

    companion object {
        private const val PT_TIMESYNC_REQUEST: Byte = 0xD2.toByte()
        private const val PT_TIMESYNC_RESPONSE: Byte = 0xD3.toByte()
        private const val PACKET_BYTES = 32

        /**
         * 构造 timesync 应答；非 timesync 请求返回 null。
         * [nowNanos]：单调时钟当前值（System.nanoTime 语义，可为任意起点——NTP 差值计算只用相对量）。
         */
        fun buildResponse(
            request: ByteArray,
            nowNanos: Long,
        ): ByteArray? {
            if (request.size < PACKET_BYTES) return null
            val version = (request[0].toInt() and 0xFF) shr 6
            if (version != 2) return null
            if (request[1] != PT_TIMESYNC_REQUEST) return null
            val length = ((request[2].toInt() and 0xFF) shl 8) or (request[3].toInt() and 0xFF)
            if (length != PACKET_BYTES / 4 - 1) return null

            val response = ByteArray(PACKET_BYTES)
            response[0] = (2 shl 6).toByte()
            response[1] = PT_TIMESYNC_RESPONSE
            response[2] = 0
            response[3] = (PACKET_BYTES / 4 - 1).toByte()
            // rtp_ts(4..8) = 0
            System.arraycopy(request, 24, response, 8, 8) // t1 = 请求的 t3（ntp_xmit 回显）
            val now = ntpFromNanos(nowNanos)
            System.arraycopy(now, 0, response, 16, 8) // t2 = 接收时刻
            System.arraycopy(now, 0, response, 24, 8) // t3 = 发送时刻
            return response
        }

        /** 单调纳秒 → NTP 64 位（秒<<32 | (纳秒分数 * 2^32 / 1e9)），大端 8 字节。 */
        fun ntpFromNanos(nanos: Long): ByteArray {
            val secs = Math.floorDiv(nanos, 1_000_000_000L)
            val fracNanos = Math.floorMod(nanos, 1_000_000_000L)
            val frac = (fracNanos.toLong() shl 32) / 1_000_000_000L
            val packed = (secs shl 32) or (frac and 0xFFFF_FFFFL)
            return ByteArray(8) { index -> (packed ushr (8 * (7 - index))).toByte() }
        }
    }
}
