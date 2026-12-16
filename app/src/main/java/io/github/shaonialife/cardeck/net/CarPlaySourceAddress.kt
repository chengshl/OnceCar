package io.github.shaonialife.cardeck.net

import java.net.Inet6Address
import java.net.InetAddress

/** Select a source belonging to the chosen Wi-Fi, not an unrelated VPN interface. */
internal object CarPlaySourceAddress {
    fun select(peer: InetAddress, addresses: List<Pair<InetAddress, Int>>): InetAddress? {
        val candidates = addresses.filter { (address, prefix) ->
            address.address.size == peer.address.size &&
                !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress &&
                prefix in 0..address.address.size * 8 &&
                (peer !is Inet6Address || address.isLinkLocalAddress == peer.isLinkLocalAddress)
        }
        val onLink = candidates.filter { (address, prefix) -> prefixMatches(address, peer, prefix) }
        val best = onLink.maxOfOrNull { it.second }
        return if (best != null) {
            onLink.filter { it.second == best }.map { it.first }.distinct().singleOrNull()
        } else {
            candidates.map { it.first }.distinct().singleOrNull()
        }
    }

    private fun prefixMatches(a: InetAddress, b: InetAddress, bits: Int): Boolean {
        val aa = a.address
        val bb = b.address
        for (i in 0 until bits) {
            val mask = 1 shl (7 - i % 8)
            if ((aa[i / 8].toInt() and mask) != (bb[i / 8].toInt() and mask)) return false
        }
        return true
    }
}
