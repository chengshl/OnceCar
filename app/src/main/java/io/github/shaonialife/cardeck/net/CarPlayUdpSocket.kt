package io.github.shaonialife.cardeck.net

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/** A car-only UDP socket; a refused Network.bindSocket never changes process/VPN policy. */
internal object CarPlayUdpSocket {
    data class Opened(val socket: DatagramSocket, val route: String)

    fun open(
        bindNetwork: ((DatagramSocket) -> Unit)?,
        label: String,
        log: (String) -> Unit,
        sourceAddress: InetAddress? = null,
        requireSource: Boolean = false,
    ): Opened {
        if (requireSource && sourceAddress == null) {
            throw java.io.IOException("No selected CarPlay source for $label UDP")
        }
        var socket = DatagramSocket(null)
        var route = "system-lan"
        try {
            if (bindNetwork != null) {
                try {
                    bindNetwork(socket)
                    route = "physical-wifi"
                } catch (error: Exception) {
                    // Discard the failed descriptor; fallback is an ordinary new socket, not a VPN bypass.
                    socket.close()
                    socket = DatagramSocket(null)
                    route = if (sourceAddress != null) "wifi-source" else "system-lan"
                    log("CAR-NET: $label explicit Wi-Fi unavailable (${error.javaClass.simpleName}: ${error.message}); ordinary source binding (VPN rules apply)")
                }
            }
            socket.reuseAddress = true
            socket.bind(if (sourceAddress != null) InetSocketAddress(sourceAddress, 0) else InetSocketAddress(0))
            log("CAR-NET: $label UDP route=$route")
            return Opened(socket, route)
        } catch (error: Exception) {
            socket.close()
            throw error
        }
    }
}
