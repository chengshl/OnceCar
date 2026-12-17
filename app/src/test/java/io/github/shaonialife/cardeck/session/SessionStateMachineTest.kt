package io.github.shaonialife.cardeck.session

import io.github.shaonialife.cardeck.iap2.Iap2SenderSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话连接状态机全量回归单测：
 * 锁定历史上所有高频竞态与漏清状态隐患（P0-1 断流清热点绑定、T38 迟到 onEnded、
 * 推流中冗余 0x4301/0x5703、晚到 0x4301 热更新、配对失败恢复蓝牙门闸、用户取消使旧任务失效）。
 */
class SessionStateMachineTest {
    private fun endpoint(
        ssid: String = "E5",
        ips: List<String> = listOf("fe80::3c79:cdff:fe63:aec0"),
        port: Int = 7000,
    ) = Iap2SenderSession.CarPlayEndpoint(
        ssid = ssid,
        passphrase = "secret",
        channel = 36,
        securityType = 2,
        airPlayPort = port,
        deviceIdentifier = "30:DF:17:9F:AE:4C",
        publicKey = null,
        sourceVersion = "450.14",
        ipAddresses = ips,
    )

    private fun wifi(ssid: String = "E5") =
        Iap2SenderSession.WifiConfiguration(ssid = ssid, passphrase = "secret", channel = 36, securityType = 2)

    @Test
    fun fullLifecycleAndDisconnectStreamClearsWifiBindingAndResumesBluetoothGate() {
        val sm = SessionStateMachine()

        val start = sm.reduce(SessionEvent.UserStart)
        assertTrue(start.current is SessionPhase.Listening)
        assertTrue(start.effects.any { it is SessionEffect.StartTransports })
        assertTrue(start.effects.contains(SessionEffect.SyncBtSessionGate(false)))

        val ep = endpoint()
        val gotEp = sm.reduce(SessionEvent.EndpointReceived(ep, "主动连车机"))
        val prep = gotEp.current as SessionPhase.PreparingWifi
        assertTrue(sm.isStartingAttempt())
        assertTrue(gotEp.effects.any { it is SessionEffect.PrepareWifiForEndpoint && it.attemptId == prep.attemptId })

        val wifiOk = sm.reduce(SessionEvent.WifiPrepared(prep.attemptId, bound = true))
        val pairing = wifiOk.current as SessionPhase.Pairing
        assertEquals(prep.attemptId, pairing.attemptId)
        assertTrue(wifiOk.effects.contains(SessionEffect.SyncBtSessionGate(true)))
        assertTrue(wifiOk.effects.any { it is SessionEffect.StartAirPlayAttempt && it.attemptId == pairing.attemptId })

        val started = sm.reduce(SessionEvent.StreamStarted(pairing.attemptId))
        assertTrue(started.current is SessionPhase.Streaming)
        assertTrue(started.effects.contains(SessionEffect.SetPhaseHint(null)))
        assertFalse(sm.isStartingAttempt())
        assertTrue(sm.isStreaming())

        // 离车断流：必须触发 TEARDOWN 退役、清空 Wi-Fi 绑定（releaseConnector=true）、恢复蓝牙探测门闸
        val ended = sm.reduce(SessionEvent.StreamEnded(pairing.attemptId))
        assertTrue(ended.current is SessionPhase.Listening)
        assertTrue(ended.effects.any { it is SessionEffect.RetireAttempt && it.attemptId == pairing.attemptId && it.attemptTeardown })
        assertTrue(ended.effects.contains(SessionEffect.ResetWifiBinding(releaseConnector = true)))
        assertTrue(ended.effects.contains(SessionEffect.SyncBtSessionGate(false)))

        // 再次上车收到新 0x4301：必须进入新 attemptId 的 PreparingWifi
        val secondEp = sm.reduce(SessionEvent.EndpointReceived(ep, "主动连车机"))
        val secondPrep = secondEp.current as SessionPhase.PreparingWifi
        assertTrue(secondPrep.attemptId > prep.attemptId)
    }

