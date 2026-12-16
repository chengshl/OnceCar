package io.github.shaonialife.cardeck.bt

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import io.github.shaonialife.cardeck.iap2.Iap2PeerDetectResetException
import io.github.shaonialife.cardeck.iap2.Iap2SenderSession
import io.github.shaonialife.cardeck.iap2.Iap2SilentHandshakeTimeoutException
import io.github.shaonialife.cardeck.transport.Iap2LinkChannel
import io.github.shaonialife.cardeck.transport.StreamDuplexStream
import io.github.shaonialife.cardeck.util.DeviceIdentity
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * 手机侧（iPhone 角色）**主动连接车机**的无线 iAP2 RFCOMM 客户端 —— 真车阶段新增。
 *
 * 真无线 CarPlay 建链方向（对照 carplay-wifi-extractor client 模式，已在真车验证）：
 * 手机与车机完成系统级蓝牙配对后，由**手机主动连入**车机 SDP 广播的配件端服务
 * （UUID 00000000-deca-fade-deca-deafdecacaff，奥迪 MIB3 SDP 实测存在）；
 * 车机从不主动回连手机（测试台 DiPlay 会回连，那是接收端的测试行为）。
 *
 * 连上后复用与测试台完全相同的发送端 bring-up（[Iap2SenderSession]），
 * 成功时回调 [onEndpoint] 交出热点凭据与 AirPlay 端点。
 */
