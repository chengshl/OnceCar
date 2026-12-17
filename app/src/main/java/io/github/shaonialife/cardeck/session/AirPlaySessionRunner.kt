package io.github.shaonialife.cardeck.session

import android.content.Context
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import io.github.shaonialife.cardeck.airplay.AirPlayClient
import io.github.shaonialife.cardeck.audio.AudioSender
import io.github.shaonialife.cardeck.audio.BuickAudioTimingPolicy
import io.github.shaonialife.cardeck.buick.BuickInsets
import io.github.shaonialife.cardeck.buick.BuickSafeAreaGeometry
import io.github.shaonialife.cardeck.buick.BuickVehiclePrefs
import io.github.shaonialife.cardeck.buick.BuickViewport
import io.github.shaonialife.cardeck.capture.HiddenDisplaySource
import io.github.shaonialife.cardeck.iap2.BuickB233VirtualPostAuth
import io.github.shaonialife.cardeck.iap2.Iap2MessageIds
import io.github.shaonialife.cardeck.iap2.Iap2SenderSession
import io.github.shaonialife.cardeck.iap2.NowPlayingProgressGate
import io.github.shaonialife.cardeck.input.HidNavigation
import io.github.shaonialife.cardeck.input.TouchReports
import io.github.shaonialife.cardeck.input.TouchRouter
import io.github.shaonialife.cardeck.launcher.settings.AppOrientationCompat
import io.github.shaonialife.cardeck.launcher.settings.DisplayPrefs
import io.github.shaonialife.cardeck.media.MediaSessionsState
import io.github.shaonialife.cardeck.service.CarPlayService
import io.github.shaonialife.cardeck.shizuku.ShizukuGate
import io.github.shaonialife.cardeck.util.Bg
import io.github.shaonialife.cardeck.video.VideoSender

/**
 * 单次投屏会话执行器（强绑 attemptId）：
 * 负责 AirPlay 配对 → SETUP → Events → 主屏视频流 → RECORD → 隐形屏 → 音频流的完整生命周期，
 * 所有状态终结都回调至 [SessionStateMachine]，严禁自行读写蓝牙门闸或 Wi-Fi 绑定标记。
 */
