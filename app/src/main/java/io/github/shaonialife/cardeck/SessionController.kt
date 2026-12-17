package io.github.shaonialife.cardeck

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import io.github.shaonialife.cardeck.airplay.AirPlayClient
import io.github.shaonialife.cardeck.audio.AudioSender
import io.github.shaonialife.cardeck.bt.BtProfiles
import io.github.shaonialife.cardeck.bt.BtSessionGate
import io.github.shaonialife.cardeck.bt.Iap2BluetoothClient
import io.github.shaonialife.cardeck.bt.Iap2BluetoothServer
import io.github.shaonialife.cardeck.bt.TargetDevicePrefs
import io.github.shaonialife.cardeck.capture.HiddenDisplaySource
import io.github.shaonialife.cardeck.gateway.CriticalEventTrail
import io.github.shaonialife.cardeck.iap2.Iap2SenderSession
import io.github.shaonialife.cardeck.launcher.settings.AppOrientationCompat
import io.github.shaonialife.cardeck.net.CarPlayCtrlAdvertiser
import io.github.shaonialife.cardeck.service.CarPlayService
import io.github.shaonialife.cardeck.session.AirPlayEventDispatcher
import io.github.shaonialife.cardeck.session.AirPlaySessionRunner
import io.github.shaonialife.cardeck.session.CarWifiCoordinator
import io.github.shaonialife.cardeck.session.SessionEffect
import io.github.shaonialife.cardeck.session.SessionEvent
import io.github.shaonialife.cardeck.session.SessionLogStore
import io.github.shaonialife.cardeck.session.SessionPhase
import io.github.shaonialife.cardeck.session.SessionStateMachine
import io.github.shaonialife.cardeck.shizuku.Shell
import io.github.shaonialife.cardeck.shizuku.ShizukuGate
import io.github.shaonialife.cardeck.util.Bg
import io.github.shaonialife.cardeck.util.DeviceIdentity
import io.github.shaonialife.cardeck.video.VideoSender
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 进程级会话门面：将所有蓝牙 / Wi-Fi / AirPlay 回调统一收口到 [SessionStateMachine]，
 * 并把具体职责分别委派给：
 *  - [SessionLogStore]：进程级日志缓冲与增量 UI 推送；
 *  - [CarWifiCoordinator]：热点校验/自动加入/物理 Wi-Fi 绑定/mDNS/ctrl 广播；
 *  - [AirPlaySessionRunner]：单次 attemptId 的配对/SETUP/推流/TEARDOWN；
 *  - [AirPlayEventDispatcher]：车机反向 HID 与事件路由。
 *
 * 对 [MainActivity]、[CarPlayService] 与设置面板保持既有公开 API 100% 兼容。
 */
object SessionController {
    private val logStore = SessionLogStore()
    private val stateMachine = SessionStateMachine()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var wifiCoordinator: CarWifiCoordinator? = null

    @Volatile
    private var airPlayRunner: AirPlaySessionRunner? = null

    @Volatile
    private var bluetoothServer: Iap2BluetoothServer? = null

    @Volatile
    private var bluetoothClient: Iap2BluetoothClient? = null

    private val eventDispatcher =
        AirPlayEventDispatcher(
            log = ::appendLog,
            dispatchMediaKey = ::dispatchMediaKey,
        )

    // ---- 对外兼容的日志与 UI 钩子 ----

    var logListener: ((String) -> Unit)?
        get() = logStore.logListener
        set(value) {
            logStore.logListener = value
        }

    var logEnabled: Boolean
        get() = logStore.logEnabled
        set(value) {
            logStore.logEnabled = value
        }

    /** 兼容旧读取点（如 MainActivity.tickState）：由状态机派生，外部不直接写入。 */
    val sessionStarting = AtomicBoolean(false)

    @Volatile
    var connectCancelled: Boolean = false

    @Volatile
    var phaseHint: String? = null

