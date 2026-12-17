package io.github.shaonialife.cardeck.airplay

import io.github.shaonialife.cardeck.buick.BuickSafeArea
import io.github.shaonialife.cardeck.buick.BuickSafeAreaGeometry

import android.content.Context
import android.net.Network
import android.os.SystemClock
import io.github.shaonialife.cardeck.audio.AudioCodec
import io.github.shaonialife.cardeck.audio.AudioProfile
import io.github.shaonialife.cardeck.audio.AudioSender
import io.github.shaonialife.cardeck.audio.BuickAudioTimingPolicy
import io.github.shaonialife.cardeck.iap2.BuickB233VirtualPostAuth
import io.github.shaonialife.cardeck.iap2.Iap2Csm
import io.github.shaonialife.cardeck.iap2.Iap2FileTransferSender
import io.github.shaonialife.cardeck.iap2.Iap2LinkEngine
import io.github.shaonialife.cardeck.iap2.Iap2MessageIds
import io.github.shaonialife.cardeck.iap2.Iap2SenderSession
import io.github.shaonialife.cardeck.iap2.NowPlayingArtworkPolicy
import io.github.shaonialife.cardeck.input.ConsumerKeys
import io.github.shaonialife.cardeck.net.CarPlayNetworkSockets
import io.github.shaonialife.cardeck.net.CarPlayUdpSocket
import io.github.shaonialife.cardeck.net.EndpointHosts
import io.github.shaonialife.cardeck.util.DeviceIdentity
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/**
 * AirPlay 客户端（Phase 2）：
 *  - /info 能力清单拉取与 bplist 解析
 *  - /pair-setup + /pair-verify 完整配对（持久 RTSP 连接上顺序 POST TLV8）
 * 控制器长期身份（ed25519 + 配对 ID）首次生成后存入 SharedPreferences。
 * 后续在此叠加 SETUP/RECORD 流媒体会话。
 */
