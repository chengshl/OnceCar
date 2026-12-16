package io.github.shaonialife.cardeck.net

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * T47: CarPlay traffic belongs on the *physical head-unit Wi-Fi*, not the
 * phone's VPN default route. VPN stays enabled for other applications.
 *
 * Android VPN lockdown / disallow-bypass may forbid selecting an underlying
 * Network (EPERM). Never attempt to bypass that policy: try the ordinary
 * system route as a fallback, which works only if the VPN allows local LAN.
 */
object CarPlayNetworkSockets {
    fun isVpnActive(cm: ConnectivityManager): Boolean =
        cm.getNetworkCapabilities(cm.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

    fun isPhysicalWifi(cm: ConnectivityManager, network: Network?): Boolean {
        if (network == null) return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        val iface = cm.getLinkProperties(network)?.interfaceName ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            !iface.startsWith("tun", ignoreCase = true) &&
            !iface.startsWith("wg", ignoreCase = true) &&
            !iface.startsWith("ppp", ignoreCase = true)
    }

    fun wifiSource(cm: ConnectivityManager, wifi: Network, peer: InetAddress): InetAddress? {
        if (!isPhysicalWifi(cm, wifi)) return null
        val properties = cm.getLinkProperties(wifi) ?: return null
        val selected = CarPlaySourceAddress.select(peer, properties.linkAddresses.map { it.address to it.prefixLength })
        if (selected is Inet6Address && selected.isLinkLocalAddress && selected.scopeId == 0) {
            val iface = properties.interfaceName?.let { NetworkInterface.getByName(it) } ?: return null
            return Inet6Address.getByAddress(null, selected.address, iface)
        }
        return selected
    }

    internal fun permissionRefused(error: Exception): Boolean =
        error is SocketException &&
            (error.message?.contains("EPERM") == true || error.message?.contains("EACCES") == true)

    fun connectTcp(
        physicalWifi: Network?,
        address: InetAddress,
        port: Int,
        timeoutMillis: Int,
        log: (String) -> Unit,
        sourceAddress: InetAddress? = null,
    ): Socket {
        if (physicalWifi != null && sourceAddress == null) {
            throw IOException("No unambiguous car Wi-Fi source address for TCP $port")
        }
        var socket = Socket()
        var route = "system-lan"
        try {
            if (physicalWifi != null) {
                try {
                    physicalWifi.bindSocket(socket)
                    route = "physical-wifi"
                } catch (error: Exception) {
                    if (!permissionRefused(error)) throw error
                    socket.close()
                    socket = Socket()
                    route = "wifi-source"
                    log("CAR-NET: TCP $port Network mark refused; try ordinary socket with selected Wi-Fi source (VPN policy still applies)")
                }
            }
            if (sourceAddress != null) socket.bind(InetSocketAddress(sourceAddress, 0))
            socket.connect(InetSocketAddress(address, port), timeoutMillis)
            if (sourceAddress != null && socket.localAddress != sourceAddress) {
                throw IOException("TCP $port source differs from selected CarPlay source")
            }
            log("CAR-NET: TCP $port route=$route sourceSelected=${sourceAddress != null}")
            return socket
        } catch (failure: Exception) {
            runCatching { socket.close() }
            throw failure
        }
    }
}