    @Test
    fun staleOnEndedFromPreviousAttemptNeverKillsNewSession() {
        val sm = SessionStateMachine()
        sm.reduce(SessionEvent.UserStart)
        val firstAttempt = (sm.reduce(SessionEvent.EndpointReceived(endpoint(), "主动连车机")).current as SessionPhase.PreparingWifi).attemptId
        sm.reduce(SessionEvent.WifiPrepared(firstAttempt, bound = true))
        sm.reduce(SessionEvent.PairingFailed(firstAttempt))

        // 启动第二代会话并进入推流态
        val secondAttempt = (sm.reduce(SessionEvent.EndpointReceived(endpoint(), "主动连车机")).current as SessionPhase.PreparingWifi).attemptId
        sm.reduce(SessionEvent.WifiPrepared(secondAttempt, bound = true))
        sm.reduce(SessionEvent.StreamStarted(secondAttempt))
        assertTrue(sm.isStreaming())

        // 第一代的迟到 StreamEnded 绝不能破坏第二代会话
        val stale = sm.reduce(SessionEvent.StreamEnded(firstAttempt))
        assertTrue(stale.current is SessionPhase.Streaming)
        assertEquals(secondAttempt, (stale.current as SessionPhase.Streaming).attemptId)
        assertFalse(stale.effects.any { it is SessionEffect.RetireAttempt })
        assertFalse(stale.effects.any { it is SessionEffect.ResetWifiBinding })
    }

    @Test
    fun streamingIgnoresRedundantEndpointsAndOnlyUpdatesPskForWifiCredentials() {
        val sm = SessionStateMachine()
        sm.reduce(SessionEvent.UserStart)
        val attempt = (sm.reduce(SessionEvent.EndpointReceived(endpoint(), "车机回连")).current as SessionPhase.PreparingWifi).attemptId
        sm.reduce(SessionEvent.WifiPrepared(attempt, bound = true))
        sm.reduce(SessionEvent.StreamStarted(attempt))

        val dupEp = sm.reduce(SessionEvent.EndpointReceived(endpoint(), "车机回连"))
        assertTrue(dupEp.current is SessionPhase.Streaming)
        assertFalse(dupEp.effects.any { it is SessionEffect.PrepareWifiForEndpoint || it is SessionEffect.RetireAttempt })

        val dupWifi = sm.reduce(SessionEvent.WifiCredentialsReceived(wifi()))
        assertTrue(dupWifi.current is SessionPhase.Streaming)
        assertTrue(dupWifi.effects.any { it is SessionEffect.UpdateLastWifiPsk })
        assertFalse(dupWifi.effects.any { it is SessionEffect.AutoJoinWifi })
    }

    @Test
    fun lateEndpointUpdatesPreparingAndHotUpdatesPairing() {
        val sm = SessionStateMachine()
        sm.reduce(SessionEvent.UserStart)
        val prep = sm.reduce(SessionEvent.EndpointReceived(endpoint(ips = listOf("fe80::1")), "主动连车机")).current as SessionPhase.PreparingWifi

        val updatedEp = endpoint(ips = listOf("198.51.100.71", "fe80::1"))
        val inPrep = sm.reduce(SessionEvent.LateEndpointReceived(updatedEp))
        assertEquals(updatedEp, (inPrep.current as SessionPhase.PreparingWifi).endpoint)

        sm.reduce(SessionEvent.WifiPrepared(prep.attemptId, bound = true))
        val hotterEp = endpoint(ips = listOf("198.51.100.88"), port = 7001)
        val inPairing = sm.reduce(SessionEvent.LateEndpointReceived(hotterEp))
        assertTrue(inPairing.current is SessionPhase.Pairing)
        assertTrue(inPairing.effects.contains(SessionEffect.HotUpdatePairingEndpoint(prep.attemptId, hotterEp)))
    }