    /** 单次连接周期内只弹一次同机双开冲突提示，避免重复打断操作。 */
    @Volatile
    private var localConflictAlertedInSession: Boolean = false

    var lastWifiPsk: String?
        get() = wifiCoordinator?.lastWifiPsk
        set(value) {
            wifiCoordinator?.lastWifiPsk = value
        }

    @Volatile
    var ssidSink: ((String) -> Unit)? = null

    @Volatile
    var uiHintSink: ((String) -> Unit)? = null

    /** 弹窗规格（加入热点确认、车机异常告警等两按钮询问）。 */
    data class DialogSpec(
        val title: String,
        val message: String,
        val positive: String,
        val negative: String,
        val openWifiSettingsOnNegative: Boolean = true,
    )

    @Volatile
    var dialogSink: ((DialogSpec, onChoice: (Boolean?) -> Unit) -> Unit)? = null

    // ---- 运行态快照透传（兼容 MainActivity / DisplayPanelFragment）----

    var videoSender: VideoSender?
        get() = airPlayRunner?.videoSender
        set(value) {
            airPlayRunner?.videoSender = value
        }

    var audioSender: AudioSender?
        get() = airPlayRunner?.audioSender
        set(value) {
            airPlayRunner?.audioSender = value
        }

    var currentClient: AirPlayClient?
        get() = airPlayRunner?.currentClient
        set(value) {
            airPlayRunner?.currentClient = value
        }

    var currentHiddenSource: HiddenDisplaySource?
        get() = airPlayRunner?.currentHiddenSource
        set(value) {
            airPlayRunner?.currentHiddenSource = value
        }

    var currentSharedSecret: ByteArray?
        get() = airPlayRunner?.currentSharedSecret
        set(value) {
            airPlayRunner?.currentSharedSecret = value
        }

    var currentAudioHost: String?
        get() = airPlayRunner?.currentAudioHost
        set(value) {
            airPlayRunner?.currentAudioHost = value
        }

    var activeScalePercent: Int
        get() = airPlayRunner?.activeScalePercent ?: 100
        set(value) {
            airPlayRunner?.activeScalePercent = value
        }

    var activeTargetFps: Int
        get() = airPlayRunner?.activeTargetFps ?: 30
        set(value) {
            airPlayRunner?.activeTargetFps = value
        }

    @Volatile
    private var pendingAudioEnabled: Boolean = false

    var audioEnabledForSession: Boolean
        get() = airPlayRunner?.audioEnabledForSession ?: pendingAudioEnabled
        set(value) {
            pendingAudioEnabled = value
            airPlayRunner?.audioEnabledForSession = value
        }

    /** Activity onCreate 时调用：登记 applicationContext 并初始化会话协作对象（幂等）。 */
    fun ensure(context: Context) {
        val appCtx = context.applicationContext
        appContext = appCtx
        ensureSessionObjects(appCtx)
        AppOrientationCompat.diagSink = ::appendLog
        Shell.violationSink = ::appendLog
        // 冷启预热本机蓝牙 MAC：避免用户点击「启动连接」后 RFCOMM 与 ctrl 广播抢占同一把 Shizuku shell 锁（省 ~0.8s）
        if (DeviceIdentity.cachedBluetoothMac() == null) {
            Bg.run("bt-mac-prewarm") {
                if (ShizukuGate.state(appCtx) == ShizukuGate.State.READY) {
                    DeviceIdentity.bluetoothMac(appCtx)
                }
            }
        }
    }

    fun appendLog(message: String) {
        logStore.append(appContext, message)
    }

    fun logText(): String = logStore.text()

    fun clearLog() {
        logStore.clear()
    }

