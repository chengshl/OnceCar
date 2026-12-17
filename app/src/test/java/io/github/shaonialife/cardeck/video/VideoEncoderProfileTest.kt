package io.github.shaonialife.cardeck.video

import android.media.MediaCodecInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 视频编码器 VBR、码率封顶与静态 I 帧 QP 下限回归。
 *
 * 2026-12-17 别克 E5（B233）+ 索尼 Xperia 1 V 实车日志显示：原先 1972×520@60 9.2Mbps +
 * KEY_I_FRAME_INTERVAL=1 + 未设 VBR/QP 下限时，静止图标桌面每 2 秒发出 274~294KB 超大 I 帧，
 * 持续压迫车机解码器并出现桌面画面与触控冻死。单测锁住码率计算、GOP 与 QP 合法区间。
 */
class VideoEncoderProfileTest {
    @Test
    fun buickE5ProfileUsesModerateVbrAndTwoSecondGop() {
        val profile = VideoSender.computeEncoderProfile(width = 1972, height = 520, targetFps = 60)

        assertEquals(60, profile.frameRate)
        assertEquals(5_537_376, profile.bitrateBps)
        assertEquals(VideoSender.DEFAULT_I_FRAME_INTERVAL_SEC, profile.iFrameIntervalSec)
        assertEquals(2, profile.iFrameIntervalSec)
        assertEquals(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, profile.bitrateMode)
        assertEquals(22, profile.minQpI)
        assertEquals(20, profile.minQpP)
        assertEquals(42, profile.maxQp)
        assertTrue(profile.minQpI in 1..51)
        assertTrue(profile.minQpP in 1..51)
        assertTrue(profile.maxQp in profile.minQpI..51)
        assertTrue(profile.maxQp in profile.minQpP..51)
    }

    @Test
    fun bitrateClampsAcrossSmallAndLargeDisplays() {
        val small30 = VideoSender.computeEncoderProfile(width = 800, height = 480, targetFps = 30)
        assertEquals(2_000_000, small30.bitrateBps)
        assertEquals(30, small30.frameRate)

        val small60 = VideoSender.computeEncoderProfile(width = 800, height = 480, targetFps = 60)
        assertEquals(2_700_000, small60.bitrateBps)

        val fhd30 = VideoSender.computeEncoderProfile(width = 1920, height = 1080, targetFps = 30)
        assertEquals(6_000_000, fhd30.bitrateBps)

        val fhd60 = VideoSender.computeEncoderProfile(width = 1920, height = 1080, targetFps = 60)
        assertEquals(8_000_000, fhd60.bitrateBps)
    }

    @Test
    fun frameRateIsBoundedForAbnormalInputs() {
        val low = VideoSender.computeEncoderProfile(width = 1280, height = 720, targetFps = 0)
        assertEquals(15, low.frameRate)
        assertEquals(3_686_400, low.bitrateBps)

        val high = VideoSender.computeEncoderProfile(width = 1280, height = 720, targetFps = 120)
        assertEquals(60, high.frameRate)
        assertEquals(4_976_640, high.bitrateBps)
    }
}
