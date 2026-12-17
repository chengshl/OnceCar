package io.github.shaonialife.cardeck.session

import io.github.shaonialife.cardeck.iap2.Iap2SenderSession

/**
 * 连接生命周期单一状态真源（纯 Kotlin，无 Android 依赖，供 JVM 单测锁死全部并发竞态）。
 *
 * 设计目标：
 *  1. 用显式 [SessionPhase] 取代散落的 sessionStarting / connectCancelled / BtSessionGate 手动置位；
 *  2. 用单调递增的 [epoch]（连接总代次）与 [attemptId]（单次投屏尝试代次）拦截所有迟到异步回调；
 *  3. 明确区分三档清理边界：
 *     - [SessionEffect.RetireAttempt]：仅退役投屏管线，严禁断蓝牙 RFCOMM（兼容 DiPlay/Audi）；
 *     - [SessionEffect.ResetWifiBinding]：清空热点绑定标记并按需释放旧句柄（根治 P0-1）；
 *     - [SessionEffect.StopAllTransports]：用户取消/断开终态全停。
 */
internal sealed interface SessionPhase {
    data object Idle : SessionPhase

    /** 蓝牙与 ctrl 广播运行中，等待车机下发 0x5703 / 0x4301。 */
    data class Listening(
        val epoch: Long,
    ) : SessionPhase

    /** 已收到车机端点，正在校验/等待/绑定车机物理 Wi-Fi。 */
    data class PreparingWifi(
        val epoch: Long,
        val attemptId: Long,
        val ssid: String,
        val source: String,
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
    ) : SessionPhase

    /** 物理 Wi-Fi 已就绪，正在执行 AirPlay 配对 / SETUP / RECORD。 */
    data class Pairing(
        val epoch: Long,
        val attemptId: Long,
        val ssid: String,
        val source: String,
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
    ) : SessionPhase

    /** 视频流已启动并处于推流态。 */
    data class Streaming(
        val epoch: Long,
        val attemptId: Long,
        val ssid: String,
        val source: String,
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
    ) : SessionPhase
}

internal sealed interface SessionEvent {
    data object UserStart : SessionEvent

    data object UserCancel : SessionEvent

    data object UserDisconnect : SessionEvent

    data class WifiCredentialsReceived(
        val wifi: Iap2SenderSession.WifiConfiguration,
    ) : SessionEvent

    data class EndpointReceived(
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
        val source: String,
    ) : SessionEvent

    data class LateEndpointReceived(
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
    ) : SessionEvent

    data class WifiPrepared(
        val attemptId: Long,
        val bound: Boolean,
        val failureHint: String? = null,
    ) : SessionEvent

    data class WifiLost(
        val ssid: String,
    ) : SessionEvent

    data class StreamStarted(
        val attemptId: Long,
    ) : SessionEvent

    data class PairingFailed(
        val attemptId: Long,
        val failureHint: String? = null,
    ) : SessionEvent

    data class StreamEnded(
        val attemptId: Long,
    ) : SessionEvent

    data class BuickVirtualIapAuthenticated(
        val attemptId: Long,
    ) : SessionEvent
}

internal sealed interface SessionEffect {
    data class StartTransports(
        val epoch: Long,
    ) : SessionEffect

    data class StopAllTransports(
        val cancelled: Boolean,
    ) : SessionEffect

    data class UpdateLastWifiPsk(
        val passphrase: String,
    ) : SessionEffect

    data class NotifySsid(
        val ssid: String,
    ) : SessionEffect

    data class AutoJoinWifi(
        val epoch: Long,
        val wifi: Iap2SenderSession.WifiConfiguration,
    ) : SessionEffect

    data class PrepareWifiForEndpoint(
        val epoch: Long,
        val attemptId: Long,
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
        val source: String,
    ) : SessionEffect

    data class StartAirPlayAttempt(
        val epoch: Long,
        val attemptId: Long,
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
        val source: String,
    ) : SessionEffect

    data class HotUpdatePairingEndpoint(
        val attemptId: Long,
        val endpoint: Iap2SenderSession.CarPlayEndpoint,
    ) : SessionEffect

    data class RetireAttempt(
        val attemptId: Long?,
        val attemptTeardown: Boolean = false,
    ) : SessionEffect

