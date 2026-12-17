package io.github.shaonialife.cardeck.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRecoverySchedulerTest {
    @Test
    fun immediateAndDelayedFollowUpBothArmResendConfig() {
        val scheduler = VideoRecoveryScheduler(followUpDelayMs = 400L)

        // resendConfig=false 不触发 VideoConfig 重发与二次补发
        scheduler.onSyncRequested(nowMs = 1_000L, resendConfig = false, reason = "普通关键帧")
        assertFalse(scheduler.consumeResendConfigOnKeyFrame())
        assertNull(scheduler.pollFollowUpReason(nowMs = 2_000L))

        // resendConfig=true 立即置位并计划 400ms 后二次补发
        scheduler.onSyncRequested(nowMs = 1_000L, resendConfig = true, reason = "changeModes屏幕归还")
        assertTrue(scheduler.consumeResendConfigOnKeyFrame())
        assertFalse(scheduler.consumeResendConfigOnKeyFrame())
        assertNull(scheduler.pollFollowUpReason(nowMs = 1_399L))

        // 到点触发一次二次补发，并重新置位 pendingResendConfig
        assertEquals("changeModes屏幕归还(二次补发)", scheduler.pollFollowUpReason(nowMs = 1_400L))
        assertNull(scheduler.pollFollowUpReason(nowMs = 1_800L))
        assertTrue(scheduler.consumeResendConfigOnKeyFrame())
        assertFalse(scheduler.consumeResendConfigOnKeyFrame())
    }

    @Test
    fun rapidScreenSwitchesDebounceFollowUpAndResetClearsState() {
        val scheduler = VideoRecoveryScheduler(followUpDelayMs = 400L)

        scheduler.onSyncRequested(nowMs = 1_000L, resendConfig = true, reason = "changeModes屏幕归还")
        assertTrue(scheduler.consumeResendConfigOnKeyFrame())

        // 200ms 内再次切屏，二次补发时间顺延至 1200 + 400 = 1600ms
        scheduler.onSyncRequested(nowMs = 1_200L, resendConfig = true, reason = "requestUI切回")
        assertTrue(scheduler.consumeResendConfigOnKeyFrame())
        assertNull(scheduler.pollFollowUpReason(nowMs = 1_450L))
        assertEquals("requestUI切回(二次补发)", scheduler.pollFollowUpReason(nowMs = 1_600L))

        // reset 彻底清空挂起状态
        scheduler.onSyncRequested(nowMs = 2_000L, resendConfig = true, reason = "建链就绪切屏")
        scheduler.reset()
        assertFalse(scheduler.consumeResendConfigOnKeyFrame())
        assertNull(scheduler.pollFollowUpReason(nowMs = 3_000L))
    }

    @Test
    fun dropsNonKeyFramesWhileWaitingForResendConfigAndFailsOpenAfterCap() {
        val scheduler = VideoRecoveryScheduler(followUpDelayMs = 400L, dropNonKeyFrameCapMs = 2_000L)
        assertFalse(scheduler.shouldDropNonKeyFrame(nowMs = 1_000L))

        // 请求重发 VideoConfig 后，在收到 IDR 前丢弃 P 帧
        scheduler.onSyncRequested(nowMs = 1_000L, resendConfig = true, reason = "requestUI重绘")
        assertTrue(scheduler.shouldDropNonKeyFrame(nowMs = 1_050L))
        assertTrue(scheduler.shouldDropNonKeyFrame(nowMs = 2_999L))
        // 超过兜底上限（2000ms）自动放行，避免编码器异常时永久无帧
        assertFalse(scheduler.shouldDropNonKeyFrame(nowMs = 3_000L))

        // 消费关键帧后立即解除 P 帧拦截
        assertTrue(scheduler.consumeResendConfigOnKeyFrame())
        assertFalse(scheduler.shouldDropNonKeyFrame(nowMs = 1_100L))
    }
}