    @Test
    fun wifiBindFailureAndPairingFailureAlwaysUnlockBtGate() {
        val sm = SessionStateMachine()
        sm.reduce(SessionEvent.UserStart)

        val a1 = (sm.reduce(SessionEvent.EndpointReceived(endpoint(), "主动连车机")).current as SessionPhase.PreparingWifi).attemptId
        val wifiFail = sm.reduce(SessionEvent.WifiPrepared(a1, bound = false, failureHint = "超时"))
        assertTrue(wifiFail.current is SessionPhase.Listening)
        assertTrue(wifiFail.effects.contains(SessionEffect.SyncBtSessionGate(false)))
        assertFalse(sm.isStartingAttempt())

        val a2 = (sm.reduce(SessionEvent.EndpointReceived(endpoint(), "主动连车机")).current as SessionPhase.PreparingWifi).attemptId
        sm.reduce(SessionEvent.WifiPrepared(a2, bound = true))
        val pairFail = sm.reduce(SessionEvent.PairingFailed(a2, failureHint = "配对失败"))
        assertTrue(pairFail.current is SessionPhase.Listening)
        assertTrue(pairFail.effects.any { it is SessionEffect.RetireAttempt && it.attemptId == a2 && !it.attemptTeardown })
        assertTrue(pairFail.effects.contains(SessionEffect.SyncBtSessionGate(false)))
    }

    @Test
    fun userCancelInvalidatesInFlightEpochAndAttemptCallbacks() {
        val sm = SessionStateMachine()
        val epoch1 = (sm.reduce(SessionEvent.UserStart).current as SessionPhase.Listening).epoch
        val attempt1 = (sm.reduce(SessionEvent.EndpointReceived(endpoint(), "主动连车机")).current as SessionPhase.PreparingWifi).attemptId
        assertTrue(sm.isEpochActive(epoch1))
        assertTrue(sm.isAttemptActive(attempt1))

        val cancelled = sm.reduce(SessionEvent.UserCancel)
        assertEquals(SessionPhase.Idle, cancelled.current)
        assertFalse(sm.isEpochActive(epoch1))
        assertFalse(sm.isAttemptActive(attempt1))
        assertTrue(cancelled.effects.contains(SessionEffect.StopAllTransports(cancelled = true)))
        assertTrue(cancelled.effects.contains(SessionEffect.SyncBtSessionGate(false)))

        // 取消后迟到的 WifiPrepared / StreamStarted 全部被拦截
        assertEquals(SessionPhase.Idle, sm.reduce(SessionEvent.WifiPrepared(attempt1, bound = true)).current)
        assertEquals(SessionPhase.Idle, sm.reduce(SessionEvent.StreamStarted(attempt1)).current)
    }

    @Test
    fun buickVirtualIapHandoverOnlyFiresForActiveStreamingAttempt() {
        val sm = SessionStateMachine()
        sm.reduce(SessionEvent.UserStart)
        val a1 = (sm.reduce(SessionEvent.EndpointReceived(endpoint(), "主动连车机")).current as SessionPhase.PreparingWifi).attemptId
        sm.reduce(SessionEvent.WifiPrepared(a1, bound = true))

        // 配对尚未进入 Streaming 不触发
        val tooEarly = sm.reduce(SessionEvent.BuickVirtualIapAuthenticated(a1))
        assertFalse(tooEarly.effects.any { it is SessionEffect.RetireBuickRfcommHandover })

        sm.reduce(SessionEvent.StreamStarted(a1))
        // 匹配当前推流 attempt 才触发
        val ok = sm.reduce(SessionEvent.BuickVirtualIapAuthenticated(a1))
        assertTrue(ok.effects.contains(SessionEffect.RetireBuickRfcommHandover(a1)))

        // 不匹配的 attempt 忽略
        val mismatch = sm.reduce(SessionEvent.BuickVirtualIapAuthenticated(a1 + 99))
        assertFalse(mismatch.effects.any { it is SessionEffect.RetireBuickRfcommHandover })
    }
}
