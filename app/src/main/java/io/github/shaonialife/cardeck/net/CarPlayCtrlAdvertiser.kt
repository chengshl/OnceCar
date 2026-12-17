package io.github.shaonialife.cardeck.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.SystemClock
import io.github.shaonialife.cardeck.session.PeerOnceCarDetector
import io.github.shaonialife.cardeck.util.Bg
import io.github.shaonialife.cardeck.util.DeviceIdentity
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 广播手机侧（iPhone 角色）的 _carplay-ctrl._tcp 控制服务并应答接收端探测。
 *
 * 无线 CarPlay 中接收端发现该服务后会反连此端口，先发
 * `GET /ctrl-int/1/connect`（携带 AirPlay-Receiver-Device-ID）探测手机是否在线，
 * 期待 HTTP 200（对照 xcertplay CarPlayBonjour.probeOnce：只读状态行）。
 * 探测通过后，iAP2 控制会话经 AirPlay 事件通道的 type-130 隧道接管（Phase 2 后续）。
 *
 * 本类同时把每个连接的请求行打进日志——DiPlay 后续发什么会直接可见。
 */
class CarPlayCtrlAdvertiser(
    private val context: Context,
    private val onLocalConflict: ((LocalConflict) -> Unit)? = null,
    private val log: (String) -> Unit,
) {
    /** 同机其他 OnceCar 安装包正在广播 `_carplay-ctrl._tcp` 导致的 mDNS 冲突事实。 */
    data class LocalConflict(
        val registeredName: String,
        val peerPort: Int,
        val ownPort: Int,
        val peerHost: String?,
    )
    companion object {
        const val SERVICE_TYPE = "_carplay-ctrl._tcp"
        // Buick-Test/Audi MMI 3315 regression contract: these on-wire values are not branding.
        internal const val SENDER_SRCVERS = "950.7.1"
        internal const val SERVICE_NAME = "sender"
        private const val TAG = "CTRL"
        private const val MAX_HEAD_BYTES = 16 * 1024

        /** 同一 SSID 的强制重注册冷却（见 ensureForNetwork）。 */
        private const val FORCE_COOLDOWN_MILLIS = 2_000L
    }

    private var serverSocket: ServerSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var diagnosticDiscovery: NsdManager.DiscoveryListener? = null
    @Volatile private var diagnosticResolveStarted = false

    @Volatile private var tcpAcceptCount = 0
    @Volatile private var httpRequestCount = 0
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager

    @Volatile
    private var registered = false

    /**
     * 车机 ctrl 邀请计数（每次 `GET /ctrl-int/1/connect` 加一）。
     *
     * catplay 发送端的连接触发点就是这条邀请：它代表「车机已发现我们、并打开了
     * AirPlay 窗口」，收到后立即连 AirPlay，不做固定 sleep。主控据此替代
     * 原先「交接端点后睡 1.6s」的时序猜测。
     */
    @Volatile
    var inviteCount: Int = 0
        private set

    /** 新一轮连接开始时清零（避免把上一轮的邀请当成本轮信号）。 */
    fun resetInviteCount() {
        inviteCount = 0
    }

    /** 注册时的 WiFi SSID：换网（2.4G→5G 或车机热点切换）后旧注册不可见，需重新注册。 */
    private var registeredSsid: String? = null

    /** 当前生效的注册监听器（每次 start 换新实例，避免 already-in-use）。 */
    private var activeListener: NsdManager.RegistrationListener? = null

    /** 本次注册时刻（force 冷却判定用）。 */
    @Volatile
    private var registeredAtMillis: Long = 0L

    /** 本次注册写入 TXT 的 MAC（占位值 = 车机不会邀请，需尽快重注册）。 */
    @Volatile
    private var registeredWithMac: String? = null

    /** 本次注册时进程所处的网络（用于判断「绑定后是否需要重注册」）。 */
    private var registeredNetwork: android.net.Network? = null

    /** 本进程近期监听过的本地端口（防止自身重注册的旧 mDNS 缓存被误判成其他安装包冲突）。 */
    private val ownRecentPorts = LinkedHashSet<Int>()

    /** Android NSD 是否因同名冲突将本次注册改名为 `sender (2)`。 */
    @Volatile
    private var registeredAsDuplicate: Boolean = false

    @Volatile
    private var registeredActualName: String = SERVICE_NAME

    /**
     * T43: prefer the Wi-Fi Network explicitly bound for this car session.
     * Modern multi-interface Android phones may use wlan1, not wlan0.
     * T42 real Buick log: boundNetwork=144, interface=wlan1, while NSD
     * selection returned null and advertised without setNetwork().
     */
    private fun wifiNetwork(): android.net.Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun usable(network: android.net.Network?): Boolean {
            if (network == null) return false
            val props = cm.getLinkProperties(network)
            return CarPlayNetworkSockets.isPhysicalWifi(cm, network) &&
                props?.linkAddresses?.any { it.address is Inet4Address } == true
        }
        val prior = registeredNetwork
        if (usable(prior)) return prior
        val bound = cm.boundNetworkForProcess
        if (usable(bound)) return bound
        val active = cm.activeNetwork
        if (usable(active)) return active
        return cm.allNetworks.firstOrNull { usable(it) }
    }

    val port: Int get() = serverSocket?.localPort ?: -1

    /** 当前广播的 TXT id 是否是占位 MAC（车机据此匹配手机，占位则永不邀请）。 */
    val macPlaceholder: Boolean
        get() = registeredWithMac == DeviceIdentity.PLACEHOLDER_MAC

    /**
     * 确保广播在指定 SSID 的网络上可见（每次会话拿到 0x5703 时调用）。
     * 真车实测（2026-10-11）：手机从 2.4G 换到 5G 热点后，旧 mDNS 注册
     * 不再被车机看到（车机不再发 ctrl-int 探测 → 不开 AirPlay 窗口）。
     * SSID 变化时先注销再重新注册，让广播落到当前网络。
     *
     * P2-3：重注册时复用既有 ServerSocket 端口并等待旧 onServiceUnregistered 完成，
     * 彻底消除换端口导致的 CTRL T13 port mismatch。
     */
    @Synchronized
    fun ensureForNetwork(
        ssid: String,
        force: Boolean = false,
        network: android.net.Network? = null,
    ): Boolean {
        if (registered && registeredSsid == ssid && !force && !macPlaceholder) return true
        val sameNetwork = network == null || network == registeredNetwork
        if (force &&
            registered &&
            registeredSsid == ssid &&
            !macPlaceholder &&
            sameNetwork &&
            SystemClock.uptimeMillis() - registeredAtMillis < FORCE_COOLDOWN_MILLIS
        ) {
            log("$TAG: 跳过重复的强制重注册（${SystemClock.uptimeMillis() - registeredAtMillis}ms 前刚注册）")
            return true
        }
        val reuseRunningSocket = serverSocket?.isClosed == false
        if (registered) {
            log(
                "$TAG: 重新注册 mDNS 广播（${registeredSsid ?: "?"}${if (force) "，绑定后时机修正" else " → $ssid"}" +
                    if (reuseRunningSocket) "，复用监听端口 :${serverSocket?.localPort}）" else "）",
            )
            if (reuseRunningSocket) {
                unregisterActiveServiceAndWait(wait = true)
            } else {
                stop()
            }
        }
        registeredSsid = ssid
        registeredNetwork = network ?: registeredNetwork
        var ok = startInternal(reuseExistingSocket = reuseRunningSocket)
        if (!ok) {
            try {
                Thread.sleep(1_200)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            ok = startInternal(reuseExistingSocket = serverSocket?.isClosed == false)
        }
        return ok
    }

    /** T9: record Wi-Fi visibility at the exact time the service is advertised. */
    private fun logNetworkSnapshot() {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val bound = cm.boundNetworkForProcess
            log("$TAG T7: processBoundNetwork=${bound ?: "(none)"} activeNetwork=${cm.activeNetwork ?: "(none)"}")
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!CarPlayNetworkSockets.isPhysicalWifi(cm, network)) continue
                val props = cm.getLinkProperties(network)
                val ips = props?.linkAddresses?.joinToString(",") { it.address.hostAddress ?: "?" }
                val gateway = props?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress
                log("$TAG T7: wifiNetwork=$network interface=${props?.interfaceName} ips=${ips ?: "?"} gateway=${gateway ?: "?"} bound=${network == bound}")
            }
        } catch (error: Exception) {
            log("$TAG T7: network snapshot failed: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    @Synchronized
    fun start(): Boolean = startInternal(reuseExistingSocket = false)

    @Synchronized
    private fun startInternal(reuseExistingSocket: Boolean): Boolean {
        if (registered) return true
        var createdNewSocket = false
        return try {
            val existingSocket = if (reuseExistingSocket) serverSocket?.takeIf { !it.isClosed } else null
            val socket =
                if (existingSocket != null) {
                    existingSocket
                } else {
                    createdNewSocket = true
                    ServerSocket(0).also { serverSocket = it }
                }
            synchronized(ownRecentPorts) {
                ownRecentPorts.add(socket.localPort)
                while (ownRecentPorts.size > 16) {
                    ownRecentPorts.iterator().let { it.next(); it.remove() }
                }
            }
            registeredAsDuplicate = false
            registeredActualName = SERVICE_NAME
            // T30: enable local Wi-Fi multicast reception during NSD diagnosis.
            // This does not prove outbound mDNS delivery or car discovery.
            if (multicastLock?.isHeld != true) {
                try {
                    val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                    val lock = wifiManager.createMulticastLock("cardeck-carplay-ctrl-t30")
                    lock.setReferenceCounted(false)
                    lock.acquire()
                    multicastLock = lock
                    log("$TAG T30: Wi-Fi multicast lock acquired=${lock.isHeld} (local-only)")
                } catch (error: Exception) {
                    log("$TAG T30: Wi-Fi multicast lock unavailable: ${error.javaClass.simpleName}: ${error.message}")
                }
            }
            // 占位 MAC 时强制重试一次（启动连接即发布广播时，Shizuku 可能还没就绪；
            // 广播内容错了车机就永远不会邀请我们）
            var mac = DeviceIdentity.bluetoothMac(context)
            if (mac == DeviceIdentity.PLACEHOLDER_MAC) {
                mac = DeviceIdentity.bluetoothMac(context, forceRetry = true)
                log("$TAG: 蓝牙 MAC 解析为占位值，已强制重试${if (mac == DeviceIdentity.PLACEHOLDER_MAC) "（仍未成功——车机可能不会邀请，请确认 Shizuku 已启动）" else "成功"}")
            }
            val serviceWifi = wifiNetwork()
            registeredNetwork = serviceWifi
            val cmForRoute = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            log("$TAG T47: NSD physicalHotspot=${serviceWifi ?: "(none)"} " +
                "vpnActive=${CarPlayNetworkSockets.isVpnActive(cmForRoute)} " +
                "defaultNetwork=${cmForRoute.activeNetwork ?: "(none)"}")
            val info =
                NsdServiceInfo().apply {
                    serviceName = SERVICE_NAME
                    serviceType = SERVICE_TYPE
                    setPort(socket.localPort)
                    // Android 13+: restrict this NSD advertisement to the confirmed car Wi-Fi.
                    // Do not bind the entire process; Bluetooth and other sockets remain unaffected.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && serviceWifi != null) {
                        setNetwork(serviceWifi)
                    }
                    // TXT id = 本机真实蓝牙 MAC（catplay CarPlayInviter 实证：车机按此
                    // 匹配待邀请的手机，占位值会导致车机永远不邀请 → 0x4301 永不到达）。
                    setAttribute("id", mac)
                    setAttribute("srcvers", SENDER_SRCVERS)
                }
            val unregLatch = java.util.concurrent.CountDownLatch(1)
            val freshListener = createListener(unregLatch)
            activeListener = freshListener
            activeUnregisterLatch = unregLatch
            val myGen = ++registrationGeneration
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, freshListener)
            registered = true
            registeredAtMillis = SystemClock.uptimeMillis()
            registeredWithMac = mac
            log("$TAG: 已监听 :${socket.localPort}，广播 $SERVICE_TYPE；TXT id=$mac（复用端口=${!createdNewSocket}）")
            log("$TAG T11: TXT id=$mac srcvers=$SENDER_SRCVERS name=$SERVICE_NAME service=$SERVICE_TYPE port=${socket.localPort}")
            val nsdInterface = serviceWifi?.let {
                (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .getLinkProperties(it)?.interfaceName
            } ?: "(none)"
            log("$TAG T43: NSD network=${serviceWifi ?: "(none)"} interface=$nsdInterface explicit=${Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && serviceWifi != null} socketBound=0.0.0.0:${socket.localPort}")
            logNetworkSnapshot()
            if (mac == DeviceIdentity.PLACEHOLDER_MAC) {
                Bg.run("ctrl-mac-repair") { repairPlaceholderMac() }
            }
            Bg.run("ctrl-wifi-watch") { watchWifiNetwork(socket, myGen) }
            Bg.run("ctrl-t11-diag") { diagnoseControlService(socket, serviceWifi, myGen) }
            Bg.run("ctrl-t12-nsd") { diagnoseNsdDiscovery(socket, serviceWifi, myGen) }
            if (createdNewSocket) {
                Thread({ acceptLoop(socket) }, "ctrl-accept").apply {
                    isDaemon = true
                    start()
                }
            }
            true
        } catch (error: Exception) {
            if (createdNewSocket) {
                runCatching { multicastLock?.release() }
                multicastLock = null
                runCatching { serverSocket?.close() }
                serverSocket = null
            }
            log("$TAG: 启动失败 - ${error.message}")
            false
        }
    }

    /**
     * T11 diagnostics. A local TCP probe only proves that Android can reach
     * its own listener over the selected Wi-Fi interface; it does NOT prove
     * that the Buick receiver can discover mDNS or reach this phone.
     */
    private fun diagnoseControlService(
        ownerSocket: ServerSocket,
        network: android.net.Network?,
        expectedGeneration: Long = registrationGeneration,
    ) {
        try {
            Thread.sleep(1_500)
            if (!registered || serverSocket !== ownerSocket || registrationGeneration != expectedGeneration) return
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val wifi = network?.takeIf { CarPlayNetworkSockets.isPhysicalWifi(cm, it) } ?: wifiNetwork()
            if (CarPlayNetworkSockets.isVpnActive(cm)) {
                log("$TAG T47: VPN active; skipping explicit Wi-Fi loopback selftest " +
                    "(Android may reject physical-network socket with EPERM; " +
                    "this does not imply CarPlay TCP is unreachable)")
                return
            }
            val ipv4 = wifi?.let { cm.getLinkProperties(it)?.linkAddresses
                ?.map { address -> address.address }
                ?.firstOrNull { address -> address is Inet4Address } }
            if (wifi == null || ipv4 == null) {
                log("$TAG T43: SELFTEST unavailable: no active car Wi-Fi IPv4 (wlan0/wlan1)")
            } else {
                try {
                    wifi.socketFactory.createSocket().use { probe ->
                        probe.connect(InetSocketAddress(ipv4, ownerSocket.localPort), 2_500)
                        log("$TAG T11: SELFTEST TCP PASS via wifi=$wifi address=${ipv4.hostAddress} port=${ownerSocket.localPort} (local-only, not car reachability)")
                    }
                } catch (error: Exception) {
                    log("$TAG T11: SELFTEST TCP FAIL via wifi=$wifi address=${ipv4.hostAddress} port=${ownerSocket.localPort}: ${error.javaClass.simpleName}: ${error.message}")
                }
            }
            repeat(9) { index ->
                Thread.sleep(10_000)
                if (!registered || serverSocket !== ownerSocket || registrationGeneration != expectedGeneration) return
                log("$TAG T11: WATCH elapsed=${(index + 1) * 10}s tcpAccepts=$tcpAcceptCount httpRequests=$httpRequestCount ctrlInvites=$inviteCount wifi=${wifiNetwork() ?: "(none)"} active=${cm.activeNetwork ?: "(none)"} listener=${ownerSocket.localPort}")
            }
            if (registered && serverSocket === ownerSocket && registrationGeneration == expectedGeneration) {
                log("$TAG T11 SUMMARY: 90s tcpAccepts=$tcpAcceptCount httpRequests=$httpRequestCount ctrlInvites=$inviteCount (zero accepts means no inbound TCP observed; does not by itself prove mDNS failure)")
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            log("$TAG T11: diagnostic error: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    /**
     * T12: Android NSD discovery cross-check. Seeing our own record is only
     * local DNS-SD evidence, NOT evidence the Buick received multicast.
     */
    private fun diagnoseNsdDiscovery(
        ownerSocket: ServerSocket,
        wifi: android.net.Network?,
        expectedGeneration: Long = registrationGeneration,
    ) {
        try {
            Thread.sleep(2_500)
            if (!registered || serverSocket !== ownerSocket || registrationGeneration != expectedGeneration) return
            var duplicateSeenInDiscovery = false
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    log("$TAG T12: NSD discovery started type=$serviceType wifi=$wifi (local observation only)")
                }
                override fun onServiceFound(service: NsdServiceInfo) {
                    log("$TAG T12: NSD FOUND name=${service.serviceName} type=${service.serviceType} port=${service.port} network=${if (Build.VERSION.SDK_INT >= 33) service.network else "(API<33)"} (NOT proof of car discovery)")
                    val foundName = service.serviceName ?: ""
                    if (PeerOnceCarDetector.isDuplicateServiceName(foundName, SERVICE_NAME)) {
                        duplicateSeenInDiscovery = true
                        if (!registeredAsDuplicate) {
                            registeredAsDuplicate = true
                            registeredActualName = foundName
                        }
                    }
                    // Discovery port=0 is often unresolved; check the local SRV/TXT record.
                    if (service.serviceName == SERVICE_NAME && !diagnosticResolveStarted) {
                        diagnosticResolveStarted = true
                        try {
                            nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                                override fun onServiceResolved(resolved: NsdServiceInfo) {
                                    val txtId = resolved.attributes["id"]?.toString(Charsets.UTF_8) ?: "(missing)"
                                    val txtVersion = resolved.attributes["srcvers"]?.toString(Charsets.UTF_8) ?: "(missing)"
                                    val resolvedHost = resolved.host?.hostAddress
                                    log("$TAG T13: NSD RESOLVED host=${resolvedHost ?: "(none)"} port=${resolved.port} id=$txtId srcvers=$txtVersion network=${if (Build.VERSION.SDK_INT >= 33) resolved.network else "(API<33)"} (local-only)")
                                    if (resolved.port != ownerSocket.localPort) log("$TAG T13: WARNING port mismatch resolved=${resolved.port} listener=${ownerSocket.localPort}")
                                    val ownPortsSnapshot = synchronized(ownRecentPorts) { ownRecentPorts.toSet() }
                                    val ownRealMac = registeredWithMac?.takeUnless { it == DeviceIdentity.PLACEHOLDER_MAC }
                                    val localConflict =
                                        PeerOnceCarDetector.isLocalMdnsPeerConflict(
                                            registeredAsDuplicate = registeredAsDuplicate || duplicateSeenInDiscovery,
                                            resolvedServiceName = resolved.serviceName ?: "",
                                            resolvedHost = resolvedHost,
                                            resolvedPort = resolved.port,
                                            ownCurrentPort = ownerSocket.localPort,
                                            ownRecentPorts = ownPortsSnapshot,
                                            resolvedMac = txtId.takeUnless { it == "(missing)" },
                                            ownRealMac = ownRealMac,
                                            localIpv4s = localPhysicalWifiIpv4s(),
                                            expectedBaseName = SERVICE_NAME,
                                        )
                                    if (localConflict) {
                                        val actualName = registeredActualName
                                        log(
                                            "CONFLICT: 检测到同机其他 OnceCar 实例正在广播 $SERVICE_TYPE" +
                                                "（本实例被重命名为 $actualName，对方监听 ${resolvedHost ?: "?"}:${resolved.port}，" +
                                                "本机监听 :${ownerSocket.localPort}）",
                                        )
                                        onLocalConflict?.invoke(
                                            LocalConflict(
                                                registeredName = actualName,
                                                peerPort = resolved.port,
                                                ownPort = ownerSocket.localPort,
                                                peerHost = resolvedHost,
                                            ),
                                        )
                                    }
                                }
                                override fun onResolveFailed(failed: NsdServiceInfo, errorCode: Int) {
                                    log("$TAG T13: NSD RESOLVE FAILED code=$errorCode (local-only)")
                                }
                            })
                        } catch (error: Exception) {
                            log("$TAG T13: NSD RESOLVE exception ${error.javaClass.simpleName}: ${error.message}")
                        }
                    }
                }
                override fun onServiceLost(service: NsdServiceInfo) {
                    log("$TAG T12: NSD LOST name=${service.serviceName}")
                }
                override fun onDiscoveryStopped(serviceType: String) {
                    log("$TAG T12: NSD discovery stopped")
                }
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    log("$TAG T12: NSD discovery START FAILED code=$errorCode")
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    log("$TAG T12: NSD discovery STOP FAILED code=$errorCode")
                }
            }
            synchronized(this) {
                if (!registered || serverSocket !== ownerSocket || registrationGeneration != expectedGeneration) return
                diagnosticResolveStarted = false
                diagnosticDiscovery = listener
            }
            try {
                nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (error: Exception) {
                log("$TAG T12: NSD discovery unavailable: ${error.javaClass.simpleName}: ${error.message}")
                return
            }
            Thread.sleep(15_000)
            runCatching { nsdManager.stopServiceDiscovery(listener) }
            synchronized(this) { if (diagnosticDiscovery === listener) diagnosticDiscovery = null }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            log("$TAG T12: NSD diagnostic error: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    /** T43: follow the active bound Wi-Fi interface, whether wlan0 or wlan1. */
    private fun watchWifiNetwork(
        ownerSocket: ServerSocket,
        expectedGeneration: Long = registrationGeneration,
    ) {
        repeat(90) {
            try {
                Thread.sleep(2_000)
            } catch (_: InterruptedException) {
                return
            }
            if (!registered || serverSocket !== ownerSocket || registrationGeneration != expectedGeneration) return
            val current = try {
                wifiNetwork()
            } catch (error: Exception) {
                log("$TAG T9: Wi-Fi 查询失败: ${error.message}")
                return@repeat
            }
            if (current != null && current != registeredNetwork) {
                log("$TAG T43: 检测到绑定 Wi-Fi 网络切换 ${registeredNetwork ?: "(none)"} -> $current；重注册 mDNS")
                ensureForNetwork(registeredSsid ?: "", force = true, network = current)
                return
            }
        }
    }

    /** 占位 MAC 的自我修复：每 2s 重试解析，成功后按当前 SSID 重注册一次。 */
    private fun repairPlaceholderMac() {
        repeat(15) {
            try {
                Thread.sleep(2_000)
            } catch (_: InterruptedException) {
                return
            }
            if (!registered || !macPlaceholder) return
            val mac = DeviceIdentity.bluetoothMac(context, forceRetry = true)
            if (mac == DeviceIdentity.PLACEHOLDER_MAC) return@repeat
            log("$TAG: 蓝牙 MAC 已解析为 $mac——重新注册 ctrl 广播（修复占位 id）")
            ensureForNetwork(registeredSsid ?: "", force = true)
            return
        }
        log("$TAG: 30s 内未能解析真实蓝牙 MAC——ctrl 广播 id 仍是占位值，车机可能不会邀请（请确认 Shizuku 已启动）")
    }

    private fun acceptLoop(targetSocket: ServerSocket? = serverSocket) {
        val socket = targetSocket ?: return
        while (serverSocket === socket && !socket.isClosed) {
            val client =
                try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
            val isLocalProbe = client.inetAddress?.hostAddress == client.localAddress?.hostAddress
            if (!isLocalProbe) tcpAcceptCount++
            log("$TAG T11: TCP accepted from ${client.inetAddress?.hostAddress ?: "?"}:${client.port} to localPort=${client.localPort}")
            Bg.run("ctrl-client") { handleClient(client) }
        }
    }

    private fun handleClient(client: Socket) {
        val peer = client.inetAddress?.hostAddress ?: "?"
        try {
            client.soTimeout = 10_000
            val input = BufferedInputStream(client.getInputStream())
            val head = readUntilHeaderEnd(input)
            if (head.isEmpty()) {
                log("$TAG: $peer 连入但无请求（EOF）")
                return
            }
            if (peer != client.localAddress?.hostAddress) httpRequestCount++
            val requestLine = head.lineSequence().firstOrNull() ?: ""
            val headers =
                head
                    .substringAfter("\r\n", "")
                    .lineSequence()
                    .filter { it.contains(':') }
                    .joinToString("; ") { it.trim() }
            log("$TAG: $peer -> [$requestLine] $headers")

            // 车机 ctrl 邀请：这是「车机已发现手机、AirPlay 窗口已开」的权威信号
            // （catplay CarPlayCtrlSession：收到即把邀请交给连接流程）。
            if (requestLine.startsWith("GET /ctrl-int/1/connect")) {
                val receiverId =
                    head
                        .lineSequence()
                        .firstOrNull {
                            it.substringBefore(':').trim().equals("AirPlay-Receiver-Device-ID", ignoreCase = true)
                        }?.substringAfter(':')
                        ?.trim()
                inviteCount++
                log("$TAG: ✓ 车机 ctrl 邀请（第 $inviteCount 次，receiver=${receiverId ?: "?"}）——AirPlay 窗口已开启")
            }

            val output = client.getOutputStream()
            val response =
                when {
                    requestLine.startsWith("GET /ctrl-int/") -> {
                        log("$TAG: ✓ 应答 ctrl-int 探测 200 OK")
                        "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    }

                    else -> {
                        log("$TAG: 未识别的请求，按 200 空应答处理（后续实现按需细化）")
                        "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    }
                }
            output.write(response.toByteArray(Charsets.US_ASCII))
            output.flush()

            // 对端 Connection: close 会自行断开；等待期间若还有字节（隧道/事件），转储出来
            client.soTimeout = 3_000
            val rest = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            try {
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    rest.write(buffer, 0, count)
                    if (rest.size() > 64 * 1024) break
                }
            } catch (_: IOException) {
                // 读超时即停止转储
            }
            if (rest.size() > 0) {
                log(
                    "$TAG: 应答后收到 ${rest.size()} 字节：" +
                        rest.toByteArray().take(64).joinToString(" ") {
                            "%02x".format(it.toInt() and 0xFF)
                        },
                )
            }
            log("$TAG: $peer 连接结束")
        } catch (error: IOException) {
            log("$TAG: $peer 连接异常 - ${error.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun readUntilHeaderEnd(input: BufferedInputStream): String {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(2048)
        while (buffer.size() < MAX_HEAD_BYTES) {
            val count =
                try {
                    input.read(chunk)
                } catch (_: IOException) {
                    break
                }
            if (count < 0) break
            buffer.write(chunk, 0, count)
            val text = buffer.toString("ISO-8859-1")
            if (text.contains("\r\n\r\n")) return text
        }
        return buffer.toString("ISO-8859-1")
    }

    private var activeUnregisterLatch: java.util.concurrent.CountDownLatch? = null

    @Volatile
    private var registrationGeneration: Long = 0L

    private fun unregisterActiveServiceAndWait(
        wait: Boolean,
        timeoutMillis: Long = 1_500L,
    ) {
        registered = false
        diagnosticDiscovery?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        diagnosticDiscovery = null
        val oldListener = activeListener
        activeListener = null
        val latch = activeUnregisterLatch
        activeUnregisterLatch = null
        if (oldListener != null) {
            val requested = runCatching { nsdManager.unregisterService(oldListener); true }.getOrDefault(false)
            if (wait &&
                requested &&
                latch != null &&
                android.os.Looper.myLooper() != android.os.Looper.getMainLooper()
            ) {
                try {
                    val completed = latch.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (!completed) {
                        log("$TAG: 等待旧 mDNS 注销回调超时（${timeoutMillis}ms），继续重注册")
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    /** 收集本机全部物理 Wi-Fi 接口上的 IPv4 地址，用于确认冲突 `sender` 是否就在同一台手机上。 */
    private fun localPhysicalWifiIpv4s(): Set<String> =
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            buildSet {
                for (network in cm.allNetworks) {
                    if (!CarPlayNetworkSockets.isPhysicalWifi(cm, network)) continue
                    val props = cm.getLinkProperties(network) ?: continue
                    for (linkAddr in props.linkAddresses) {
                        val ip = (linkAddr.address as? Inet4Address)?.hostAddress
                        if (!ip.isNullOrBlank()) add(ip)
                    }
                }
            }
        }.getOrDefault(emptySet())

    @Synchronized
    fun stop() {
        registrationGeneration++
        unregisterActiveServiceAndWait(wait = false)
        registeredSsid = null
        registeredWithMac = null
        registeredAsDuplicate = false
        registeredActualName = SERVICE_NAME
        tcpAcceptCount = 0
        httpRequestCount = 0
        registeredNetwork = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        multicastLock?.let { lock ->
            runCatching { if (lock.isHeld) lock.release() }
                .onFailure { log("$TAG T30: multicast lock release error: ${it.javaClass.simpleName}") }
            log("$TAG T30: Wi-Fi multicast lock released")
        }
        multicastLock = null
        log("$TAG: 已停止")
    }

    /** 每次注册新建 listener（见 start() 注释；复用同一实例会触发 already in use）。 */
    private fun createListener(
        unregLatch: java.util.concurrent.CountDownLatch = java.util.concurrent.CountDownLatch(1),
    ): NsdManager.RegistrationListener =
        object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                val actualName = serviceInfo.serviceName ?: SERVICE_NAME
                registeredActualName = actualName
                if (PeerOnceCarDetector.isDuplicateServiceName(actualName, SERVICE_NAME)) {
                    registeredAsDuplicate = true
                }
                log("$TAG: mDNS 注册回调 $actualName callbackNetwork=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) serviceInfo.network else "(API<33)"} callbackPort=${serviceInfo.port} listenerPort=$port（回调端口可能未填充）")
            }

            override fun onRegistrationFailed(
                serviceInfo: NsdServiceInfo,
                errorCode: Int,
            ) {
                // 重置状态：下一次 ensureForNetwork（新会话的 0x5703）会重新注册
                registered = false
                unregLatch.countDown()
                log("$TAG: mDNS 注册失败 code=$errorCode（下次会话自动重试）")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                unregLatch.countDown()
            }

            override fun onUnregistrationFailed(
                serviceInfo: NsdServiceInfo,
                errorCode: Int,
            ) {
                unregLatch.countDown()
            }
        }
}
