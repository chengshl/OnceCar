package io.github.shaonialife.cardeck.net

import io.github.shaonialife.cardeck.iap2.Iap2SenderSession

/**
 * 车机热点重连与配对期端点刷新判定（纯逻辑，无 Android 运行时依赖，供 JVM 单测锁死回归）。
 *
 * 解决真车「下车断连 → 再次上车自动重连」三类根因：
 *  1. 旧物理 Wi-Fi 句柄已失效却仍命中 boundCarSsid 跳过绑定；
 *  2. `cmd wifi status` 明确返回未连 Wi-Fi（ssid=null）时误判为命令不可用而跳过等待；
 *  3. AirPlay 配对重试期间热点晚连上后，未把新物理 Wi-Fi 的 IPv4 网关/mDNS 合并进目标端点。
 */
internal object CarWifiReconnectPolicy {
    data class WifiStatusSnapshot(
        val available: Boolean,
        val enabled: Boolean,
        val ssid: String?,
    )

    fun isIpv4(host: String): Boolean = host.contains('.') && !host.contains(':')

    /**
     * 是否允许直接复用既有车机热点绑定、跳过 `bindCarWifiAndRegister`。
     * 当 `cmd wifi status` 可用且当前 Wi-Fi 为 null 或其它 SSID 时一律禁止跳过。
     */
    fun canReuseBoundCarWifi(
        boundSsid: String?,
        targetSsid: String,
        hasLivePhysicalWifi: Boolean,
        wifiStatus: WifiStatusSnapshot,
    ): Boolean {
        if (!hasLivePhysicalWifi) return false
        if (targetSsid.isBlank() || boundSsid != targetSsid) return false
        if (wifiStatus.available) {
            return wifiStatus.enabled && wifiStatus.ssid == targetSsid
        }
        return true
    }

    /**
     * `cmd wifi status` 可用但当前尚未连上目标车机热点（包括未连接任何 Wi-Fi 的 ssid=null）时，
     * 应等待系统自动或用户手动加入目标热点，而不是盲绑旧网络或直接用空网络进配对。
     */
    fun shouldWaitForTargetWifi(
        targetSsid: String,
        wifiStatus: WifiStatusSnapshot,
    ): Boolean = targetSsid.isNotBlank() && wifiStatus.available && wifiStatus.ssid != targetSsid

    /**
     * 别克 E5 等不发 0x5703、仅通过 0x4301 下发 SSID/密码的新协议车机：
     * 当手机尚未连上目标热点、Wi-Fi 已开启且 Shizuku 就绪时，允许在 prepareForEndpoint 阶段
     * 主动发起 `cmd wifi connect-network` 自动加入，避免干等 45 秒超时。
     */
    fun shouldAutoJoinFromEndpoint(
        source: String,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        wifiStatus: WifiStatusSnapshot,
        shizukuReady: Boolean,
    ): Boolean =
        shizukuReady &&
            endpoint.ssid.isNotBlank() &&
            wifiStatus.available &&
            wifiStatus.enabled &&
            wifiStatus.ssid != endpoint.ssid &&
            (source.contains("主动连车机") || source.contains("晚到 0x4301"))

    /**
     * 配对重试循环每轮合并最新 mDNS 解析结果与物理 Wi-Fi IPv4 网关。
     * 返回 null 表示端点无变化（调用方不触发重连抖动）。
     */
    fun mergeRefreshedEndpoint(
        current: Iap2SenderSession.CarPlayEndpoint,
        mdnsHost: String?,
        mdnsPort: Int?,
        gatewayIpv4: String?,
    ): Iap2SenderSession.CarPlayEndpoint? {
        var ips = current.ipAddresses
        var port = current.airPlayPort

        if (mdnsHost != null && isIpv4(mdnsHost)) {
            if (ips.firstOrNull() != mdnsHost) {
                ips = listOf(mdnsHost) + ips.filterNot { it == mdnsHost }
            }
            if (port <= 0 && (mdnsPort ?: 0) > 0) {
                port = mdnsPort!!
            }
        } else if (gatewayIpv4 != null && isIpv4(gatewayIpv4)) {
            if (ips.none(::isIpv4)) {
                ips = listOf(gatewayIpv4) + ips
                if (port <= 0) port = 7000
            } else if (gatewayIpv4 !in ips) {
                ips = ips + gatewayIpv4
            }
        }

        if (ips == current.ipAddresses && port == current.airPlayPort) return null
        return current.copy(ipAddresses = ips, airPlayPort = port)
    }
}
