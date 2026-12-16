package io.github.shaonialife.cardeck.net

import io.github.shaonialife.cardeck.airplay.AirPlayClient
import io.github.shaonialife.cardeck.iap2.Iap2SenderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 别克 E5 熄火再上车重连回归测试：
 *  1. 失效物理 Wi-Fi 或当前 Wi-Fi 为 null 时绝不复用旧绑定；
 *  2. 当前 Wi-Fi 为 null 时进入热点等待，而非跳过等待直接拿空网进配对；
 *  3. 配对重试期间热点晚到后，IPv4 网关与 mDNS 均可热合并进 AirPlayClient 端点。
 */
class CarWifiReconnectPolicyTest {
    private fun endpoint(
        ips: List<String> = listOf("fe80::3c79:cdff:fe63:aec0"),
        port: Int = 7000,
    ) = Iap2SenderSession.CarPlayEndpoint(
        ssid = "E5",
        passphrase = "secret",
        channel = 36,
        securityType = 2,
        airPlayPort = port,
        deviceIdentifier = "30:DF:17:9F:AE:4C",
        publicKey = null,
        sourceVersion = "450.14",
        ipAddresses = ips,
    )

    @Test
    fun neverReuseWhenCurrentWifiIsNullOrMismatched() {
        val disconnected = CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = null)
        assertFalse(
            CarWifiReconnectPolicy.canReuseBoundCarWifi(
                boundSsid = "E5",
                targetSsid = "E5",
                hasLivePhysicalWifi = true,
                wifiStatus = disconnected,
            ),
        )
        val homeWifi = CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = "HomeWiFi")
        assertFalse(
            CarWifiReconnectPolicy.canReuseBoundCarWifi(
                boundSsid = "E5",
                targetSsid = "E5",
                hasLivePhysicalWifi = true,
                wifiStatus = homeWifi,
            ),
        )
    }

    @Test
    fun neverReuseWhenPhysicalWifiHandleIsDead() {
        val onE5 = CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = "E5")
        assertFalse(
            CarWifiReconnectPolicy.canReuseBoundCarWifi(
                boundSsid = "E5",
                targetSsid = "E5",
                hasLivePhysicalWifi = false,
                wifiStatus = onE5,
            ),
        )
    }

    @Test
    fun reusesOnlyWhenLiveWifiAndMatchingSsid() {
        val onE5 = CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = "E5")
        assertTrue(
            CarWifiReconnectPolicy.canReuseBoundCarWifi(
                boundSsid = "E5",
                targetSsid = "E5",
                hasLivePhysicalWifi = true,
                wifiStatus = onE5,
            ),
        )
        val unavailable = CarWifiReconnectPolicy.WifiStatusSnapshot(available = false, enabled = true, ssid = null)
        assertTrue(
            CarWifiReconnectPolicy.canReuseBoundCarWifi(
                boundSsid = "E5",
                targetSsid = "E5",
                hasLivePhysicalWifi = true,
                wifiStatus = unavailable,
            ),
        )
    }

    @Test
    fun waitsWhenStatusAvailableAndWifiDisconnectedOrOtherSsid() {
        assertTrue(
            CarWifiReconnectPolicy.shouldWaitForTargetWifi(
                "E5",
                CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = null),
            ),
        )
        assertTrue(
            CarWifiReconnectPolicy.shouldWaitForTargetWifi(
                "E5",
                CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = "Office"),
            ),
        )
        assertFalse(
            CarWifiReconnectPolicy.shouldWaitForTargetWifi(
                "E5",
                CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = "E5"),
            ),
        )
        assertFalse(
            CarWifiReconnectPolicy.shouldWaitForTargetWifi(
                "E5",
                CarWifiReconnectPolicy.WifiStatusSnapshot(available = false, enabled = true, ssid = null),
            ),
        )
    }

    @Test
    fun autoJoinsFromBuickEndpointOnlyWhenWifiEnabledAndNotOnTargetSsid() {
        val ep = endpoint()
        val disconnected = CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = null)
        val otherWifi = CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = "HomeWiFi")
        val onTarget = CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = true, ssid = "E5")
        val disabled = CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = false, ssid = null)

        assertTrue(CarWifiReconnectPolicy.shouldAutoJoinFromEndpoint("主动连车机", ep, disconnected, shizukuReady = true))
        assertTrue(CarWifiReconnectPolicy.shouldAutoJoinFromEndpoint("主动连车机", ep, otherWifi, shizukuReady = true))
        assertTrue(CarWifiReconnectPolicy.shouldAutoJoinFromEndpoint("晚到 0x4301", ep, disconnected, shizukuReady = true))

        assertFalse(CarWifiReconnectPolicy.shouldAutoJoinFromEndpoint("主动连车机", ep, onTarget, shizukuReady = true))
        assertFalse(CarWifiReconnectPolicy.shouldAutoJoinFromEndpoint("主动连车机", ep, disabled, shizukuReady = true))
        assertFalse(CarWifiReconnectPolicy.shouldAutoJoinFromEndpoint("主动连车机", ep, disconnected, shizukuReady = false))
        assertFalse(CarWifiReconnectPolicy.shouldAutoJoinFromEndpoint("车机回连", ep, disconnected, shizukuReady = true))
    }

    @Test
    fun mergesLateIpv4GatewayIntoIpv6OnlyBuickEndpoint() {
        val initial = endpoint(ips = listOf("fe80::3c79:cdff:fe63:aec0"), port = 7000)
        val refreshed =
            CarWifiReconnectPolicy.mergeRefreshedEndpoint(
                current = initial,
                mdnsHost = null,
                mdnsPort = null,
                gatewayIpv4 = "198.51.100.71",
            )
        assertNotNull(refreshed)
        assertEquals(listOf("198.51.100.71", "fe80::3c79:cdff:fe63:aec0"), refreshed!!.ipAddresses)
        assertEquals(7000, refreshed.airPlayPort)
        // 再次用相同网关刷新应幂等返回 null，避免误关连接
        assertNull(
            CarWifiReconnectPolicy.mergeRefreshedEndpoint(
                current = refreshed,
                mdnsHost = null,
                mdnsPort = null,
                gatewayIpv4 = "198.51.100.71",
            ),
        )
    }

    @Test
    fun prefersMdnsIpv4OverGatewayAndKeepsExplicitIpv4First() {
        val initial = endpoint(ips = listOf("198.51.100.71", "fe80::1"), port = 0)
        val fromMdns =
            CarWifiReconnectPolicy.mergeRefreshedEndpoint(
                current = initial,
                mdnsHost = "198.51.100.88",
                mdnsPort = 7001,
                gatewayIpv4 = "198.51.100.71",
            )
        assertNotNull(fromMdns)
        assertEquals("198.51.100.88", fromMdns!!.ipAddresses.first())
        assertEquals(7001, fromMdns.airPlayPort)

        val explicit = endpoint(ips = listOf("203.0.113.50"), port = 7000)
        val withFallbackGw =
            CarWifiReconnectPolicy.mergeRefreshedEndpoint(
                current = explicit,
                mdnsHost = null,
                mdnsPort = null,
                gatewayIpv4 = "203.0.113.1",
            )
        assertNotNull(withFallbackGw)
        assertEquals(listOf("203.0.113.50", "203.0.113.1"), withFallbackGw!!.ipAddresses)
    }

    @Test
    fun airPlayClientUpdatesEndpointFromRefresherDuringPairing() {
        val initial = endpoint(ips = listOf("fe80::3c79:cdff:fe63:aec0"), port = 7000)
        val client =
            AirPlayClient(
                initialEndpoint = initial,
                log = {},
                endpointRefresher = { current ->
                    CarWifiReconnectPolicy.mergeRefreshedEndpoint(
                        current = current,
                        mdnsHost = null,
                        mdnsPort = null,
                        gatewayIpv4 = "198.51.100.71",
                    )
                },
                carWifiNetworkProvider = { null },
            )
        val refreshed =
            CarWifiReconnectPolicy.mergeRefreshedEndpoint(
                current = client.currentEndpoint,
                mdnsHost = null,
                mdnsPort = null,
                gatewayIpv4 = "198.51.100.71",
            )!!
        assertTrue(client.updateEndpoint(refreshed, "late-gateway"))
        assertEquals(listOf("198.51.100.71", "fe80::3c79:cdff:fe63:aec0"), client.currentEndpoint.ipAddresses)
        assertFalse(client.refreshCarWifiNetwork("still-null"))
    }
}
