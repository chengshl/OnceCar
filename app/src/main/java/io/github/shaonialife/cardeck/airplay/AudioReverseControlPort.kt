package io.github.shaonialife.cardeck.airplay

import io.github.shaonialife.cardeck.audio.RtpRetransmitCache
import io.github.shaonialife.cardeck.net.CarPlayUdpSocket
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 手机本地反向 RTCP 控制端口（在音频 SETUP 请求中通告给车机）。
 *
 * 职责：
 * 1. 通过 [CarPlayUdpSocket.open] 绑定车机物理 Wi-Fi（兼容 VPN，不改系统默认路由）；
 * 2. 监听车机侧发来的 RTCP 报文，收到 0xD5 重传请求时从发送端缓存取出原 RTP 包，
 *    封装为 0xD6 重传响应直接回发给车机，避免丢包造成破音或断流。
 */
class AudioReverseControlPort(
    private val bindNetwork: ((DatagramSocket) -> Unit)?,
    private val sourceAddress: InetAddress?,
    private val requireSource: Boolean,
    private val log: (String) -> Unit,
) : AutoCloseable {
    @Volatile
    private var socket: DatagramSocket? = null

    @Volatile
    var onRetransmitRequest: ((firstSeq: Int, count: Int) -> List<ByteArray>)? = null

    private val received = AtomicInteger(0)
    private val retransmitRequests = AtomicInteger(0)
    private val retransmitReplies = AtomicInteger(0)

    val port: Int get() = socket?.takeUnless { it.isClosed }?.localPort ?: 0

    @Synchronized
    fun start(): Int {
        if (port > 0) return port
        val datagram =
            try {
                CarPlayUdpSocket
                    .open(
                        bindNetwork = bindNetwork,
                        label = "audio-rtcp-ctrl",
                        log = log,
                        sourceAddress = sourceAddress,
                        requireSource = requireSource,
                    ).socket
                    .apply { soTimeout = 1_000 }
            } catch (error: Exception) {
                log("AUDIO: 手机本地 RTCP 控制端口创建失败 - ${error.javaClass.simpleName}: ${error.message}")
                return 0
            }
        socket = datagram
        log("AUDIO: 手机本地 RTCP 控制端口已监听 localControlPort=${datagram.localPort}")
        Thread(
            {
                val buffer = ByteArray(1_500)
                while (!datagram.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        datagram.receive(packet)
                        val n = received.incrementAndGet()
                        val pt = if (packet.length >= 2) buffer[1].toInt() and 0xFF else -1
                        val retransmit = RtpRetransmitCache.parseRetransmitRequest(buffer, packet.length)
                        if (retransmit != null) {
                            val (firstSeq, count) = retransmit
                            val reqNo = retransmitRequests.incrementAndGet()
                            val replies = onRetransmitRequest?.invoke(firstSeq, count).orEmpty()
                            for (reply in replies) {
                                runCatching {
                                    datagram.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                                    retransmitReplies.incrementAndGet()
                                }
                            }
                            if (reqNo <= 8 || reqNo % 30 == 0) {
                                log(
                                    "AUDIO: 收到车机 RTCP 重传请求 #$reqNo firstSeq=$firstSeq count=$count " +
                                        "命中回发=${replies.size}",
                                )
                            }
                        } else if (n <= 8 || n % 30 == 0) {
                            log("AUDIO: 收到车机反向 RTCP 包 #$n size=${packet.length} pt=0x${pt.toString(16)}")
                        }
                    } catch (_: SocketTimeoutException) {
                        // 等待下一次收包直到会话关闭
                    } catch (error: SocketException) {
                        if (!datagram.isClosed) {
                            log("AUDIO: 反向 RTCP 套接字结束 - ${error.message}")
                        }
                        break
                    } catch (error: Exception) {
                        if (!datagram.isClosed) {
                            log("AUDIO: 反向 RTCP 接收异常 - ${error.message}")
                        }
                        break
                    }
                }
            },
            "audio-rtcp-reverse",
        ).apply {
            isDaemon = true
            start()
        }
        return datagram.localPort
    }

    @Synchronized
    override fun close() {
        val active = socket ?: return
        socket = null
        onRetransmitRequest = null
        runCatching { active.close() }
        log(
            "AUDIO: 手机本地 RTCP 控制端口已关闭（收包=${received.get()} 重传请求=${retransmitRequests.get()} " +
                "重传回发=${retransmitReplies.get()}）",
        )
    }
}
