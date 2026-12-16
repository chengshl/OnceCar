package io.github.shaonialife.cardeck.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.SystemClock
import io.github.shaonialife.cardeck.util.Bg
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 用车机热点承载 CarPlay 流量。
 *
 * **两种入网方式，默认应用专属网络**：
 *  - [joinCarPlayNetwork]：`WifiNetworkSpecifier` 请求「只对本进程可见」的 WiFi。
 *    系统不会把它保存成普通网络、也不会设为默认网络——其它应用（微信/地图/导航）
 *    继续走 4G/5G。这是无互联网车机热点的正确形态：否则系统会把它当成「已连接但
 *    无网络」的默认 WiFi，部分 ROM 会连带关掉移动数据，用户一上车就断网。
 *  - [bindCurrentWifi]：旧路径，绑定「任意已连接的 WiFi」。仅在用户手动到 WLAN
 *    设置连了热点（系统级网络）时兜底用。
 *
 * 关键点：
 *  - 请求不带 `NET_CAPABILITY_INTERNET`，系统不会因「无互联网」拆连接；
 *  - 应用专属网络必须 `bindProcessToNetwork` 后再建 socket / 注册 mDNS；
 *  - 首次连接会弹系统确认框；SSID 必须精确匹配（热点名可能带空格/中文）。
 */
