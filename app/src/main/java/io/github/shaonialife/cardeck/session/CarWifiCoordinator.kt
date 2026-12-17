package io.github.shaonialife.cardeck.session

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import io.github.shaonialife.cardeck.SessionController
import io.github.shaonialife.cardeck.iap2.Iap2SenderSession
import io.github.shaonialife.cardeck.net.CarPlayCtrlAdvertiser
import io.github.shaonialife.cardeck.net.CarPlayServiceBrowser
import io.github.shaonialife.cardeck.net.CarWifiReconnectPolicy
import io.github.shaonialife.cardeck.net.WifiCarPlayConnector
import io.github.shaonialife.cardeck.shizuku.Shell
import io.github.shaonialife.cardeck.shizuku.ShizukuGate
import io.github.shaonialife.cardeck.util.Bg
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 车机 Wi-Fi / mDNS 唯一协调器：
 * 独占持有 [WifiCarPlayConnector]、[CarPlayCtrlAdvertiser]、[CarPlayServiceBrowser]
 * 与 [boundCarSsid]，确保断网/断流/断开三种清理路径绝不漏清缓存状态。
 */
internal class CarWifiCoordinator(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onWifiLost: (String) -> Unit,
    private val onLocalPeerConflict: ((CarPlayCtrlAdvertiser.LocalConflict) -> Unit)? = null,
) {
    private val wifiBindLock = Any()

    @Volatile
    private var boundCarSsid: String? = null

    @Volatile
    var lastWifiPsk: String? = null

    @Volatile
    private var lastAutoJoinSsid: String? = null

    @Volatile
    private var lastAutoJoinAtMs: Long = 0L

    private val wifiConnector =
        WifiCarPlayConnector(context) { line -> log(line) }.apply {
            onNetworkLost = { ssid ->
                synchronized(wifiBindLock) {
                    boundCarSsid = null
                }
                onWifiLost(ssid)
            }
        }

    private val ctrlAdvertiser =
        CarPlayCtrlAdvertiser(
            context = context,
            onLocalConflict = onLocalPeerConflict,
            log = { line -> log(line) },
        )

    private val endpointBrowser =
        CarPlayServiceBrowser(
            context,
            log = { line -> log(line) },
            accept = { info ->
                val ip = info.host?.hostAddress ?: return@CarPlayServiceBrowser false
                val prefix = wifiConnector.localIpv4Address()?.substringBeforeLast('.')?.plus(".")
                ip.contains('.') && !ip.contains(':') && (prefix == null || ip.startsWith(prefix))
            },
        )

    val currentNetwork: Network? get() = wifiConnector.currentNetwork

    val ctrlPort: Int get() = ctrlAdvertiser.port

    fun refreshActivePhysicalWifi(): Network? = wifiConnector.refreshActivePhysicalWifi()

    fun startAdvertising() {
        ctrlAdvertiser.resetInviteCount()
        Bg.run("ctrl-publish") { ctrlAdvertiser.start() }
    }

    fun clearBinding(releaseConnector: Boolean) {
        synchronized(wifiBindLock) {
            boundCarSsid = null
            if (releaseConnector) {
                runCatching { wifiConnector.release() }
            }
        }
    }

    fun stopAll() {
        ctrlAdvertiser.stop()
        endpointBrowser.stop()
        clearBinding(releaseConnector = true)
    }

    /** 0x5703 到来时对齐 ctrl 广播并发起热点自动加入。 */
    fun onWifiCredentials(
        wifi: Iap2SenderSession.WifiConfiguration,
        isStillValid: () -> Boolean,
        onPhaseHint: (String) -> Unit,
        onUiHint: (String) -> Unit,
        onDialog: (SessionController.DialogSpec, (Boolean?) -> Unit) -> Unit,
    ) {
        lastWifiPsk = wifi.passphrase
        log(">>> 拿到车机热点凭据（0x5703）——立即绑定 WiFi + 广播 _carplay-ctrl")
        ctrlAdvertiser.ensureForNetwork(wifi.ssid)
        log("CTRL: 广播已在启动连接时发布，此处对齐到热点 ${wifi.ssid}")
        autoJoinCarWifi(wifi, isStillValid, onPhaseHint, onUiHint, onDialog)
    }

    /**
     * 为即将进入 AirPlay 配对的端点校验/等待/绑定车机物理 Wi-Fi。
     * 完成后通过 [onResult] 回传到状态机（绝不直接越权启动 AirPlay）。
     */
    fun prepareForEndpoint(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        isStillValid: () -> Boolean,
        onPhaseHint: (String) -> Unit,
        onUiHint: (String) -> Unit,
        onResult: (bound: Boolean, failureHint: String?) -> Unit,
    ) {
        Bg.run("wifi-bind-wait") {
            if (!isStillValid()) return@run
            val initialWifiStatus = shellWifiStatus()
            if (source.contains("主动连车机")) {
                log(">>> [Buick T19] 0x4301 SSID=${endpoint.ssid} 当前WiFi=${initialWifiStatus.ssid} port=${endpoint.airPlayPort} ips=${endpoint.ipAddresses}；优先复用已连接热点")
            }
            val wifiConfig =
                Iap2SenderSession.WifiConfiguration(
                    endpoint.ssid,
                    endpoint.passphrase,
                    endpoint.channel,
                    endpoint.securityType,
                )
            val liveWifi = wifiConnector.currentNetwork
            val canReuse =
                CarWifiReconnectPolicy.canReuseBoundCarWifi(
                    boundSsid = boundCarSsid,
                    targetSsid = endpoint.ssid,
                    hasLivePhysicalWifi = liveWifi != null,
                    wifiStatus = initialWifiStatus,
                )
            if (canReuse) {
                log(">>> [$source] 已绑定车机热点 ${endpoint.ssid}，跳过重复绑定")
                onResult(true, null)
                return@run
            }
            if (boundCarSsid != null) {
                log(
                    "WIFI: 清理失效热点绑定记录 bound=$boundCarSsid currentSsid=${initialWifiStatus.ssid} liveWifi=${liveWifi != null}",
                )
                clearBinding(releaseConnector = false)
            }
            val deadline = SystemClock.uptimeMillis() + CAR_WIFI_BIND_WAIT_MS
            var status = initialWifiStatus
            var lastHintAt = SystemClock.uptimeMillis()
            var endpointAutoJoinAttempts = 0
            var endpointAutoJoinLastAt = 0L

            fun maybeTriggerEndpointAutoJoin(currentStatus: CarWifiReconnectPolicy.WifiStatusSnapshot) {
                val shizukuReady = ShizukuGate.state(context) == ShizukuGate.State.READY
                if (!CarWifiReconnectPolicy.shouldAutoJoinFromEndpoint(source, endpoint, currentStatus, shizukuReady)) {
                    return
                }
                val now = SystemClock.uptimeMillis()
                if (endpointAutoJoinAttempts == 0 &&
                    lastAutoJoinSsid == endpoint.ssid &&
                    now - lastAutoJoinAtMs < AUTO_JOIN_DEDUP_WINDOW_MS
                ) {
                    return
                }
                endpointAutoJoinAttempts += 1
                endpointAutoJoinLastAt = now
                lastAutoJoinSsid = endpoint.ssid
                lastAutoJoinAtMs = now
                onPhaseHint("正在经 Shizuku 自动加入车机热点 ${endpoint.ssid}…")
                log(
                    ">>> [$source] 手机未连车机热点（当前 ${currentStatus.ssid ?: "未连接"}）——" +
                        "使用 0x4301 凭据经 Shizuku 自动加入 \"${endpoint.ssid}\"（第 $endpointAutoJoinAttempts 次）",
                )
                val security =
                    if (endpoint.passphrase.isEmpty()) "open" else "wpa2 ${shellQuote(endpoint.passphrase)}"
                val result = Shell.exec("cmd wifi connect-network ${shellQuote(endpoint.ssid)} $security", 10_000L)
                if (result.ok) {
                    log("WIFI: 0x4301 connect-network 已发起（等待系统切换到 \"${endpoint.ssid}\"…）")
                } else {
                    log(
                        "WIFI: 0x4301 connect-network 失败（${result.output.take(80).ifEmpty { "exit=${result.exitCode}" }}）" +
                            "——继续等待自动/手动加入 \"${endpoint.ssid}\"",
                    )
                }
            }

            if (CarWifiReconnectPolicy.shouldWaitForTargetWifi(endpoint.ssid, status)) {
                if (!status.enabled) {
                    onPhaseHint("手机 Wi-Fi 未开启——请打开 WLAN 后加入 ${endpoint.ssid}")
                    log(">>> [$source] 手机 Wi-Fi 未开启，无法自动加入 \"${endpoint.ssid}\"——请打开 WLAN")
                } else {
                    maybeTriggerEndpointAutoJoin(status)
                    status = shellWifiStatus()
                }
            }
            while (CarWifiReconnectPolicy.shouldWaitForTargetWifi(endpoint.ssid, status) &&
                SystemClock.uptimeMillis() < deadline &&
                isStillValid()
            ) {
                val now = SystemClock.uptimeMillis()
                // 别克车机热点有时在 0x4301 后晚 2~4 秒才拉起信标，8 秒仍未切入时补发一次自动加入
                if (endpointAutoJoinAttempts < MAX_ENDPOINT_AUTO_JOIN_ATTEMPTS &&
                    (endpointAutoJoinAttempts == 0 || now - endpointAutoJoinLastAt >= ENDPOINT_AUTO_JOIN_RETRY_MS)
                ) {
                    maybeTriggerEndpointAutoJoin(status)
                    status = shellWifiStatus()
                    if (!CarWifiReconnectPolicy.shouldWaitForTargetWifi(endpoint.ssid, status)) break
                }
                if (now - lastHintAt > 5_000) {
                    lastHintAt = now
                    onPhaseHint(
                        if (!status.enabled) {
                            "手机 Wi-Fi 未开启——请打开 WLAN 加入 ${endpoint.ssid}"
                        } else {
                            "等待手机加入车机热点 ${endpoint.ssid}…"
                        },
                    )
                    log("WIFI: 等待切换到车机热点（当前 ${status.ssid ?: if (!status.enabled) "WiFi已关闭" else "未连接"}）…")
                }
                try {
                    Thread.sleep(400)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@run
                }
                status = shellWifiStatus()
            }
            if (!isStillValid()) return@run
            if (CarWifiReconnectPolicy.shouldWaitForTargetWifi(endpoint.ssid, status)) {
                val hint = "手机不在车机热点——请到 WLAN 设置加入 ${endpoint.ssid}"
                log(">>> [$source] 等待车机热点超时（当前 WiFi: ${status.ssid ?: "未连接"}）——请到 设置>WLAN 加入 \"${endpoint.ssid}\" 后重新连接")
                onUiHint("未连上车机热点 \"${endpoint.ssid}\"——请到 WLAN 设置中主动连接")
                onResult(false, hint)
                return@run
            }
            val bound = bindCarWifiAndRegister(wifiConfig, isStillValid, onPhaseHint)
            if (!isStillValid()) return@run
            if (!bound) {
                val hint = "手机不在车机热点——请到 WLAN 设置加入 ${endpoint.ssid}"
                log(">>> [$source] 手机当前不在该热点——请到 设置>WLAN 加入 \"${endpoint.ssid}\" 后断开重连")
                onResult(false, hint)
            } else {
                onResult(true, null)
            }
        }
    }

    /**
     * 物理 Wi-Fi 就绪后的 AirPlay 前置准备：
     *  1. 在目标物理 Wi-Fi 上复用端口重注册 ctrl 广播、启动 scoped mDNS 发现；
     *  2. 若 0x4301 自带 IPv4+端口，或主动连车机路径下热点网关 IPv4 与端口已就绪，直接快路径进入配对（省掉 4s ctrl + 3s mDNS 空等）；
     *  3. 否则等车机 ctrl 邀请再解析 mDNS / 网关兜底（兼容 Audi MIB3 等老路径）。
     */
    fun preparePairingAndResolveEndpoint(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        isStillValid: () -> Boolean,
        onPhaseHint: (String) -> Unit,
    ): Iap2SenderSession.CarPlayEndpoint {
        val liveWifi = wifiConnector.refreshActivePhysicalWifi() ?: wifiConnector.currentNetwork
        ctrlAdvertiser.ensureForNetwork(endpoint.ssid, force = true, network = liveWifi)
        endpointBrowser.resetCache()
        endpointBrowser.start(carWifiNetwork = liveWifi)

        val endpointSelfContained =
            endpoint.airPlayPort > 0 && endpoint.ipAddresses.any(CarWifiReconnectPolicy::isIpv4)
        if (endpointSelfContained) {
            log("AIRPLAY: 0x4301 端点完整（${endpoint.ipAddresses.firstOrNull()}:${endpoint.airPlayPort}）——直接配对，不等 ctrl 邀请")
            return endpoint
        }

        // 别克 E5 等主动连车机路径：0x4301 常只给 fe80:: + port=7000，若物理热点 IPv4 网关已就绪，
        // 立刻把网关插到首位直连 AirPlay（mDNS 保持后台运行，配对循环内仍会热合并）。
        val fastGateway = wifiConnector.gatewayAddress()?.takeIf(CarWifiReconnectPolicy::isIpv4)
        if (source.contains("主动连车机") && endpoint.airPlayPort > 0 && fastGateway != null) {
            val merged =
                CarWifiReconnectPolicy.mergeRefreshedEndpoint(
                    current = endpoint,
                    mdnsHost = null,
                    mdnsPort = null,
                    gatewayIpv4 = fastGateway,
                ) ?: endpoint
            log(">>> [Buick FAST] 热点网关已就绪（$fastGateway:${merged.airPlayPort}），跳过 4s ctrl 与 3s mDNS 空等直接配对（mDNS 后台热更新）")
            return merged
        }

        awaitCtrlInvite(endpoint.ssid, CTRL_INVITE_WAIT_MS, isStillValid)
        if (!isStillValid()) return endpoint
        return resolveEndpointHost(endpoint, source, onPhaseHint)
    }

    /** 配对重试循环的非阻塞端点刷新器：同步刷新物理 Wi-Fi、mDNS 作用域与最新 IPv4 网关。 */
    fun refreshEndpointForPairing(
        current: Iap2SenderSession.CarPlayEndpoint,
    ): Iap2SenderSession.CarPlayEndpoint? {
        val liveWifi = wifiConnector.refreshActivePhysicalWifi()
        if (liveWifi != null) {
            endpointBrowser.ensureNetwork(liveWifi)
        }
        val mdns = endpointBrowser.awaitEndpoint(0)
        val mdnsHost = mdns?.host?.hostAddress
        val mdnsPort = mdns?.port?.takeIf { it > 0 }
        val gateway = wifiConnector.gatewayAddress()
        var result =
            CarWifiReconnectPolicy.mergeRefreshedEndpoint(
                current = current,
                mdnsHost = mdnsHost,
                mdnsPort = mdnsPort,
                gatewayIpv4 = gateway,
            ) ?: return null
        if (mdns != null) {
            if (result.publicKey == null) {
                mdns.attributes["pk"]
                    ?.toString(Charsets.UTF_8)
                    ?.trimEnd { it.code == 0 }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { result = result.copy(publicKey = it) }
            }
            if (result.deviceIdentifier == null) {
                mdns.attributes["deviceid"]
                    ?.toString(Charsets.UTF_8)
                    ?.trimEnd { it.code == 0 }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { result = result.copy(deviceIdentifier = it) }
            }
            if (result.sourceVersion == null) {
                mdns.attributes["srcvers"]
                    ?.toString(Charsets.UTF_8)
                    ?.trimEnd { it.code == 0 }
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { result = result.copy(sourceVersion = it) }
            }
        }
        return result
    }

    private fun autoJoinCarWifi(
        wifi: Iap2SenderSession.WifiConfiguration,
        isStillValid: () -> Boolean,
        onPhaseHint: (String) -> Unit,
        onUiHint: (String) -> Unit,
        onDialog: (SessionController.DialogSpec, (Boolean?) -> Unit) -> Unit,
    ) {
        val shizukuReady = ShizukuGate.state(context) == ShizukuGate.State.READY
        if (!shizukuReady) {
            onPhaseHint("手机不在车机热点——请到 WLAN 设置加入 ${wifi.ssid}")
            log(
                ">>> 手机不在车机热点 \"${wifi.ssid}\" 且 Shizuku 未就绪（无法自动加入）——" +
                    "请到 系统设置>WLAN 手动加入（密码可点「去连接」复制）",
            )
            return
        }
        Bg.run("wifi-auto-join") {
            if (!isStillValid()) return@run
            if (shellWifiDisabled()) {
                val open =
                    askWifiJoinChoice(
                        SessionController.DialogSpec(
                            title = "WiFi 未开启",
                            message = "连接车机热点需要打开手机 WLAN。是否打开 WLAN 设置？",
                            positive = "打开 WLAN 设置",
                            negative = "取消",
                        ),
                        onDialog,
                    )
                if (!isStillValid()) return@run
                when (open) {
                    true -> {
                        openWlanSettings()
                        onUiHint("请在 WLAN 设置中打开 WiFi 开关")
                    }

                    false -> {
                        onPhaseHint("已取消——连接车机热点需要开启 WLAN")
                        log("WIFI: 用户取消——自动加入中止（WiFi 未开启）")
                        return@run
                    }

                    null -> {
                        onPhaseHint("WiFi 未开启——连接车机热点需要开启 WLAN")
                        log("WIFI: 弹窗无人应答——自动加入中止（WiFi 未开启）")
                        return@run
                    }
                }
                var waited = 0
                while (shellWifiDisabled() && waited < WLAN_WAIT_TIMEOUT_MS && isStillValid()) {
                    if (waited == 0) {
                        onPhaseHint("等待打开 WLAN（最长 120 秒，取消连接可中止）")
                        log("WIFI: 等待用户打开 WLAN（最长 120 秒，取消连接可中止）")
                    }
                    Thread.sleep(2_000)
                    waited += 2_000
                }
                if (!isStillValid()) return@run
                if (shellWifiDisabled()) {
                    onPhaseHint("WiFi 未开启——无法连接车机热点")
                    log("WIFI: 等待超时 WiFi 仍未开启——自动加入中止，请打开 WLAN 后重新连接")
                    return@run
                }
            }

            val current = shellWifiStatus().ssid
            if (current == wifi.ssid) {
                log("WIFI: 手机已在车机热点 \"$current\"——直接绑定")
                bindCarWifiAndRegister(wifi, isStillValid, onPhaseHint)
                return@run
            }
            if (!isStillValid()) return@run
            val choice =
                askWifiJoinChoice(
                    SessionController.DialogSpec(
                        title = "连接车机热点",
                        message =
                            "将自动加入 \"${wifi.ssid}\" 热点。由于系统限制（热点无互联网），" +
                                "可能出现断连并自动切回原 WiFi。\n\n出现断连时，请到 WLAN 设置中主动连接 " +
                                "\"${wifi.ssid}\"（手动连接不会被切回）。",
                        positive = "继续自动加入",
                        negative = "打开 WLAN 设置",
                    ),
                    onDialog,
                )
            if (!isStillValid()) return@run
            if (choice == false) {
                copyHotspotPsk(wifi.passphrase, onUiHint)
                openWlanSettings()
                onPhaseHint("请在 WLAN 设置中连接 ${wifi.ssid}…")
                log("WIFI: 用户选择手动连接——等待 WLAN 连上 \"${wifi.ssid}\"（最长 120 秒）")
                val manualDeadline = SystemClock.uptimeMillis() + WLAN_WAIT_TIMEOUT_MS
                while (SystemClock.uptimeMillis() < manualDeadline) {
                    if (!isStillValid()) return@run
                    Thread.sleep(5_000)
                    if (shellWifiStatus().ssid == wifi.ssid) {
                        bindCarWifiAndRegister(wifi, isStillValid, onPhaseHint)
                        return@run
                    }
                }
                onPhaseHint("尚未连接 ${wifi.ssid}——自动加入已中止")
                log("WIFI: 手动连接等待超时——自动加入中止")
                return@run
            }
            onPhaseHint("正在自动加入车机热点 ${wifi.ssid}…")
            log(
                ">>> 手机当前 WiFi: ${current ?: "未连接"}（非车机热点）——" +
                    "经 Shizuku 自动切换到 \"${wifi.ssid}\"。注意：热点无互联网，系统可能自动切回原 WiFi；" +
                    "若出现断连，请到 系统设置>WLAN 手动连接 \"${wifi.ssid}\"（手动连接不会被切回）",
            )
            if (!isStillValid()) return@run
            lastAutoJoinSsid = wifi.ssid
            lastAutoJoinAtMs = SystemClock.uptimeMillis()
            val security = if (wifi.passphrase.isEmpty()) "open" else "wpa2 ${shellQuote(wifi.passphrase)}"
            val result = Shell.exec("cmd wifi connect-network ${shellQuote(wifi.ssid)} $security", 10_000L)
            if (!result.ok) {
                onPhaseHint("自动加入热点失败——请到 WLAN 设置加入 ${wifi.ssid}")
                log(
                    "WIFI: connect-network 失败（${result.output.take(80).ifEmpty { "exit=${result.exitCode}" }}）" +
                        "——请到 系统设置>WLAN 手动加入（密码可点「去连接」复制）",
                )
                return@run
            }
            onPhaseHint("正在加入车机热点 ${wifi.ssid}…若被切回原 WiFi，请在 WLAN 中手动连接")
            log("WIFI: connect-network 已发起（自动保存网络，等待切换…）")
            repeat(20) {
                if (!isStillValid()) {
                    log("WIFI: 自动加入已取消（用户断开）")
                    return@run
                }
                val status = shellWifiStatus()
                if (!status.available) {
                    bindCarWifiAndRegister(wifi, isStillValid, onPhaseHint)
                    return@run
                }
                if (status.ssid == wifi.ssid) {
                    log("WIFI: 已切到车机热点 ${wifi.ssid}")
                    bindCarWifiAndRegister(wifi, isStillValid, onPhaseHint)
                    return@run
                }
                Thread.sleep(800)
            }
            onPhaseHint("未能在热点驻留——请到 WLAN 设置手动连接 ${wifi.ssid}")
            onUiHint("未能在热点驻留——请到 WLAN 设置中主动连接 ${wifi.ssid}")
            log(
                ">>> WiFi 自动加入超时（可能被系统切回原 WiFi）——" +
                    "请到 系统设置>WLAN 手动连接 \"${wifi.ssid}\"（手动连接不会被自动切回）",
            )
        }
    }

    private fun bindCarWifiAndRegister(
        wifi: Iap2SenderSession.WifiConfiguration,
        isStillValid: () -> Boolean,
        onPhaseHint: (String) -> Unit,
    ): Boolean {
        var bound = false
        synchronized(wifiBindLock) {
            if (boundCarSsid == wifi.ssid && wifiConnector.currentNetwork != null) {
                bound = true
            } else {
                val latch = CountDownLatch(1)
                wifiConnector.bindCurrentWifi { ok ->
                    bound = ok
                    latch.countDown()
                }
                val deadline = SystemClock.uptimeMillis() + WIFI_BIND_WAIT_S * 1_000
                while (isStillValid() && !bound && SystemClock.uptimeMillis() < deadline) {
                    if (latch.await(200, TimeUnit.MILLISECONDS)) break
                }
                if (bound) boundCarSsid = wifi.ssid
            }
        }
        if (bound && isStillValid()) {
            onPhaseHint("已加入车机热点")
            ctrlAdvertiser.ensureForNetwork(wifi.ssid, force = true, network = wifiConnector.currentNetwork)
            log(">>> WiFi 已绑定车机热点，ctrl 广播已重新注册，等待车机 ctrl 邀请（随后才回 0x4301）")
        } else if (isStillValid()) {
            onPhaseHint("手机不在车机热点——请到 WLAN 设置加入 ${wifi.ssid}")
            log(
                ">>> 等待 ${WIFI_BIND_WAIT_S}s 仍未绑定到 \"${wifi.ssid}\"——" +
                    "请在 系统设置>WLAN 手动加入该热点后重新连接",
            )
        }
        return bound
    }

    private fun awaitCtrlInvite(
        ssid: String,
        timeoutMillis: Long,
        isStillValid: () -> Boolean,
    ): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        val startedAt = SystemClock.uptimeMillis()
        var lastLogAt = startedAt
        var reannounced = false
        while (SystemClock.uptimeMillis() < deadline) {
            if (!isStillValid()) return false
            val invites = ctrlAdvertiser.inviteCount
            if (invites > 0) {
                log(
                    "CTRL: ✓ 收到车机邀请（${SystemClock.uptimeMillis() - startedAt}ms，第 $invites 次）" +
                        "——立即连接 AirPlay",
                )
                return true
            }
            if (endpointBrowser.awaitEndpoint(0) != null) {
                log("CTRL: 已发现 _airplay._tcp（未收到邀请，旧机型行为）——直接连接 AirPlay")
                return true
            }
            val now = SystemClock.uptimeMillis()
            if (!reannounced && now - startedAt >= 2_000) {
                reannounced = true
                log("CTRL: 2s 未收到邀请——强制重新公告一次（catplay 同款 force_announce）")
                ctrlAdvertiser.ensureForNetwork(ssid, force = true, network = wifiConnector.currentNetwork)
            }
            if (now - lastLogAt > 1_200) {
                log("CTRL: 等待车机 ctrl 邀请…（已等 ${now - startedAt}ms）")
                lastLogAt = now
            }
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        log("CTRL: ${timeoutMillis}ms 未收到邀请——按超时继续连接（可能车机走旧发现路径）")
        return false
    }

    private fun resolveEndpointHost(
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        onPhaseHint: (String) -> Unit,
    ): Iap2SenderSession.CarPlayEndpoint {
        val needHost = !endpoint.ipAddresses.any(CarWifiReconnectPolicy::isIpv4)
        val needPort = endpoint.airPlayPort <= 0
        if (!needHost && !needPort) return endpoint

        onPhaseHint("mDNS 解析车机地址…")
        log(">>> [$source] 0x4301 端点不完整（port=${endpoint.airPlayPort} ips=${endpoint.ipAddresses}），取 mDNS 车机 _airplay._tcp…")
        val info =
            endpointBrowser.awaitEndpoint(ENDPOINT_RESOLVE_WAIT_MS) ?: run {
                val gateway = wifiConnector.gatewayAddress()
                if (gateway != null && CarWifiReconnectPolicy.isIpv4(gateway)) {
                    log(">>> [$source] mDNS 未发现，兜底使用网关地址 $gateway:7000（车机热点网关=车机）")
                    return endpoint.copy(
                        ipAddresses = listOf(gateway) + endpoint.ipAddresses,
                        airPlayPort = if (needPort) 7000 else endpoint.airPlayPort,
                    )
                }
                log(">>> [$source] mDNS 未发现车机 AirPlay 服务（车机可能尚未启动无线会话）")
                return endpoint
            }
        val address = info.host?.hostAddress
        var result = endpoint
        if (address != null && CarWifiReconnectPolicy.isIpv4(address)) {
            result = result.copy(ipAddresses = listOf(address) + result.ipAddresses)
            log(">>> [$source] mDNS 解析到车机地址 $address:${info.port}")
        }
        if (needPort && info.port > 0) {
            result = result.copy(airPlayPort = info.port)
        }
        if (result.publicKey == null) {
            info.attributes["pk"]
                ?.toString(Charsets.UTF_8)
                ?.trimEnd { it.code == 0 }
                ?.takeIf { it.isNotEmpty() }
                ?.let { result = result.copy(publicKey = it) }
        }
        if (result.deviceIdentifier == null) {
            info.attributes["deviceid"]
                ?.toString(Charsets.UTF_8)
                ?.trimEnd { it.code == 0 }
                ?.takeIf { it.isNotEmpty() }
                ?.let { result = result.copy(deviceIdentifier = it) }
        }
        if (result.sourceVersion == null) {
            info.attributes["srcvers"]
                ?.toString(Charsets.UTF_8)
                ?.trimEnd { it.code == 0 }
                ?.takeIf { it.isNotEmpty() }
                ?.let { result = result.copy(sourceVersion = it) }
        }
        return result
    }

    private fun askWifiJoinChoice(
        spec: SessionController.DialogSpec,
        onDialog: (SessionController.DialogSpec, (Boolean?) -> Unit) -> Unit,
    ): Boolean? {
        val latch = CountDownLatch(1)
        var choice: Boolean? = null
        Handler(Looper.getMainLooper()).post {
            onDialog(spec) { result ->
                choice = result
                latch.countDown()
            }
        }
        latch.await(JOIN_DIALOG_TIMEOUT_S, TimeUnit.SECONDS)
        return choice
    }

    private fun openWlanSettings() {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }

    private fun copyHotspotPsk(
        passphrase: String,
        onUiHint: (String) -> Unit,
    ) {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("carplay-wifi", passphrase))
                onUiHint("热点密码已复制（${passphrase.length} 位）——粘贴到密码框即可")
            }
        }
    }

    private fun shellWifiStatus(): CarWifiReconnectPolicy.WifiStatusSnapshot {
        val result = Shell.exec("cmd wifi status", 5_000L)
        if (!result.ok) {
            return CarWifiReconnectPolicy.WifiStatusSnapshot(available = false, enabled = true, ssid = null)
        }
        val enabled = !result.output.contains("Wifi is disabled")
        val ssid = Regex("connected to \"(.*)\"").find(result.output)?.groupValues?.get(1)
        return CarWifiReconnectPolicy.WifiStatusSnapshot(available = true, enabled = enabled, ssid = ssid)
    }

    private fun shellWifiDisabled(): Boolean = !shellWifiStatus().enabled

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private companion object {
        const val WLAN_WAIT_TIMEOUT_MS = 120_000L
        const val JOIN_DIALOG_TIMEOUT_S = 90L
        const val CTRL_INVITE_WAIT_MS = 4_000L
        const val ENDPOINT_RESOLVE_WAIT_MS = 3_000L
        const val CAR_WIFI_BIND_WAIT_MS = 45_000L
        const val WIFI_BIND_WAIT_S = 15L
        const val AUTO_JOIN_DEDUP_WINDOW_MS = 15_000L
        const val ENDPOINT_AUTO_JOIN_RETRY_MS = 8_000L
        const val MAX_ENDPOINT_AUTO_JOIN_ATTEMPTS = 2
    }
}