class AirPlayClient(
    initialEndpoint: Iap2SenderSession.CarPlayEndpoint,
    private val log: (String) -> Unit,
    private val context: Context? = null,
    /**
     * 配对窗口内的端点刷新器（每轮重试前调用，必须非阻塞）：返回并入 mDNS 新结果后的
     * 端点，null = 无新信息。Audi MIB3 的 `_airplay._tcp` 常在首次解析之后才上线，
     * 早期实现只在配对前查一次，失败后只能对着网关兜底地址空转到 120s 窗口耗尽。
     */
    private val endpointRefresher: ((Iap2SenderSession.CarPlayEndpoint) -> Iap2SenderSession.CarPlayEndpoint?)? = null,
    /** CarPlay's physical Wi-Fi; does not change the VPN/system default route. */
    carWifiNetwork: Network? = null,
    /** 配对重试阶段动态读取最新活跃车机物理 Wi-Fi；一旦配对连上即锁定给本会话媒体通道复用。 */
    private val carWifiNetworkProvider: (() -> Network?)? = null,
) {
    @Volatile
    private var activeWifiNetwork: Network? = carWifiNetwork

    internal fun refreshCarWifiNetwork(reason: String): Boolean {
        val provider = carWifiNetworkProvider ?: return false
        val latest = provider()
        if (latest == activeWifiNetwork) return false
        val previous = activeWifiNetwork
        activeWifiNetwork = latest
        log("AIRPLAY: 车机 Wi-Fi 网络已刷新（$reason）${previous ?: "(none)"} → ${latest ?: "(none)"}")
        return true
    }

    private fun openCarTcp(address: InetAddress, port: Int, timeoutMillis: Int): Socket {
        val wifi = activeWifiNetwork
        val cm = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val matchingSessionSource =
            sessionLocalAddress()?.takeIf { local ->
                local.address.size == address.address.size &&
                    (address !is Inet6Address || local.isLinkLocalAddress == address.isLinkLocalAddress)
            }
        val source = matchingSessionSource ?: if (wifi != null && cm != null) {
            CarPlayNetworkSockets.wifiSource(cm, wifi, address)
        } else null
        return CarPlayNetworkSockets.connectTcp(wifi, address, port, timeoutMillis, log, source)
    }

    /** Media uses the actual successful CONTROL local address for this session. */
    fun sessionLocalAddress(): InetAddress? = socket?.localAddress?.takeUnless { it.isAnyLocalAddress }

    /** Evaluate before retiring the session. Do not claim zero valid replies means zero UDP traffic. */
    fun vpnTimingSuspect(): Boolean {
        val cm = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            ?: return false
        return timingServer.vpnTimingSuspect(CarPlayNetworkSockets.isVpnActive(cm))
    }

    /** Locked to the physical Wi-Fi Network that established pairing for this session. */
    fun sessionWifiNetwork(): Network? = activeWifiNetwork

    /** Socket source is evidence, not a request to bypass VPN. */
    private fun logControlRoute(client: Socket) {
        val cm = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
        val wifi = activeWifiNetwork
        val matches = wifi?.let { network ->
            cm.getLinkProperties(network)?.linkAddresses?.any { it.address == client.localAddress }
        }
        log("CAR-NET: control route vpnActive=${CarPlayNetworkSockets.isVpnActive(cm)} wifiSourceMatch=${matches ?: "unknown"}")
    }

    /**
     * 当前使用的接收端端点。0x4301 晚到 / mDNS 后上线时由主控热更新；
     * 配对循环每轮重试都重新读取，改动在下一轮即生效。
     */
    @Volatile
    private var endpoint: Iap2SenderSession.CarPlayEndpoint = initialEndpoint

    /** 端点代数：ensureConnected 用它检测「连接途中端点被换掉」，避免把新端点的请求发到旧地址。 */
    @Volatile
    private var endpointGeneration = 0

    private var socket: Socket? = null
    private var cSeq = 0

    /** T38: invalidates heartbeat tasks when a client is closed/reconnected. */
    @Volatile
    private var backgroundGeneration = 0

    @Volatile
    private var linkHealth = AirPlayLinkHealth()

    /** Health is scoped to this transport generation; a retired reader cannot affect a new one. */
    fun linkHealthWarning(): String? = linkHealth.warning()

    /**
     * 最近一次成功连上接收端时使用的地址（字符串形式，IPv6 链路本地地址带 `%<iface>`）。
     *
     * 车机（尤其奥迪）的 `_airplay._tcp` / 0x4301 常常只给 **IPv6 link-local**；
     * 旧实现只认 IPv4（`contains('.')`），这类端点会被当成「无地址」，退回
     * 网关:7000 兜底——4xxx 固件的车机网关/端口未必是 .1:7000，于是永远连不上。
     * 现在按 catplay 的做法直接使用 Bonjour/0x4301 给的地址，IPv4 优先、IPv6 兜底，
     * 并把**真正连通的地址**交给视频/音频/事件通道（它们必须与配对走同一地址）。
     */
    @Volatile
    var activeHost: String? = null
        private set

    /** 连通地址的解析结果（视频/音频端口复用同一 InetAddress，避免二次解析失败）。 */
    @Volatile
    private var activeAddress: InetAddress? = null

    /**
     * 计时服务（初始 SETUP 通告端口；车机 NTP ping 它同步媒体时钟）。
     * 懒启动、跨重试常驻（close() 不停它——UDP socket 无会话状态）。
     */
    private val timingServer = TimingServer(log)

    /** pair-verify 之后启用：所有后续 RTSP 报文整体加密封装。 */
    private var cipher: ControlCipher? = null

    /** `/feedback` 应答中的单条流时钟回报（供音频相位锚点追踪）。 */
    data class FeedbackStreamReport(
        val type: Long,
        val sampleRate: Long,
        val streamConnectionId: Long,
        val sampleTime: Double?,
        val timestamp: Long?,
        val timestampRawNs: Long?,
    )

    @Volatile
    var onFeedbackStreams: ((List<FeedbackStreamReport>) -> Unit)? = null

    @Volatile
    private var reverseAudioControlPort: AudioReverseControlPort? = null

    private fun closeReverseAudioControlPort() {
        val active = reverseAudioControlPort
        reverseAudioControlPort = null
        runCatching { active?.close() }
    }

    /** 握手阶段缓存的 /info（音频协商用：audioType/格式/延迟按车机声明选）。 */
    @Volatile
    private var negotiatedInfo: Map<*, *>? = null

    /** 主屏/主音频资源归属状态机（由 /info 初始化，随 changeModes / requestUI 更新）。 */
    private val resourceState = AirPlayResourceState()

    @Volatile
    private var includeAudioResourceInModes: Boolean = true

    /** 车机通过 Wi-Fi 虚拟 iAP2（0x6802 AccessoryHIDReport）发来的方向盘/面板媒体键回调。 */
    @Volatile
    var onMediaKey: ((Int) -> Unit)? = null

    /** 主屏归还/requestUI 恢复时请求视频编码器补发 IDR 关键帧（必要时重发 VideoConfig）。 */
    @Volatile
    var onVideoKeyFrameRequested: ((resendConfig: Boolean, reason: String) -> Unit)? = null

    /** 主屏 changeModes 已同步回传授权应答后的异步生命周期通知（禁止阻塞 event-reader）。 */
    @Volatile
    var onScreenChangeModesApplied: ((wasScreenPhone: Boolean, nowScreenPhone: Boolean, summary: String) -> Unit)? = null

    /** 收到车机 requestUI 后的异步生命周期通知（禁止阻塞 event-reader）。 */
    @Volatile
    var onScreenRequestUi: (() -> Unit)? = null

    /** 最近一次成功 SETUP 的主屏流 streamConnectionID，供单流 TEARDOWN(type=110) 携带。 */
    @Volatile
    private var activeScreenConnectionId: Long? = null

    internal data class NowPlayingPayload(
        val title: String?,
        val artist: String?,
        val playing: Boolean,
        val durationMs: Long,
        val positionMs: Long,
        val appName: String?,
        val bundleId: String?,
        val artworkJpeg: ByteArray? = null,
    )

    @Volatile
    private var latestNowPlaying: NowPlayingPayload? = null

    fun isBuickB233(): Boolean = isBuickE5Receiver()

    fun isAudioTakenByCar(): Boolean = resourceState.isAudioTakenByCar()

    fun isScreenOwnedByController(): Boolean = resourceState.isScreenOwnedByController()

    fun isControlSessionAlive(): Boolean = !cancelled && socket?.let { it.isConnected && !it.isClosed } == true

    fun claimScreenFromRequestUi(): Boolean = resourceState.requestPhoneScreen(forceFromBorrow = true)

    fun claimScreenIfNotBorrowed(): Boolean = resourceState.requestPhoneScreen(forceFromBorrow = false)

    fun republishModes(reason: String): Boolean = sendModesChanged(reason)

    fun resourceSummary(): String = resourceState.summary()

    /**
     * 更新并推送当前媒体信息到 Wi-Fi 虚拟 iAP2（0x5001 NowPlayingUpdate + File Transfer 专辑图）。
     * 必须在后台线程调用（内部可能经 CONTROL RTSP 发送 iAP2 帧）。
     */
    fun updateNowPlaying(
        title: String?,
        artist: String?,
        playing: Boolean,
        durationMs: Long,
        positionMs: Long,
        appName: String?,
        bundleId: String?,
        artworkJpeg: ByteArray? = null,
        logVerbose: Boolean = true,
    ): Boolean {
        val payload =
            NowPlayingPayload(
                title = title,
                artist = artist,
                playing = playing,
                durationMs = durationMs,
                positionMs = positionMs,
                appName = appName,
                bundleId = bundleId,
                artworkJpeg = artworkJpeg,
            )
        latestNowPlaying = payload
        return iapLink?.pushNowPlayingIfSubscribed(payload, logVerbose = logVerbose) == true
    }

    // ---- 对外流程 ----

    /** pair-setup 是否被 403 拒绝（真车特征）；主控据此决定是否使用 BT 退役 hack。 */
    @Volatile
    var pairSetupRejected: Boolean = false
        private set

    /** 本轮是否真正开始过配对（TCP 连上过接收端）。DiPlay 断链 hack 的启用条件。 */
    @Volatile
    var attemptedPairing: Boolean = false
        private set

    /**
     * 接收端**根本不支持** HomeKit 配对（/pair-setup 回 404/405/501 或 455）。
     *
     * 这类是 pre-HomeKit 老车机（CarPlay 210.81 时代，catplay 的接收端分类 1）：
     * 它们只接受 `et=NONE` 明文会话 + AES-CTR 屏幕流。继续在配对窗口里重试
     * 120 秒毫无意义——实测用户看到的就是「一直连不上」（2026-10-19 奥迪 4xxx）。
     */
    @Volatile
    var pairingUnsupported: Boolean = false
        private set

    /** 控制通道是否已加密（pair-verify 完成）。false = 明文会话（老车机 / 未配对）。 */
    val controlEncrypted: Boolean get() = cipher != null

    /**
     * 跳过 HomeKit 配对，直接走 `et=NONE` 明文会话（pre-HomeKit 老车机）。
     *
     * 依据是 `_airplay._tcp` TXT features 未声明 bit38 HK_PAIRING_AND_ENCRYPT
     * （catplay 的接收端分类 1：「pre-HomeKit: has no /pair-setup and no
     * HK_PAIRING_AND_ENCRYPT Bonjour flag (v210 era +/-)」）。
     * 不试 pair-setup 可以省掉注定失败的请求；若 TXT 判断有误，配对仍会在
     * SETUP 被拒后由调用方回退（不会比旧行为更差）。
     */
    fun skipPairing(reason: String) {
        pairingUnsupported = true
        log("AIRPLAY: 跳过 HomeKit 配对（$reason）——使用 et=NONE 明文会话 + AES-CTR 屏幕流")
    }

    /** 重新建立控制通道（配对失败/跳过配对后，SETUP 之前必须有一次新连接）。 */
    fun reconnect(timeoutMillis: Int = 5_000): Boolean = ensureConnected(timeoutMillis)

    /**
     * 明文 SETUP 被拒后的「加密升级」重试（catplay `handle_setup_result` 同义）：
     * 先按 pre-HomeKit 车机走 `et=NONE`，若 SETUP 被拒且此前没试过配对，
     * 就补做一次 pair-setup/pair-verify 再 SETUP。TXT features 判断错误时不至于直接失败。
     */
    fun retryWithPairing(windowMillis: Long = 30_000): PairVerifyClient.ControlKeys? {
        pairingUnsupported = false
        close()
        log("AIRPLAY: 明文 SETUP 未通过——尝试加密升级（补做 HomeKit 配对）")
        return runPairing(windowMillis)
    }

    /**
     * 配对：先试 pair-setup（注册长期公钥）→ pair-verify（派生控制密钥）；
     * 若 pair-setup 被 **403** 拒绝（真车 Audi MIB3 实测：iAP2 阶段已完成 MFi 信任，
     * 不接受匿名 SRP 配对窗口），则改走「已配对设备快路径」直接 pair-verify。
     * 每次重试都换全新 TCP 连接（部分接收端按连接维护状态机）。
     *
     * 不预热 /info：真车实测（2026-10-11）车机对未配对连接上的 /info 应答 455
     * 且此后同连接上的 pair-setup 被 403；Apple 客户端与 catplay 均直接进配对。
     * 配对请求头按 catplay PairingHelperTx 逐字对齐（X-Apple-HKP / X-Apple-PD）。
     */

    /** 取消标志（会话退役时置位）：配对重试循环立即退出，不再跑满等待窗口。 */
    @Volatile
    var cancelled: Boolean = false

    /** 配对重试循环是否仍在跑（主控据此判断「晚到端点」应热更新还是忽略）。 */
    @Volatile
    var pairingInProgress: Boolean = false
        private set

    /** 当前端点（主控合并晚到端点时用作兜底，避免 0x4301 不带 IP 时把可用地址抹掉）。 */
    val currentEndpoint: Iap2SenderSession.CarPlayEndpoint get() = endpoint

    /**
     * 热更新接收端端点（0x4301 晚到 / 配对期间 mDNS 新结果）。
     * 地址或端口变化时关闭当前 TCP，让配对循环下一轮按新地址重连。
     *
     * @return true = 端点确有变化（已切换）；false = 与当前一致，未做任何事
     */
    fun updateEndpoint(
        newEndpoint: Iap2SenderSession.CarPlayEndpoint,
        reason: String,
    ): Boolean {
        val old = endpoint
        val unchanged =
            old.ipAddresses == newEndpoint.ipAddresses &&
                old.airPlayPort == newEndpoint.airPlayPort &&
                old.publicKey == newEndpoint.publicKey &&
                old.deviceIdentifier == newEndpoint.deviceIdentifier
        if (unchanged) return false
        endpoint = newEndpoint
        endpointGeneration++
        log(
            "AIRPLAY: 端点更新（$reason）" +
                "${old.ipAddresses.firstOrNull()}:${old.airPlayPort} → " +
                "${newEndpoint.ipAddresses.firstOrNull()}:${newEndpoint.airPlayPort}" +
                "（配对循环下一轮使用新地址）",
        )
        close()
        return true
    }

    fun runPairing(windowMillis: Long = PAIRING_WINDOW_MILLIS): PairVerifyClient.ControlKeys? {
        pairingInProgress = true
        try {
            return runPairingLoop(windowMillis)
        } finally {
            pairingInProgress = false
        }
    }

    private fun runPairingLoop(windowMillis: Long): PairVerifyClient.ControlKeys? {
        val identity = loadOrCreateIdentity()
        log("AIRPLAY: 控制器身份 pairingId=${identity.pairingId}")
        // 车机 AirPlay 窗口是「用户点车机上的手机图标 / 收到 ctrl 邀请后才开」的
        // （Audi 实测：端口从 Connection refused 变为开放）。因此重试采用时限制：
        // 默认 120s 内每 2s 试一次——用户在车机上点一下的等待不会被提前放弃。
        val deadline = System.currentTimeMillis() + windowMillis
        var attempt = 0
        while (System.currentTimeMillis() < deadline && !cancelled) {
            attempt++
            // 每轮重试前刷新物理 Wi-Fi 与端点（网关/mDNS）：防止热点晚连上时对着死网络或纯 IPv6 空转 120s。
            refreshCarWifiNetwork("配对重试 #$attempt")
            endpointRefresher?.invoke(endpoint)?.let { refreshed ->
                updateEndpoint(refreshed, "配对期间网络/mDNS 刷新")
            }
            close()
            if (!ensureConnected(2_000)) {
                if (attempt == 1 || attempt % 5 == 0) {
                    log("AIRPLAY: 车机 AirPlay 端口未开（等待你点车机上的手机图标 / 车机发 ctrl 邀请）…第 $attempt 次重试")
                }
                Thread.sleep(2_000)
                continue
            }
            attemptedPairing = true
            val transport = TlvTransport { path, body -> postPairing(path, body) }
            try {
                val setupStatus =
                    try {
                        PairSetupClient(identity, transport, log).run()
                        null
                    } catch (error: IOException) {
                        val message = error.message.orEmpty()
                        val forbidden = message.contains("403")
                        if (forbidden) pairSetupRejected = true
                        val unsupported = PAIRING_UNSUPPORTED_STATUS.any { message.contains(it) }
                        log(
                            "AIRPLAY: pair-setup " +
                                when {
                                    forbidden -> "被 403 拒绝（车机不接受匿名配对——iAP2 已完成信任）→ 转已配对快路径"
                                    unsupported -> "不被支持（$message）——该接收端是 pre-HomeKit 老车机，转明文会话"
                                    else -> "失败（$message）"
                                },
                        )
                        if (unsupported) {
                            pairingUnsupported = true
                            close()
                            return null
                        }
                        if (forbidden) "403" else "failed"
                    }
                // 403 后旧连接的状态机不可用：换全新连接走快路径
                if (setupStatus == "403") {
                    close()
                    if (!ensureConnected(2_000)) continue
                    val fastPathTransport = TlvTransport { path, body -> postPairing(path, body) }
                    val receiverStaticKey = endpoint.publicKey?.let(::hexToBytes)
                    val keys = PairVerifyClient(identity, fastPathTransport, log).run(receiverStaticKey)
                    cipher = ControlCipher(keys.phoneReadKey, keys.phoneWriteKey)
                    log("AIRPLAY: 控制通道加密已启用（已配对快路径）")
                    return keys
                }
                val receiverStaticKey = endpoint.publicKey?.let(::hexToBytes)
                val keys = PairVerifyClient(identity, transport, log).run(receiverStaticKey)
                // pair-verify 之后双方立即启用加密（接收端在 M4 应答后开启）
                cipher = ControlCipher(keys.phoneReadKey, keys.phoneWriteKey)
                log("AIRPLAY: 控制通道加密已启用")
                return keys
            } catch (error: IOException) {
                val message = error.message.orEmpty()
                log("AIRPLAY: 配对第 $attempt 次尝试失败 - $message")
                if (PAIRING_UNSUPPORTED_STATUS.any { message.contains(it) }) {
                    pairingUnsupported = true
                    log("AIRPLAY: 接收端不提供 HomeKit 配对通道——停止重试，转明文会话（et=NONE）")
                    close()
                    return null
                }
                Thread.sleep(500)
            }
        }
        log("AIRPLAY: 配对最终失败（接收端 RTSP 无应答）")
        return null
    }

    /** 拉取并解析 /info（注意：接收端在活跃会话期间可能不应答）。 */
    fun fetchInfo(timeoutMillis: Int = 5_000): Map<*, *>? {
        if (!ensureConnected()) return null
        return try {
            val (statusLine, body) = requestInfo(timeoutMillis)
            log("AIRPLAY: ✓ /info [$statusLine] body=${body.size} 字节")
            if (body.isEmpty()) return null
            val root = BinaryPlist.parse(body)
            if (root is Map<*, *>) {
                logInfoSummary(root)
                root
            } else {
                null
            }
        } catch (error: IOException) {
            log("AIRPLAY: /info 失败 - ${error.message}")
            null
        }
    }

    /**
     * KeepAlive UDP 心跳（对照 catplay KeepAliveClient）：向车机 keepAlivePort 发 4 字节
     * 随机 UDP；协议无应答。**缺失时车机 10s 看门狗拆整轮会话**。
     *
     * 间隔取 **5s** 而不是 catplay 的 10s：10s 与车机看门狗等长，`Thread.sleep` 的
     * 毫秒级抖动会让每次心跳都晚到 deadline 之后 1ms（2026-10-19 奥迪 3315 两轮实测：
     * ping #2 距 #1 恰好 10.001s，随后 213~247ms 内整轮被 reset，RECORD 后 10.2s）。
     * catplay 的 10s 只适用于它自家接收端；对真车必须留出至少一半的余量。
     */
    fun startKeepAlive(
        host: String,
        port: Int,
    ) {
        if (port <= 0) return
        val generation = backgroundGeneration
        Thread({
            var udp: java.net.DatagramSocket? = null
            try {
                val physicalWifi = activeWifiNetwork
                val binder: ((java.net.DatagramSocket) -> Unit)? =
                    physicalWifi?.let { network -> { socket -> network.bindSocket(socket) } }
                udp = CarPlayUdpSocket.open(binder, "keepAlive", log, sessionLocalAddress(), physicalWifi != null).socket
                val address = resolveAddress(host)
                var sent = 0
                var lastSentAt = 0L
                while (generation == backgroundGeneration && isSessionAlive() && udp?.isClosed == false) {
                    val now = SystemClock.uptimeMillis()
                    val gap = if (lastSentAt == 0L) 0L else now - lastSentAt
                    lastSentAt = now
                    val payload = ByteArray(4).also(java.security.SecureRandom()::nextBytes)
                    udp.send(java.net.DatagramPacket(payload, payload.size, address, port))
                    sent++
                    if (sent <= 3 || sent % 60 == 0) {
                        log("AIRPLAY: keepAlive ping #$sent → $host:$port（间隔 ${gap}ms）")
                    }
                    Thread.sleep(KEEPALIVE_INTERVAL_MS)
                }
            } catch (_: InterruptedException) {
            } catch (error: IOException) {
                log("AIRPLAY: keepAlive 结束 - ${error.message}")
            } finally {
                udp?.close()
            }
        }, "airplay-keepalive").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * RTSP /feedback: bounded request wait, start-to-start pacing and retry after transient errors.
     * CONTROL remains the only outbound command channel; a failed feedback is not proof of disconnect.
     */
    fun startFeedbackLoop() {
        val generation = backgroundGeneration
        val health = linkHealth
        if (!health.startFeedback()) return
        Thread({
            var sent = 0
            try {
                while (generation == backgroundGeneration && isSessionAlive()) {
                    val startedAt = SystemClock.uptimeMillis()
                    try {
                        val (status, body) = request("POST", "/feedback", ByteArray(0), timeoutMillis = 1_200)
                        if (generation != backgroundGeneration) break
                        val ok = status.split(' ').getOrNull(1) == "200"
                        val previousFailures = health.snapshot().feedbackFailures
                        val failures = health.feedbackResult(ok)
                        if (ok) {
                            sent++
                            if (previousFailures > 0 || sent <= 6 || sent % 30 == 0) {
                                log("AIRPLAY: feedback #$sent [$status] gapMs=${health.snapshot().lastGapMs} recovered=$previousFailures")
                            }
                            if (body.isNotEmpty()) handleFeedbackBody(body, verbose = sent <= 3)
                        } else if (failures <= 3 || failures % 30 == 0) {
                            log("AIRPLAY: feedback rejected [$status] failures=$failures session=${health.id}")
                        }
                    } catch (error: IOException) {
                        if (generation != backgroundGeneration || Thread.currentThread().isInterrupted) break
                        val failures = health.feedbackResult(false)
                        if (failures <= 3 || failures % 30 == 0) {
                            log("AIRPLAY: feedback failed failures=$failures session=${health.id} - ${error.message}")
                        }
                    }
                    val remaining = (1_000L - (SystemClock.uptimeMillis() - startedAt)).coerceAtLeast(0L)
                    if (remaining > 0L) Thread.sleep(remaining)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                health.stopFeedback()
                log("AIRPLAY: feedback loop stopped session=${health.id} failures=${health.snapshot().feedbackFailures} retired=${generation != backgroundGeneration}")
            }
        }, "airplay-feedback").apply {
            isDaemon = true
            start()
        }
    }

    /** 解析 `/feedback` 应答（bplist），前几次打印全字段，同时持续回传给音频相位锚点。 */
    private fun handleFeedbackBody(
        body: ByteArray,
        verbose: Boolean,
    ) {
        val root =
            runCatching { BinaryPlist.parse(body) as? Map<*, *> }.getOrNull()
        if (root == null) {
            if (verbose) {
                log("AIRPLAY: feedback body 解析失败（${body.size}B）hex=${body.joinToString("") { "%02x".format(it) }}")
            }
            return
        }
        val streams = root["streams"] as? List<*>
        if (streams == null) {
            if (verbose) log("AIRPLAY: feedback 无 streams 键（keys=${root.keys}）全字段=$root")
            return
        }
        val reports = ArrayList<FeedbackStreamReport>(streams.size)
        streams.forEachIndexed { index, entry ->
            val stream = entry as? Map<*, *> ?: return@forEachIndexed
            val type = (stream["type"] as? Number)?.toLong() ?: -1L
            val sr = (stream["sr"] as? Number)?.toLong() ?: 0L
            val connId = (stream["streamConnectionID"] as? Number)?.toLong() ?: 0L
            val sampleTime = (stream["sampleTime"] as? Number)?.toDouble()
            val ts = (stream["timestamp"] as? Number)?.toLong()
            val tsRawNs = (stream["timestampRawNs"] as? Number)?.toLong()
            reports += FeedbackStreamReport(type, sr, connId, sampleTime, ts, tsRawNs)
            if (verbose) {
                log(
                    "AIRPLAY: feedback.stream[$index] type=$type sr=$sr " +
                        "connId=$connId sampleTime=$sampleTime " +
                        "ts=$ts tsRawNs=$tsRawNs 全字段=$stream",
                )
            }
        }
        if (reports.isNotEmpty()) {
            runCatching { onFeedbackStreams?.invoke(reports) }
        }
    }

    /** 心跳线程的存活判据：RTSP socket 仍连着。 */
    private fun isSessionAlive(): Boolean = socket?.isClosed == false

    /**
     * T42 diagnostic / recovery: on Buick B233 only, try to release the active
     * screen stream before disposing the RTSP control socket. CatPlay's sender
     * uses TEARDOWN "/" with plist streams=[{type:110,uuid:<display>}].
     *
     * Best effort only. A receiver that already reset its Events channel may
     * also have shut down RTSP; never delay local cleanup beyond 900 ms.
     * Must be called on a worker thread (VideoSender.onEnded), not the UI thread.
     */
    fun tryTeardownBuickScreen(displayUuid: String?): Boolean {
        if (!isBuickE5Receiver()) return false
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            log("AIRPLAY T42: TEARDOWN skipped on main thread")
            return false
        }
        val active = socket
        if (active?.isConnected != true || active.isClosed) {
            log("AIRPLAY T42: TEARDOWN skipped; RTSP control socket already closed")
            return false
        }
        val stream = linkedMapOf<String, Any?>("type" to SCREEN_STREAM_TYPE)
        activeScreenConnectionId?.let { stream["streamConnectionID"] = it }
        if (!displayUuid.isNullOrBlank()) stream["uuid"] = displayUuid
        val body = BinaryPlist.encode(linkedMapOf("streams" to listOf(stream)))
        return try {
            val (status, _) = request(
                "TEARDOWN",
                "/",
                body,
                timeoutMillis = 900,
                contentType = "application/x-apple-binary-plist",
            )
            val ok = status.startsWith("RTSP/1.0 200") || status.startsWith("HTTP/1.1 200")
            log("AIRPLAY T42: screen TEARDOWN status=$status ok=$ok uuidPresent=${displayUuid != null}")
            ok
        } catch (error: IOException) {
            log("AIRPLAY T42: screen TEARDOWN failed/timeout (<=900ms) - ${error.message}")
            false
        }
    }

    /**
     * 标准 CarPlay 主屏单流 TEARDOWN（`type=110` + `streamConnectionID` + `uuid`）。
     *
     * 车机接管/借用屏幕（`TAKE`/`BORROW`）时只拆屏幕流、保留 RTSP 控制/Events/iAP2/音频，
     * 切回时仅重建 `SETUP(110)` 并直连推流（不重发会话级 `RECORD`），确保车机侧新建的 `SurfaceView`/解码器正确绑定出画。
     */
    fun teardownScreenStream(
        displayUuid: String?,
        connectionId: Long? = activeScreenConnectionId,
    ): Boolean {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            log("AIRPLAY: 主屏单流 TEARDOWN 跳过（主线程禁止阻塞）")
            return false
        }
        val active = socket
        if (active?.isConnected != true || active.isClosed) {
            log("AIRPLAY: 主屏单流 TEARDOWN 跳过（控制通道已关闭）")
            return false
        }
        val stream = linkedMapOf<String, Any?>("type" to SCREEN_STREAM_TYPE)
        if (connectionId != null) stream["streamConnectionID"] = connectionId
        if (!displayUuid.isNullOrBlank()) stream["uuid"] = displayUuid
        val body = BinaryPlist.encode(linkedMapOf("streams" to listOf(stream)))
        return try {
            val (status, _) =
                request(
                    "TEARDOWN",
                    "/",
                    body,
                    timeoutMillis = 1_500,
                    contentType = "application/x-apple-binary-plist",
                )
            val ok = status.startsWith("RTSP/1.0 200") || status.startsWith("HTTP/1.1 200")
            if (activeScreenConnectionId == connectionId) activeScreenConnectionId = null
            log(
                "AIRPLAY: 主屏单流 TEARDOWN connId=$connectionId " +
                    "uuidPresent=${!displayUuid.isNullOrBlank()} -> [$status] ok=$ok",
            )
            ok
        } catch (error: IOException) {
            if (activeScreenConnectionId == connectionId) activeScreenConnectionId = null
            log("AIRPLAY: 主屏单流 TEARDOWN 失败/超时 connId=$connectionId - ${error.message}")
            false
        }
    }

    fun close() {
        // T38: stop all transports of THIS session, not only RTSP. The old version left
        // event TCP + NTP timing UDP alive after the video stream had already ended.
        backgroundGeneration++
        activeScreenConnectionId = null
        onFeedbackStreams = null
        onScreenChangeModesApplied = null
        onScreenRequestUi = null
        closeReverseAudioControlPort()
        runCatching { socket?.close() }
        socket = null
        synchronized(eventCommandLock) {
            linkHealth = AirPlayLinkHealth()
            log("EVENT T40: reverse Events session closed (outbound commands use CONTROL RTSP); ctrlIapTx=$controlIapCommandCount unexpectedReverseReplies=$unexpectedEventResponseCount")
            runCatching { eventCommandSocket?.close() }
            eventCommandSocket = null
            eventCommandCipher = null
        }
        iapLink?.logDiagnosticSummary()
        iapLink = null
        timingServer.stop()
        activeHost = null
        activeAddress = null
        // 新连接总是从**明文**开始（pair-verify 成功后才切加密）：旧连接的 cipher 必须
        // 清掉，否则重连后的读线程会把明文应答当密文帧解，后续所有请求超时。
        cipher = null
        synchronized(rtspWriteLock) {
            readerSocket = null
            readerThread = null
            readerGeneration++
        }
        failAllPending("控制通道关闭")
        runCatching { iapTunnel?.socket?.close() }
        iapTunnel = null
    }

    /**
     * 声明 HID 输入模式（hidSetInputMode，FromDevice 方向——手机→车机的触摸启用命令）。
     * 对照 catplay CommandHidSetInputMode {hidInputMode u8, uuid string}；
     * uuid 为 /info hidDevices[].uuid 的十六进制串（DiPlay sendHidReport 同款 uid.toString(16)）。
     * 奥迪 display features=0x08（高保真触摸）+ hidDevices 齐备，触摸无报文的最大嫌疑
     * 是缺这一步武装。
     */
    fun sendHidSetInputMode(
        deviceUuidHex: String,
        mode: Int = 0,
    ): Boolean {
        val sent =
            postControlCommand(
                linkedMapOf(
                    "type" to "hidSetInputMode",
                    "params" to
                        linkedMapOf<String, Any?>(
                            "hidInputMode" to mode.toLong(),
                            "uuid" to deviceUuidHex,
                        ),
                ),
            )
        log("AIRPLAY T40: hidSetInputMode(RTSP控制通道) uuid=$deviceUuidHex mode=$mode ok=$sent")
        return sent
    }

    /**
     * 声明资源归属（modesChanged）：手机持有主屏 + 主音频（对照 catplay assert_modes）。
     * 真车验证的顺序：modesChanged → 屏幕流 SETUP。跳过此声明时 Audi MIB3 对
     * 屏幕流 SETUP 直接 400（资源仲裁未通过）。appStates：话机/导航归 None（0）、
     * 语音 None（-1）；resources：主屏(1)/主音频(2)，entity=permanent=Controller(1)。
     */

    // ---- AirPlay directionality (T40) ----
    // Car -> phone commands arrive as RTSP requests on the reverse Events socket.
    // Phone -> car commands MUST travel on the existing encrypted RTSP control
    // connection (:7000), where the receiver handles POST /command. Sending
    // requests on Events (:5001) instead was silently ignored by CatPlay's
    // response-only EventsClient; Buick exhibited a 30s DETECT watchdog.
    // The Events socket below is retained for inbound requests and 200 responses.

    @Volatile
    private var eventCommandSocket: Socket? = null

    /** null = 明文事件通道（et=NONE 的老车机会话，catplay `EventsServer::unencrypted`）。 */
    @Volatile
    private var eventCommandCipher: ControlCipher? = null

    private val eventCommandLock = Any()

    /** Reverse Events requests are sent by the car; phone must only reply. */
    private var unexpectedEventResponseCount = 0
    private var controlIapCommandCount = 0

    /**
     * T40: phone-originated commands use the encrypted control RTSP socket,
     * NOT the reverse Events socket. Control POST /command is handled by the
     * receiver (see catplay carplay_rx::receiver::respond_command).
     *
     * Called from the background session starter or the Events reader thread;
     * 1500ms timeout avoids pinning the reader for 10s when a car drops requests.
     */
    private fun postControlCommand(command: Map<String, Any?>): Boolean {
        val type = command["type"]?.toString() ?: "unknown"
        return try {
            val (status, _) =
                request(
                    "POST",
                    "/command",
                    BinaryPlist.encode(command),
                    timeoutMillis = 1_500,
                    contentType = "application/x-apple-binary-plist",
                )
            if (type == "iAPSendMessage") controlIapCommandCount++
            val ok = status.contains("200")
            if (type != "iAPSendMessage" || controlIapCommandCount <= 12 || controlIapCommandCount % 10 == 0 || !ok) {
                log("AIRPLAY T40: CONTROL POST /command type=$type status=$status ok=$ok iapTx=$controlIapCommandCount")
            }
            ok
        } catch (error: IOException) {
            log("AIRPLAY T40: CONTROL POST /command type=$type failed - ${error.message}")
            false
        }
    }

    /** 未知请求（非 /command 的合法请求）累计数：前 10 条留痕后静默。 */
    @Volatile
    private var unknownEventRequests = 0

    /** 事件通道建立后由 connectEventChannel 调用。cipher=null 表示明文通道。 */
    private fun registerEventCommandChannel(
        socket: Socket,
        cipher: ControlCipher?,
        health: AirPlayLinkHealth,
        generation: Int,
    ): Boolean = synchronized(eventCommandLock) {
        if (generation != backgroundGeneration || health !== linkHealth) return@synchronized false
        if (eventCommandSocket !== socket) runCatching { eventCommandSocket?.close() }
        eventCommandSocket = socket
        eventCommandCipher = cipher
        unexpectedEventResponseCount = 0
        health.eventConnected()
        true
    }

    /**
     * 事件通道请求应答：只对**车机的请求**回 RTSP/1.0 200 OK，并 echo 其 CSeq
     * （DiPlay buildResponse 同款，对照 RtspMessage.kt:76）。踩坑记录（2026-10-11）：
     * 此前对一切入向消息都回 200——对"应答"回应答与 DiPlay 形成乒乓：DiPlay 把我们的
     * 多余应答解析成请求（"RTSP/1.0" 当 method 剥掉后 protocol 取到第三 token），
     * 回出畸形行 "OK 200 OK"；我们再回 → 无限回声，日志雪崩且空耗加密通道。
     * 通道上的应答与事件写共用锁，避免两线程加密帧交叉。
     */
    private fun respondEventRequest(
        socket: Socket,
        cipher: ControlCipher?,
        cseq: String?,
        body: ByteArray = ByteArray(0),
        contentType: String? = null,
    ) {
        synchronized(eventCommandLock) {
            if (eventCommandSocket !== socket) return
            val plaintext = buildEventResponseBytes(cseq, body, contentType)
            socket.getOutputStream().apply {
                write(cipher?.encrypt(plaintext) ?: plaintext)
                flush()
            }
        }
    }

    private class AppliedChangeModes(
        val wasScreenPhone: Boolean,
        val nowScreenPhone: Boolean,
        val detail: String,
        val replyBody: ByteArray,
    )

    private fun applyInboundChangeModesForReply(command: Map<*, *>): AppliedChangeModes {
        val wasScreenPhone = resourceState.isScreenOwnedByController()
        val params = command["params"] as? Map<*, *>
        val detail = resourceState.applyCarChangeModes(params)
        val nowScreenPhone = resourceState.isScreenOwnedByController()
        val rawParams = AirPlayResourceState.formatChangeModesRawParams(params)
        val replyBody = BinaryPlist.encode(resourceState.toChangeModesGrantReply(includeAudioResourceInModes))
        log("EVENT: 车机请求 changeModes $detail reply=${replyBody.size}B raw=[$rawParams]")
        return AppliedChangeModes(
            wasScreenPhone = wasScreenPhone,
            nowScreenPhone = nowScreenPhone,
            detail = detail,
            replyBody = replyBody,
        )
    }

    private fun dispatchPostChangeModes(applied: AppliedChangeModes): Boolean {
        val lifecycleHandler = onScreenChangeModesApplied
        if (lifecycleHandler != null) {
            lifecycleHandler.invoke(applied.wasScreenPhone, applied.nowScreenPhone, applied.detail)
            return true
        }
        val ok = sendModesChanged(reason = "响应changeModes")
        AirPlayResourceState.screenRecoveryAfterChangeModes(applied.wasScreenPhone, applied.nowScreenPhone)?.let { action ->
            onVideoKeyFrameRequested?.invoke(action.resendConfig, action.reason)
        }
        return ok
    }

    fun assertModes(claimAudio: Boolean = true): Boolean {
        includeAudioResourceInModes = claimAudio
        if (claimAudio) {
            resourceState.claimAudio()
        }
        resourceState.requestPhoneScreen()
        return sendModesChanged(reason = if (claimAudio) "初始声明(主屏+主音频)" else "初始声明(仅主屏)")
    }

    fun handleChangeModes(command: Map<*, *>): Boolean {
        val applied = applyInboundChangeModesForReply(command)
        return dispatchPostChangeModes(applied)
    }

    fun handleRequestUi(command: Map<*, *>): Boolean {
        val lifecycleHandler = onScreenRequestUi
        if (lifecycleHandler != null) {
            lifecycleHandler.invoke()
            return true
        }
        val alreadyPhoneScreen = resourceState.isScreenOwnedByController()
        // 车机主动发来 requestUI（点击 CarPlay 或 360 退出后请求恢复）时，即使处于 2/1 借用态也恢复为 1/1
        val claimed = resourceState.requestPhoneScreen(forceFromBorrow = true)
        log("EVENT: 车机请求 requestUI claimedScreen=$claimed alreadyScreen=$alreadyPhoneScreen state=${resourceState.summary()}")
        val ok = sendModesChanged(reason = "响应requestUI")
        val action = AirPlayResourceState.screenRecoveryAfterRequestUi(alreadyPhoneScreen)
        onVideoKeyFrameRequested?.invoke(action.resendConfig, action.reason)
        return ok
    }

    /** RECORD 出帧后再确认一次主屏归属，解决 B233 刚连上偶尔停在原车界面未自动切入 CarPlay 的问题。 */
    fun reassertScreenAfterRecord(): Boolean {
        if (resourceState.isScreenOwnedByController()) {
            return sendModesChanged(reason = "RECORD后确认主屏")
        }
        val claimed = resourceState.requestPhoneScreen(forceFromBorrow = false)
        return if (claimed) sendModesChanged(reason = "RECORD后接管主屏") else false
    }

    fun reclaimAudioFocusIfTaken(reason: String = "恢复播放"): Boolean {
        if (!includeAudioResourceInModes) return false
        if (!resourceState.reclaimAudioIfTaken()) return false
        log("AIRPLAY: 检测到车机曾接管 mainAudio（audio=2/2），$reason → 发送 modesChanged 抢回主音频焦点")
        return sendModesChanged(reason = reason)
    }

    private fun sendModesChanged(reason: String): Boolean {
        val body = BinaryPlist.encode(resourceState.toModesChangedCommand(includeAudioResource = includeAudioResourceInModes))
        return try {
            val (statusLine, responseBody) =
                request(
                    "POST",
                    "/command",
                    body,
                    contentType = "application/x-apple-binary-plist",
                )
            val reply = AirPlayResourceState.parseModesReply(responseBody)
            val ok = statusLine.contains("200") && reply.accepted
            log(
                "AIRPLAY: modesChanged($reason ${resourceState.summary()}) " +
                    "[$statusLine] status=${reply.status ?: "none"} body=${reply.bodyBytes}B " +
                    "keys=[${reply.keysSummary}] replyRes=${reply.resourcesSummary} ok=$ok",
            )
            ok
        } catch (error: IOException) {
            log("AIRPLAY: modesChanged($reason) 失败 - ${error.message}")
            false
        }
    }

    /**
     * SETUP #1：发送会话信息，接收 eventPort/timingPort/enabledFeatures。
     *
     * features 必须发「完整 iPhone 能力清单」：接收端计算
     * enabledFeatures = 车机支持 ∩ 手机提议，**不在提议里的能力一律不启用**。
     * 2026-10-11 奥迪实测教训：只提议 ["videoPlayback"] 时车机返回
     * enabledFeatures=[]（视频管线未启用），随后的屏幕流 SETUP 被 400。
     * 清单对照 catplay（真车验证的发送端，含 viewAreas/uiContext 等视频必需项）。
     */
    fun runSetup(): SetupInfo? {
        // 计时端口：catplay 真车实现始终绑定真实 UDP timing server 通告给车机
        // （媒体时钟同步源）；timingPort=0 曾是我们的屏幕流 400 头号嫌疑。
        val physicalWifi = activeWifiNetwork
        val timingBinder: ((java.net.DatagramSocket) -> Unit)? =
            physicalWifi?.let { network -> { udp -> network.bindSocket(udp) } }
        if (!timingServer.start(timingBinder, sessionLocalAddress(), physicalWifi != null)) {
            log("AIRPLAY: 计时服务启动失败，停止本轮 SETUP（避免声明不可用的 timingPort）")
            return null
        }
        val deviceId = setupDeviceId()
        val body = buildSessionSetupBody(deviceId, timingServer.port, encrypted = cipher != null)
        log(
            "AIRPLAY: 初始 SETUP body=${body.size}B timingPort=${timingServer.port} " +
                "deviceID=$deviceId 加密=${if (cipher != null) "是" else "否（et=NONE）"}",
        )
        val (statusLine, responseBody) =
            try {
                // 请求 URI 用相对路径 `/setup`（catplay AirPlayRtspClient::initial_setup 同款）：
                // 部分老固件（210.81 时代）只认相对 URI，发绝对 `rtsp://host:port/` 会 404/400。
                request(
                    "SETUP",
                    "/setup",
                    body,
                    contentType = "application/x-apple-binary-plist",
                )
            } catch (error: IOException) {
                log("AIRPLAY: SETUP 失败 - ${error.message}")
                return null
            }
        if (!statusLine.contains("200")) {
            log("AIRPLAY: SETUP 应答 [$statusLine]（自报 deviceID=$deviceId）")
            if (statusLine.contains("403")) {
                // 403 的两类成因按可能性排序：设备过滤（WinPlay 等「只接受指定
                // iPhone」）最常见，其次是接收端不接受的配对/信任状态。把本机
                // 蓝牙地址直接打出来，用户对照接收端设置即可自查。
                log(
                    "AIRPLAY: 403 排查——接收端若启用了设备过滤，请在接收端选择本机蓝牙地址 " +
                        "$deviceId" +
                        if (deviceId == DeviceIdentity.PLACEHOLDER_MAC) {
                            "（当前是占位值：未能解析真实蓝牙 MAC，Shizuku 是否就绪？）"
                        } else {
                            ""
                        },
                )
            }
            return null
        }
        val root =
            try {
                BinaryPlist.parse(responseBody)
            } catch (error: IllegalArgumentException) {
                log("AIRPLAY: SETUP 应答 plist 解析失败（${responseBody.size} 字节）")
                null
            } as? Map<*, *>
        if (root == null) {
            log("AIRPLAY: SETUP 应答不是字典")
            return null
        }
        // 拉取主显示屏参数（跟随接收端屏幕方向；横屏车机应推横屏画面，触摸坐标也按此对齐）
        var infoRoot: Map<*, *>? = null
        val display =
            try {
                val (_, infoBody) = requestInfo()
                val info = BinaryPlist.parse(infoBody) as? Map<*, *>
                infoRoot = info
                // 缓存供音频协商使用（audioType / latency / 格式按车机实际声明选择，
                // 不写死某一台车机的值——2026-10-17 兼容性加固）
                negotiatedInfo = info
                val displays = info?.get("displays") as? List<*>
                displays?.firstOrNull() as? Map<*, *>
            } catch (_: Exception) {
                null
            }
        // /info 全量转储：找奥迪私有的数据流 UUID（type-130 的 clientTypeUUID 候选）、
        // HID 设备描述（触摸）、以及任何我们没实现的能力声明
        // uuid 原样保留（奥迪发字符串 "0"/"1"，DiPlay 用整数——hidSetInputMode 原样回传）
        val parsedHidUuids = ArrayList<String>()
        // uuid → HID 描述符（媒体键记录需按下标取 Usage，触摸记录不需要但一并留存）
        val parsedHidDescriptors = HashMap<String, ByteArray>()
        infoRoot?.let { root ->
            val initialModes = resourceState.initFromInfo(root["modes"] as? Map<*, *>)
            log("AIRPLAY: /info 初始资源归属 $initialModes")
            val skipped = setOf("displays")
            val summary =
                root.entries.joinToString("; ") { (key, value) ->
                    if (key in skipped) "$key=[${(value as? List<*>)?.size ?: "?"}项]" else "$key=${value.toString().take(200)}"
                }
            log("AIRPLAY: /info 字段: $summary")
            (root["displays"] as? List<*>)?.forEachIndexed { index, d ->
                log("AIRPLAY: /info displays[$index]=$d")
            }
            // 音频能力逐条打印（整行 /info 被 take(200) 截断，audioFormats 恰好断在中间）：
            // 决定 audioType 只能靠这里——奥迪 type=100 到底声明了 compatibility 还是 media
            (root["audioFormats"] as? List<*>)?.forEachIndexed { index, entry ->
                val format = entry as? Map<*, *> ?: return@forEachIndexed
                val output = (format["audioOutputFormats"] as? Number)?.toLong() ?: 0L
                val input = (format["audioInputFormats"] as? Number)?.toLong() ?: 0L
                log(
                    "AIRPLAY: audioFormat[$index] type=${format["type"]} audioType=${format["audioType"]} " +
                        "output=0x${output.toString(16)} input=0x${input.toString(16)}" +
                        "（PCM48k立体声 bit15=${if ((output and (1L shl 15)) != 0L) "✓" else "✗"}）",
                )
            }
            (root["audioLatencies"] as? List<*>)?.forEachIndexed { index, entry ->
                val latency = entry as? Map<*, *> ?: return@forEachIndexed
                log(
                    "AIRPLAY: audioLatency[$index] type=${latency["type"]} audioType=${latency["audioType"]} " +
                        "in=${latency["inputLatencyMicros"]} out=${latency["outputLatencyMicros"]}",
                )
            }
            for (hidKey in listOf("hidDevices", "hids", "hid")) {
                (root[hidKey] as? List<*>)?.forEachIndexed { index, h ->
                    log("AIRPLAY: /info $hidKey[$index]=$h")
                    if (h is Map<*, *>) {
                        // 奥迪实测：uuid 是字符串 "0"/"1"（13:38 诊断 uuidClass=String）；
                        // DiPlay 是整数。统一转字符串，hidSetInputMode/hidSendReport 原样回传
                        val uuid =
                            when (val raw = h["uuid"]) {
                                is Number -> raw.toString()
                                is String -> raw
                                else -> null
                            }
                        if (uuid != null) parsedHidUuids += uuid
                        (h["hidDescriptor"] as? ByteArray)?.let { descriptor ->
                            log(
                                "AIRPLAY: hidDescriptor[$index] ${descriptor.size}B hex=" +
                                    descriptor.take(96).joinToString(" ") { "%02x".format(it) },
                            )
                            // 媒体键（Consumer Control）的 Usage 数组顺序只能从描述符得到：
                            // Array 报告的字节是「下标」而非 Usage ID（见 ConsumerKeys 注释）
                            if (uuid != null) parsedHidDescriptors[uuid] = descriptor
                        }
                    }
                }
            }
        }
        log("AIRPLAY: hidDevices 解析结果 uuids=$parsedHidUuids")
        val info =
            SetupInfo(
                eventPort = portOf(root["eventPort"]),
                timingPort = portOf(root["timingPort"]),
                keepAlivePort = root["keepAlivePort"]?.let(::portOf)?.takeIf { it != 0 },
                enabledFeatures = (root["enabledFeatures"] as? List<*>)?.map { it.toString() }.orEmpty(),
                displayWidth = ((display?.get("widthPixels") as? Long) ?: 1080L).toInt(),
                displayHeight = ((display?.get("heightPixels") as? Long) ?: 2320L).toInt(),
                receiverSafeArea = BuickSafeAreaGeometry.parse(display),
                receiverModel = infoRoot?.get("model") as? String,
                receiverManufacturer = infoRoot?.get("manufacturer") as? String,
                receiverDeviceId = infoRoot?.get("deviceID") as? String,
                // /info displays[0] 的显示屏 UUID（真实 iPhone 会把它回填进屏幕流 SETUP；
                // 键名以小写 "uuid" 为准，大写 "UUID" 兜底）
                displayUuid = (display?.get("uuid") ?: display?.get("UUID"))?.toString(),
                maxFps = ((display?.get("maxFPS") as? Long) ?: 30L).toInt(),
                hidDeviceUuids = parsedHidUuids,
                hidDescriptors = parsedHidDescriptors,
                // 奥迪 MMI 3315 声明 true：屏幕流 keepAlive 用 opcode=5 带 bplist 统计体
                keepAliveSendStatsAsBody = (infoRoot?.get("keepAliveSendStatsAsBody") as? Boolean) == true,
            )
        log(
            "AIRPLAY: ✓ SETUP 完成 eventPort=${info.eventPort} timingPort=${info.timingPort} " +
                "keepAlive=${info.keepAlivePort ?: "无"} features=${info.enabledFeatures} " +
                "display=${info.displayWidth}x${info.displayHeight}@${info.maxFps} " +
                "displayUuid=${info.displayUuid}",
        )
        return info
    }

    class SetupInfo(
        val eventPort: Int,
        val timingPort: Int,
        val keepAlivePort: Int?,
        val enabledFeatures: List<String>,
        /** 主显示屏参数（/info displays[0]，跟随接收端当前屏幕方向）。 */
        val displayWidth: Int,
        val displayHeight: Int,
        val displayUuid: String?,
        val maxFps: Int,
        /** /info hidDevices[].uuid 列表（0=触摸、1=旋钮；DiPlay 同款编号）。 */
        val hidDeviceUuids: List<String> = emptyList(),
        /**
         * uuid → HID 描述符。媒体键（Consumer Control）的 Array 报告字节是 Usage 数组下标，
         * 必须解析描述符才能得到正确映射（奥迪实测：按下「下一首」收 0x05=usages[5]=0xB5）。
         */
        val hidDescriptors: Map<String, ByteArray> = emptyMap(),
        /**
         * `/info.keepAliveSendStatsAsBody`：屏幕流 keepAlive 帧是否携带统计体
         * （true → opcode=5 + bplist；false → opcode=2 空帧）。奥迪 3315 为 true。
         */
        val keepAliveSendStatsAsBody: Boolean = false,
        val receiverSafeArea: BuickSafeArea? = null,
        val receiverModel: String? = null,
        val receiverManufacturer: String? = null,
        val receiverDeviceId: String? = null,
    )

    /** 屏幕流协商结果。 */
    class ScreenStreamInfo(
        val streamConnectionId: Long,
        val dataPort: Int,
        /** 帧加密方式：ChaCha20（已配对）或 AES-128-CTR（未配对会话）。 */
        val cipher: StreamFrameCipher,
    )

    /**
     * iAP 隧道（type-130 DataStream，对照 DiPlay IapTunnel）：现代 CarPlay 的 iAP2
     * EA 数据通道——**车机→手机的 iAP2 消息（含触摸 HID）走这条加密 TCP**，
     * 手机→车机走事件通道 iAPSendMessage 命令（[sendIap]）。
     * 线格式：ChaCha 帧（2B LE 长度作 AAD + 密文 + 16B tag，nonce=8B LE 计数器，
     * 密钥 = HKDF(shared, "DataStream-Salt$seed", "DataStream-Output-Encryption-Key")）
     * ⊃ APTransportPackage（4B BE 总长，32B 头，偏移 16 处 type="comm"）→ body = iAP2 消息。
     */
    inner class IapTunnelClient(
        val socket: Socket,
        private val readKey: ByteArray,
        private val logPrefix: String = "TUNNEL",
        private val writeKey: ByteArray = readKey,
    ) {
        @Volatile
        var messageCount = 0
            private set

        /** 车机→手机 iAP2 消息回调（CSM 帧字节）。 */
        var onIapMessage: ((Iap2Csm.Frame) -> Unit)? = null

        private val parser =
            Iap2Csm
                .Parser()

        private val writeLock = Any()
        private var writeCounter = 0L
        private var writeFailureLogged = false

        /**
         * 手机→接收端方向（隧道）写入：DiPlay 的隧道链路引擎**只从 TCP socket 读**
         * （AirPlayIapTunnelStream 的 inbound=IapTunnel/TCP，outbound=事件通道），
         * 因此发送端必须把 iAP2 链路字节以「ChaCha 帧（2B LE 长度作 AAD + 密文 + 16B tag）
         * ⊃ APTransportPackage（4B BE 总长、偏移 16 处 type="comm"）」写进该 socket。
         * 密钥与读取方向同源（OUTPUT 标签 = 手机→接收端方向，2026-08 对照源码确认）。
         * 返回是否写出（socket 关闭/异常返回 false，调用方仅记录一次）。
         */
        fun writeIapBytes(bytes: ByteArray): Boolean {
            if (socket.isClosed || !socket.isConnected || bytes.isEmpty()) return false
            return try {
                val size = TUNNEL_PACKAGE_HEADER_BYTES + bytes.size
                val plain = ByteArray(size)
                plain[0] = (size ushr 24).toByte()
                plain[1] = (size ushr 16).toByte()
                plain[2] = (size ushr 8).toByte()
                plain[3] = size.toByte()
                plain[16] = 'c'.code.toByte()
                plain[17] = 'o'.code.toByte()
                plain[18] = 'm'.code.toByte()
                plain[19] = 'm'.code.toByte()
                bytes.copyInto(plain, TUNNEL_PACKAGE_HEADER_BYTES)
                val aad =
                    byteArrayOf(
                        (size and 0xFF).toByte(),
                        ((size ushr 8) and 0xFF).toByte(),
                    )
                // 计数器自增必须与写 socket 同锁：ChaCha nonce 乱序 = 对端解密失败
                synchronized(writeLock) {
                    val sealed =
                        AirPlayCrypto.chachaSeal(
                            writeKey,
                            AirPlayCrypto.nonce64(writeCounter++),
                            plain,
                            aad,
                        )
                    val output = socket.getOutputStream()
                    output.write(aad)
                    output.write(sealed)
                    output.flush()
                }
                writeFailureLogged = false
                true
            } catch (error: IOException) {
                if (!writeFailureLogged) {
                    writeFailureLogged = true
                    log("$logPrefix: 写出失败 - ${error.message}")
                }
                false
            }
        }

        fun startReading() {
            Thread({
                val input = socket.getInputStream()
                var pending = ByteArray(0)
                var plaintext = ByteArray(0)
                val buffer = ByteArray(16 * 1024)
                try {
                    while (socket.isClosed == false) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        pending += buffer.copyOf(count)
                        val decrypted = decryptFrames(pending)
                        pending = decrypted.second
                        plaintext += decrypted.first
                        plaintext = parsePackages(plaintext)
                    }
                    log("$logPrefix: 通道关闭（EOF），共 $messageCount 条 iAP2 消息")
                } catch (error: IOException) {
                    log("$logPrefix: 读取结束 - ${error.message}")
                }
            }, "iap-tunnel-reader").apply {
                isDaemon = true
                start()
            }
        }

        /** ChaCha 帧解密（与 ControlCipher 同帧格式，独立计数器/密钥）。 */
        private fun decryptFrames(buffer: ByteArray): Pair<ByteArray, ByteArray> {
            val output = ArrayList<ByteArray>()
            var offset = 0
            while (buffer.size - offset >= 2) {
                val length = (buffer[offset].toInt() and 0xFF) or ((buffer[offset + 1].toInt() and 0xFF) shl 8)
                val frameLength = 2 + length + 16
                if (buffer.size - offset < frameLength) break
                val aad = buffer.copyOfRange(offset, offset + 2)
                val sealed = buffer.copyOfRange(offset + 2, offset + frameLength)
                val plain =
                    AirPlayCrypto.chachaOpen(
                        readKey,
                        AirPlayCrypto.nonce64(tunnelReadCounter++),
                        sealed,
                        aad,
                    )
                output += plain
                offset += frameLength
            }
            val rest = buffer.copyOfRange(offset, buffer.size)
            return if (output.isEmpty()) ByteArray(0) to rest else output.reduce { a, b -> a + b } to rest
        }

        /** APTransportPackage 解析：4B BE 总长，32B 头，偏移 16 type="comm" → body=iAP2。 */
        private fun parsePackages(buffer: ByteArray): ByteArray {
            var offset = 0
            while (buffer.size - offset >= 32) {
                val size =
                    ((buffer[offset].toInt() and 0xFF) shl 24) or
                        ((buffer[offset + 1].toInt() and 0xFF) shl 16) or
                        ((buffer[offset + 2].toInt() and 0xFF) shl 8) or
                        (buffer[offset + 3].toInt() and 0xFF)
                if (size < 32 || buffer.size - offset < size) break
                val messageType = String(buffer, offset + 16, 4, Charsets.US_ASCII)
                if (messageType == "comm") {
                    val body = buffer.copyOfRange(offset + 32, offset + size)
                    onIapBytes(body)
                }
                offset += size
            }
            return buffer.copyOfRange(offset, buffer.size)
        }

        private fun onIapBytes(bytes: ByteArray) {
            messageCount++
            val frames = parser.offer(bytes)
            for (frame in frames) {
                // hex 格式化有成本：只在真要打日志的分支里做（此前每条消息都先算一遍）
                if (messageCount <= 20) {
                    val hex = bytes.joinToString(" ") { "%02x".format(it) }
                    log(
                        "$logPrefix: iAP2 msg #$messageCount id=0x${frame.messageId.toString(16)} " +
                            "(${Iap2MessageIds.nameOf(frame.messageId)}) body=${frame.body.size}B " +
                            "hex=${hex.take(160)}",
                    )
                } else if (messageCount % 100 == 0) {
                    log("$logPrefix: iAP2 msg #$messageCount id=0x${frame.messageId.toString(16)} body=${frame.body.size}B")
                }
                onIapMessage?.invoke(frame)
            }
        }

        private var tunnelReadCounter = 0L
    }

    /**
     * SETUP type-130 iAP 隧道并连接车机 dataPort。失败返回 null（会话继续，触摸不可用）。
     * 手机→车机方向用 [sendIap]（事件通道 iAPSendMessage）。
     */
    fun runIapTunnel(sessionKey: ByteArray?): IapTunnelClient? {
        // 隧道 socket 用 DataStream 密钥加密，未配对会话没有共享密钥可派生 → 跳过。
        if (sessionKey == null) {
            log("TUNNEL: 未配对会话没有共享密钥——跳过 iAP 隧道（触摸不可用）")
            return null
        }
        val host = receiverHost() ?: return null
        val seed = (System.currentTimeMillis() % 0x7FFF_FFFFL) + 1L
        val connectionId = java.security.SecureRandom().nextLong() and Long.MAX_VALUE or 1L
        val body =
            BinaryPlist.encode(
                linkedMapOf(
                    "streams" to
                        listOf(
                            linkedMapOf<String, Any?>(
                                "type" to 130L,
                                "clientTypeUUID" to IAP_DATASTREAM_UUID,
                                "seed" to seed,
                                "streamConnectionID" to connectionId,
                            ),
                        ),
                ),
            )
        val (statusLine, responseBody) =
            try {
                request("SETUP", "/", body, contentType = "application/x-apple-binary-plist")
            } catch (error: IOException) {
                log("TUNNEL: SETUP 失败 - ${error.message}")
                return null
            }
        if (!statusLine.contains("200")) {
            log("TUNNEL: SETUP 应答 [$statusLine]（响应头：${lastResponseHeadOfRequest()}）")
            return null
        }
        val root =
            try {
                BinaryPlist.parse(responseBody) as? Map<*, *>
            } catch (_: IllegalArgumentException) {
                null
            } ?: run {
                log("TUNNEL: SETUP 应答解析失败")
                return null
            }
        val streams = root["streams"] as? List<*>
        val stream = streams?.firstOrNull() as? Map<*, *>
        val dataPort = ((stream?.get("dataPort") as? Long) ?: 0L).toInt() and 0xFFFF
        if (dataPort == 0) {
            log("TUNNEL: SETUP 应答无 dataPort（streams=$streams）")
            log("TUNNEL T39: SETUP reply keys=${root.keys}, streamsClass=${root["streams"]?.javaClass?.simpleName ?: "null"}, iAPChannel enabled in initial response=not reported")
            return null
        }
        val key =
            AirPlayCrypto.hkdfSha512(
                sessionKey,
                "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII),
                "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
            )
        val tcp =
            try {
                openCarTcp(resolveAddress(host), dataPort, 5_000)
            } catch (error: IOException) {
                log("TUNNEL: TCP 连接失败 - ${error.message}")
                return null
            }
        return try {
            tcp.tcpNoDelay = true
            log("TUNNEL: ✓ iAP 隧道已建立 $host:$dataPort（seed=$seed）")
            val client = IapTunnelClient(tcp, key)
            client.startReading()
            iapTunnel = client
            client
        } catch (error: IOException) {
            log("TUNNEL: TCP 连接失败 - ${error.message}")
            runCatching { tcp.close() }
            null
        }
    }

    /**
     * 隧道客户端引用（DiPlay 形态）：事件通道虚拟链路（[IapLinkOverEvent]）的**出站方向**
     * 必须写进 type-130 TCP（DiPlay 的隧道链路引擎只从 TCP 读；其出站走事件通道，
     * 与我们被动接收一致）。无隧道时出站改由主控制 RTSP [sendIap] 发送。
     */
    @Volatile
    private var iapTunnel: IapTunnelClient? = null

    private var sendIapCount = 0

    /**
     * 手机→车机 iAP2: POST /command on encrypted CONTROL RTSP (:7000).
     * Car→phone iAP2 stays on the separate Events channel (:5001).
     */
    fun sendIap(data: ByteArray): Boolean {
        val sent =
            postControlCommand(
                linkedMapOf(
                    "type" to "iAPSendMessage",
                    "params" to linkedMapOf<String, Any?>("data" to data),
                ),
            )
        sendIapCount++
        if (sendIapCount <= 10) {
            log(
                "IAPLINK T40: tx(控制RTSP) ${data.size}B ok=$sent hex=" +
                    data.joinToString(" ") { "%02x".format(it) }.take(120),
            )
        }
        return sent
    }

    // ---- 事件通道上的虚拟 iAP2 链路 ----
    //
    // 奥迪实测（2026-10-11）：车机通过 iAPSendMessage 发来 iAP2 链路层 marker
    // （ff 55 02 00 ee 10）——它在事件通道上开了一条虚拟 iAP2 链路（type-130 TCP
    // 被车机拒绝：200 但无 dataPort）。EA 数据（触摸 HID）走这条链路。
    // 复用 [io.github.shaonialife.cardeck.iap2.Iap2LinkEngine] 完成握手与帧收发。

    @Volatile
    private var iapLink: IapLinkOverEvent? = null

    /**
     * T44 Buick B233 experiment: called ONCE after the Wi-Fi virtual iAP2
     * receiver ACKs 0xAA05, never merely after our send() returns.
     * SessionController may then hand over from the old RFCOMM transport.
     */
    @Volatile
    var onVirtualIapAuthenticated: (() -> Unit)? = null

    /** 车机 iAPSendMessage 字节入口（MainActivity 事件命令处理器调用）。 */
    fun onIapEventBytes(data: ByteArray) {
        val link =
            iapLink ?: synchronized(this) {
                iapLink ?: IapLinkOverEvent().also {
                    it.begin()
                    iapLink = it
                }
            }
        link.onCarBytes(data)
    }

    /** T38 is deliberately scoped to the verified Buick E5 receiver, never Audi/DiPlay. */
    private fun isBuickE5Receiver(): Boolean {
        val info = negotiatedInfo ?: return false
        return info["model"]?.toString() == "B233" &&
            info["manufacturer"]?.toString()?.contains("Saic General Motors", ignoreCase = true) == true
    }

    inner class IapLinkOverEvent {
        private val lock = Any()
        private val engine = Iap2LinkEngine()
        private val parser =
            Iap2Csm
                .Parser()
        private var frameCount = 0
        private var eaCount = 0
        private var started = false
        private var detectReplies = 0
        private var linkFrameLogs = 0
        private var linkSentLogs = 0
        private var linkAckLogs = 0
        private var firstDetectAt = 0L
        private var awaitingVirtualMfiFrame = false
        private var virtualMfiSequence: Int? = null
        private var virtualMfiAckNotified = false
        private var virtualAdvertisedReceives: Set<Int> = emptySet()
        private var t48AckTraces = 0

        /** T45 Buick-only diagnostic: idle iAP2 ACK frame every 5s after Wi-Fi MFi ACK. */
        private var lastVirtualIdleAckAt = 0L
        private var virtualIdleAckCount = 0
        private var lastNormalDetectEchoAt = 0L

        /** 车机经 Wi-Fi 虚拟 iAP2 下发的 0x6800/0x6802 方向盘媒体键状态。 */
        private var hidDescriptor: ByteArray? = null
        private var lastHidUsages: Set<Int> = emptySet()
        private var hidHoldStartedAtMs: Long = 0L
        private var hidReportLogs: Int = 0
        private var nowPlayingSubscribed: Boolean = false
        private val fileTransferSender = Iap2FileTransferSender()
        private val artworkPolicy = NowPlayingArtworkPolicy()
        private var lastQuietNowPlayingLogAt: Long = 0L

        /** Diagnostic boundary: whether the car ever advanced past DETECT. */
        fun logDiagnosticSummary() {
            synchronized(lock) {
                val age = if (firstDetectAt == 0L) -1L else SystemClock.uptimeMillis() - firstDetectAt
                val csmAge = if (virtualCsmStartedAt == 0L) -1L else SystemClock.uptimeMillis() - virtualCsmStartedAt
                log("IAPLINK T43: summary DETECT=$detectReplies linkState=${engine.state} elapsedSinceFirstDetect=${age}ms csmStarted=$virtualCsmStarted csmIdentified=$virtualIdentified csmElapsed=${csmAge}ms echoDelivered=$virtualEchoDelivered idleAckCount=$virtualIdleAckCount")
            }
        }

        /**
         * T43: the receiver-side virtual iAP2 over AirPlay Events is another
         * control link, even when type-130 SETUP returns no dataPort.
         * Earlier code only started its CSM when a separate TCP tunnel existed,
         * leaving Buick in NORMAL with no StartIdentification until its 30s reset.
         */
        private var virtualCsmStarted = false
        private var virtualIdentified = false

        /** Only start CSM after the peer's SYN echo reached its transport. */
        private var pendingEchoFlush = false
        private var virtualEchoDelivered = false
        private var virtualCsmStartedAt = 0L

        init {
            engine.onEaData = { bytes -> handleEaData(bytes) }
            engine.onSynchronizationEchoSent = { pendingEchoFlush = true }
            engine.onFrameReceived = { control, seq, ack, sessionId, size ->
                linkFrameLogs++
                if (linkFrameLogs <= 20) {
                    log("IAPLINK T40: rx control=0x${control.toString(16)} seq=$seq ack=$ack session=$sessionId payload=$size state=${engine.state}")
                }
            }
            engine.onPeerSynchronizationAdopted = { sync ->
                log("IAPLINK T43: peer SYN adopted, sessions=${sync.sessions} state=${engine.state}")
            }
            // T43: if Buick accepts POST /command but never processes 0x1D00,
            // the virtual ACK and CSM sequence numbers will identify the exact stall.
            engine.onFrameSent = { ctl, seq, ack, sid, size ->
                // Record the actual transmitted 0xAA05 sequence, not a guessed 104.
                // Some receivers may use different initial sequence/window layouts.
                if (awaitingVirtualMfiFrame && sid != 0 && size == Iap2Csm.HEADER_BYTES &&
                    ctl and 0x40 != 0 && ctl and 0x80 == 0
                ) {
                    awaitingVirtualMfiFrame = false
                    virtualMfiSequence = seq
                    log("IAPLINK T44: virtual 0xAA05 sent as seq=$seq; awaiting peer ACK before Bluetooth handover")
                }
                if (isBuickE5Receiver() && linkSentLogs++ < 16) {
                    log("IAPLINK T43: tx frame ctl=0x${ctl.toString(16)} seq=$seq ack=$ack session=$sid payload=$size")
                }
            }
            engine.onAcknowledgementProgress = { ack, _, _ ->
                if (virtualMfiAckNotified && t48AckTraces++ < 12) {
                    log("IAPLINK T48: virtual post-auth peer ACK=${ack} state=${engine.state}")
                }
                if (!virtualMfiAckNotified && virtualMfiSequence == ack &&
                    engine.state == Iap2LinkEngine.State.NORMAL &&
                    iapTunnel == null && isBuickE5Receiver()
                ) {
                    virtualMfiAckNotified = true
                    lastVirtualIdleAckAt = SystemClock.uptimeMillis()
                    log("IAPLINK T44: Buick Wi-Fi virtual MFi 0xAA05 ACK=$ack confirmed; requesting controlled RFCOMM handover")
                    log("IAPLINK T45: B233 idle-link ACK probe armed; interval=5000ms, active until AirPlay closes")
                    // T48: ACK-only probes did not prevent the repeatable 30s teardown.
                    // Only send post-MFi messages the receiver explicitly advertises.
                    val postAuth = BuickB233VirtualPostAuth.burst(virtualAdvertisedReceives)
                    log("IAPLINK T48: B233 post-auth capability-gated burst ids=" +
                        postAuth.joinToString(" ") { "0x%04x".format(it.first) } +
                        " accepted=${virtualAdvertisedReceives.size} (no Audi-specific raw messages)")
                    for ((messageId, body) in postAuth) {
                        sendCsmLocked(messageId, body)
                    }
                    onVirtualIapAuthenticated?.invoke()
                }
            }
            engine.onLinkAckDiagnostic = { detail ->
                if (isBuickE5Receiver() && (detail.startsWith("retransmit") || linkAckLogs++ < 16)) {
                    log("IAPLINK T43: peer ACK $detail")
                }
            }
            engine.onNormalResyncConfirmed = {
                if (iapTunnel == null && isBuickE5Receiver()) {
                    virtualIdentified = false
                    awaitingVirtualMfiFrame = false
                    virtualMfiSequence = null
                    virtualMfiAckNotified = false
                    lastVirtualIdleAckAt = 0L
                    virtualAdvertisedReceives = emptySet()
                    lastHidUsages = emptySet()
                    hidHoldStartedAtMs = 0L
                    nowPlayingSubscribed = false
                    fileTransferSender.reset()
                    artworkPolicy.reset()
                    lastQuietNowPlayingLogAt = 0L
                    log("IAPLINK: B233 虚拟链路重同步确认，重新发起 0x1D00 识别握手")
                    sendCsmLocked(Iap2MessageIds.START_IDENTIFICATION)
                }
            }
            engine.onFileTransferTimeout = { seq ->
                fileTransferSender.reset()
                log("IAPLINK FT: 专辑图传输包 seq=$seq 未获 ACK，已安全放弃本次传图（保活虚拟链路）")
            }
            // 节拍线程：驱动引擎计时器（重传等）
            Thread({
                while (socket?.isClosed == false) {
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    synchronized(lock) {
                        engine.advanceTime(System.nanoTime() / 1_000_000L)
                        // T45 isolated idle test. Do not send business CSM messages,
                        // increment the data sequence or enable the probe for Audi.
                        // The virtual-link pacer stops when the RTSP socket closes.
                        val now = SystemClock.uptimeMillis()
                        fileTransferSender.expireStale(now)?.let { expiredId ->
                            log("IAPLINK FT: 专辑图传输 ftId=0x%02x 超时未完成，自动释放状态".format(expiredId))
                        }
                        if (virtualMfiAckNotified &&
                            lastVirtualIdleAckAt > 0L &&
                            now - lastVirtualIdleAckAt >= 5_000L &&
                            iapTunnel == null &&
                            isBuickE5Receiver() &&
                            engine.state == Iap2LinkEngine.State.NORMAL
                        ) {
                            lastVirtualIdleAckAt = now
                            if (engine.offerIdleAcknowledgement()) {
                                virtualIdleAckCount++
                                log(
                                    "IAPLINK T45: Buick virtual idle ACK #$virtualIdleAckCount " +
                                        "detectAgeMs=${now - firstDetectAt} " +
                                        "state=${engine.state} (no CSM data)",
                                )
                            }
                        }
                        drainLocked()
                    }
                }
            }, "iap-link-pacer").apply {
                isDaemon = true
                start()
            }
        }

        fun begin() {
            synchronized(lock) {
                if (started) return
                started = true
                // DETECT 语义（catplay LinkLayer server 角色）：静默进协商，
                // 车机（客户端）DETECT 一次我们回一次，绝不主动重发
                engine.enterNegotiating()
                log("IAPLINK: 车机发来链路 marker（DETECT）——服务端模式待命，等车机 SYN")
            }
        }

        fun onCarBytes(bytes: ByteArray) {
            synchronized(lock) {
                // 隧道存在时切换「回显先行」协商语义（DiPlay 对端引擎硬性期望，详见 Iap2LinkEngine）
                engine.echoFirst = iapTunnel != null
                val buickVirtual = iapTunnel == null && isBuickE5Receiver()
                // B233 在补发 RECORD 等场景下可能在 NORMAL 态重新发 DETECT 重同步虚拟 iAP2；
                // 开启 deferDetectReset 避免 2 次 DETECT 直接判 DEAD，改为回显一次 DETECT 并承接重同步 SYN。
                engine.deferDetectReset = buickVirtual
                val isMarker =
                    bytes.size == 6 &&
                        bytes[0] == 0xFF.toByte() &&
                        bytes[1] == 0x55.toByte()
                // 车机 DETECT：一问一答（catplay server 角色：收到即回、绝不主动）。
                if (isMarker && engine.state == Iap2LinkEngine.State.NEGOTIATING) {
                    detectReplies++
                    if (detectReplies == 1) firstDetectAt = SystemClock.uptimeMillis()
                    log("IAPLINK: 回 DETECT #$detectReplies")
                    sendLinkBytes(Iap2LinkEngine.MARKER)
                } else if (isMarker && engine.state == Iap2LinkEngine.State.NORMAL && buickVirtual) {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastNormalDetectEchoAt >= 1_500L) {
                        lastNormalDetectEchoAt = now
                        detectReplies++
                        log("IAPLINK: NORMAL 态收到 B233 DETECT（重连/二次 RECORD 触发）→ 回显 DETECT 等待车机重同步 SYN")
                        sendLinkBytes(Iap2LinkEngine.MARKER)
                    }
                }
                engine.feed(bytes, System.nanoTime() / 1_000_000L)
                // T38 one-shot SYN was ignored; T40 fixes the outbound command socket.
                // 仅在 NEGOTIATING 态收到第 3 次 DETECT 时记录一次，避免 NORMAL 态普通业务帧误刷屏。
                if (isMarker && engine.state == Iap2LinkEngine.State.NEGOTIATING && detectReplies == 3 && buickVirtual) {
                    log("IAPLINK T40: Buick B233 DETECT #3; replies now travel over CONTROL RTSP, awaiting peer SYN")
                }
                drainLocked()
            }
        }

        internal fun pushNowPlayingIfSubscribed(
            payload: NowPlayingPayload,
            logVerbose: Boolean = true,
        ): Boolean {
            synchronized(lock) {
                if (iapTunnel != null || !isBuickE5Receiver()) return false
                if (!nowPlayingSubscribed || engine.state != Iap2LinkEngine.State.NORMAL) return false
                sendNowPlayingLocked(payload, forceArtwork = false, logVerbose = logVerbose)
                flushOutputLocked()
                return true
            }
        }

        private fun sendNowPlayingLocked(
            payload: NowPlayingPayload,
            forceArtwork: Boolean,
            logVerbose: Boolean = true,
        ) {
            val nowMs = SystemClock.uptimeMillis()
            val nowMono = System.nanoTime() / 1_000_000L
            val artBytes = payload.artworkJpeg?.takeIf { it.isNotEmpty() }
            val trackKey = "${payload.title.orEmpty()}|${payload.artist.orEmpty()}"
            val decision =
                artworkPolicy.decide(
                    trackKey = trackKey,
                    artBytes = artBytes,
                    forceArtwork = forceArtwork,
                    hasFileTransfer = engine.hasPeerFileTransfer,
                    fileTransferVersion = engine.fileTransferVersion,
                    nowMs = nowMs,
                    sender = fileTransferSender,
                )
            val body =
                BuickB233VirtualPostAuth.encodeNowPlayingUpdate(
                    title = payload.title,
                    artist = payload.artist,
                    playing = payload.playing,
                    durationMs = payload.durationMs,
                    positionMs = payload.positionMs,
                    appName = payload.appName,
                    bundleId = payload.bundleId,
                    artworkFileTransferId = decision.ftIdForUpdate,
                )
            val hasTransferAction = decision.setupPacket != null
            val shouldLog =
                logVerbose ||
                    hasTransferAction ||
                    (nowMs - lastQuietNowPlayingLogAt >= 30_000L)
            sendCsmLocked(Iap2MessageIds.NOW_PLAYING_UPDATE, body, quiet = !shouldLog)
            if (shouldLog) {
                if (!logVerbose && !hasTransferAction) {
                    lastQuietNowPlayingLogAt = nowMs
                }
                val staleNote = if (decision.suppressedStaleArt) " staleArtSuppressed" else ""
                log(
                    "IAPLINK: 已推送 0x5001 NowPlaying（${payload.title ?: "空"} / ${payload.artist ?: ""} " +
                        "playing=${payload.playing} pos=${payload.positionMs}/${payload.durationMs}ms " +
                        "app=${payload.appName ?: ""} " +
                        "ftId=${decision.ftIdForUpdate?.let { "0x%02x".format(it) } ?: "无"}$staleNote ${body.size}B）",
                )
            }
            val setupPacket = decision.setupPacket
            val ftId = decision.ftIdForUpdate
            if (setupPacket != null && ftId != null) {
                decision.cancelPreviousPacket?.let { cancelPkt ->
                    engine.sendFileTransfer(cancelPkt, nowMono)
                }
                val setupOk = engine.sendFileTransfer(setupPacket, nowMono)
                val ftIdHex = "0x%02x".format(ftId)
                if (decision.isClearCache) {
                    log(
                        "IAPLINK FT: 发送空封面 Setup 清车机缓存 ftId=$ftIdHex size=0B " +
                            "session=${engine.fileTransferSessionId} v${engine.fileTransferVersion} ok=$setupOk",
                    )
                } else {
                    log(
                        "IAPLINK FT: 发送专辑图 Setup ftId=$ftIdHex size=${artBytes?.size ?: 0}B " +
                            "session=${engine.fileTransferSessionId} v${engine.fileTransferVersion} ok=$setupOk",
                    )
                }
            }
        }

        private fun handleFileTransferLocked(bytes: ByteArray) {
            val result = fileTransferSender.onPeerPacket(bytes, SystemClock.uptimeMillis()) ?: return
            log("IAPLINK FT: ${result.summary}")
        }

        private fun pumpFileTransferLocked() {
            if (iapTunnel != null || !isBuickE5Receiver()) return
            if (!fileTransferSender.isSending || engine.state != Iap2LinkEngine.State.NORMAL) return
            val maxLinkPayload = ((engine.peerSynchronization?.maxLength ?: 2048) - Iap2LinkEngine.HEADER_BYTES - 1)
                .coerceAtLeast(128)
            val budget = engine.availableSendWindow().coerceAtMost(3)
            if (budget <= 0) return
            val nowMs = SystemClock.uptimeMillis()
            val nowMono = System.nanoTime() / 1_000_000L
            for (i in 0 until budget) {
                val (chunk, finishedLog) = fileTransferSender.pollNextChunk(maxLinkPayload, nowMs) ?: break
                val queued = engine.sendFileTransfer(chunk, nowMono)
                if (!queued) {
                    fileTransferSender.reset()
                    log("IAPLINK FT: 专辑图分片入队失败，终止本次传输")
                    break
                }
                if (finishedLog != null) {
                    log("IAPLINK FT: $finishedLog")
                    break
                }
            }
        }

        /** 链路字节出站：有隧道走隧道 TCP（DiPlay），否则走控制 RTSP（T40）。 */
        private fun sendLinkBytes(bytes: ByteArray) {
            if (bytes.isEmpty()) return
            val tunnel = iapTunnel
            if (tunnel != null) {
                tunnel.writeIapBytes(bytes)
            } else {
                sendIap(bytes)
            }
        }

        /**
         * 引擎出站字节落盘：有隧道写隧道 TCP（成功且内容含同步回显时标记回显已送达），
         * 否则走主 RTSP 控制通道（手机→车机 POST /command），不再误走反向 Events。
         */
        private fun flushOutputLocked() {
            val out = engine.takeOutput()
            if (out.isEmpty()) return
            val tunnel = iapTunnel
            if (tunnel != null) {
                val ok = tunnel.writeIapBytes(out)
                if (ok && pendingEchoFlush) {
                    pendingEchoFlush = false
                    if (!virtualEchoDelivered) {
                        virtualEchoDelivered = true
                        log("IAPLINK T43: ✓ SYN echo delivered through type-130 TCP; CSM can start after NORMAL")
                    }
                }
            } else {
                val ok = sendIap(out)
                if (ok && pendingEchoFlush) {
                    pendingEchoFlush = false
                    if (!virtualEchoDelivered) {
                        virtualEchoDelivered = true
                        log("IAPLINK T43: ✓ SYN echo accepted by Buick CONTROL RTSP; waiting for NORMAL before CSM")
                    }
                } else if (!ok && pendingEchoFlush) {
                    log("IAPLINK T43: SYN echo RTSP send failed; virtual CSM will NOT start prematurely")
                }
            }
        }

        private fun drainLocked() {
            while (true) {
                when (val event = engine.pollEvent()) {
                    null -> break
                    is Iap2LinkEngine.Event.Control ->
                        handleFrameLocked(event.bytes)

                    is Iap2LinkEngine.Event.Dead -> {
                        fileTransferSender.reset()
                        log("IAPLINK: 虚拟链路终止 - ${event.reason ?: "EOF"}")
                        return
                    }
                }
            }
            while (true) {
                val ftBytes = engine.pollFileTransfer() ?: break
                handleFileTransferLocked(ftBytes)
            }
            pumpFileTransferLocked()
            // Deliver peer's SYN echo BEFORE first CSM; then flush 0x1D00.
            flushOutputLocked()
            maybeStartVirtualCsmLocked()
            pumpFileTransferLocked()
            flushOutputLocked()
        }

        /**
         * T43: after NORMAL, run virtual iAP2 CSM over either type-130 TCP
         * (existing lab receiver) OR Buick B233's Events/RTSP bridge.
         * The latter has streams=null and was previously permanently gated out.
         * Only B233 is changed; other receiver Events links stay passive.
         */
        private fun maybeStartVirtualCsmLocked() {
            if (virtualCsmStarted || !virtualEchoDelivered) return
            if (engine.state != Iap2LinkEngine.State.NORMAL) return
            if (iapTunnel == null && !isBuickE5Receiver()) return
            virtualCsmStarted = true
            virtualCsmStartedAt = SystemClock.uptimeMillis()
            log("IAPLINK T43: virtual link NORMAL; starting 0x1D00 over ${if (iapTunnel != null) "type-130 TCP" else "Buick AirPlay CONTROL RTSP"}")
            sendCsmLocked(Iap2MessageIds.START_IDENTIFICATION)
        }

        /** Virtual iAP2 CSM send (engine chooses the peer's advertised control session ID). */
        private fun sendCsmLocked(
            messageId: Int,
            body: ByteArray = ByteArray(0),
            quiet: Boolean = false,
        ) {
            val frame =
                Iap2Csm
                    .encode(messageId, body)
            val awaitAck =
                BuickB233VirtualPostAuth.shouldAwaitVirtualCsmAck(
                    isBuickB233 = iapTunnel == null && isBuickE5Receiver(),
                    messageId = messageId,
                )
            val ok = engine.sendControl(frame, System.nanoTime() / 1_000_000L, awaitAck = awaitAck)
            if (!quiet) {
                log(
                    "IAPLINK T43: virtual CSM tx 0x${messageId.toString(16)} " +
                        "(${Iap2MessageIds.nameOf(messageId)}) " +
                        "${frame.size}B ok=$ok" +
                        if (!awaitAck) " (best-effort)" else "",
                )
            }
        }

        /**
         * 隧道发送端握手（对照 DiPlay Iap2WirelessControlClient 的对端期望）：
         *   0x1D01 → 回 0x1D02（识别完成）→ 随发 0xAA00
         *   0xAA01 → 发 0xAA02 挑战（32B，DiPlay CARLINKIT 身份只接受精确 32B）
         *   0xAA03 → 发 0xAA05（自报成功）
         * 完成后对方发出订阅并视为隧道就绪，5 分钟拆链不再发生。
         */
        private fun maybeRespondTunnelCsmLocked(frame: Iap2Csm.Frame) {
            val ids = Iap2MessageIds
            if (frame.messageId == ids.START_HID) {
                handleStartHidLocked(frame.body)
                return
            }
            if (frame.messageId == ids.ACCESSORY_HID_REPORT) {
                handleAccessoryHidReportLocked(frame.body)
                return
            }
            if (frame.messageId == ids.STOP_HID) {
                lastHidUsages = emptySet()
                hidHoldStartedAtMs = 0L
                return
            }
            if (iapTunnel == null && !isBuickE5Receiver()) return
            when (frame.messageId) {
                ids.IDENTIFICATION_INFORMATION -> {
                    if (virtualIdentified) return
                    virtualIdentified = true
                    val params =
                        Iap2Csm
                            .parseParams(frame.body)
                            .associateBy { it.id }
                    if (isBuickE5Receiver() && iapTunnel == null) {
                        virtualAdvertisedReceives = BuickB233VirtualPostAuth.receiveIds(params[7]?.value)
                        log("IAPLINK T48: B233 virtual 0x1D01 canReceive(${virtualAdvertisedReceives.size})=" +
                            virtualAdvertisedReceives.sorted().joinToString(" ") { "0x%04x".format(it) })
                        if (virtualAdvertisedReceives.isEmpty()) {
                            log("IAPLINK T48: no advertised receivable IDs; skip B233 post-auth burst")
                        }
                    }
                    log(
                        "IAPLINK T43: virtual rx 0x1d01 identity " +
                            "name=${params[0]?.value?.decodeToString()?.trimEnd('\u0000')} " +
                            "model=${params[1]?.value?.decodeToString()?.trimEnd('\u0000')}",
                    )
                    sendCsmLocked(ids.IDENTIFICATION_ACCEPTED)
                    sendCsmLocked(ids.MFI_REQUEST_CERTIFICATE)
                }

                ids.MFI_CERTIFICATE -> {
                    val challenge = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
                    sendCsmLocked(
                        ids.MFI_REQUEST_CHALLENGE,
                        Iap2Csm
                            .param(0, challenge),
                    )
                }

                ids.MFI_RESPONSE -> {
                    if (!virtualMfiAckNotified && virtualMfiSequence == null) {
                        awaitingVirtualMfiFrame = true
                        sendCsmLocked(ids.MFI_AUTHENTICATION_SUCCEEDED)
                        log("IAPLINK T43: virtual MFi response received; 0xAA05 sent (receipt is NOT signature verification)")
                    }
                }

                ids.START_NOW_PLAYING_UPDATES -> {
                    if (iapTunnel == null && isBuickE5Receiver()) {
                        nowPlayingSubscribed = true
                        artworkPolicy.reset()
                        val current = latestNowPlaying
                        if (current != null) {
                            sendNowPlayingLocked(current, forceArtwork = true)
                        } else {
                            BuickB233VirtualPostAuth.replyToSubscription(frame.messageId)?.let { (replyId, body) ->
                                log("IAPLINK T48: B233 subscription 0x%04x -> 0x%04x (empty state)".format(frame.messageId, replyId))
                                sendCsmLocked(replyId, body)
                            }
                        }
                    }
                }

                else -> {
                    // T48c: only respond to subscriptions actually requested by B233.
                    // Audi/DiPlay virtual iAP2 paths are intentionally unchanged.
                    if (iapTunnel == null && isBuickE5Receiver()) {
                        BuickB233VirtualPostAuth.replyToSubscription(frame.messageId)?.let { (replyId, body) ->
                            log("IAPLINK T48: B233 subscription 0x%04x -> 0x%04x (empty state)".format(frame.messageId, replyId))
                            sendCsmLocked(replyId, body)
                        }
                    }
                }
            }
        }

        private fun handleStartHidLocked(body: ByteArray) {
            val params = Iap2Csm.parseParams(body)
            val descriptor =
                params.firstOrNull { it.id == 4 && it.value.size > 4 }?.value
                    ?: params.map { it.value }.firstOrNull { it.size > 8 }
            if (descriptor != null) {
                hidDescriptor = descriptor
                val parsed = ConsumerKeys.parseDescriptor(descriptor)
                log(
                    "IAPLINK: 车机 0x6800 StartHID 描述符 ${descriptor.size}B " +
                        "usages=${parsed?.usages?.map { "0x%02x".format(it) } ?: "未解析"} " +
                        "mode=${parsed?.let { if (it.isArray) "Array" else "Variable" } ?: "none"}",
                )
            } else {
                log("IAPLINK: 车机 0x6800 StartHID（无描述符）参数=${params.map { it.id }}")
            }
        }

        private fun handleAccessoryHidReportLocked(body: ByteArray) {
            val params = Iap2Csm.parseParams(body)
            val report = extractIapHidReport(params)
            val keyMap = hidDescriptor?.let(ConsumerKeys::parseDescriptor)
            val usages =
                when {
                    report == null -> emptyList()
                    keyMap != null -> keyMap.usagesFor(report)
                    report.isNotEmpty() -> listOf(report[0].toInt() and 0xFF).filter { it != 0 }
                    else -> emptyList()
                }
            if (hidReportLogs < 12) {
                hidReportLogs++
                log(
                    "IAPLINK: 车机 0x6802 report=" +
                        (report?.joinToString(" ") { "%02x".format(it) } ?: "空") +
                        " usages=${usages.map { "0x%02x".format(it) }}",
                )
            }
            val now = SystemClock.uptimeMillis()
            if (usages.isEmpty()) {
                lastHidUsages = emptySet()
                hidHoldStartedAtMs = 0L
                return
            }
            val fresh = usages.filter { it !in lastHidUsages }
            val repeat =
                fresh.isEmpty() &&
                    hidHoldStartedAtMs > 0L &&
                    now - hidHoldStartedAtMs >= 650L
            lastHidUsages = usages.toSet()
            if (fresh.isNotEmpty()) hidHoldStartedAtMs = now
            if (fresh.isEmpty() && !repeat) return
            if (repeat) hidHoldStartedAtMs = now
            val firing = if (fresh.isNotEmpty()) fresh else usages
            for (usage in firing) {
                val keyCode = ConsumerKeys.keyCodeFor(usage)
                log(
                    "IAPLINK: 车机媒体键 ${ConsumerKeys.nameOf(usage)}(0x%02x) → keyCode=".format(usage) +
                        if (keyCode != 0) "$keyCode 已注入" else "无对应 Android 键（忽略）",
                )
                if (keyCode != 0) onMediaKey?.invoke(keyCode)
            }
        }

        private fun handleFrameLocked(bytes: ByteArray) {
            frameCount++
            val frames = parser.offer(bytes)
            for (frame in frames) {
                val hex = frame.body.joinToString(" ") { "%02x".format(it) }
                if (frameCount <= 30 || frameCount % 100 == 0) {
                    log(
                        "IAPLINK: rx 0x${frame.messageId.toString(16)} " +
                            "(${Iap2MessageIds.nameOf(frame.messageId)}) " +
                            "${frame.body.size}B hex=${hex.take(160)}",
                    )
                }
                maybeRespondTunnelCsmLocked(frame)
            }
            if (frames.isEmpty() && frameCount <= 10) {
                log("IAPLINK: rx ${bytes.size}B（非 CSM）hex=" + bytes.joinToString(" ") { "%02x".format(it) }.take(160))
            }
        }

        /** 引擎回调：EA 会话（2 号）数据帧——触摸 HID 的高概率载体。 */
        var onEaData: ((ByteArray) -> Unit)? = null

        fun handleEaData(bytes: ByteArray) {
            eaCount++
            val hex = bytes.joinToString(" ") { "%02x".format(it) }
            if (eaCount <= 30 || eaCount % 100 == 0) {
                log("IAPLINK: EA 数据 #$eaCount ${bytes.size}B hex=${hex.take(200)}")
            }
            onEaData?.invoke(bytes)
        }
    }

    /** 音频流协商结果（RTP over UDP；密钥同视频流规则，盐用音频连接 ID）。 */
    class AudioStreamInfo(
        val streamConnectionId: Long,
        val dataPort: Int,
        val controlPort: Int,
        val streamKey: ByteArray,
        /** 协商出的采样率（Hz）：按车机声明选择，AudioSender 必须用同一值采集。 */
        val sampleRate: Int = 48_000,
        /** 命中的完整音频档位（含 streamType 与 codec）。 */
        val profile: AudioProfile = AudioProfile(AUDIO_TYPE_MEDIA, AUDIO_FORMAT_PCM_48K_STEREO, sampleRate, AUDIO_LATENCY_FALLBACK_MS),
        /** 手机本地反向 RTCP 控制端口（接收车机 0xD5 重传请求并回 0xD6）。 */
        internal val reverseControlPort: AudioReverseControlPort? = null,
        val isBuickB233: Boolean = false,
    )

    /** plist 端口是 u16 但以 2 字节有符号整数编码（>32767 读出为负），按位掩出真实值。 */
    private fun portOf(value: Any?): Int = ((value as? Long) ?: 0L).toInt() and 0xFFFF

    internal companion object {
        /** 主屏视频流类型（对照接收端 STREAM_TYPE_MAIN_SCREEN；100 是音频、130 是数据/iAP 隧道）。 */
        const val SCREEN_STREAM_TYPE = 110L

        /** 主音频流类型（PCM 通路）。 */
        const val AUDIO_STREAM_TYPE = 100L

        /** 高质量主音频流类型（MainHighAudio，AAC-LC 媒体通路）。 */
        const val AUDIO_STREAM_TYPE_MAIN_HIGH = 102L

        /** 音频格式位：PCM 48000Hz 16bit 立体声（1<<15）。 */
        const val AUDIO_FORMAT_PCM_48K_STEREO = 1L shl 15

        /** 音频格式位：PCM 44100Hz 16bit 立体声（1<<11）。 */
        const val AUDIO_FORMAT_PCM_44K_STEREO = 1L shl 11

        /** AAC-LC 44100Hz 立体声（1<<22）。 */
        const val AUDIO_FORMAT_AAC_44K_STEREO = 1L shl 22

        /** AAC-LC 48000Hz 立体声（1<<23，B233 type=102 media 声明 0x800000）。 */
        const val AUDIO_FORMAT_AAC_48K_STEREO = 1L shl 23

        /**
         * 媒体音频通道的 audioType（真 iPhone 媒体音频走这条）。
         * 具体选哪个由 [negotiateAudio] 按车机 /info 的 audioFormats 决定——这里只是
         * 「有 media 档时优先」的判据与其在 /info 缺失时的协议基线值。
         */
        const val AUDIO_TYPE_MEDIA = "media"

        /**
         * 音频延迟兜底值（ms）：车机 /info 的 audioLatencies 里没给 outputLatencyMicros 时用。
         * catplay 注释：AirPlay 推流最低 250ms 才稳定（clamp 32..2000）——兜底取 250。
         */
        const val AUDIO_LATENCY_FALLBACK_MS = 250L

        /**
         * SETUP 里的 iPhone 能力清单（接收端按「车机支持 ∩ 提议」计算 enabledFeatures，
         * 缺失的能力整个功能被关——2026-10-11 奥迪实测：videoPlayback 单独提议时
         * 视频管线未启用、屏幕流 400）。清单对照 catplay 真车发送端。
         */
        val CONTROLLER_FEATURES =
            listOf(
                "uiContext",
                "viewAreas",
                "cornerMasks",
                "focusTransfer",
                "h.264Level5.1",
                "mainBuffered",
                "altScreen",
                "enhancedSiri",
                "hevc",
                "sessionManagement",
                "logTransfer",
                "iAPChannel",
                "vehicleStateProtocol",
                "videoPlayback",
            )

        /** 等车机打开 AirPlay 窗口的总时长（用户在车机上点手机图标的等待窗口）。 */
        private const val PAIRING_WINDOW_MILLIS = 120_000L

        /**
         * 接收端明确回「没有这个接口」的 HTTP 状态。命中即判定为 pre-HomeKit 老车机，
         * 立刻转明文会话，不再把 120s 配对窗口空跑完。
         */
        private val PAIRING_UNSUPPORTED_STATUS = listOf("404", "405", "455", "501")

        /** 发送端自报的 AirPlay 版本（catplay 真车验证值，iOS 15.0.2 时代；勿用车机的版本）。 */
        private const val SENDER_SOURCE_VERSION = "566.25.21"

        /**
         * UDP keepAlive 间隔。catplay 用 10s，但那是它自家接收端的口径；真车（奥迪
         * MMI 3315）看门狗同为 10s，等长即必输（sleep 抖动让心跳晚 1ms 到）。
         */
        private const val KEEPALIVE_INTERVAL_MS = 5_000L

        /** 读线程结束/连接关闭时投递给等待者的哨兵状态行（非真实 RTSP 应答）。 */
        private const val RTSP_CLOSED_MARK = "__closed__"

        /** 屏幕流延迟（catplay c2a car_manager 实测值）。 */
        private const val SCREEN_LATENCY_MS = 25L

        /** iAP DataStream 的 clientTypeUUID（DiPlay IAP_DATASTREAM_UUID，真 iPhone 同款）。 */
        private const val IAP_DATASTREAM_UUID = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2"

        /** 隧道 APTransportPackage 头长（4B BE 总长 + 12B 保留 + 4B type="comm" + 12B 保留）。 */
        private const val TUNNEL_PACKAGE_HEADER_BYTES = 32

        /** RTSP 报文头结束分隔符与头部字段正则（请求/应答两条重组路径共用，勿再内联）。 */
        private val HEAD_SEPARATOR = "\r\n\r\n".toByteArray(Charsets.US_ASCII)

        private val CONTENT_LENGTH_REGEX = Regex("Content-Length:\\s*(\\d+)", RegexOption.IGNORE_CASE)

        private val CSEQ_REGEX = Regex("CSeq:\\s*(\\d+)", RegexOption.IGNORE_CASE)

        /** 解析 RTSP 报文头：首行 + Content-Length（两条重组路径共用）。 */
        fun parseRtspHead(headText: String): Pair<String, Int> {
            val contentLength =
                CONTENT_LENGTH_REGEX
                    .find(headText)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull() ?: 0
            val firstLine = headText.lineSequence().firstOrNull() ?: ""
            return firstLine to contentLength
        }

        fun indexOf(
            source: ByteArray,
            target: ByteArray,
        ): Int {
            outer@ for (index in 0..source.size - target.size) {
                for (offset in target.indices) {
                    if (source[index + offset] != target[offset]) continue@outer
                }
                return index
            }
            return -1
        }

        /** 从 0x6802 AccessoryHIDReport 的 TLV 参数中提取真实 HID 报告字节（param id=1 优先）。 */
        internal fun extractIapHidReport(params: List<Iap2Csm.Param>): ByteArray? =
            params.firstOrNull { it.id == 1 && it.value.isNotEmpty() }?.value
                ?: params.lastOrNull { it.id != 0 && it.value.size in 1..8 }?.value
                ?: params.lastOrNull { it.value.size in 1..8 }?.value

        /**
         * 构造 Events 反向通道的 RTSP 200 OK 应答字节。
         * 当 [body] 非空时（例如 `changeModes` 的 `{status:0, params:...}` bplist 授权体）
         * 附带 `Content-Type` 与真实 `Content-Length` 并紧接正文。
         */
        internal fun buildEventResponseBytes(
            cseq: String?,
            body: ByteArray = ByteArray(0),
            contentType: String? = null,
        ): ByteArray {
            val head =
                buildString {
                    append("RTSP/1.0 200 OK\r\n")
                    if (body.isNotEmpty() && !contentType.isNullOrBlank()) {
                        append("Content-Type: $contentType\r\n")
                    }
                    append("Content-Length: ${body.size}\r\n")
                    if (cseq != null) append("CSeq: $cseq\r\n")
                    append("\r\n")
                }.toByteArray(Charsets.US_ASCII)
            return if (body.isEmpty()) head else head + body
        }
    }

    /**
     * SETUP：协商主音频流（支持 type=102 AAC-LC 与 type=100 PCM）。
     *
     * 对齐 catplay 发送端字段：
     * - 绑定手机本地反向 RTCP `controlPort` 并在 SETUP 中声明；
     * - 声明 `input=false`、`supportsRTPPacketRedundancy=false`、`spf`（AAC=1024 / PCM=352）；
     * - 延迟按 `max(车机声明, 250ms)` 保护，防止 Wi-Fi 抖动导致欠载。
     */
    fun runAudioStream(
        sharedSecret: ByteArray,
        requestedProfile: AudioProfile? = null,
    ): AudioStreamInfo? {
        val profile = requestedProfile ?: audioCandidates().first()
        val isB233 = isBuickE5Receiver()
        val modernTiming = BuickAudioTimingPolicy.useModernSenderTiming(isB233, profile)
        log(
            "AIRPLAY: 音频协商 → ${profile.label} b233=$isB233 modernTiming=$modernTiming",
        )
        val connectionId = (SecureRandom().nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)

        closeReverseAudioControlPort()
        var reverseControl: AudioReverseControlPort? = null
        var localControlPort = 0
        if (profile.codec == AudioCodec.AAC_LC) {
            val physicalWifi = activeWifiNetwork
            val udpBinder: ((java.net.DatagramSocket) -> Unit)? =
                physicalWifi?.let { network -> { udp -> network.bindSocket(udp) } }
            val created =
                AudioReverseControlPort(
                    bindNetwork = udpBinder,
                    sourceAddress = sessionLocalAddress(),
                    requireSource = physicalWifi != null,
                    log = log,
                )
            val boundPort = created.start()
            if (boundPort > 0) {
                reverseAudioControlPort = created
                reverseControl = created
                localControlPort = boundPort
            } else {
                created.close()
            }
        }

        val streamDict =
            linkedMapOf<String, Any?>(
                "type" to profile.streamType,
                "streamConnectionID" to connectionId,
                "audioFormat" to profile.formatBit,
                "audioType" to profile.audioType,
                "audioLatencyMs" to profile.latencyMs,
                "input" to false,
                "supportsRTPPacketRedundancy" to false,
                // PCM(type=100) 对齐 B233 T85/T88 已验证有声形态（false + 无手机 controlPort）；
                // 现代 AAC-LC(type=102) 保持高精度时间戳与反向 controlPort。
                "supportsHighAccuracyTimestamps" to modernTiming,
                "spf" to profile.spf.toLong(),
            ).apply {
                if (localControlPort > 0) {
                    put("controlPort", localControlPort.toLong())
                }
            }
        val body = BinaryPlist.encode(linkedMapOf("streams" to listOf(streamDict)))
        val host = endpoint.ipAddresses.firstOrNull() ?: "receiver"
        val startedAt = SystemClock.uptimeMillis()
        val (statusLine, responseBody) =
            try {
                request(
                    "SETUP",
                    "rtsp://$host:${endpoint.airPlayPort}/",
                    body,
                    timeoutMillis = 8_000,
                    contentType = "application/x-apple-binary-plist",
                )
            } catch (error: IOException) {
                closeReverseAudioControlPort()
                log("AIRPLAY: 音频流协商失败（${profile.label}）- ${error.message}")
                return null
            }
        log("AIRPLAY: 音频 SETUP 往返 ${SystemClock.uptimeMillis() - startedAt}ms [$statusLine] (${profile.label})")
        if (!statusLine.contains("200")) {
            closeReverseAudioControlPort()
            log("AIRPLAY: 音频流协商应答 [$statusLine] (${profile.label})")
            return null
        }
        val root =
            try {
                BinaryPlist.parse(responseBody) as? Map<*, *>
            } catch (error: IllegalArgumentException) {
                null
            } ?: run {
                closeReverseAudioControlPort()
                log("AIRPLAY: 音频流协商应答解析失败")
                return null
            }
        val streams =
            root["streams"] as? List<*> ?: run {
                closeReverseAudioControlPort()
                log("AIRPLAY: 音频流协商应答缺少 streams")
                return null
            }
        val audio =
            streams.firstOrNull { entry ->
                ((entry as? Map<*, *>)?.get("type") as? Long) == profile.streamType
            } as? Map<*, *> ?: run {
                closeReverseAudioControlPort()
                log("AIRPLAY: 音频流被拒绝（targetType=${profile.streamType} streams=$streams）")
                return null
            }
        val dataPort = portOf(audio["dataPort"])
        if (dataPort == 0) {
            closeReverseAudioControlPort()
            log("AIRPLAY: 音频流未返回 dataPort（$audio）")
            return null
        }
        val streamKey =
            AirPlayCrypto.hkdfSha512(
                sharedSecret,
                "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
                "DataStream-Output-Encryption-Key".toByteArray(Charsets.US_ASCII),
            )
        val remoteControlPort = portOf(audio["controlPort"])
        log(
            "AIRPLAY: ✓ 音频流协商成功（${profile.label}）" +
                "dataPort=$dataPort remoteControlPort=$remoteControlPort localControlPort=$localControlPort " +
                "connId=$connectionId 全字段=$audio",
        )
        return AudioStreamInfo(
            streamConnectionId = connectionId,
            dataPort = dataPort,
            controlPort = remoteControlPort,
            streamKey = streamKey,
            sampleRate = profile.sampleRate,
            profile = profile,
            reverseControlPort = if (localControlPort > 0) reverseControl else null,
            isBuickB233 = isB233,
        )
    }

    /** 仅撤回单个音频流（带非空 streams 数组，绝不拆除主屏视频会话）。 */
    fun teardownAudioStream(streamType: Long): Boolean {
        if (!isSessionAlive()) return false
        val body =
            BinaryPlist.encode(
                linkedMapOf<String, Any?>(
                    "streams" to listOf(linkedMapOf<String, Any?>("type" to streamType)),
                ),
            )
        return try {
            val (statusLine, _) =
                request(
                    "TEARDOWN",
                    "/",
                    body,
                    timeoutMillis = 3_000,
                    contentType = "application/x-apple-binary-plist",
                )
            val ok = statusLine.contains("200")
            log("AIRPLAY: 音频单流 TEARDOWN type=$streamType -> [$statusLine] ok=$ok")
            ok
        } catch (error: IOException) {
            log("AIRPLAY: 音频单流 TEARDOWN 不可用 - ${error.message}")
            false
        }
    }

    /**
     * 按车机 `/info` 的 `audioFormats` / `audioLatencies` 生成有序候选音频档位：
     * - B233 等声明了 `type=102 / media / AAC-LC 48k` 的现代车机优先 102/AAC-LC，随后 100/PCM 兜底；
     * - 延迟统一钳制下限 [AUDIO_LATENCY_FALLBACK_MS]（250ms）。
     */
    fun audioCandidates(): List<AudioProfile> {
        val baseline =
            listOf(
                AudioProfile(
                    audioType = AUDIO_TYPE_MEDIA,
                    formatBit = AUDIO_FORMAT_PCM_48K_STEREO,
                    sampleRate = 48_000,
                    latencyMs = AUDIO_LATENCY_FALLBACK_MS,
                    streamType = AUDIO_STREAM_TYPE,
                    codec = AudioCodec.PCM,
                ),
            )
        val info = negotiatedInfo ?: return baseline
        val declared =
            (info["audioFormats"] as? List<*>)
                ?.mapNotNull { it as? Map<*, *> }
                .orEmpty()
        if (declared.isEmpty()) return baseline

        val aac = mutableListOf<AudioProfile>()
        val aacOptions =
            listOf(
                Triple(AUDIO_STREAM_TYPE_MAIN_HIGH, AUDIO_FORMAT_AAC_48K_STEREO, 48_000),
                Triple(AUDIO_STREAM_TYPE_MAIN_HIGH, AUDIO_FORMAT_AAC_44K_STEREO, 44_100),
                Triple(AUDIO_STREAM_TYPE, AUDIO_FORMAT_AAC_48K_STEREO, 48_000),
                Triple(AUDIO_STREAM_TYPE, AUDIO_FORMAT_AAC_44K_STEREO, 44_100),
            )
        aacOptions.forEach { (streamType, bit, rate) ->
            declared
                .filter { ((it["type"] as? Number)?.toLong()) == streamType }
                .forEach { channel ->
                    val output = (channel["audioOutputFormats"] as? Number)?.toLong() ?: 0L
                    if ((output and bit) == 0L) return@forEach
                    val audioType = (channel["audioType"] as? String)?.lowercase() ?: return@forEach
                    if (audioType != AUDIO_TYPE_MEDIA) return@forEach
                    aac +=
                        AudioProfile(
                            audioType = audioType,
                            formatBit = bit,
                            sampleRate = rate,
                            latencyMs = audioLatencyFor(info, audioType, streamType),
                            streamType = streamType,
                            codec = AudioCodec.AAC_LC,
                        )
                }
        }

        val pcmFormats = declared.filter { ((it["type"] as? Number)?.toLong()) == AUDIO_STREAM_TYPE }
        val mediaPool =
            pcmFormats.filter { channel ->
                val type = (channel["audioType"] as? String)?.lowercase()
                type == AUDIO_TYPE_MEDIA || type == "compatibility" || type == "default"
            }.ifEmpty { pcmFormats }
        val pcm = mutableListOf<AudioProfile>()
        listOf(AUDIO_FORMAT_PCM_48K_STEREO to 48_000, AUDIO_FORMAT_PCM_44K_STEREO to 44_100).forEach { (bit, rate) ->
            mediaPool.forEach { channel ->
                val output = (channel["audioOutputFormats"] as? Number)?.toLong() ?: 0L
                if ((output and bit) == 0L) return@forEach
                val type = (channel["audioType"] as? String)?.lowercase() ?: return@forEach
                pcm +=
                    AudioProfile(
                        audioType = type,
                        formatBit = bit,
                        sampleRate = rate,
                        latencyMs = audioLatencyFor(info, type, AUDIO_STREAM_TYPE),
                        streamType = AUDIO_STREAM_TYPE,
                        codec = AudioCodec.PCM,
                    )
            }
        }
        val pcmOrdered =
            pcm.sortedBy {
                when (it.audioType) {
                    AUDIO_TYPE_MEDIA -> 0
                    "compatibility" -> 1
                    else -> 2
                }
            }
        val ordered =
            BuickAudioTimingPolicy.orderCandidates(
                isBuickB233 = isBuickE5Receiver(),
                aac = aac,
                pcm = pcmOrdered,
            )
        if (ordered.isEmpty()) {
            log("AIRPLAY: 车机未声明可用的 AAC-LC/PCM 立体声档位（共 ${declared.size} 档）→ 回退协议基线")
            return baseline
        }
        log("AIRPLAY: 音频候选=${ordered.map { it.label }}")
        return ordered
    }

    private fun audioLatencyFor(
        info: Map<*, *>,
        audioType: String,
        streamType: Long,
    ): Long {
        val declaredMs =
            (info["audioLatencies"] as? List<*>)
                ?.mapNotNull { it as? Map<*, *> }
                ?.firstOrNull {
                    ((it["type"] as? Number)?.toLong()) == streamType &&
                        (it["audioType"] as? String)?.lowercase() == audioType
                }?.let { (it["outputLatencyMicros"] as? Number)?.toLong() }
                ?.takeIf { it > 0 }
                ?.let { it / 1000 }
        return declaredMs?.coerceAtLeast(AUDIO_LATENCY_FALLBACK_MS) ?: AUDIO_LATENCY_FALLBACK_MS
    }

    /**
     * SETUP #2：协商主屏视频流（type 110）。streamConnectionID 由客户端指定，
     * 两端各自按会话加密方式派生流密钥；接收端开 TCP 数据端口并在应答里返回。
     *
     * [sessionKey]：pair-verify 派生的共享密钥；null = 未配对会话（`et=NONE`），
     * 按 catplay 走 AES-128-CTR + 全零会话密钥。
     */
    fun runScreenStream(
        sessionKey: ByteArray?,
        displayUuid: String? = null,
    ): ScreenStreamInfo? {
        // 对照 catplay（真车验证）：streamConnectionID = 随机 u64（+1 保证非零）
        val connectionId = java.security.SecureRandom().nextLong() and Long.MAX_VALUE or 1L
        val body =
            BinaryPlist.encode(
                linkedMapOf(
                    "streams" to
                        listOf(
                            linkedMapOf<String, Any?>(
                                "type" to SCREEN_STREAM_TYPE, // 110 = 主屏（100 是音频，DiPlay 会开 UDP 端口）
                                "streamConnectionID" to connectionId,
                                // 真实 iPhone / catplay 发送端：uuid 与 latencyMs 都必带。
                                // uuid 必须是接收端 /info displays[] 声明的显示屏 UUID（真车会校验；
                                // 随机值曾致 Audi 直接 400 拆会话）。latencyMs=25 为 catplay 实测值。
                                "uuid" to (
                                    displayUuid ?: java.util.UUID
                                        .randomUUID()
                                        .toString()
                                ),
                                "latencyMs" to SCREEN_LATENCY_MS,
                            ),
                        ),
                ),
            )
        log("AIRPLAY: screen SETUP start type=$SCREEN_STREAM_TYPE uuidPresent=${displayUuid != null} ${timingServer.diagnostic()}")
        // 请求路径与 catplay 完全一致：流 SETUP 走 "/"（初始 SETUP 走 "/setup"）。
        // 部分接收端（Audi 固件）对路径敏感，路径不符会整包 400。
        val (statusLine, responseBody) =
            try {
                request(
                    "SETUP",
                    "/",
                    body,
                    contentType = "application/x-apple-binary-plist",
                )
            } catch (error: IOException) {
                log("AIRPLAY: 流协商失败 - ${error.message}; ${timingServer.diagnostic()}")
                return null
            }
        if (!statusLine.contains("200")) {
            log(
                "AIRPLAY: 流协商应答 [$statusLine]（响应头：${lastResponseHeadOfRequest()}） " +
                    "type=$SCREEN_STREAM_TYPE uuidPresent=${displayUuid != null} ${timingServer.diagnostic()}",
            )
            return null
        }
        val root =
            try {
                BinaryPlist.parse(responseBody) as? Map<*, *>
            } catch (error: IllegalArgumentException) {
                null
            } ?: run {
                log("AIRPLAY: 流协商应答解析失败")
                return null
            }
        val streams =
            root["streams"] as? List<*> ?: run {
                log("AIRPLAY: 流协商应答缺少 streams")
                return null
            }
        val screen = streams.firstOrNull() as? Map<*, *>
        val dataPort = portOf(screen?.get("dataPort"))
        if (screen == null || dataPort == 0) {
            log("AIRPLAY: 主屏流被拒绝（streams=$streams）")
            return null
        }
        val cipher =
            if (sessionKey != null) {
                StreamFrameCipher.ChaCha(AirPlayStreamKeys.chachaStreamKey(sessionKey, connectionId))
            } else {
                val (key, iv) = AirPlayStreamKeys.aesStreamKeys(AirPlayStreamKeys.ZERO_SESSION_KEY, connectionId)
                StreamFrameCipher.AesCtr(key, iv)
            }
        activeScreenConnectionId = connectionId
        log(
            "AIRPLAY: ✓ 主屏流协商成功 dataPort=$dataPort connId=$connectionId " +
                "加密=${if (cipher is StreamFrameCipher.ChaCha) "ChaCha20" else "AES-128-CTR（未配对会话）"}",
        )
        return ScreenStreamInfo(connectionId, dataPort, cipher)
    }

    /** RECORD：激活会话（接收端 onSessionActive）。路径用相对 `/`（catplay record() 同款）。 */
    fun record(): Boolean =
        try {
            val (statusLine, _) =
                request(
                    "RECORD",
                    "/",
                    BinaryPlist.encode(linkedMapOf<String, Any?>()),
                    contentType = "application/x-apple-binary-plist",
                )
            val ok = statusLine.contains("200")
            log(if (ok) "AIRPLAY: ✓ RECORD 完成——会话已激活" else "AIRPLAY: RECORD 应答 [$statusLine]")
            ok
        } catch (error: IOException) {
            log("AIRPLAY: RECORD 失败 - ${error.message}")
            false
        }

    /**
     * 连接事件通道（接收端在 SETUP 应答的 eventPort 上等我们）。
     *
     * [sessionKey] 非 null 时用 Events 密钥加密（注意方向标签与直觉相反：接收端用
     * Events-Read 读我们的数据）；**null = 未配对会话，通道全程明文**（catplay
     * `EventsServer::unencrypted` 同款，pre-HomeKit 老车机只认这种）。
     * 读取线程把明文按 RTSP 报文重组、解析 plist 命令（如 hidSendReport 触摸）并回调 [onCommand]。
     */
    fun connectEventChannel(
        sessionKey: ByteArray?,
        setup: SetupInfo,
        onCommand: (Map<*, *>) -> Unit = {},
    ) {
        if (setup.eventPort == 0) {
            log("EVENT: SETUP 未提供 eventPort，跳过")
            return
        }
        val generation = backgroundGeneration
        val health = linkHealth
        val host = receiverHost() ?: run {
            health.eventLost()
            log("EVENT: missing receiver host; session=${health.id}")
            return
        }
        var openingSocket: Socket? = null
        try {
            val socket = openCarTcp(resolveAddress(host), setup.eventPort, 5_000)
            openingSocket = socket
            socket.tcpNoDelay = true
            socket.soTimeout = 30_000
            log("EVENT: ✓ 已连接事件通道 $host:${setup.eventPort}（${if (sessionKey != null) "加密" else "明文"}）")
            val cipher =
                sessionKey?.let { secret ->
                    val phoneWriteKey =
                        AirPlayCrypto.hkdfSha512(
                            secret,
                            "Events-Salt".toByteArray(),
                            "Events-Read-Encryption-Key".toByteArray(),
                        )
                    val phoneReadKey =
                        AirPlayCrypto.hkdfSha512(
                            secret,
                            "Events-Salt".toByteArray(),
                            "Events-Write-Encryption-Key".toByteArray(),
                        )
                    ControlCipher(phoneReadKey, phoneWriteKey)
                }
            if (!registerEventCommandChannel(socket, cipher, health, generation)) {
                socket.close()
                return
            }
            openingSocket = null
            Thread({
                val accumulator = RtspAccumulator()
                var pending = ByteArray(0)
                val buffer = ByteArray(8192)
                try {
                    val input = socket.getInputStream()
                    while (generation == backgroundGeneration && eventCommandSocket === socket) {
                        val count =
                            try {
                                input.read(buffer)
                            } catch (_: java.net.SocketTimeoutException) {
                                // 30s 空闲是正常状态（事件通道低频）：仅作唤醒节拍，绝不能退出——
                                // 读取线程退出会被接收端视作事件连接断开并拆除整个会话（含视频/蓝牙）
                                continue
                            }
                        if (count < 0) {
                            log("EVENT: 通道关闭（EOF）")
                            break
                        }
                        pending += buffer.copyOf(count)
                        val plain =
                            if (cipher == null) {
                                val all = pending
                                pending = ByteArray(0)
                                all
                            } else {
                                val decrypted = cipher.decrypt(pending)
                                pending = decrypted.rest
                                decrypted.data
                            }
                        var eventOtherLogged = 0
                        for (message in accumulator.offer(plain)) {
                            val firstLine = message.firstLine
                            // (a) 反向 Events 通道的正常入向消息是车机请求。
                            //     意外收到状态行时只诊断、不回包，避免回应答导致回声。
                            if (firstLine.startsWith("RTSP/") || firstLine.startsWith("HTTP/")) {
                                unexpectedEventResponseCount++
                                if (unexpectedEventResponseCount <= 3) {
                                    log("EVENT T40: unexpected response on reverse Events channel [$firstLine]; expected car-originated POST requests")
                                }
                                continue
                            }
                            // (b) 请求判定：方法 token + "/"-开头路径。畸形行（如 "OK 200 OK"：
                            //     第 2 token 是数字）判为非请求 → 静默丢弃，不回不记
                            val tokens = firstLine.split(" ")
                            val isRequest = tokens.size >= 2 && tokens[1].startsWith("/")
                            if (!isRequest) continue
                            val cseq = CSEQ_REGEX.find(message.head)?.groupValues?.get(1)
                            if (eventCommandSocket !== socket || generation != backgroundGeneration) break
                            if (!firstLine.contains("/command")) {
                                respondEventRequest(socket, cipher, cseq)
                                unknownEventRequests++
                                if (unknownEventRequests <= 10) {
                                    log("EVENT: 未知请求 [$firstLine] body=${message.body.size}B")
                                }
                                continue
                            }
                            val command =
                                try {
                                    BinaryPlist.parse(message.body) as? Map<*, *>
                                } catch (error: Exception) {
                                    // Malformed event payload must never kill the event reader.
                                    log("EVENT: 命令解析异常 - ${error.javaClass.simpleName}: ${error.message}")
                                    null
                                }
                            if (command == null) {
                                respondEventRequest(socket, cipher, cseq)
                                log("EVENT: 命令 plist 解析失败 [$firstLine] body=${message.body.size}B prefix=" + message.body.take(32).joinToString(" ") { "%02x".format(it) })
                                continue
                            }
                            if (command["type"] == "changeModes") {
                                // changeModes 须在同一事件事务内返回含 {status:0, params:...} 的 bplist 授权体
                                val applied = applyInboundChangeModesForReply(command)
                                respondEventRequest(
                                    socket,
                                    cipher,
                                    cseq,
                                    body = applied.replyBody,
                                    contentType = "application/x-apple-binary-plist",
                                )
                                try {
                                    if (eventCommandSocket === socket && generation == backgroundGeneration) {
                                        dispatchPostChangeModes(applied)
                                    }
                                } catch (error: Exception) {
                                    log("EVENT: changeModes 后续处理异常 - ${error.message}")
                                }
                                continue
                            }
                            respondEventRequest(socket, cipher, cseq)
                            try {
                                if (eventCommandSocket === socket && generation == backgroundGeneration) onCommand(command)
                            } catch (error: Exception) {
                                log("EVENT: 命令处理异常 - ${error.message}")
                            }
                        }
                    }
                } catch (error: Exception) {
                    if (generation == backgroundGeneration && eventCommandSocket === socket) {
                        log("EVENT: 读取结束 - ${error.javaClass.simpleName}: ${error.message}")
                    }
                } finally {
                    // Only the owner may change health; close() and replacement are not failures.
                    synchronized(eventCommandLock) {
                        if (eventCommandSocket === socket) {
                            eventCommandSocket = null
                            eventCommandCipher = null
                            if (generation == backgroundGeneration && health === linkHealth) {
                                health.eventLost()
                                log("EVENT: 当前通道异常退出，交互降级；session=${health.id}，不重用加密连接")
                            }
                        }
                    }
                    runCatching { socket.close() }
                }
            }, "event-reader").apply {
                isDaemon = true
                start()
            }
        } catch (error: Exception) {
            runCatching { openingSocket?.close() }
            synchronized(eventCommandLock) {
                if (generation == backgroundGeneration && health === linkHealth && eventCommandSocket == null) {
                    health.eventLost()
                    log("EVENT: 连接失败 session=${health.id} - ${error.javaClass.simpleName}: ${error.message}")
                }
            }
        }
    }

    /** 流式 RTSP 报文重组器：喂入任意分片明文，弹出完整消息（首行 + body）。 */
    private class RtspAccumulator {
        /** 完整报文：首行（分类用）、头部全文（提取 CSeq）、body。 */
        class Message(
            val firstLine: String,
            val head: String,
            val body: ByteArray,
        )

        private var buffer = ByteArray(0)

        fun offer(bytes: ByteArray): List<Message> {
            if (bytes.isEmpty()) return emptyList()
            buffer += bytes
            val messages = ArrayList<Message>()
            while (true) {
                val index = indexOf(buffer, HEAD_SEPARATOR)
                if (index < 0) break
                val headText = String(buffer, 0, index, Charsets.ISO_8859_1)
                val (firstLine, contentLength) = parseRtspHead(headText)
                val bodyStart = index + HEAD_SEPARATOR.size
                if (buffer.size - bodyStart < contentLength) break
                messages +=
                    Message(
                        firstLine,
                        headText,
                        buffer.copyOfRange(bodyStart, bodyStart + contentLength),
                    )
                buffer = buffer.copyOfRange(bodyStart + contentLength, buffer.size)
            }
            return messages
        }
    }

    /**
     * `GET /info`（catplay `AirPlayRtspClient::info` 同款）：
     * body 是**空的 bplist 字典**（不是零长度），Content-Type 必须是
     * `application/x-apple-binary-plist`。老固件（210.81 时代）对无 body/错
     * Content-Type 的 /info 会回 400/455，后续 SETUP 直接失败。
     */
    private fun requestInfo(timeoutMillis: Int = 10_000): Pair<String, ByteArray> =
        request(
            "GET",
            "/info",
            BinaryPlist.encode(linkedMapOf<String, Any?>()),
            timeoutMillis,
            contentType = "application/x-apple-binary-plist",
        )

    // ---- RTSP 请求 ----

    private fun ensureConnected(timeoutMillis: Int = 5_000): Boolean {
        if (socket?.isConnected == true && socket?.isClosed == false) return true
        // 快照端点与代数：连接期间主控可能换端点（0x4301 晚到），
        // 若用旧地址建好连接再被请求，会一直连错机器到本轮超时。
        val target = endpoint
        val generation = endpointGeneration
        val candidates = EndpointHosts.candidates(target.ipAddresses)
        if (candidates.isEmpty()) {
            log("AIRPLAY: 0x4301/ mDNS 未提供可用地址，无法连接")
            return false
        }
        if (target.airPlayPort <= 0) {
            log("AIRPLAY: 端口未知（${target.airPlayPort}），无法连接")
            return false
        }
        val failures = ArrayList<String>(candidates.size)
        for (host in candidates) {
            val address =
                try {
                    resolveAddress(host)
                } catch (error: Exception) {
                    failures += "$host（解析失败：${error.message}）"
                    continue
                }
            try {
                val newSocket = openCarTcp(address, target.airPlayPort, timeoutMillis)
                if (generation != endpointGeneration) {
                    // 连接途中端点已更新：丢弃这条旧连接，下一轮按新地址重连
                    runCatching { newSocket.close() }
                    return false
                }
                // 读由独立读线程负责（阻塞等数据），请求超时由待响应表的 poll 控制；
                // 这里若留 soTimeout，读线程会周期性收到 SocketTimeoutException 而退出
                newSocket.soTimeout = 0
                socket = newSocket
                activeAddress = address
                activeHost = addressLiteral(address)
                log("AIRPLAY: TCP 已连通 $activeHost:${target.airPlayPort}（本机 ${newSocket.localAddress.hostAddress}）")
                runCatching { logControlRoute(newSocket) }
                return true
            } catch (error: IOException) {
                failures += "$host（${error.message}）"
            }
        }
        log(
            "AIRPLAY: 连接失败 - ${failures.joinToString("；")}\n" +
                "  ↳ 若反复失败：确认手机当前连的是接收端热点 \"${target.ssid}\"，" +
                "而不是家里/公司 WiFi（绑定到的网络不对时到达不了车机网段）",
        )
        return false
    }

    /**
     * 解析连接地址。IPv6 link-local 必须带 scope（`%wlan0`）才能被 Java 使用：
     * mDNS 返回的通常是带 scope 的地址，而 0x4301 里的 `fe80::…` 不带——这里补上
     * 当前 WiFi 接口，否则 `connect` 会报 Network is unreachable。
     */
    private fun resolveAddress(host: String): InetAddress {
        val address = InetAddress.getByName(host)
        if (address is Inet6Address && address.isLinkLocalAddress && address.scopeId == 0) {
            val zone = host.substringAfter('%', "").takeIf { it.isNotEmpty() }
            val iface = zone?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() } ?: wifiInterface()
            if (iface != null) {
                return Inet6Address.getByAddress(null, address.address, iface)
            }
        }
        return address
    }

    /** 找承载车机热点流量的接口（IPv6 link-local scope 用）。 */
    private fun wifiInterface(): NetworkInterface? {
        val wifi = activeWifiNetwork
        val cm = context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val boundIfaceName = wifi?.let { runCatching { cm?.getLinkProperties(it)?.interfaceName }.getOrNull() }
        if (!boundIfaceName.isNullOrBlank()) {
            runCatching { NetworkInterface.getByName(boundIfaceName) }.getOrNull()?.let { return it }
        }
        val candidates =
            runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            }.getOrDefault(emptyList())
        return candidates.firstOrNull { nic ->
            nic.isUp &&
                !nic.isLoopback &&
                (nic.name.startsWith("wlan") || nic.name.startsWith("ap") || nic.name.startsWith("eth"))
        } ?: candidates.firstOrNull { nic -> nic.isUp && !nic.isLoopback }
    }

    /**
     * 地址文本：IPv6 链路本地必须带 scope 才能被后续 `InetAddress.getByName` 使用。
     * 统一输出**数字 scope id**（`fe80::1%3`）——接口名形式在不同 ROM 上的解析支持不一致。
     */
    private fun addressLiteral(address: InetAddress): String {
        val text = address.hostAddress ?: return address.toString()
        if (address is Inet6Address && address.scopeId != 0) {
            return "${text.substringBefore('%')}%${address.scopeId}"
        }
        return text
    }

    private fun post(
        path: String,
        body: ByteArray,
    ): ByteArray {
        val (statusLine, responseBody) = request("POST", path, body)
        if (!statusLine.contains("200")) {
            throw IOException("POST $path 应答 [$statusLine]")
        }
        return responseBody
    }

    /**
     * 配对请求（pair-setup / pair-verify）：Apple 客户端与 catplay PairingHelperTx 同款头。
     * carplay 真车实测（catplay TX 方向工作于真实车机）：
     *  - Content-Type: application/pairing+tlv8
     *  - X-Apple-HKP: 2（HomeKit 配对 v2，Apple 客户端的标识头）
     *  - X-Apple-PD: 1（Pair-Derive，pair-verify 专用）
     * 2026-10-11：此前发默认 application/octet-stream 且无这两个头，奥迪对
     * pair-setup/pair-verify 全部回 403（HTTP 层拒绝，未进入 TLV 解析）。
     */
    private fun postPairing(
        path: String,
        body: ByteArray,
    ): ByteArray {
        val extra =
            buildList {
                add("X-Apple-HKP" to "2")
                if (path.endsWith("pair-verify")) add("X-Apple-PD" to "1")
            }
        val (statusLine, responseBody) =
            request(
                "POST",
                path,
                body,
                contentType = "application/pairing+tlv8",
                extraHeaders = extra,
            )
        // 诊断（真车 403 排查）：请求长度 + 应答状态行/长度/头部字节
        val headHex = responseBody.take(16).joinToString(" ") { "%02x".format(it) }
        log(
            "AIRPLAY: $path req=${body.size}B -> [$statusLine] resp=${responseBody.size}B" +
                if (responseBody.isNotEmpty()) " head=[$headHex]" else "",
        )
        if (!statusLine.contains("200")) {
            throw IOException("POST $path 应答 [$statusLine]")
        }
        return responseBody
    }

    private fun request(
        method: String,
        path: String,
        body: ByteArray,
        timeoutMillis: Int = 10_000,
        contentType: String = "application/octet-stream",
        extraHeaders: List<Pair<String, String>> = emptyList(),
    ): Pair<String, ByteArray> {
        val client = socket ?: throw IOException("未连接")
        val startedAt = SystemClock.uptimeMillis()
        val health = linkHealth
        val feedbackBefore = health.snapshot().feedbackSent
        startReader(client)
        val queue = java.util.concurrent.LinkedBlockingQueue<Pair<String, ByteArray>>(1)
        val cseq: Int
        synchronized(rtspWriteLock) {
            cseq = ++cSeq
            // 先登记再写：响应可能在 write 返回前就到达
            pendingResponses[cseq] = queue
            try {
                val head =
                    "$method $path RTSP/1.0\r\n" +
                        "CSeq: $cseq\r\n" +
                        "User-Agent: AirPlay/$SENDER_SOURCE_VERSION\r\n" +
                        "Content-Type: $contentType\r\n" +
                        extraHeaders.joinToString("") { "${it.first}: ${it.second}\r\n" } +
                        "Content-Length: ${body.size}\r\n" +
                        "\r\n"
                val plaintext = head.toByteArray(Charsets.US_ASCII) + body
                val encryption = cipher
                val wire =
                    if (encryption != null) {
                        synchronized(encryption) { encryption.encrypt(plaintext) }
                    } else {
                        plaintext
                    }
                val output = client.getOutputStream()
                output.write(wire)
                output.flush()
                if (method == "POST" && path == "/feedback") health.feedbackSent(SystemClock.uptimeMillis())
            } catch (error: Throwable) {
                pendingResponses.remove(cseq)
                throw error
            }
        }
        val response =
            try {
                queue.poll(timeoutMillis.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
                    ?: throw IOException("RTSP 超时（${timeoutMillis}ms，CSeq=$cseq $method $path）")
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("RTSP 被中断（CSeq=$cseq $method $path）")
            } finally {
                pendingResponses.remove(cseq)
            }
        if (response.first == RTSP_CLOSED_MARK) {
            throw IOException("控制通道已关闭（CSeq=$cseq $method $path）")
        }
        val elapsed = SystemClock.uptimeMillis() - startedAt
        if (elapsed > 1_500) {
            val state = health.snapshot()
            log(
                "AIRPLAY: 慢应答 ${elapsed}ms（$method $path，CSeq=$cseq） " +
                    "session=${health.id} feedbackSentDelta=${state.feedbackSent - feedbackBefore} " +
                    "lastGapMs=${state.lastGapMs} failures=${state.feedbackFailures} running=${state.feedbackRunning}",
            )
        }
        lastRequestCSeq.set(cseq)
        return response
    }

    /**
     * 控制通道读线程：统一收包、解密、按 CSeq 把响应派发给对应请求。
     *
     * 为什么必须异步（2026-10-17 实测根因）：奥迪的音频 SETUP 应答要 ~2.7s，此前
     * 「一条连接一把锁 + 同步读响应」会让 feedback 心跳在这段时间完全停摆；车机对
     * feedback 有 ~3s 看门狗——音频 SETUP 期间断供即 reset 事件通道并拆掉整轮会话
     * （日志特征：feedback #1 与 #2 间隔 2.7s、随后 `EVENT: 读取结束 - Connection reset`）。
     * 改为异步后任何长请求都不再阻塞心跳。
     */

    /**
     * 读线程按「加密是否已启用」切分缓冲区：
     * cipher 从 null 变为非 null 的那一刻（pair-verify 完成），此前的明文残渣必须丢弃——
     * 若把明文尾巴拼进密文帧解析，ChaCha 帧边界会错位、后续所有应答都解不出来。
     */
    private fun readLoop(
        client: Socket,
        generation: Int,
    ) {
        var cipherPending = ByteArray(0)
        var buffer = ByteArray(0)
        var encryptedMode = false
        try {
            val input = client.getInputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val count = input.read(chunk)
                if (count < 0) break
                val encryption = cipher
                if (encryption != null && !encryptedMode) {
                    // 切换点：清掉明文侧残留，之后一律走帧解密
                    encryptedMode = true
                    cipherPending = ByteArray(0)
                }
                val data =
                    if (encryption == null) {
                        chunk.copyOf(count)
                    } else {
                        cipherPending += chunk.copyOf(count)
                        val decrypted =
                            try {
                                synchronized(encryption) { encryption.decrypt(cipherPending) }
                            } catch (error: Exception) {
                                log("AIRPLAY: 控制通道解密失败 - ${error.message}")
                                break
                            }
                        cipherPending = decrypted.rest
                        decrypted.data
                    }
                if (data.isEmpty()) continue
                buffer += data
                while (true) {
                    val parsed = parseRtspMessage(buffer) ?: break
                    buffer = parsed.rest
                    dispatchResponse(parsed.statusLine, parsed.body, parsed.head)
                }
            }
        } catch (_: IOException) {
        } finally {
            // 只由「当前」读线程清账：重连会换 socket 与新读线程，旧线程不得误伤新会话
            if (generation == readerGeneration) {
                failAllPending("控制通道读线程结束")
            }
        }
    }

    /** 控制通道报文（CSeq 派发用；head 供诊断与请求/应答分类）。 */
    private class RtspMessage(
        val statusLine: String,
        val body: ByteArray,
        val head: String,
    ) {
        val cseq: Int? get() =
            CSEQ_REGEX
                .find(head)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()

        /** 车机主动发来的请求（首行是 `METHOD /path RTSP/1.0`）；应答首行是 `RTSP/1.0 200 OK`。 */
        val isRequest: Boolean
            get() {
                val tokens = statusLine.split(" ")
                return tokens.size >= 2 && tokens[1].startsWith("/")
            }
    }

    private fun dispatchResponse(
        statusLine: String,
        body: ByteArray,
        head: String,
    ) {
        val message = RtspMessage(statusLine, body, head)
        message.cseq?.let { responseHeads[it] = head }
        val queue = message.cseq?.let { pendingResponses[it] }
        if (queue != null) {
            queue.offer(message.statusLine to message.body)
            return
        }
        // 无匹配：车机可能在控制通道上发自己的请求（须回 200 否则它会拆通道）。
        // 仅节流留痕，不静默丢弃——此前同步实现会把它错当成前一个请求的应答。
        unmatchedMessages++
        if (unmatchedMessages <= 5) {
            log(
                "AIRPLAY: 控制通道无匹配报文（#$unmatchedMessages）" +
                    "[$statusLine] cseq=${message.cseq} request=${message.isRequest} body=${body.size}B",
            )
        }
        if (message.isRequest) {
            // 复用请求 CSeq 回空应答（与事件通道同一约定）
            runCatching {
                val payload =
                    "RTSP/1.0 200 OK\r\nContent-Length: 0\r\n" +
                        (message.cseq?.let { "CSeq: $it\r\n" } ?: "") + "\r\n"
                val encryption = cipher
                synchronized(rtspWriteLock) {
                    val out = socket?.getOutputStream() ?: return@runCatching
                    out.write(
                        if (encryption != null) {
                            synchronized(encryption) { encryption.encrypt(payload.toByteArray(Charsets.US_ASCII)) }
                        } else {
                            payload.toByteArray(Charsets.US_ASCII)
                        },
                    )
                    out.flush()
                }
            }
        }
    }

    /** 无匹配报文计数（节流日志用）。 */
    private var unmatchedMessages = 0

    private fun failAllPending(reason: String) {
        val waiting = pendingResponses.values.toList()
        pendingResponses.clear()
        if (waiting.isEmpty()) return
        log("AIRPLAY: $reason——唤醒 ${waiting.size} 个待响应请求")
        waiting.forEach { it.offer(RTSP_CLOSED_MARK to ByteArray(0)) }
    }

    private fun startReader(client: Socket) {
        val previous: Socket?
        synchronized(rtspWriteLock) {
            if (readerSocket === client && readerThread?.isAlive == true) return
            previous = readerSocket
            readerSocket = client
            val generation = ++readerGeneration
            readerThread =
                Thread({ readLoop(client, generation) }, "airplay-rtsp-reader").apply {
                    isDaemon = true
                    start()
                }
        }
        // 旧 socket 由本线程持有其输入流：必须关掉（会抛 SocketException 让旧读线程退出），
        // 否则两个读线程可能阻塞在同一连接上抢包——异步派发后这会导致响应错投
        if (previous != null && previous !== client) {
            runCatching { previous.close() }
        }
    }

    /** 待响应的 CSeq → 响应队列（异步派发；feedback 不再被长请求饿死）。 */
    private val pendingResponses =
        java.util.concurrent.ConcurrentHashMap<Int, java.util.concurrent.LinkedBlockingQueue<Pair<String, ByteArray>>>()

    /** 写侧串行：CSeq 分配 + 加密器写计数 + socket 写必须原子（读侧在独立线程）。 */
    private val rtspWriteLock = Any()

    private var readerThread: Thread? = null
    private var readerSocket: Socket? = null

    /** 读线程代次：重连后旧线程不得清理新会话的待响应表。 */
    private var readerGeneration = 0

    /** 最近一次 RTSP 响应头（按 CSeq 存：读线程与请求线程并发，单一字段会错配到别的请求）。 */
    private val responseHeads = java.util.concurrent.ConcurrentHashMap<Int, String>()

    /** 本线程最近一次 request() 的 CSeq（诊断取响应头用；ThreadLocal 避免并发错配）。 */
    private val lastRequestCSeq = ThreadLocal<Int>()

    /** 取本线程最近一次请求的响应头（诊断用；读不到返回空串）。 */
    private fun lastResponseHeadOfRequest(): String =
        lastRequestCSeq
            .get()
            ?.let { responseHeads[it] }
            ?.replace("\r\n", " | ")
            .orEmpty()

    /** 解析结果（报文 + 未消费的剩余字节）。 */
    private class ParsedRtsp(
        val statusLine: String,
        val body: ByteArray,
        val head: String,
        val rest: ByteArray,
    )

    /**
     * 从缓冲区切出完整报文（头 + Content-Length body）。
     * 只在控制通道读线程里调用（缓冲区是该线程的局部状态，无跨线程共享）。
     */
    private fun parseRtspMessage(buffer: ByteArray): ParsedRtsp? {
        val separatorIndex = indexOf(buffer, HEAD_SEPARATOR)
        if (separatorIndex < 0) return null
        val headText = String(buffer, 0, separatorIndex, Charsets.ISO_8859_1)
        val (statusLine, contentLength) = parseRtspHead(headText)
        val bodyStart = separatorIndex + HEAD_SEPARATOR.size
        if (buffer.size - bodyStart < contentLength) return null
        val responseBody = buffer.copyOfRange(bodyStart, bodyStart + contentLength)
        val rest =
            if (buffer.size > bodyStart + contentLength) {
                buffer.copyOfRange(bodyStart + contentLength, buffer.size)
            } else {
                ByteArray(0)
            }
        return ParsedRtsp(statusLine, responseBody, headText, rest)
    }

    // ---- 身份持久化 ----

    private fun loadOrCreateIdentity(): ControllerIdentity {
        val preferences = context?.getSharedPreferences("airplay_identity", Context.MODE_PRIVATE)
        val storedId = preferences?.getString("pairingId", null)
        val storedPrivate = preferences?.getString("privateKey", null)
        if (storedId != null && storedPrivate != null) {
            val privateKey = Base64.getDecoder().decode(storedPrivate)
            val publicKey = AirPlayCrypto.ed25519PublicKey(privateKey)
            return ControllerIdentity(storedId, privateKey, publicKey)
        }
        val keyPair = AirPlayCrypto.ed25519Generate()
        val pairingId = UUID.randomUUID().toString()
        preferences
            ?.edit()
            ?.putString("pairingId", pairingId)
            ?.putString("privateKey", Base64.getEncoder().encodeToString(keyPair.privateKey))
            ?.apply()
        return ControllerIdentity(pairingId, keyPair.privateKey, keyPair.publicKey)
    }

    // ---- 工具 ----

    /**
     * 接收端地址（事件通道 / iAP 隧道 / 视频 / 音频共用）。
     *
     * 优先用**配对时真正连通**的那个地址：多地址端点里 IPv4 可能不可达（奥迪热点
     * 常只给链路本地 IPv6），其它通道若各自回头挑 IPv4 就会「控制通道通了、视频通不了」。
     */
    private fun receiverHost(): String? = activeHost ?: EndpointHosts.candidates(endpoint.ipAddresses).firstOrNull()

    /**
     * 会话级 SETUP 自报的 deviceID（接收端用于识别「这是哪台 iPhone」）。
     *
     * 必须是本机真实蓝牙 MAC：WinPlay 2026-10-19 实测按用户选中的 iPhone 蓝牙
     * 地址过滤，占位/假值一律 403；Audi MIB3 与 DiPlay 不校验，所以旧写死值
     * 一直没暴露问题。BT 阶段必然已解析并缓存（0x4300/0x4E0E 也依赖它），
     * 这里优先读缓存避免再起 shell；缓存缺失才走一次阻塞解析。
     */
    private fun setupDeviceId(): String {
        val applicationContext = context ?: return DeviceIdentity.PLACEHOLDER_MAC
        // 缓存命中即返回（BT 阶段已解析）；缺失时才允许一次阻塞查询。
        return DeviceIdentity.cachedBluetoothMac()
            ?: DeviceIdentity.bluetoothMac(applicationContext)
    }

    /**
     * 构造会话级 SETUP 报文体（拆出来是为了单测：deviceID 一旦退回写死假值，
     * WinPlay 这类按设备过滤的接收端会直接 403，且现象是 45 秒后才断开）。
     */
    internal fun buildSessionSetupBody(
        deviceId: String,
        timingPort: Int,
        /** false = 未配对/未加密会话：必须显式带 `et=NONE`（catplay do_initial_setup 同款）。 */
        encrypted: Boolean = true,
    ): ByteArray {
        val fields =
            linkedMapOf<String, Any?>(
                "deviceID" to deviceId,
                "macAddress" to "aa:bb:cc:dd:ee:ff",
                "name" to "iPhone",
                "model" to "iPhone14,2",
                "osName" to "iPhone OS",
                "osBuildVersion" to "19A404",
                "osVersion" to "15.0.2",
                // iPhone 自己的 AirPlay 版本（catplay 实证值）；此前误用车机的 320.17.7
                "sourceVersion" to SENDER_SOURCE_VERSION,
                "timingPort" to timingPort.toLong(),
                "sessionUUID" to
                    java.util.UUID
                        .randomUUID()
                        .toString()
                        .uppercase(),
                "sessionCorrelationUUID" to
                    java.util.UUID
                        .randomUUID()
                        .toString()
                        .uppercase(),
                "statsCollectionEnabled" to false,
                "updateSessionRequest" to false,
                "keepAliveLowPower" to true,
                "features" to CONTROLLER_FEATURES,
            )
        if (!encrypted) {
            // AirPlayEncryptionType::NONE = 1<<0（catplay 未走 /pair-setup 时的降级值）。
            // 缺这个键时严格接收端可能把会话当成「加密但无密钥」而拒绝。
            fields["et"] = 1L
        }
        return BinaryPlist.encode(fields)
    }

    private fun logInfoSummary(root: Map<*, *>) {
        val features = root["features"] as? Long
        log(
            "AIRPLAY: /info 摘要 name=${root["name"]} model=${root["model"]} " +
                "deviceID=${root["deviceID"]}" +
                if (features != null) " features=0x${features.toString(16)}" else "",
        )
        (root["displays"] as? List<*>)?.forEachIndexed { index, display ->
            if (display is Map<*, *>) {
                log(
                    "AIRPLAY: display[$index] uuid=${display["UUID"]} " +
                        "${display["WidthPhysical"]}x${display["HeightPhysical"]}@${display["RefreshRate"]}Hz",
                )
            }
        }
        // 音频能力逐条打印（整行 /info 的日志会被截断，audioFormats 恰好落在截断处）：
        // 各车机为 type=100 声明的 audioType 档位与位图差异很大，协商依赖这些明细
        (root["audioFormats"] as? List<*>)?.forEachIndexed { index, entry ->
            val format = entry as? Map<*, *> ?: return@forEachIndexed
            val output = (format["audioOutputFormats"] as? Number)?.toLong() ?: 0L
            val input = (format["audioInputFormats"] as? Number)?.toLong() ?: 0L
            log(
                "AIRPLAY: audioFormat[$index] type=${format["type"]} audioType=${format["audioType"]} " +
                    "output=0x${output.toString(16)} input=0x${input.toString(16)}" +
                    "（PCM48k立体声 bit15=${if ((output and (1L shl 15)) != 0L) "✓" else "✗"}）",
            )
        }
        (root["audioLatencies"] as? List<*>)?.forEachIndexed { index, entry ->
            val latency = entry as? Map<*, *> ?: return@forEachIndexed
            log(
                "AIRPLAY: audioLatency[$index] type=${latency["type"]} audioType=${latency["audioType"]} " +
                    "in=${latency["inputLatencyMicros"]} out=${latency["outputLatencyMicros"]}",
            )
        }
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val cleaned = hex.trim()
        if (cleaned.length % 2 != 0) return null
        return try {
            ByteArray(cleaned.length / 2) { index ->
                cleaned.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        } catch (_: NumberFormatException) {
            null
        }
    }
}