internal class AirPlaySessionRunner(
    private val context: Context,
    private val wifiCoordinator: CarWifiCoordinator,
    private val eventDispatcher: AirPlayEventDispatcher,
    private val log: (String) -> Unit,
    private val detachActiveBtSessions: () -> Unit,
) {
    private val lock = Any()
    private val audioStartInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var activeAttemptId: Long = -1L

    @Volatile
    private var activeDisplayUuid: String? = null

    @Volatile
    var videoSender: VideoSender? = null

    @Volatile
    var audioSender: AudioSender? = null

    @Volatile
    var currentClient: AirPlayClient? = null

    @Volatile
    var currentHiddenSource: HiddenDisplaySource? = null

    @Volatile
    private var screenLifecycle: ScreenStreamLifecycleCoordinator? = null

    @Volatile
    var currentSharedSecret: ByteArray? = null

    @Volatile
    var currentAudioHost: String? = null

    @Volatile
    var activeScalePercent: Int = 100

    @Volatile
    var activeTargetFps: Int = 30

    @Volatile
    var audioEnabledForSession: Boolean = false

    private var nowPlayingListener: (() -> Unit)? = null
    private val nowPlayingProgressGate = NowPlayingProgressGate()
    private var lastEncodedArtIdentity: Int = 0
    private var lastEncodedArtJpeg: ByteArray? = null

    private fun registerNowPlayingRelay(client: AirPlayClient) {
        unregisterNowPlayingRelay()
        val listener: () -> Unit = {
            relayNowPlayingAsync(client)
        }
        synchronized(lock) {
            if (currentClient !== client) return
            nowPlayingListener = listener
            nowPlayingProgressGate.reset()
            lastEncodedArtIdentity = 0
            lastEncodedArtJpeg = null
        }
        MediaSessionsState.addProgressListener(listener)
        relayNowPlayingAsync(client)
    }

    private fun unregisterNowPlayingRelay() {
        val removed =
            synchronized(lock) {
                val prev = nowPlayingListener
                nowPlayingListener = null
                nowPlayingProgressGate.reset()
                lastEncodedArtIdentity = 0
                lastEncodedArtJpeg = null
                prev
            }
        if (removed != null) {
            MediaSessionsState.removeProgressListener(removed)
        }
    }

    private fun relayNowPlayingAsync(client: AirPlayClient) {
        val np = MediaSessionsState.nowPlaying
        val artBitmap = np?.art
        val artIdentity = artBitmap?.let { System.identityHashCode(it) } ?: 0
        val digest =
            if (np == null) {
                "IDLE"
            } else {
                "${np.title.orEmpty()}|${np.artist.orEmpty()}|${np.playing}|${np.durationMs}|${np.pkg.orEmpty()}|$artIdentity"
            }
        val nowElapsedMs = android.os.SystemClock.elapsedRealtime()
        val elapsedMs =
            when {
                np == null -> 0L
                np.durationMs > 0L -> np.displayPositionAt(nowElapsedMs)
                else -> np.positionMs.coerceAtLeast(0L)
            }
        val reason =
            synchronized(lock) {
                if (currentClient !== client) {
                    NowPlayingProgressGate.Reason.NONE
                } else {
                    nowPlayingProgressGate.evaluate(
                        digest = digest,
                        playing = np?.playing == true,
                        positionMs = elapsedMs,
                        nowElapsedMs = nowElapsedMs,
                    )
                }
            }
        if (reason == NowPlayingProgressGate.Reason.NONE) return
        val appName = np?.pkg?.let(BuickB233VirtualPostAuth::displayAppName)
        val verbose = reason != NowPlayingProgressGate.Reason.PERIODIC_PROGRESS
        Bg.run("nowplaying-relay") {
            if (currentClient !== client) return@run
            val jpeg: ByteArray? =
                if (artBitmap == null) {
                    synchronized(lock) {
                        lastEncodedArtIdentity = 0
                        lastEncodedArtJpeg = null
                    }
                    null
                } else {
                    val cached =
                        synchronized(lock) {
                            if (artIdentity == lastEncodedArtIdentity) lastEncodedArtJpeg else null
                        }
                    cached
                        ?: encodeArtworkJpeg(artBitmap)?.also { encoded ->
                            synchronized(lock) {
                                if (currentClient === client) {
                                    lastEncodedArtIdentity = artIdentity
                                    lastEncodedArtJpeg = encoded
                                }
                            }
                        }
                }
            client.updateNowPlaying(
                title = np?.title,
                artist = np?.artist,
                playing = np?.playing == true,
                durationMs = np?.durationMs ?: 0L,
                positionMs = elapsedMs,
                appName = appName,
                bundleId = np?.pkg,
                artworkJpeg = jpeg,
                logVerbose = verbose,
            )
            if (reason == NowPlayingProgressGate.Reason.METADATA_OR_STATE &&
                np?.playing == true &&
                audioEnabledForSession &&
                audioSender?.isRunning == true
            ) {
                client.reclaimAudioFocusIfTaken("媒体恢复播放")
            }
        }
    }

    private fun encodeArtworkJpeg(
        source: Bitmap,
        maxSide: Int = 256,
        quality: Int = 80,
    ): ByteArray? =
        runCatching {
            if (source.isRecycled || source.width <= 0 || source.height <= 0) return null
            val side = maxOf(source.width, source.height)
            val scaled =
                if (side > maxSide) {
                    val scale = maxSide.toFloat() / side.toFloat()
                    val w = (source.width * scale).toInt().coerceAtLeast(1)
                    val h = (source.height * scale).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(source, w, h, true)
                } else {
                    source
                }
            try {
                val out = ByteArrayOutputStream(16 * 1024)
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                val first = out.toByteArray()
                if (first.size <= 32 * 1024) return first
                val smaller = ByteArrayOutputStream(16 * 1024)
                if (!scaled.compress(Bitmap.CompressFormat.JPEG, 60, smaller)) return first
                smaller.toByteArray()
            } finally {
                if (scaled !== source) runCatching { scaled.recycle() }
            }
        }.getOrNull()

    fun linkHealthWarning(): String? = currentClient?.linkHealthWarning()

    fun isScreenPausedByCar(): Boolean = screenLifecycle?.isPausedByCar() == true

    fun hotUpdateEndpoint(
        attemptId: Long,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
    ) {
        val client = synchronized(lock) { if (activeAttemptId == attemptId) currentClient else null }
        if (client != null && client.pairingInProgress) {
            client.updateEndpoint(endpoint, "晚到 0x4301")
        }
    }

    /**
     * 仅退役投屏管线（严禁触碰 BT RFCOMM）。
     * 在锁内先摘除所有权引用，再在锁外执行 TEARDOWN / close，防止阻塞主线程断开。
     */
    fun retire(
        expectedAttemptId: Long? = null,
        attemptTeardown: Boolean = false,
    ) {
        val retiredVideo: VideoSender?
        val retiredAudio: AudioSender?
        val retiredHidden: HiddenDisplaySource?
        val retiredClient: AirPlayClient?
        val retiredDisplayUuid: String?
        val retiredLifecycle: ScreenStreamLifecycleCoordinator?
        synchronized(lock) {
            if (expectedAttemptId != null && activeAttemptId != expectedAttemptId) return
            activeAttemptId = -1L
            retiredLifecycle = screenLifecycle
            screenLifecycle = null
            retiredVideo = videoSender
            videoSender = null
            retiredAudio = audioSender
            audioSender = null
            retiredHidden = currentHiddenSource
            currentHiddenSource = null
            retiredClient = currentClient
            currentClient = null
            retiredDisplayUuid = activeDisplayUuid
            activeDisplayUuid = null
            currentSharedSecret = null
            currentAudioHost = null
            retiredClient?.cancelled = true
        }
        val cleanup = {
            retiredLifecycle?.close()
            unregisterNowPlayingRelay()
            if (attemptTeardown && retiredClient != null) {
                runCatching { retiredClient.tryTeardownBuickScreen(retiredDisplayUuid) }
                    .onFailure { log("AIRPLAY T42: TEARDOWN 异常（继续清理）- ${it.message}") }
            }
            retiredVideo?.stop()
            retiredClient?.onFeedbackStreams = null
            retiredClient?.onVideoKeyFrameRequested = null
            retiredClient?.onScreenChangeModesApplied = null
            retiredClient?.onScreenRequestUi = null
            retiredAudio?.stop()
            retiredHidden?.release()
            TouchRouter.reset()
            HidNavigation.reset()
            eventDispatcher.resetCounters()
            retiredClient?.close()
            AppOrientationCompat.resetAllAsync(context.applicationContext, log)
        }
        if (attemptTeardown && android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            Bg.run("attempt-retire-teardown") { cleanup() }
        } else {
            cleanup()
        }
    }

    fun runAttempt(
        attemptId: Long,
        endpoint: Iap2SenderSession.CarPlayEndpoint,
        source: String,
        isAttemptActive: () -> Boolean,
        onPhaseHint: (String) -> Unit,
        onStreamStarted: () -> Unit,
        onPairingFailed: (String?) -> Unit,
        onStreamEnded: () -> Unit,
        onBuickVirtualIapAuthenticated: () -> Unit,
    ) {
        Bg.run("airplay-pairing-$attemptId") {
            var completedStreaming = false
            try {
                if (!isAttemptActive()) {
                    log("AIRPLAY: 用户已取消——中止配对")
                    return@run
                }
                val effectiveEndpoint =
                    wifiCoordinator.preparePairingAndResolveEndpoint(
                        endpoint = endpoint,
                        source = source,
                        isStillValid = isAttemptActive,
                        onPhaseHint = onPhaseHint,
                    )
                if (source.contains("主动连车机")) {
                    log(
                        ">>> [Buick T19] AirPlay 目标 port=${effectiveEndpoint.airPlayPort} " +
                            "ips=${effectiveEndpoint.ipAddresses}；准备尝试 TCP/RTSP 配对（网络绑定=${wifiCoordinator.currentNetwork != null}）",
                    )
                }
                if (!isAttemptActive()) {
                    log("AIRPLAY: 用户已取消——中止配对")
                    return@run
                }

                retire(expectedAttemptId = null, attemptTeardown = false)

                fun newClient() =
                    AirPlayClient(
                        effectiveEndpoint,
                        log = log,
                        context = context.applicationContext,
                        endpointRefresher = { current -> wifiCoordinator.refreshEndpointForPairing(current) },
                        carWifiNetwork = wifiCoordinator.currentNetwork,
                        carWifiNetworkProvider = { wifiCoordinator.refreshActivePhysicalWifi() },
                    )

                onPhaseHint("AirPlay 配对中…")
                var client = newClient()
                synchronized(lock) {
                    if (!isAttemptActive()) {
                        client.cancelled = true
                        return@run
                    }
                    activeAttemptId = attemptId
                    currentClient = client
                }
                var keys = client.runPairing()
                if (!isAttemptActive()) {
                    log("AIRPLAY: 用户已取消——中止配对")
                    return@run
                }
                if (keys == null && !client.pairSetupRejected && client.attemptedPairing && !source.contains("主动连车机")) {
                    // 第二阶段（仅测试台 DiPlay）：复现「BT 控制已结束」状态再试一次
                    detachActiveBtSessions()
                    client = newClient()
                    synchronized(lock) {
                        if (!isAttemptActive()) {
                            client.cancelled = true
                            return@run
                        }
                        currentClient = client
                    }
                    keys = client.runPairing()
                    if (!isAttemptActive()) {
                        log("AIRPLAY: 用户已取消——中止配对")
                        return@run
                    }
                }
                if (keys == null) {
                    onPairingFailed("AirPlay 配对超时，等待车机重连…")
                    return@run
                }

                onPhaseHint("配对完成，建立 CarPlay 会话…")
                log(
                    "AIRPLAY: ✓ 配对完成 writeKey=" +
                        keys.phoneWriteKey.joinToString("") { "%02x".format(it) }.take(16) + "… " +
                        "readKey=" + keys.phoneReadKey.joinToString("") { "%02x".format(it) }.take(16) + "…",
                )
                val setup = client.runSetup()
                if (setup == null) {
                    if (isAttemptActive()) onPairingFailed("初始会话协商失败，请取消后重试")
                    return@run
                }
                synchronized(lock) {
                    if (!isAttemptActive() || currentClient !== client) return@run
                    activeDisplayUuid = setup.displayUuid
                    currentSharedSecret = keys.sharedSecret
                    currentAudioHost = client.activeHost
                }
                var pendingVideoW = 0
                var pendingVideoH = 0
                var pendingVideoDensity = 0
                var pendingSafeViewport: BuickViewport? = null
                val sessionHost = client.activeHost

                lateinit var lifecycle: ScreenStreamLifecycleCoordinator
                fun createVideoSender(
                    streamInfo: AirPlayClient.ScreenStreamInfo,
                    targetHost: String,
                ): VideoSender {
                    lateinit var created: VideoSender
                    created =
                        VideoSender(
                            host = targetHost,
                            dataPort = streamInfo.dataPort,
                            frameCipher = streamInfo.cipher,
                            keepAliveWithStats = setup.keepAliveSendStatsAsBody,
                            carWifiNetwork = client.sessionWifiNetwork(),
                            sourceAddress = client.sessionLocalAddress(),
                            stalledStreamTimeoutMs = if (setup.receiverModel == "B233") 20_000L else 0L,
                            width = pendingVideoW,
                            height = pendingVideoH,
                            targetFps = activeTargetFps,
                            log = log,
                            onEnded = {
                                val isCurrent =
                                    synchronized(lock) {
                                        currentClient === client && videoSender === created
                                    }
                                if (!lifecycle.handleUnexpectedVideoEnd(isCurrentSender = isCurrent)) {
                                    onStreamEnded()
                                }
                            },
                        )
                    return created
                }

                lifecycle =
                    ScreenStreamLifecycleCoordinator(
                        ops =
                            object : ScreenStreamLifecycleCoordinator.Ops {
                                override fun isSessionAlive(): Boolean =
                                    isAttemptActive() &&
                                        currentClient === client &&
                                        client.isControlSessionAlive()

                                override fun isScreenOwnedByPhone(): Boolean =
                                    client.isScreenOwnedByController()

                                override fun resourceSummary(): String = client.resourceSummary()

                                override fun claimScreenFromRequestUi(): Boolean =
                                    client.claimScreenFromRequestUi()

                                override fun claimScreenIfNotBorrowed(): Boolean =
                                    client.claimScreenIfNotBorrowed()

                                override fun publishModesChanged(reason: String): Boolean =
                                    client.republishModes(reason)

                                override fun detachComposerOutput(): Boolean =
                                    currentHiddenSource?.swapOutputSurface(null) == true

                                override fun stopCurrentVideoSilently() {
                                    val active =
                                        synchronized(lock) {
                                            if (currentClient !== client) return
                                            val old = videoSender
                                            videoSender = null
                                            old
                                        }
                                    active?.stopSilently()
                                }

                                override fun teardownScreenStream(): Boolean =
                                    client.teardownScreenStream(setup.displayUuid)

                                override fun setupAndStartScreenStream(): Boolean {
                                    val targetHost = sessionHost ?: return false
                                    if (!isSessionAlive() || pendingVideoW <= 0 || pendingVideoH <= 0) {
                                        return false
                                    }
                                    val rebuilt =
                                        client.runScreenStream(keys.sharedSecret, setup.displayUuid)
                                            ?: return false
                                    if (!isSessionAlive() || !client.isScreenOwnedByController()) {
                                        client.teardownScreenStream(setup.displayUuid, rebuilt.streamConnectionId)
                                        return false
                                    }
                                    val replacement = createVideoSender(rebuilt, targetHost)
                                    synchronized(lock) {
                                        if (!isAttemptActive() || currentClient !== client) {
                                            replacement.stopSilently()
                                            return false
                                        }
                                        videoSender = replacement
                                    }
                                    if (!replacement.openDataPort()) {
                                        replacement.stopSilently()
                                        synchronized(lock) { if (videoSender === replacement) videoSender = null }
                                        client.teardownScreenStream(setup.displayUuid, rebuilt.streamConnectionId)
                                        return false
                                    }
                                    // 初次建链已完成会话级 RTSP RECORD；运行期重建单流（type=110）严禁再发 RECORD。
                                    // 实车证实（2026-12-17 11:09/11:23/11:24）：对 B233 补发 RECORD 会触发车机重激活会话，
                                    // 立即反手下发 changeModes(screen:TAKE) 抢回主屏并重置虚拟 iAP2（StopHID + DETECT）。
                                    var swapped = false
                                    val started =
                                        replacement.start { newSurface ->
                                            swapped = currentHiddenSource?.swapOutputSurface(newSurface) == true
                                            log("SCREEN-LIFECYCLE: 合成器热切换输出 Surface ok=$swapped")
                                        }
                                    if (!started || !swapped) {
                                        replacement.stopSilently()
                                        synchronized(lock) { if (videoSender === replacement) videoSender = null }
                                        client.teardownScreenStream(setup.displayUuid, rebuilt.streamConnectionId)
                                        return false
                                    }
                                    // 预约 400ms 延迟二次 VideoConfig + IDR 补发，兜底车机 Surface 晚于 SETUP 绑定的窗口
                                    replacement.requestSyncFrame(resendConfig = true, reason = "切屏单流重建就绪")
                                    return true
                                }

                                override fun rearmHidInputModes() {
                                    setup.hidDeviceUuids.forEach { uuid ->
                                        client.sendHidSetInputMode(uuid, mode = 0)
                                    }
                                }

                                override fun requestSoftRecovery(
                                    resendConfig: Boolean,
                                    reason: String,
                                ) {
                                    videoSender?.requestSyncFrame(resendConfig = resendConfig, reason = reason)
                                }
                            },
                        log = log,
                    )
                synchronized(lock) {
                    if (!isAttemptActive() || currentClient !== client) {
                        lifecycle.close()
                        return@run
                    }
                    screenLifecycle = lifecycle
                }
                client.onMediaKey = { keyCode ->
                    eventDispatcher.emitMediaKey(keyCode)
                }
                client.onVideoKeyFrameRequested = { resendConfig, reason ->
                    videoSender?.requestSyncFrame(resendConfig = resendConfig, reason = reason)
                }
                client.onScreenChangeModesApplied = { wasScreenPhone, nowScreenPhone, summary ->
                    lifecycle.onChangeModesApplied(wasScreenPhone, nowScreenPhone, summary)
                }
                client.onScreenRequestUi = {
                    lifecycle.onRequestUi()
                }
                client.onVirtualIapAuthenticated = {
                    Bg.run("buick-t44-rfcomm-handover") {
                        try {
                            Thread.sleep(1_800L)
                            onBuickVirtualIapAuthenticated()
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    }
                }

                onPhaseHint("建立 Events 事件通道…")
                client.connectEventChannel(keys.sharedSecret, setup) { command ->
                    eventDispatcher.dispatch(context.applicationContext, client, setup, command)
                }
                client.assertModes(claimAudio = audioEnabledForSession)
                setup.hidDeviceUuids.forEach { uuid ->
                    client.sendHidSetInputMode(uuid, mode = 0)
                }

                onPhaseHint("协商 CarPlay 主屏视频流…")
                val screen = client.runScreenStream(keys.sharedSecret, setup.displayUuid)
                if (screen == null) {
                    if (isAttemptActive()) {
                        val vpnTimingSuspect = runCatching { client.vpnTimingSuspect() }.getOrDefault(false)
                        log("SESSION: 主屏视频流协商失败，退役本轮 AirPlay 会话；vpnTimingSuspect=$vpnTimingSuspect")
                        val hint =
                            if (vpnTimingSuspect) {
                                "VPN 下未收到车机时钟报文，请检查 VPN 的局域网直连或应用分流设置"
                            } else {
                                "主屏视频流协商失败，请取消后重试"
                            }
                        onPairingFailed(hint)
                    }
                    return@run
                }

                val host = sessionHost
                if (host != null && setup.keepAlivePort != null) {
                    client.startKeepAlive(host, setup.keepAlivePort!!)
                }
                client.startFeedbackLoop()

                onPhaseHint("建立 iAP2 隧道…")
                val tunnel = client.runIapTunnel(keys.sharedSecret)
                tunnel?.onIapMessage = { frame ->
                    if (frame.messageId != 0x0000) {
                        val hex = frame.body.joinToString(" ") { "%02x".format(it) }
                        log(
                            "TUNNEL: rx 0x${frame.messageId.toString(16)} " +
                                "(${Iap2MessageIds.nameOf(frame.messageId)}) ${frame.body.size}B" +
                                if (frame.body.isNotEmpty()) " hex=${hex.take(120)}" else "",
                        )
                    }
                }

                if (host != null) {
                    val scalePct = DisplayPrefs.scalePercent(context.applicationContext)
                    val scale = scalePct / 100f
                    val streamW = ((setup.displayWidth * scale).toInt().coerceAtLeast(320) / 2) * 2
                    val streamH = ((setup.displayHeight * scale).toInt().coerceAtLeast(180) / 2) * 2
                    val observed =
                        BuickVehiclePrefs.observe(
                            context.applicationContext,
                            setup.receiverDeviceId,
                            setup.receiverModel,
                            setup.displayWidth,
                            setup.displayHeight,
                            setup.receiverSafeArea,
                        )
                    if (BuickVehiclePrefs.enabled(context.applicationContext)) {
                        pendingSafeViewport =
                            BuickSafeAreaGeometry.resolve(
                                setup.receiverSafeArea,
                                setup.displayWidth,
                                setup.displayHeight,
                                streamW,
                                streamH,
                                observed?.mode ?: "auto",
                                observed?.manual ?: BuickInsets.ZERO,
                            )
                    }
                    log(
                        "BUICK E5 T55: 车辆配置=" +
                            (if (observed != null) "已保存" else "暂无车机标识") +
                            " safe=" + (setup.receiverSafeArea?.insets?.toString() ?: "未提供") +
                            " viewport=" + (pendingSafeViewport?.toString() ?: "全铺满"),
                    )
                    val fps = DisplayPrefs.fps(context.applicationContext)
                    activeScalePercent = scalePct
                    activeTargetFps = fps

                    val touchFormats = setup.hidDescriptors.values.mapNotNull(TouchReports::formatFromDescriptor)
                    log("TOUCH: receiver HID formats=${touchFormats.joinToString()} (single absolute cannot report two simultaneous contacts)")
                    val hidLogical =
                        setup.hidDescriptors.values
                            .asSequence()
                            .mapNotNull(TouchReports::logicalMaximaFromDescriptor)
                            .firstOrNull()
                    TouchRouter.reset()
                    TouchRouter.setCoordinateScale(
                        setup.displayWidth,
                        setup.displayHeight,
                        streamW,
                        streamH,
                        hidMaxX = hidLogical?.x,
                        hidMaxY = hidLogical?.y,
                    )
                    log(
                        "TOUCH T57: HID=${hidLogical?.x ?: "unknown"}x" +
                            "${hidLogical?.y ?: "unknown"} → " +
                            "stream=${streamW}x$streamH normalized=${hidLogical != null}",
                    )
                    log("DISPLAY: 流 ${setup.displayWidth}x${setup.displayHeight} → ${streamW}x$streamH（$scalePct%）@${fps}fps")
                    pendingVideoW = streamW
                    pendingVideoH = streamH
                    pendingVideoDensity = (420f * minOf(streamW, streamH) / 540f).toInt().coerceIn(120, 1680)

                    val createdSender = createVideoSender(screen, host)
                    synchronized(lock) {
                        if (!isAttemptActive() || currentClient !== client) {
                            createdSender.stopSilently()
                            return@run
                        }
                        videoSender = createdSender
                    }
                    if (!createdSender.openDataPort()) {
                        if (isAttemptActive()) onPairingFailed("主屏数据端口连接失败，请重试")
                        return@run
                    }
                }

                onPhaseHint("激活 CarPlay 会话（RECORD）…")
                if (!client.record()) {
                    if (isAttemptActive()) {
                        log("SESSION: RECORD 激活失败，退役本轮 AirPlay 会话")
                        onPairingFailed("会话激活失败，请取消后重试")
                    }
                    return@run
                }

                var initialScreenStarted = false
                if (host != null) {
                    val videoW = pendingVideoW
                    val videoH = pendingVideoH
                    val videoDensity = pendingVideoDensity
                    initialScreenStarted =
                        videoSender?.start { surface ->
                            val sourceDisplay =
                                HiddenDisplaySource(
                                    context.applicationContext,
                                    log = log,
                                    safeViewport = pendingSafeViewport,
                                )
                            currentHiddenSource = sourceDisplay
                            val ok = sourceDisplay.attach(surface, videoW, videoH, videoDensity)
                            log(
                                "MODE: 隐形屏 ${if (ok) "已启动（高德车机版优先）display=${sourceDisplay.displayId}" else "启动失败（Shizuku 就绪？）"}",
                            )
                        } == true
                }
                lifecycle.activate(initialStreamActive = initialScreenStarted)

                completedStreaming = true
                onStreamStarted()
                registerNowPlayingRelay(client)

                // 在主屏虚拟屏就绪并开始推帧后再起音频流（对齐同车 3956s 有声时序：
                // 音频 SETUP → AudioSender 启动并立即发送 RTP/0xD4 同步包 → 补发 RECORD 激活音频流；
                // 虚拟 iAP2 已具备 deferDetectReset 与重同步自愈，不会因补发 RECORD 进入 DEAD）
                startAudioChannel(context, client, keys.sharedSecret, host)

                if (isAttemptActive() && currentClient === client && client.isBuickB233()) {
                    // B233 初始主屏或音频补发 RECORD 后可能暂时被车机 TAKE；
                    // 交由串行协调器确认归属，若流已被暂拆则不重发 RECORD 直接重建并拉起主屏。
                    lifecycle.reassertInitialScreen(reason = "建链就绪切屏", armGraceWindow = true)
                }
            } catch (error: Throwable) {
                log("AIRPLAY: 配对线程异常 - ${error.message ?: error.javaClass.simpleName}")
                if (!completedStreaming && isAttemptActive()) {
                    onPairingFailed("配对异常，等待车机重连…")
                }
            }
        }
    }

    fun maybeStartAudioNow(context: Context) {
        val client: AirPlayClient?
        val secret: ByteArray?
        val host: String?
        synchronized(lock) {
            client = currentClient
            secret = currentSharedSecret
            host = currentAudioHost
            if (audioSender?.isRunning == true) return
        }
        if (client == null) {
            log("MODE: 投屏已就绪（当前无会话——下次连接时自动启用音频）")
            return
        }
        if (secret == null) return
        log("MODE: 会话进行中，动态补启音频通道…")
        startAudioChannel(context, client, secret, host)
    }

    fun startAudioChannel(
        context: Context,
        client: AirPlayClient,
        sharedSecret: ByteArray,
        host: String?,
    ): Boolean {
        if (!audioEnabledForSession) {
            log("AUDIO: 本次连接未开启车机侧声音（「启动连接」弹窗选择）——仅推视频")
            return false
        }
        if (host == null) {
            log("AUDIO: 无已连接接收端地址，跳过音频通道")
            return false
        }
        val projection = CarPlayService.mediaProjection
        if (projection == null) {
            log(
                "AUDIO: 缺少投屏权限（PlaybackCapture 依赖 MediaProjection，请在系统弹窗选「整个屏幕」）——" +
                    "音频通道未启动，保留视频会话",
            )
            return false
        }
        if (!audioStartInProgress.compareAndSet(false, true)) return false
        return try {
            synchronized(lock) {
                if (currentClient !== client) return false
                if (audioSender?.isRunning == true) return true
            }
            val candidates = client.audioCandidates()
            for (candidate in candidates) {
                if (currentClient !== client) return false
                val audio = client.runAudioStream(sharedSecret, candidate) ?: continue
                if (currentClient !== client) {
                    audio.reverseControlPort?.close()
                    return false
                }
                if (!installAudioSender(context, client, host, audio, projection)) {
                    log("AUDIO: 档位 ${audio.profile.label} 发送端启动失败，撤回单流并尝试下一档位")
                    audio.reverseControlPort?.close()
                    client.teardownAudioStream(audio.profile.streamType)
                    continue
                }
                log("AUDIO: 音频流已启动（${audio.profile.label}），补发 RECORD 激活音频通路")
                if (!client.record()) {
                    log("AUDIO: 音频 RECORD 未确认（${audio.profile.label}），停止发送端并尝试下一档位")
                    synchronized(lock) {
                        if (audioSender?.isRunning == true) {
                            audioSender?.stop()
                            audioSender = null
                        }
                    }
                    audio.reverseControlPort?.close()
                    client.teardownAudioStream(audio.profile.streamType)
                    continue
                }
                return true
            }
            log("AUDIO: 全部候选音频档位启动失败（已保留视频会话）")
            false
        } catch (error: Exception) {
            log("AUDIO: 通道启动异常 - ${error.message}")
            false
        } finally {
            audioStartInProgress.set(false)
        }
    }

    private fun installAudioSender(
        context: Context,
        client: AirPlayClient,
        host: String,
        audio: AirPlayClient.AudioStreamInfo,
        projection: android.media.projection.MediaProjection,
    ): Boolean {
        val sender =
            AudioSender(
                host = host,
                dataPort = audio.dataPort,
                streamKey = audio.streamKey,
                log = log,
                context = context.applicationContext,
                sampleRate = audio.sampleRate,
                carWifiNetwork = client.sessionWifiNetwork(),
                sourceAddress = client.sessionLocalAddress(),
                codec = audio.profile.codec,
                streamType = audio.profile.streamType,
                controlPort = audio.controlPort,
                // 只要车机下发 controlPort(>0)，均发送初始 0xD4 同步包建立 RTP↔NTP 锚点；
                // B233 若约 8 秒后对 6011 返回 ECONNREFUSED，同步线程自动静默退出并保留 RTP 与视频会话（对齐 3956s 有声记录）。
                sendLegacyAudioSyncPackets = true,
                streamConnectionId = audio.streamConnectionId,
                preferShizukuSubmix = false,
                onStopped = { audio.reverseControlPort?.close() },
            )
        audio.reverseControlPort?.onRetransmitRequest = sender::handleRetransmitRequest
        if (!sender.start(projection)) return false
        val installed =
            synchronized(lock) {
                if (currentClient !== client) {
                    false
                } else {
                    audioSender = sender
                    true
                }
            }
        if (!installed) {
            sender.stop()
            return false
        }
        client.onFeedbackStreams = { reports -> sender.onReceiverFeedback(reports) }
        return true
    }
}