class Iap2BluetoothClient(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onEndpoint: (Iap2SenderSession.CarPlayEndpoint) -> Unit = {},
    /** 0x5703 一到即触发（绑 WiFi + 广播 _carplay-ctrl），真车 0x4301 的前置条件。 */
    private val onWifiCredentials: (Iap2SenderSession.WifiConfiguration) -> Unit = {},
    /** Phase 1 之后车机补发 0x4301（CarPlay 窗口晚开）时交给主控热更新端点。 */
    private val onEndpointUpdate: (Iap2SenderSession.CarPlayEndpoint) -> Unit = onEndpoint,
    /** 目标车机（动态读取：选择后无需重启链路，下一轮尝试即生效）。 */
    private val targetProvider: () -> TargetDevicePrefs.Target? = { null },
    /** 连续 3 次收到车机 DETECT 重置或 0 字节协商超时时触发一次 UI 告警，提醒用户排查或重启中控。 */
    private val onHeadUnitResetAlert: ((deviceName: String, consecutiveCount: Int, kind: HeadUnitAlertKind) -> Unit)? = null,
) {
    enum class HeadUnitAlertKind {
        DETECT_RESET,
        SILENT_HANDSHAKE_TIMEOUT,
    }

    companion object {
        /**
         * 配件端（车机）无线 iAP2 服务 UUID。
         * 手机端 UUID 是 …cafe（xcertplay IAP2_IPHONE_UUID），配件端是 …caff。
         */
        val ACCESSORY_IAP2_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacaff")

        private const val SESSION_TIMEOUT_MILLIS = 90_000L
        private const val RETRY_DELAY_MILLIS = 3_000L
        private const val FAILURE_LOG_THROTTLE_MILLIS = 15_000L

        /** 「蓝牙已连接→已断开」日志节流（车机可能反复自动重连，避免刷屏）。 */
        private const val PROFILE_LOG_THROTTLE_MILLIS = 15_000L
    }

    private data class SessionOutcome(
        val peerResetByDetect: Boolean,
        val silentHandshakeTimeout: Boolean,
        val endpointDelivered: Boolean,
    )

    private var thread: Thread? = null
    private val currentSocket = AtomicReference<BluetoothSocket?>(null)
    private val backoffPolicy = CarPlayReconnectBackoffPolicy()

    /**
     * 客户端线程世代号：start()/stop() 都会递增。卡在阻塞 connect() 里的线程被
     * stop() 解除阻塞后（关闭 connecting socket），会因世代不符直接退出——
     * 防止「stop 后线程残活、用户再次启动时新旧两代并发连车机」
     * （2026-10-11 实测：多个僵尸线程并发 RFCOMM 会让车机频繁拆链）。
     */
    private val generation =
        java.util.concurrent.atomic
            .AtomicLong(0)

    @Volatile
    private var activeChannel: Iap2LinkChannel? = null

    @Volatile
    private var running = false

    /** 目标设备不在已配对列表的提示节流（避免每 3 秒刷屏）。 */
    private var lastTargetMissingLogAt = 0L

    /** 「蓝牙已连接→已断开」日志节流时间戳。 */
    private var lastProfileLogAt = 0L

    val isRunning: Boolean get() = running

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    fun start(): Boolean {
        if (running) return true
        if (!hasPermission()) {
            log("BT-C: 缺少 BLUETOOTH_CONNECT 权限")
            return false
        }
        val adapter =
            try {
                context.getSystemService(BluetoothManager::class.java)?.adapter
            } catch (_: Exception) {
                null
            }
        if (adapter == null || !adapter.isEnabled) {
            log("BT-C: 蓝牙不可用或未开启")
            return false
        }
        backoffPolicy.reset()
        running = true
        val myGeneration = generation.incrementAndGet()
        val target = targetProvider()
        log(
            "BT-C: 启动——将主动连入车机的无线 iAP2 服务（…caff）" +
                if (target != null) {
                    "，目标：「${target.name}」${target.address}（只连该设备）"
                } else {
                    "（未指定目标：依次尝试全部候选设备，可在「连接准备」中指定）"
                },
        )
        Thread({ connectLoop(myGeneration) }, "iap2-bt-client").apply {
            isDaemon = true
            thread = this
            start()
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun connectLoop(myGeneration: Long) {
        val adapter =
            try {
                context.getSystemService(BluetoothManager::class.java)?.adapter
            } catch (_: Exception) {
                null
            } ?: return
        var lastFailureLogAt = 0L
        var gmAttempts = 0
        while (running && generation.get() == myGeneration) {
            // 静默降噪（2026-10-10 用户实测后启用）——会话期间完全静默，不产生任何连接尝试/日志：
            //  - inboundActive：接收端正在连我们（两条 RFCOMM 会互相踩；Audi 实测双会话混乱）
            //  - sessionActive：CarPlay 会话已建立（已拿到端点）——与其它接收端的连接尝试全部暂停
            if (BtSessionGate.inboundActive || BtSessionGate.sessionActive) {
                sleepQuietly(2_000)
                continue
            }
            val targetSnapshot = targetProvider()
            val isGmTarget = CarPlayReconnectBackoffPolicy.isGmHeadUnit(targetSnapshot?.name)
            val candidates = candidateDevices(adapter)
            if (candidates.isEmpty()) {
                log("BT-C: 没有已配对的蓝牙设备——请先在系统设置里与车机完成蓝牙配对")
                sleepQuietly(RETRY_DELAY_MILLIS * 3)
                continue
            }
            var connected: BluetoothSocket? = null
            var connectedName = targetSnapshot?.name ?: "车机"
            for (device in candidates) {
                if (!running || generation.get() != myGeneration) return
                val name =
                    try {
                        device.name
                    } catch (_: SecurityException) {
                        null
                    } ?: device.address
                runCatching { adapter.cancelDiscovery() }
                // 「只配对、不连接」仅用于非 GM 车机且未进入 DETECT 锁定退避态时：
                // GM/Buick 车系或连续 3 次 DETECT 重置后严禁踢断 HFP/A2DP 轰炸车机。
                if (backoffPolicy.shouldDisconnectProfiles(name)) {
                    val dropped = BtProfiles.disconnect(context, device)
                    if (dropped.isNotEmpty()) {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastProfileLogAt > PROFILE_LOG_THROTTLE_MILLIS) {
                            lastProfileLogAt = now
                            val left = BtProfiles.stillConnected(context, device.address)
                            log(
                                "BT-C: $name 处于蓝牙已连接状态（${dropped.joinToString("/")}）——已断开" +
                                    if (left.isEmpty()) "" else "（仍有 ${left.joinToString("/")} 在线）",
                            )
                            log("BT-C: 车机在「蓝牙已连接」状态下不接受 CarPlay——保持仅配对")
                        }
                    }
                }
                val socket = tryConnect(device)
                if (socket != null) {
                    log("BT-C: ✓ 已连入 $name 的无线 iAP2 服务（RFCOMM 建立）")
                    connected = socket
                    connectedName = name
                    break
                } else {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastFailureLogAt > FAILURE_LOG_THROTTLE_MILLIS) {
                        lastFailureLogAt = now
                        log("BT-C: 连接 $name 失败（车机未就绪或不在无线配对窗口），${if (isGmTarget) "6" else "3"} 秒后重试…")
                    }
                }
            }
            if (connected == null) {
                val quiet =
                    when {
                        backoffPolicy.isInAlertBackoff -> 30_000L
                        isGmTarget && gmAttempts >= 3 -> 30_000L
                        isGmTarget -> 9_000L
                        else -> RETRY_DELAY_MILLIS
                    }
                sleepQuietly(quiet)
                continue
            }
            if (generation.get() != myGeneration) {
                // stop() 与 connect() 成功竞争：本线程已过期，不建会话
                currentSocket.compareAndSet(connected, null)
                runCatching { connected.close() }
                return
            }
            val isGmPeer = isGmTarget || CarPlayReconnectBackoffPolicy.isGmHeadUnit(connectedName)
            if (isGmPeer) {
                gmAttempts += 1
                log("BT-C T39: GM/Buick RFCOMM session #$gmAttempts start (name=$connectedName; no HFP/A2DP disconnect)")
            }
            val outcome = runSession(connected)
            if (!running || generation.get() != myGeneration) break
            if (isGmPeer) {
                log("BT-C T39: GM/Buick RFCOMM session #$gmAttempts ended; outbound reconnect remains enabled")
            }
            val retryDelay =
                when {
                    outcome.peerResetByDetect -> {
                        val action = backoffPolicy.recordDetectReset()
                        val profileStatus =
                            if (isGmPeer) {
                                "GM/Buick 策略保持不断开 HFP/A2DP"
                            } else {
                                "停止断开 HFP/A2DP=${action.suppressProfileDisconnect}"
                            }
                        log(
                            "BT-C: 车机「$connectedName」连续第 ${action.consecutiveCount} 次以 DETECT 重置链路；" +
                                "$profileStatus，退避 ${action.retryDelayMillis / 1000}s",
                        )
                        if (action.shouldAlertUser) {
                            onHeadUnitResetAlert?.invoke(
                                connectedName,
                                action.consecutiveCount,
                                HeadUnitAlertKind.DETECT_RESET,
                            )
                        }
                        action.retryDelayMillis
                    }

                    outcome.silentHandshakeTimeout -> {
                        val action = backoffPolicy.recordSilentHandshakeTimeout()
                        val profileStatus =
                            if (isGmPeer) {
                                "GM/Buick 策略保持不断开 HFP/A2DP"
                            } else {
                                "停止断开 HFP/A2DP=${action.suppressProfileDisconnect}"
                            }
                        log(
                            "BT-C: 车机「$connectedName」连续第 ${action.consecutiveCount} 次 iAP2 0 字节无响应超时；" +
                                "$profileStatus，退避 ${action.retryDelayMillis / 1000}s",
                        )
                        if (action.shouldAlertUser) {
                            onHeadUnitResetAlert?.invoke(
                                connectedName,
                                action.consecutiveCount,
                                HeadUnitAlertKind.SILENT_HANDSHAKE_TIMEOUT,
                            )
                        }
                        action.retryDelayMillis
                    }

                    outcome.endpointDelivered -> {
                        gmAttempts = 0
                        if (isGmPeer) 6_000L else RETRY_DELAY_MILLIS
                    }

                    else -> backoffPolicy.recordNormalFailure(isGmPeer, gmAttempts)
                }
            if (isGmPeer || outcome.peerResetByDetect || outcome.silentHandshakeTimeout) {
                log("BT-C T41: RFCOMM session finished; cooldown=${retryDelay / 1000}s (stop button interrupts)")
            }
            sleepQuietly(retryDelay)
        }
        log("BT-C: 客户端已停止")
    }

    /**
     * 候选设备：优先 SDP 缓存里带配件端 UUID 的已配对设备；
     * 缓存缺失时退化为全部已配对设备（connect 时的 SDP 查询会自行过滤）。
     * 指定了目标车机时**只返回该设备**（用户配对了多台车机时避免误连）。
     */
    @SuppressLint("MissingPermission")
    private fun candidateDevices(adapter: android.bluetooth.BluetoothAdapter): List<BluetoothDevice> {
        val bonded =
            try {
                adapter.bondedDevices?.toList().orEmpty()
            } catch (_: SecurityException) {
                emptyList()
            }
        targetProvider()?.let { target ->
            // 目标策略：地址命中即唯一候选——不再按 SDP 缓存过滤（缓存可能缺失，
            // 而用户显式指定就该尝试）；目标不在已配对列表时给一次提示并空转等待。
            val hit = bonded.filter { TargetDevicePrefs.matches(target, it.address) }
            if (hit.isEmpty()) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastTargetMissingLogAt > FAILURE_LOG_THROTTLE_MILLIS) {
                    lastTargetMissingLogAt = now
                    log(
                        "BT-C: 目标设备「${target.name}」(${target.address}) 不在已配对列表" +
                            "——请到系统蓝牙设置完成配对，或在「连接准备」改选目标",
                    )
                }
                return emptyList()
            }
            return hit
        }
        val withService =
            bonded.filter { device ->
                device.uuids?.any { it.uuid == ACCESSORY_IAP2_UUID } == true
            }
        return if (withService.isNotEmpty()) withService else bonded
    }

    @SuppressLint("MissingPermission")
    private fun tryConnect(device: BluetoothDevice): BluetoothSocket? {
        val socket =
            try {
                device.createRfcommSocketToServiceRecord(ACCESSORY_IAP2_UUID)
            } catch (error: IOException) {
                return null
            }
        // 连接前就登记：connect() 是阻塞调用（SDP 查询 + 建链最长可达数十秒），
        // stop() 只有能拿到 socket 引用才能 close() 打断它，否则线程会滞留。
        currentSocket.set(socket)
        return try {
            socket.connect()
            socket
        } catch (error: IOException) {
            currentSocket.compareAndSet(socket, null)
            runCatching { socket.close() }
            null
        }
    }

    private fun runSession(socket: BluetoothSocket): SessionOutcome {
        val stream =
            StreamDuplexStream(socket.inputStream, socket.outputStream) {
                runCatching { socket.close() }
            }
        val channel = Iap2LinkChannel(stream, name = "iap2-bt-car") { line -> log(line) }
        activeChannel = channel
        var peerResetByDetect = false
        var silentHandshakeTimeout = false
        var endpointDelivered = false
        val onEndpointTracked: (Iap2SenderSession.CarPlayEndpoint) -> Unit = { ep ->
            endpointDelivered = true
            backoffPolicy.recordSuccess()
            onEndpoint(ep)
        }
        val onEndpointUpdateTracked: (Iap2SenderSession.CarPlayEndpoint) -> Unit = { ep ->
            endpointDelivered = true
            backoffPolicy.recordSuccess()
            onEndpointUpdate(ep)
        }
        try {
            // T10: 优先复用冷启/首轮已缓存的真实蓝牙 MAC（0ms 命中），仅缺失时触发 Shizuku 重查
            var mac = DeviceIdentity.cachedBluetoothMac() ?: DeviceIdentity.bluetoothMac(context, forceRetry = true)
            repeat(3) {
                if (mac == DeviceIdentity.PLACEHOLDER_MAC) {
                    try {
                        Thread.sleep(600)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return SessionOutcome(
                            peerResetByDetect = false,
                            silentHandshakeTimeout = false,
                            endpointDelivered = false,
                        )
                    }
                    mac = DeviceIdentity.bluetoothMac(context, forceRetry = true)
                }
            }
            log("BT-C T10: pre-session identity=" + if (mac == DeviceIdentity.PLACEHOLDER_MAC) "unavailable" else mac)
            val postAckWaitMs =
                if (backoffPolicy.consecutiveDetectResets > 0) {
                    Iap2SenderSession.BUICK_POST_ACK108_RECOVERY_WAIT_MS
                } else {
                    Iap2SenderSession.BUICK_POST_ACK108_WAIT_MS
                }
            channel.runSenderSession(
                context,
                SESSION_TIMEOUT_MILLIS,
                log,
                onEndpointTracked,
                onWifiCredentials,
                onEndpointUpdateTracked,
                buickPostAck108WaitMs = postAckWaitMs,
            )
        } catch (error: Iap2PeerDetectResetException) {
            peerResetByDetect = true
            log("BT-C: SESSION 失败（车机 DETECT 重置） - ${error.message}")
        } catch (error: Iap2SilentHandshakeTimeoutException) {
            silentHandshakeTimeout = true
            log("BT-C: SESSION 失败（0 字节握手超时） - ${error.message}")
        } catch (error: IOException) {
            if (channel.peerResetByDetect) peerResetByDetect = true
            log("BT-C: SESSION 失败 - ${error.message}")
            if (error.message?.contains("Buick T") == true) {
                log("BT-C T39: Buick 诊断结束；保留受控的主动重连（不重启车机）")
            }
        } finally {
            if (channel.peerResetByDetect) peerResetByDetect = true
            synchronized(this) {
                if (activeChannel === channel) activeChannel = null
            }
            currentSocket.compareAndSet(socket, null)
            runCatching { socket.close() }
            channel.close()
            log(if (running) "BT-C: 本轮会话结束（自动重连仍启用）" else "BT-C: 本轮会话结束（诊断模式已停止自动重连）")
        }
        return SessionOutcome(
            peerResetByDetect = peerResetByDetect,
            silentHandshakeTimeout = silentHandshakeTimeout,
            endpointDelivered = endpointDelivered,
        )
    }

    /** 主动结束当前 BT 控制会话（不影响重连循环）。供 AirPlay 配对前复现控制通道退役状态。 */
    fun detachCurrentSession() {
        activeChannel?.let { channel ->
            activeChannel = null
            channel.close()
            log("BT-C: 已主动断开当前控制会话")
        }
        currentSocket.getAndSet(null)?.let { runCatching { it.close() } }
    }

    fun stop() {
        running = false
        backoffPolicy.reset()
        // 递增世代：即便有线程卡在 connect()，事后也会因世代不符自杀，不会在下次启动时复活
        generation.incrementAndGet()
        currentSocket.getAndSet(null)?.let { runCatching { it.close() } }
        activeChannel?.let { runCatching { it.close() } }
        thread?.interrupt()
        thread = null
        log("BT-C: 已停止")
    }

    private fun sleepQuietly(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (_: InterruptedException) {
        }
    }
}

/**
 * 入站会话门闸：车机主动连入的 iAP2 会话活跃期间，出站客户端暂停连接尝试。
 * 目的：车机通常只有单条无线 iAP2 上下文，双向同时建链会让双方互相干扰。
 */
object BtSessionGate {
    /** 入站（车机主动连入）的 iAP2 会话活跃：出站暂停，避免两条 RFCOMM 互相踩。 */
    @Volatile
    var inboundActive: Boolean = false

    /**
     * CarPlay 会话已建立（任一路径成功拿到端点后置位，由 SessionController 维护）：
     * 暂停一切出站连接尝试（静默降噪）——典型表现为连着 DiPlay 时不再探测 Audi。
     * 会话结束/手动断开时由 SessionController 清除。
     */
    @Volatile
    var sessionActive: Boolean = false
}