    fun dispatchMediaKey(keyCode: Int) {
        val ctx = appContext ?: return
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    fun statusLine(): String =
        "wifi=${wifiCoordinator?.currentNetwork != null} " +
            "bt=${bluetoothServer?.isRunning == true} ctrl=${(wifiCoordinator?.ctrlPort ?: -1) > 0}"

    fun sessionHealthWarning(): String? = airPlayRunner?.linkHealthWarning()

    fun isSessionRunning(): Boolean =
        stateMachine.isActiveSession() ||
            videoSender?.isRunning == true ||
            bluetoothServer?.isRunning == true ||
            bluetoothClient?.isRunning == true

    /**
     * 当前是否已进入活跃 CarPlay 会话态（含车机临时占屏/原车界面期间主屏流暂停但控制与音频在线的状态）。
     */
    fun isConnectedSession(): Boolean =
        stateMachine.isStreaming() || videoSender?.isRunning == true

    fun isScreenPausedByCar(): Boolean =
        airPlayRunner?.isScreenPausedByCar() == true

    fun startConnection(context: Context) {
        ensure(context)
        CriticalEventTrail.mark(context, "CONNECTION_REQUESTED")
        dispatch(SessionEvent.UserStart)
    }

    fun cancelConnecting(context: Context) {
        ensure(context)
        CriticalEventTrail.mark(context, "CONNECTION_DISCONNECT_REQUESTED")
        dispatch(SessionEvent.UserCancel)
    }

    fun disconnect(context: Context) {
        ensure(context)
        CriticalEventTrail.mark(context, "CONNECTION_DISCONNECT_REQUESTED")
        dispatch(SessionEvent.UserDisconnect)
    }

    fun retireSession() {
        airPlayRunner?.retire(expectedAttemptId = null, attemptTeardown = false)
        BtSessionGate.sessionActive = stateMachine.phase is SessionPhase.Pairing ||
            stateMachine.phase is SessionPhase.Streaming
    }

    fun maybeStartAudioNow(context: Context) {
        airPlayRunner?.maybeStartAudioNow(context)
    }

    fun onWifiCredentials(wifi: Iap2SenderSession.WifiConfiguration) {
        dispatch(SessionEvent.WifiCredentialsReceived(wifi))
    }

    fun startAudioChannel(
        context: Context,
        client: AirPlayClient,
        sharedSecret: ByteArray,
        host: String?,
    ): Boolean = airPlayRunner?.startAudioChannel(context, client, sharedSecret, host) == true

    // ---- 内部初始化与状态机派发 ----

    private fun ensureSessionObjects(context: Context) {
        if (bluetoothServer != null) return
        synchronized(this) {
            if (bluetoothServer != null) return
            val coordinator =
                CarWifiCoordinator(
                    context = context,
                    log = ::appendLog,
                    onWifiLost = { ssid -> dispatch(SessionEvent.WifiLost(ssid)) },
                    onLocalPeerConflict = { conflict -> onLocalPeerConflict(conflict) },
                )
            wifiCoordinator = coordinator
            val runner =
                AirPlaySessionRunner(
                    context = context,
                    wifiCoordinator = coordinator,
                    eventDispatcher = eventDispatcher,
                    log = ::appendLog,
                    detachActiveBtSessions = ::detachActiveBtSessions,
                ).apply {
                    audioEnabledForSession = pendingAudioEnabled
                }
            airPlayRunner = runner

            val wifiCredentialHook: (Iap2SenderSession.WifiConfiguration) -> Unit = { wifi ->
                dispatch(SessionEvent.WifiCredentialsReceived(wifi))
            }
            val lateEndpointHook: (Iap2SenderSession.CarPlayEndpoint) -> Unit = { endpoint ->
                dispatch(SessionEvent.LateEndpointReceived(endpoint))
            }
            val targetProvider: () -> TargetDevicePrefs.Target? = {
                appContext?.let { TargetDevicePrefs.get(it) }
            }
            bluetoothServer =
                Iap2BluetoothServer(
                    context,
                    log = ::appendLog,
                    onEndpoint = { endpoint -> dispatch(SessionEvent.EndpointReceived(endpoint, "车机回连")) },
                    onWifiCredentials = wifiCredentialHook,
                    onEndpointUpdate = lateEndpointHook,
                    targetProvider = targetProvider,
                )
            bluetoothClient =
                Iap2BluetoothClient(
                    context,
                    log = ::appendLog,
                    onEndpoint = { endpoint -> dispatch(SessionEvent.EndpointReceived(endpoint, "主动连车机")) },
                    onWifiCredentials = wifiCredentialHook,
                    onEndpointUpdate = lateEndpointHook,
                    targetProvider = targetProvider,
                    onHeadUnitResetAlert = { deviceName, count, kind ->
                        onHeadUnitAlert(deviceName, count, kind)
                    },
                )
        }
    }

    private fun dispatch(event: SessionEvent) {
        val transition = stateMachine.reduce(event)
        sessionStarting.set(stateMachine.isStartingAttempt())
        connectCancelled = transition.current is SessionPhase.Idle
        for (effect in transition.effects) {
            executeEffect(effect)
        }
    }

    private fun executeEffect(effect: SessionEffect) {
        val ctx = appContext
        when (effect) {
            is SessionEffect.Log -> appendLog(effect.message)

            is SessionEffect.SetPhaseHint -> phaseHint = effect.hint

            is SessionEffect.NotifySsid -> ssidSink?.invoke(effect.ssid)

            is SessionEffect.UpdateLastWifiPsk -> wifiCoordinator?.lastWifiPsk = effect.passphrase

            is SessionEffect.SyncBtSessionGate -> BtSessionGate.sessionActive = effect.sessionActive

            is SessionEffect.ResetWifiBinding -> wifiCoordinator?.clearBinding(effect.releaseConnector)

            is SessionEffect.RetireAttempt ->
                airPlayRunner?.retire(
                    expectedAttemptId = effect.attemptId,
                    attemptTeardown = effect.attemptTeardown,
                )

            is SessionEffect.StartTransports -> {
                if (ctx == null) return
                localConflictAlertedInSession = false
                when (ShizukuGate.state(ctx)) {
                    ShizukuGate.State.READY -> appendLog("SHIZUKU: 就绪（触摸注入可用）")
                    ShizukuGate.State.UNAUTHORIZED -> {
                        appendLog("SHIZUKU: 未授权本应用——已发起授权请求，请在弹窗点允许后重连")
                        ShizukuGate.requestPermission()
                    }

                    ShizukuGate.State.NOT_RUNNING ->
                        appendLog("SHIZUKU: 服务未运行——打开 Shizuku App 点「启动」")

                    ShizukuGate.State.NOT_INSTALLED ->
                        appendLog("SHIZUKU: 未安装（隐形屏模式需要）")
                }
                CarPlayService.start(ctx)
                wifiCoordinator?.startAdvertising()
                bluetoothClient?.start()
                bluetoothServer?.start()
                Bg.run("bt-profile-diag") {
                    val target = appContext?.let { TargetDevicePrefs.get(it) } ?: return@run
                    val connected = BtProfiles.connectedNames(ctx.applicationContext, target.address)
                    appendLog(
                        "BT-PROFILE: 连接前「${target.name}」的蓝牙配置文件状态=" +
                            (connected.takeIf { it.isNotEmpty() }?.joinToString("/") ?: "未连接"),
                    )
                }
            }

            is SessionEffect.StopAllTransports -> {
                localConflictAlertedInSession = false
                val hadProjection = CarPlayService.mediaProjection != null
                airPlayRunner?.retire(expectedAttemptId = null, attemptTeardown = false)
                detachActiveBtSessions()
                ctx?.let { CarPlayService.stop(it) }
                bluetoothServer?.stop()
                bluetoothClient?.stop()
                wifiCoordinator?.stopAll()
                if (hadProjection) {
                    appendLog("已手动断开并停止保活服务（常亮已恢复）；投屏授权已随服务停止失效，下次连接如需声音请重新申请")
                } else {
                    appendLog("已手动断开并停止保活服务（常亮已恢复）")
                }
            }

            is SessionEffect.AutoJoinWifi -> {
                wifiCoordinator?.onWifiCredentials(
                    wifi = effect.wifi,
                    isStillValid = { stateMachine.isEpochActive(effect.epoch) },
                    onPhaseHint = { hint ->
                        if (stateMachine.isEpochActive(effect.epoch)) phaseHint = hint
                    },
                    onUiHint = { message -> uiHintSink?.invoke(message) },
                    onDialog = { spec, onChoice ->
                        val sink = dialogSink
                        if (sink == null) onChoice(null) else sink(spec, onChoice)
                    },
                )
            }

            is SessionEffect.PrepareWifiForEndpoint -> {
                wifiCoordinator?.prepareForEndpoint(
                    endpoint = effect.endpoint,
                    source = effect.source,
                    isStillValid = { stateMachine.isAttemptActive(effect.attemptId) },
                    onPhaseHint = { hint ->
                        if (stateMachine.isAttemptActive(effect.attemptId)) phaseHint = hint
                    },
                    onUiHint = { message -> uiHintSink?.invoke(message) },
                    onResult = { bound, failureHint ->
                        dispatch(SessionEvent.WifiPrepared(effect.attemptId, bound, failureHint))
                    },
                )
            }

            is SessionEffect.StartAirPlayAttempt -> {
                airPlayRunner?.runAttempt(
                    attemptId = effect.attemptId,
                    endpoint = effect.endpoint,
                    source = effect.source,
                    isAttemptActive = { stateMachine.isAttemptActive(effect.attemptId) },
                    onPhaseHint = { hint ->
                        if (stateMachine.isAttemptActive(effect.attemptId)) phaseHint = hint
                    },
                    onStreamStarted = {
                        dispatch(SessionEvent.StreamStarted(effect.attemptId))
                    },
                    onPairingFailed = { hint ->
                        dispatch(SessionEvent.PairingFailed(effect.attemptId, hint))
                    },
                    onStreamEnded = {
                        dispatch(SessionEvent.StreamEnded(effect.attemptId))
                    },
                    onBuickVirtualIapAuthenticated = {
                        dispatch(SessionEvent.BuickVirtualIapAuthenticated(effect.attemptId))
                    },
                )
            }

            is SessionEffect.HotUpdatePairingEndpoint -> {
                airPlayRunner?.hotUpdateEndpoint(effect.attemptId, effect.endpoint)
            }

            is SessionEffect.RetireBuickRfcommHandover -> {
                if (stateMachine.isAttemptActive(effect.attemptId) && isConnectedSession()) {
                    appendLog("BT-C T44: Buick Wi-Fi virtual iAP2 authenticated and session active; retiring original RFCOMM (AirPlay remains open)")
                    detachActiveBtSessions()
                } else {
                    appendLog("BT-C T44: handover skipped (session retired/not streaming)")
                }
            }
        }
    }

    private fun detachActiveBtSessions() {
        bluetoothServer?.detachCurrentSession()
        bluetoothClient?.detachCurrentSession()
    }

    /** 车机连续 3 次 DETECT 重置或 0 字节握手超时时弹窗提示用户检查车机 CarPlay 状态或冷重启中控。 */
    private fun onHeadUnitAlert(
        deviceName: String,
        consecutiveCount: Int,
        kind: Iap2BluetoothClient.HeadUnitAlertKind,
    ) {
        val hint: String
        val title: String
        val message: String
        when (kind) {
            Iap2BluetoothClient.HeadUnitAlertKind.DETECT_RESET -> {
                hint = "车机「$deviceName」连续 $consecutiveCount 次重置 CarPlay 链路，请确认中控已点「启用」或轮换 CarPlay 标识"
                title = "车机 CarPlay 链路异常"
                message =
                    "车机「$deviceName」连续 $consecutiveCount 次在握手后回发 DETECT 重置连接。" +
                        "应用已停止断开蓝牙音频并拉长重试间隔（30s / 60s / 120s）。\n\n" +
                        "排查建议：\n" +
                        "1. 首次或重配连接时，请先在车机「使用条款」弹窗点击「启用」；\n" +
                        "2. 检查车机「设备管理 / 手机互联」中的 CarPlay 开关；\n" +
                        "3. 若仍连续重置，可前往「诊断 → 重置 CarPlay 设备标识」轮换标识，或软重启车机中控后再试。"
            }

            Iap2BluetoothClient.HeadUnitAlertKind.SILENT_HANDSHAKE_TIMEOUT -> {
                hint = "车机「$deviceName」连续 $consecutiveCount 次 iAP2 无响应，请检查本机是否双开 OnceCar 或重启中控"
                title = "车机 iAP2 无响应"
                message =
                    "车机「$deviceName」已连上蓝牙通道，但连续 $consecutiveCount 次在 iAP2 握手阶段 0 字节无响应。" +
                        "应用已拉长重试间隔（30s / 60s / 120s）。\n\n" +
                        "常见原因：\n" +
                        "1. 本机同时运行了另一个 OnceCar 版本（如正式版与 E5 测试版），或车内其他手机正在连接 CarPlay；\n" +
                        "2. 车机仅浅休眠未重启，CarPlay 后台进程处于僵死态。\n\n" +
                        "请先关闭本机其他 OnceCar 或断开其他 CarPlay 设备；若仍无响应，长按方向盘挂断键 10–15 秒重启车机中控后再试。"
            }
        }
        phaseHint = hint
        appendLog("BT-C ALERT: $hint")
        uiHintSink?.invoke(hint)
        val ctx = appContext ?: return
        Handler(Looper.getMainLooper()).post {
            val sink = dialogSink ?: return@post
            sink(
                DialogSpec(
                    title = title,
                    message = message,
                    positive = "我知道了",
                    negative = "停止连接",
                    openWifiSettingsOnNegative = false,
                ),
            ) { choice ->
                if (choice == false) {
                    cancelConnecting(ctx)
                }
            }
        }
    }

    /** 运行中经 mDNS 检测到同机另一 OnceCar 正在广播 `sender` 时立即告警，提醒停止其中一个避免互抢断连。 */
    private fun onLocalPeerConflict(conflict: CarPlayCtrlAdvertiser.LocalConflict) {
        if (stateMachine.phase is SessionPhase.Idle) return
        if (localConflictAlertedInSession) return
        localConflictAlertedInSession = true
        val hint = "检测到本机另一个 OnceCar 正在运行（端口 :${conflict.peerPort}），请先停止其中一个"
        phaseHint = hint
        appendLog("CONFLICT ALERT: $hint（本实例 mDNS=${conflict.registeredName} :${conflict.ownPort}）")
        uiHintSink?.invoke(hint)
        val ctx = appContext ?: return
        val hostDesc = conflict.peerHost?.let { "$it:${conflict.peerPort}" } ?: ":${conflict.peerPort}"
        val message =
            "检测到本机后台已有另一个 OnceCar 版本正在广播 CarPlay 控制服务（$hostDesc），" +
                "当前应用被迫改名为「${conflict.registeredName}」。\n\n" +
                "同时运行两个 OnceCar（例如正式版与 E5 测试版）会互相争抢车机蓝牙、热点、" +
                "虚拟屏和系统投屏音频权限，导致反复断连、无声或「车机 iAP2 无响应」。\n\n" +
                "建议先停止当前连接，并在多任务中关闭不需要的那个版本后再重新连接。"
        Handler(Looper.getMainLooper()).post {
            val sink = dialogSink ?: return@post
            sink(
                DialogSpec(
                    title = "检测到本机双开冲突",
                    message = message,
                    positive = "我知道了",
                    negative = "停止连接",
                    openWifiSettingsOnNegative = false,
                ),
            ) { choice ->
                if (choice == false) {
                    cancelConnecting(ctx)
                }
            }
        }
    }
}