    data class ResetWifiBinding(
        val releaseConnector: Boolean,
    ) : SessionEffect

    data class RetireBuickRfcommHandover(
        val attemptId: Long,
    ) : SessionEffect

    data class SyncBtSessionGate(
        val sessionActive: Boolean,
    ) : SessionEffect

    data class SetPhaseHint(
        val hint: String?,
    ) : SessionEffect

    data class Log(
        val message: String,
    ) : SessionEffect
}

internal class SessionStateMachine {
    data class Transition(
        val previous: SessionPhase,
        val current: SessionPhase,
        val effects: List<SessionEffect>,
    )

    @Volatile
    var phase: SessionPhase = SessionPhase.Idle
        private set

    private var epochCounter: Long = 0L
    private var attemptCounter: Long = 0L

    @Synchronized
    fun currentEpoch(): Long =
        when (val p = phase) {
            is SessionPhase.Idle -> epochCounter
            is SessionPhase.Listening -> p.epoch
            is SessionPhase.PreparingWifi -> p.epoch
            is SessionPhase.Pairing -> p.epoch
            is SessionPhase.Streaming -> p.epoch
        }

    @Synchronized
    fun isEpochActive(epoch: Long): Boolean = phase !is SessionPhase.Idle && currentEpoch() == epoch

    @Synchronized
    fun isAttemptActive(attemptId: Long): Boolean =
        when (val p = phase) {
            is SessionPhase.PreparingWifi -> p.attemptId == attemptId
            is SessionPhase.Pairing -> p.attemptId == attemptId
            is SessionPhase.Streaming -> p.attemptId == attemptId
            else -> false
        }

    fun isStartingAttempt(): Boolean =
        when (phase) {
            is SessionPhase.PreparingWifi, is SessionPhase.Pairing -> true
            else -> false
        }

    fun isStreaming(): Boolean = phase is SessionPhase.Streaming

    fun isActiveSession(): Boolean = phase !is SessionPhase.Idle