class WifiCarPlayConnector(
    private val context: Context,
    private val log: (String) -> Unit,
) {
    /** 应用专属网络的连接结果。 */
    sealed interface JoinResult {
        /** 已连接并绑定到本进程；[network] 可用于 NSD/端点判断。 */
        data class Joined(
            val network: Network,
        ) : JoinResult

        /** 系统未允许（用户拒绝/热点不在范围/超时）。可重试。 */
        data object Unavailable : JoinResult

        /** 该安全类型无法用 WifiNetworkSpecifier 表达（WEP）——调用方走旧路径。 */
        data object Unsupported : JoinResult
    }

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val callback = AtomicReference<ConnectivityManager.NetworkCallback?>(null)
    private val routeMonitor = AtomicReference<ConnectivityManager.NetworkCallback?>(null)
    private val routeState = AtomicReference<String?>(null)
    private val routeLock = Any()

    /** Test T24: passive default-route diagnostics; never changes the T47 physical Wi-Fi selection. */
    private fun monitorDefaultRoute() = synchronized(routeLock) {
        if (routeMonitor.get() != null) return@synchronized
        val observer = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                synchronized(routeLock) {
                    if (routeMonitor.get() !== this) return
                    val state = "vpn=${capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)} " +
                        "wifi=${capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)} " +
                        "cellular=${capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)}"
                    if (routeState.getAndSet(state) != state) log("WiFi T24: default route $state")
                }
            }
            override fun onLost(network: Network) {
                synchronized(routeLock) {
                    if (routeMonitor.get() !== this) return
                    if (routeState.getAndSet(null) != null) log("WiFi T24: default route lost (not vehicle Wi-Fi loss)")
                }
            }
        }
        routeMonitor.set(observer)
        runCatching { connectivityManager.registerDefaultNetworkCallback(observer) }.onFailure {
            routeMonitor.compareAndSet(observer, null)
            log("WiFi T24: default route observation unavailable: ${it.javaClass.simpleName}")
        }
        Unit
    }

    private fun stopDefaultRouteMonitor() = synchronized(routeLock) {
        routeMonitor.getAndSet(null)?.let { runCatching { connectivityManager.unregisterNetworkCallback(it) } }
        routeState.set(null)
    }

    val currentNetwork: Network?
        get() {
            val net = boundNetwork.get() ?: return null
            if (CarPlayNetworkSockets.isPhysicalWifi(connectivityManager, net)) return net
            clearBoundNetwork(net, "已清理失效的车机 Wi-Fi 句柄（$net）")
            return null
        }

    /**
     * 动态刷新当前活跃的物理 Wi-Fi 网络（排除 VPN）。
     * AirPlay 重试期间若手机晚连上车机热点或系统重建了新 Network（如 244 → 245），
     * 即使此前的绑定句柄已失效，也能立刻拾取最新物理 Wi-Fi 供 socket 绑定与网关读取。
     */
    fun refreshActivePhysicalWifi(): Network? {
        val existing = currentNetwork
        if (existing != null && gatewayAddress() != null) return existing
        val candidates =
            try {
                connectivityManager.allNetworks.filter {
                    CarPlayNetworkSockets.isPhysicalWifi(connectivityManager, it)
                }
            } catch (_: Exception) {
                emptyList()
            }
        val preferred =
            candidates.firstOrNull { net ->
                val gw =
                    try {
                        connectivityManager
                            .getLinkProperties(net)
                            ?.routes
                            ?.firstOrNull { it.isDefaultRoute }
                            ?.gateway
                            ?.hostAddress
                    } catch (_: Exception) {
                        null
                    }
                gw != null && gw.contains('.') && !gw.contains(':')
            } ?: candidates.firstOrNull()
        if (preferred != null && preferred != existing) {
            selectCarWifi(preferred, "dynamic refresh")
            return boundNetwork.get()
        }
        return existing
    }

    private val boundNetwork = AtomicReference<Network?>(null)
    /** Only undo a process-level binding if CarDeck itself successfully made it. */
    private val processBoundByUs = AtomicBoolean(false)

    private fun clearBoundNetwork(
        expected: Network,
        logMessage: String,
        ssid: String = "",
    ) {
        if (boundNetwork.compareAndSet(expected, null)) {
            if (processBoundByUs.getAndSet(false)) {
                runCatching { connectivityManager.bindProcessToNetwork(null) }
            }
            log("WiFi: $logMessage")
            onNetworkLost?.invoke(ssid)
        }
    }

    /**
     * An active VPN must keep its own default route. CarPlay can instead select
     * the physical hotspot Network for individual TCP sockets and scoped NSD.
     */
    private fun selectCarWifi(network: Network, label: String): Boolean {
        if (!CarPlayNetworkSockets.isPhysicalWifi(connectivityManager, network)) {
            log("WiFi T47: ignored non-physical Wi-Fi network=$network ($label)")
            return false
        }
        val vpnActive = CarPlayNetworkSockets.isVpnActive(connectivityManager)
        val bound = if (!vpnActive) {
            try {
                connectivityManager.bindProcessToNetwork(network)
            } catch (error: Exception) {
                log("WiFi T47: process binding unavailable: ${error.message}")
                false
            }
        } else false
        processBoundByUs.set(bound)
        boundNetwork.set(network)
        val iface = connectivityManager.getLinkProperties(network)?.interfaceName ?: "?"
        log(
            "WiFi T47: car hotspot selected network=$network interface=$iface " +
                "vpnActive=$vpnActive processBound=$bound " +
                "(CarPlay uses physical Wi-Fi per socket; VPN remains enabled)",
        )
        return true
    }

    /**
     * 应用专属网络被系统断开（热点关闭/离开范围）时回调。会话层据此提示用户；
     * 空实现 = 不关心（例如手动绑定路径）。
     */
    @Volatile
    var onNetworkLost: ((ssid: String) -> Unit)? = null

    /**
     * 当前绑定网络的网关地址（车机热点场景 = 车机 IP）。
     * mDNS 发现失败时的兜底路径。
     */
    fun gatewayAddress(): String? {
        val network = currentNetwork ?: return null
        return try {
            connectivityManager
                .getLinkProperties(network)
                ?.routes
                ?.firstOrNull { it.isDefaultRoute }
                ?.gateway
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 本机在当前绑定网络上的 IPv4 地址（如 [IP]）。
     * 用于 mDNS 结果过滤：手机双归属（连车机热点 + 自己开热点共享给电脑）时，
     * mDNS 会跨网发现电脑的 AirPlay 接收器——非本网段地址一律不是车机。
     */
    fun localIpv4Address(): String? {
        val network = currentNetwork ?: return null
        return try {
            connectivityManager
                .getLinkProperties(network)
                ?.linkAddresses
                ?.mapNotNull { it.address.hostAddress }
                ?.firstOrNull { it.contains('.') && !it.contains(':') }
                ?.substringBefore('/')
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 本机在当前绑定网络上的全部 IPv6 地址。
     *
     * mDNS 结果的网段验收用：奥迪 4xxx 的 `_airplay._tcp` 常只发链路本地 IPv6，
     * 旧过滤只按 IPv4 前缀判定，会把车机本身也当成「非本网段」丢掉（2026-10-19）。
     */
    fun localIpv6Addresses(): List<String> {
        val network = currentNetwork ?: return emptyList()
        return try {
            connectivityManager
                .getLinkProperties(network)
                ?.linkAddresses
                ?.mapNotNull { it.address.hostAddress }
                ?.filter { it.contains(':') }
                ?.map { it.substringBefore('%').substringBefore('/') }
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 用应用专属网络（WifiNetworkSpecifier）加入车机热点。
     *
     * 阻塞直到连接成功/系统拒绝/超时（内部 200ms 分片，[isCancelled] 可即时退出）。
     * 成功后进程网络已绑定，调用方可直接注册 mDNS / 建 socket。
     *
     * 安全类型映射按 0x5703（xcertplay Iap2WirelessSecurity）：
     * 0=NONE 1=WEP 2=WPA/WPA2 3=WPA3 过渡 4=WPA3 仅。
     * WEP 无对应 API（返回 [JoinResult.Unsupported]，调用方走旧路径）。
     */
    fun joinCarPlayNetwork(
        ssid: String,
        passphrase: String,
        securityType: Int,
        timeoutMillis: Long = 120_000L,
        isCancelled: () -> Boolean = { false },
    ): JoinResult {
        val specifier =
            buildSpecifier(ssid, passphrase, securityType)
                ?: return JoinResult.Unsupported
        release()
        monitorDefaultRoute()
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .setNetworkSpecifier(specifier)
                .build()
        val latch = CountDownLatch(1)
        val result = AtomicReference<Network?>(null)
        val unavailable = AtomicBoolean(false)
        val newCallback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!selectCarWifi(network, "dedicated hotspot")) return
                    result.set(network)
                    log("WiFi: 已加入应用专属网络 \"$ssid\"（$network）——不影响其它应用联网")
                    latch.countDown()
                }

                override fun onUnavailable() {
                    unavailable.set(true)
                    log("WiFi: 系统未允许加入 \"$ssid\"（用户拒绝或热点不在范围内）")
                    latch.countDown()
                }

                override fun onLost(network: Network) {
                    clearBoundNetwork(network, "应用专属网络 \"$ssid\" 已断开（$network）", ssid)
                }
            }
        callback.set(newCallback)
        val accepted =
            try {
                connectivityManager.requestNetwork(request, newCallback)
                true
            } catch (error: Exception) {
                log("WiFi: 发起应用专属网络请求失败（${error.message}）——可能需要位置权限或系统不支持")
                false
            }
        if (!accepted) {
            release()
            return JoinResult.Unavailable
        }
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        while (SystemClock.uptimeMillis() < deadline) {
            if (isCancelled()) {
                release()
                return JoinResult.Unavailable
            }
            try {
                if (latch.await(200, TimeUnit.MILLISECONDS)) break
            } catch (_: InterruptedException) {
                release()
                return JoinResult.Unavailable
            }
        }
        val network = result.get()
        if (network == null) {
            log(
                "WiFi: 等待加入 \"$ssid\" 超时（${timeoutMillis / 1000}s）" +
                    if (unavailable.get()) "——系统已判定不可用" else "——系统确认框可能仍在前台",
            )
            release()
            return JoinResult.Unavailable
        }
        return JoinResult.Joined(network)
    }

    /** 构造 specifier；WEP 或参数不合法返回 null（走旧路径）。 */
    private fun buildSpecifier(
        ssid: String,
        passphrase: String,
        securityType: Int,
    ): WifiNetworkSpecifier? {
        return try {
            val builder = WifiNetworkSpecifier.Builder().setSsid(ssid)
            when (securityType) {
                // 开放热点：无密码
                0 -> Unit
                // WEP：WifiNetworkSpecifier 无对应 API（现代车机不再使用）
                1 -> return null
                // WPA/WPA2 与 WPA3 过渡模式：过渡模式 AP 同时接受 WPA2-PSK
                2, 3 -> {
                    if (passphrase.isEmpty()) return null
                    builder.setWpa2Passphrase(passphrase)
                }
                // WPA3 仅
                4 -> {
                    if (passphrase.isEmpty()) return null
                    builder.setWpa3Passphrase(passphrase)
                }
                // 未知类型：按有密码的 WPA2 尝试（比直接放弃更可能成功）
                else -> {
                    if (passphrase.isEmpty()) return null
                    builder.setWpa2Passphrase(passphrase)
                }
            }
            builder.build()
        } catch (error: Exception) {
            log("WiFi: 构造应用专属网络参数失败（${error.message}）")
            null
        }
    }

    /**
     * 绑定「当前已连接的 WiFi」（用户手动在系统设置里加入热点后的兜底路径）。
     * 热点无互联网时系统可能不把它设为默认网络，必须显式 bindProcessToNetwork，
     * 我们的 socket 才会走 WiFi 而不是蜂窝。
     * 带看门狗：WiFi 未连接时 requestNetwork 会无限静默挂起——5 秒无果给出明确指引
     * （请求保持挂起，用户加入热点后仍会自动完成绑定并回调）。
     */
    fun bindCurrentWifi(onResult: (Boolean) -> Unit = {}) {
        release()
        monitorDefaultRoute()
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
        // 网络回调线程与 Bg 看门狗线程并发读写——原子标志保证可见性与单次投递
        val reported =
            java.util.concurrent.atomic
                .AtomicBoolean(false)
        val newCallback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!selectCarWifi(network, "current Wi-Fi")) return
                    log("WiFi: 已选定当前车机WiFi网络 $network（VPN 存在时不全局改路由）")
                    if (reported.compareAndSet(false, true)) onResult(true)
                }

                override fun onUnavailable() {
                    log("WiFi: 没有可用的WiFi连接——请先在系统设置里加入接收端热点")
                    if (reported.compareAndSet(false, true)) onResult(false)
                }

                override fun onLost(network: Network) {
                    clearBoundNetwork(network, "绑定的 WiFi 网络已断开（$network）")
                }
            }
        callback.set(newCallback)
        try {
            connectivityManager.requestNetwork(request, newCallback)
        } catch (error: Exception) {
            release()
            log("WiFi: 当前网络请求失败（${error.javaClass.simpleName}）")
            if (reported.compareAndSet(false, true)) onResult(false)
            return
        }
        // 提示性看门狗（**不决定成败**）：requestNetwork 在「手机尚未连上 WiFi」时
        // 会一直挂起，等系统关联+DCHP 完成才回调 onAvailable——实测用户手动加入
        // 热点时可达 10s+。这里只在 5s 时给用户一句指引，超时判定由调用方的
        // WIFI_BIND_WAIT_S 负责；不要在这里取消请求（回调晚到仍会正确绑定）。
        Bg.run("wifi-bind-watchdog") {
            try {
                Thread.sleep(5_000)
            } catch (_: InterruptedException) {
                return@run
            }
            if (!reported.get()) {
                log("WiFi: 5 秒尚未绑定（手机可能还没连上热点）——请到 设置>WLAN 加入接收端热点，加入后本轮绑定会自动完成")
            }
        }
    }

    fun release() {
        stopDefaultRouteMonitor()
        callback.getAndSet(null)?.let {
            runCatching { connectivityManager.unregisterNetworkCallback(it) }
        }
        boundNetwork.getAndSet(null)
        if (processBoundByUs.getAndSet(false)) {
            connectivityManager.bindProcessToNetwork(null)
        }
    }
}
