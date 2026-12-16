package io.github.shaonialife.cardeck.bt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-2 回归单测：锁定连续 DETECT 重置退避（30s/60s/120s）、停踢 HFP/A2DP 与单次告警。
 */
class CarPlayReconnectBackoffPolicyTest {
    @Test
    fun gmHeadUnitsNeverKickBluetoothProfilesRegardlessOfMac() {
        val policy = CarPlayReconnectBackoffPolicy()
        assertTrue(CarPlayReconnectBackoffPolicy.isGmHeadUnit("Buick-E5"))
        assertTrue(CarPlayReconnectBackoffPolicy.isGmHeadUnit("Cadillac_LYRIQ"))
        assertFalse(policy.shouldDisconnectProfiles("Buick-E5"))
        assertTrue(policy.shouldDisconnectProfiles("Audi MMI 3315"))
    }

    @Test
    fun threeConsecutiveDetectResetsStopProfileDisconnectApplyExponentialBackoffAndAlertOnce() {
        val policy = CarPlayReconnectBackoffPolicy()

        val first = policy.recordDetectReset()
        assertEquals(1, first.consecutiveCount)
        assertEquals(6_000L, first.retryDelayMillis)
        assertFalse(first.suppressProfileDisconnect)
        assertFalse(first.shouldAlertUser)
        assertTrue(policy.shouldDisconnectProfiles("Audi MMI 3315"))

        val second = policy.recordDetectReset()
        assertEquals(2, second.consecutiveCount)
        assertEquals(15_000L, second.retryDelayMillis)
        assertFalse(second.suppressProfileDisconnect)
        assertFalse(second.shouldAlertUser)
        assertTrue(policy.shouldDisconnectProfiles("Audi MMI 3315"))

        val third = policy.recordDetectReset()
        assertEquals(3, third.consecutiveCount)
        assertEquals(30_000L, third.retryDelayMillis)
        assertTrue(third.suppressProfileDisconnect)
        assertTrue(third.shouldAlertUser)
        assertFalse("连续 3 次 DETECT 重置后所有车型都应停止主动踢断 HFP/A2DP", policy.shouldDisconnectProfiles("Audi MMI 3315"))

        val fourth = policy.recordDetectReset()
        assertEquals(4, fourth.consecutiveCount)
        assertEquals(60_000L, fourth.retryDelayMillis)
        assertTrue(fourth.suppressProfileDisconnect)
        assertFalse("同一异常周期内不重复弹窗骚扰用户", fourth.shouldAlertUser)

        val fifth = policy.recordDetectReset()
        assertEquals(5, fifth.consecutiveCount)
        assertEquals(120_000L, fifth.retryDelayMillis)
        assertTrue(fifth.suppressProfileDisconnect)
        assertFalse(fifth.shouldAlertUser)

        val sixth = policy.recordDetectReset()
        assertEquals(120_000L, sixth.retryDelayMillis)

        // 成功拿到端点后必须清空计数与告警标记
        policy.recordSuccess()
        assertEquals(0, policy.consecutiveDetectResets)
        assertEquals(0, policy.consecutiveSilentTimeouts)
        assertFalse(policy.isInAlertBackoff)
        assertTrue(policy.shouldDisconnectProfiles("Audi MMI 3315"))
    }

    @Test
    fun threeConsecutiveSilentHandshakeTimeoutsTriggerBackoffAndSingleAlert() {
        val policy = CarPlayReconnectBackoffPolicy()

        val first = policy.recordSilentHandshakeTimeout()
        assertEquals(1, first.consecutiveCount)
        assertEquals(6_000L, first.retryDelayMillis)
        assertFalse(first.suppressProfileDisconnect)
        assertFalse(first.shouldAlertUser)

        val second = policy.recordSilentHandshakeTimeout()
        assertEquals(2, second.consecutiveCount)
        assertEquals(15_000L, second.retryDelayMillis)
        assertFalse(second.suppressProfileDisconnect)
        assertFalse(second.shouldAlertUser)

        val third = policy.recordSilentHandshakeTimeout()
        assertEquals(3, third.consecutiveCount)
        assertEquals(30_000L, third.retryDelayMillis)
        assertTrue(third.suppressProfileDisconnect)
        assertTrue(third.shouldAlertUser)
        assertTrue(policy.isInAlertBackoff)
        assertFalse("连续 3 次 0 字节超时后应停止主动踢断 HFP/A2DP", policy.shouldDisconnectProfiles("Audi MMI 3315"))

        val fourth = policy.recordSilentHandshakeTimeout()
        assertEquals(4, fourth.consecutiveCount)
        assertEquals(60_000L, fourth.retryDelayMillis)
        assertFalse("同周期 0 字节超时不重复弹窗", fourth.shouldAlertUser)

        val fifth = policy.recordSilentHandshakeTimeout()
        assertEquals(5, fifth.consecutiveCount)
        assertEquals(120_000L, fifth.retryDelayMillis)
        assertFalse(fifth.shouldAlertUser)

        policy.recordSuccess()
        assertEquals(0, policy.consecutiveSilentTimeouts)
        assertFalse(policy.isInAlertBackoff)
    }

    @Test
    fun switchingFromDetectResetToSilentTimeoutAlertsSeparatelyWhenThresholdReached() {
        val policy = CarPlayReconnectBackoffPolicy()
        repeat(3) { policy.recordDetectReset() }
        assertEquals(3, policy.consecutiveDetectResets)

        // 车机从 DETECT 重置转为 0 字节彻底僵死：计数切换，连续 3 次后触发新的无响应弹窗
        val s1 = policy.recordSilentHandshakeTimeout()
        assertEquals(0, policy.consecutiveDetectResets)
        assertEquals(1, s1.consecutiveCount)
        assertFalse(s1.shouldAlertUser)

        val s2 = policy.recordSilentHandshakeTimeout()
        assertFalse(s2.shouldAlertUser)

        val s3 = policy.recordSilentHandshakeTimeout()
        assertEquals(3, s3.consecutiveCount)
        assertTrue("切换到 0 字节无响应态满 3 次应提示用户重启中控", s3.shouldAlertUser)
    }
}