    @Synchronized
    fun reduce(event: SessionEvent): Transition {
        val prev = phase
        val effects = ArrayList<SessionEffect>()
        val next: SessionPhase =
            when (event) {
                is SessionEvent.UserStart -> {
                    if (prev is SessionPhase.Idle) {
                        val newEpoch = ++epochCounter
                        effects += SessionEffect.SetPhaseHint("蓝牙就绪，等待车机回连…")
                        effects += SessionEffect.SyncBtSessionGate(false)
                        effects += SessionEffect.StartTransports(newEpoch)
                        SessionPhase.Listening(newEpoch)
                    } else {
                        // 幂等：已在连接/推流中不重复递增代次，确保外部组件仍可补齐启动
                        effects += SessionEffect.StartTransports(currentEpoch())
                        prev
                    }
                }

                is SessionEvent.UserCancel -> {
                    ++epochCounter
                    effects += SessionEffect.Log("SESSION: 用户取消连接——正在停止蓝牙/WiFi 链路")
                    effects += SessionEffect.SyncBtSessionGate(false)
                    effects += SessionEffect.StopAllTransports(cancelled = true)
                    effects += SessionEffect.SetPhaseHint("已取消连接")
                    SessionPhase.Idle
                }

                is SessionEvent.UserDisconnect -> {
                    ++epochCounter
                    effects += SessionEffect.SyncBtSessionGate(false)
                    effects += SessionEffect.StopAllTransports(cancelled = false)
                    effects += SessionEffect.SetPhaseHint(null)
                    SessionPhase.Idle
                }

                is SessionEvent.WifiCredentialsReceived -> {
                    when (prev) {
                        is SessionPhase.Idle -> prev
                        is SessionPhase.Streaming -> {
                            effects += SessionEffect.UpdateLastWifiPsk(event.wifi.passphrase)
                            effects += SessionEffect.Log("0x5703 冗余凭据（会话推流中）——保持现有 WiFi 绑定与 ctrl 广播不变")
                            prev
                        }

                        is SessionPhase.Listening,
                        is SessionPhase.PreparingWifi,
                        is SessionPhase.Pairing,
                        -> {
                            effects += SessionEffect.NotifySsid(event.wifi.ssid)
                            effects += SessionEffect.UpdateLastWifiPsk(event.wifi.passphrase)
                            effects += SessionEffect.SetPhaseHint("拿到车机热点凭据，绑定 WiFi…")
                            effects += SessionEffect.AutoJoinWifi(currentEpoch(), event.wifi)
                            prev
                        }
                    }
                }

                is SessionEvent.EndpointReceived -> {
                    when (prev) {
                        is SessionPhase.Idle -> prev
                        is SessionPhase.Streaming -> {
                            effects += SessionEffect.Log(">>> [${event.source}] 会话推流中——忽略冗余端点（接收端周期重连的重复 0x4301）")
                            prev
                        }

                        is SessionPhase.PreparingWifi, is SessionPhase.Pairing -> {
                            effects += SessionEffect.Log(">>> [${event.source}] 已有会话在处理中，忽略本次端点（等待上一轮结束）")
                            prev
                        }

                        is SessionPhase.Listening -> {
                            val newAttempt = ++attemptCounter
                            effects +=
                                SessionEffect.Log(
                                    ">>> [${event.source}] 拿到接收端热点：SSID=${event.endpoint.ssid}；" +
                                        "密码=${if (event.endpoint.passphrase.isEmpty()) "(空)" else "已获取"}",
                                )
                            effects += SessionEffect.NotifySsid(event.endpoint.ssid)
                            if (event.endpoint.passphrase.isNotEmpty()) {
                                effects += SessionEffect.UpdateLastWifiPsk(event.endpoint.passphrase)
                            }
                            effects += SessionEffect.SetPhaseHint("蓝牙已连上车机，解析热点地址…")
                            effects += SessionEffect.PrepareWifiForEndpoint(prev.epoch, newAttempt, event.endpoint, event.source)
                            SessionPhase.PreparingWifi(
                                epoch = prev.epoch,
                                attemptId = newAttempt,
                                ssid = event.endpoint.ssid,
                                source = event.source,
                                endpoint = event.endpoint,
                            )
                        }
                    }
                }

                is SessionEvent.LateEndpointReceived -> {
                    when (prev) {
                        is SessionPhase.Idle -> prev
                        is SessionPhase.Streaming -> {
                            effects += SessionEffect.Log(">>> [晚到 0x4301] 会话推流中——忽略冗余端点更新")
                            prev
                        }

                        is SessionPhase.Listening -> {
                            val newAttempt = ++attemptCounter
                            effects += SessionEffect.NotifySsid(event.endpoint.ssid)
                            if (event.endpoint.passphrase.isNotEmpty()) {
                                effects += SessionEffect.UpdateLastWifiPsk(event.endpoint.passphrase)
                            }
                            effects += SessionEffect.SetPhaseHint("蓝牙已连上车机，解析热点地址…")
                            effects += SessionEffect.PrepareWifiForEndpoint(prev.epoch, newAttempt, event.endpoint, "晚到 0x4301")
                            SessionPhase.PreparingWifi(
                                epoch = prev.epoch,
                                attemptId = newAttempt,
                                ssid = event.endpoint.ssid,
                                source = "晚到 0x4301",
                                endpoint = event.endpoint,
                            )
                        }

                        is SessionPhase.PreparingWifi -> {
                            effects += SessionEffect.Log("WIFI: 准备热点期间吸收晚到 0x4301 端点更新")
                            prev.copy(endpoint = event.endpoint, ssid = event.endpoint.ssid.ifBlank { prev.ssid })
                        }

                        is SessionPhase.Pairing -> {
                            effects += SessionEffect.HotUpdatePairingEndpoint(prev.attemptId, event.endpoint)
                            prev.copy(endpoint = event.endpoint)
                        }
                    }
                }

                is SessionEvent.WifiPrepared -> {
                    if (prev !is SessionPhase.PreparingWifi || prev.attemptId != event.attemptId) {
                        prev
                    } else if (!event.bound) {
                        effects += SessionEffect.ResetWifiBinding(releaseConnector = false)
                        effects += SessionEffect.SyncBtSessionGate(false)
                        effects +=
                            SessionEffect.SetPhaseHint(
                                event.failureHint ?: "手机不在车机热点——请到 WLAN 设置加入 ${prev.ssid}",
                            )
                        SessionPhase.Listening(prev.epoch)
                    } else {
                        effects += SessionEffect.SyncBtSessionGate(true)
                        effects += SessionEffect.SetPhaseHint("AirPlay 配对中…")
                        effects += SessionEffect.StartAirPlayAttempt(prev.epoch, prev.attemptId, prev.endpoint, prev.source)
                        SessionPhase.Pairing(
                            epoch = prev.epoch,
                            attemptId = prev.attemptId,
                            ssid = prev.ssid,
                            source = prev.source,
                            endpoint = prev.endpoint,
                        )
                    }
                }

                is SessionEvent.WifiLost -> {
                    // 仅清理绑定记录；不强拆尚在容错窗内的推流，由 TCP/VideoSender 决定是否真正断流
                    effects += SessionEffect.ResetWifiBinding(releaseConnector = false)
                    prev
                }

                is SessionEvent.StreamStarted -> {
                    if (prev is SessionPhase.Pairing && prev.attemptId == event.attemptId) {
                        effects += SessionEffect.SyncBtSessionGate(true)
                        // 进入推流态立即清掉建链阶段提示，避免车机切屏暂停视频流时手机端残留「激活 CarPlay 会话（RECORD）…」
                        effects += SessionEffect.SetPhaseHint(null)
                        SessionPhase.Streaming(
                            epoch = prev.epoch,
                            attemptId = prev.attemptId,
                            ssid = prev.ssid,
                            source = prev.source,
                            endpoint = prev.endpoint,
                        )
                    } else {
                        prev
                    }
                }

                is SessionEvent.PairingFailed -> {
                    if (prev is SessionPhase.Pairing && prev.attemptId == event.attemptId) {
                        effects += SessionEffect.RetireAttempt(attemptId = prev.attemptId, attemptTeardown = false)
                        effects += SessionEffect.SyncBtSessionGate(false)
                        if (event.failureHint != null) {
                            effects += SessionEffect.SetPhaseHint(event.failureHint)
                        }
                        SessionPhase.Listening(prev.epoch)
                    } else {
                        prev
                    }
                }

                is SessionEvent.StreamEnded -> {
                    when {
                        prev is SessionPhase.Streaming && prev.attemptId == event.attemptId -> {
                            effects += SessionEffect.Log("SESSION T42: 当前视频流已结束——尝试标准 TEARDOWN 后清理会话")
                            effects += SessionEffect.RetireAttempt(attemptId = prev.attemptId, attemptTeardown = true)
                            effects += SessionEffect.ResetWifiBinding(releaseConnector = true)
                            effects += SessionEffect.SyncBtSessionGate(false)
                            effects += SessionEffect.SetPhaseHint("CarPlay 已断开，等待车机重新握手…")
                            effects += SessionEffect.Log(">>> CarPlay 会话结束——旧会话与热点绑定已清理，蓝牙探测恢复")
                            SessionPhase.Listening(prev.epoch)
                        }

                        prev is SessionPhase.Pairing && prev.attemptId == event.attemptId -> {
                            effects += SessionEffect.Log("SESSION T42: 配对期视频流已结束——清理会话与热点绑定")
                            effects += SessionEffect.RetireAttempt(attemptId = prev.attemptId, attemptTeardown = true)
                            effects += SessionEffect.ResetWifiBinding(releaseConnector = true)
                            effects += SessionEffect.SyncBtSessionGate(false)
                            effects += SessionEffect.SetPhaseHint("CarPlay 已断开，等待车机重新握手…")
                            SessionPhase.Listening(prev.epoch)
                        }

                        else -> {
                            effects += SessionEffect.Log("SESSION T38: 忽略已退役视频流的迟到 onEnded（attempt=${event.attemptId}，保护新会话）")
                            prev
                        }
                    }
                }

                is SessionEvent.BuickVirtualIapAuthenticated -> {
                    if (prev is SessionPhase.Streaming && prev.attemptId == event.attemptId) {
                        effects += SessionEffect.RetireBuickRfcommHandover(prev.attemptId)
                    } else {
                        effects += SessionEffect.Log("BT-C T44: handover skipped (attempt=${event.attemptId} not streaming)")
                    }
                    prev
                }
            }
        phase = next
        return Transition(previous = prev, current = next, effects = effects)
    }
}
