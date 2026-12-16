package io.github.shaonialife.cardeck.ui.phone

import io.github.shaonialife.cardeck.shizuku.ShizukuGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneUiModelsTest {
    private fun readyEnv() =
        EnvSnapshot(
            shizukuState = ShizukuGate.State.READY,
            btPermissionGranted = true,
            btEnabled = true,
            bondedCount = 1,
            targetName = "别克 E5",
            targetMissing = false,
            wifiLocationReady = true,
            notificationAccessGranted = true,
            hotspotSsid = "Buick_5G",
        )

    @Test
    fun readyIdleShowsOkTopBadgeAndReadyBottomBar() {
        val env = readyEnv()
        assertEquals(3, env.coreReadyCount)
        assertTrue(env.allCoreReady)
        assertEquals("别克 E5", env.targetChipLabel)

        val badge = PhoneUiFormatter.topBadge(HeroState.IDLE, env)
        assertEquals("就绪", badge.label)
        assertEquals(BadgeTone.OK, badge.tone)

        val bar = PhoneUiFormatter.bottomBar(HeroState.IDLE, env, phaseHint = null)
        assertEquals(BadgeTone.OK, bar.tone)
        assertTrue(bar.text.contains("环境已就绪"))
    }

    @Test
    fun connectedStateShowsActiveBadgeAndLockscreenKeepAliveBar() {
        val env = readyEnv()
        val badge = PhoneUiFormatter.topBadge(HeroState.CONNECTED, env)
        assertEquals("投屏中", badge.label)
        assertEquals(BadgeTone.ACTIVE, badge.tone)

        val bar = PhoneUiFormatter.bottomBar(HeroState.CONNECTED, env, phaseHint = null)
        assertEquals(BadgeTone.ACTIVE, bar.tone)
        assertTrue(bar.text.contains("锁屏保活"))
    }

    @Test
    fun shizukuNotRunningShowsWarnBadgeAndActionableHint() {
        val env = readyEnv().copy(shizukuState = ShizukuGate.State.NOT_RUNNING)
        assertEquals(2, env.coreReadyCount)

        val badge = PhoneUiFormatter.topBadge(HeroState.IDLE, env)
        assertEquals("待处理", badge.label)
        assertEquals(BadgeTone.WARN, badge.tone)

        val bar = PhoneUiFormatter.bottomBar(HeroState.IDLE, env, phaseHint = null)
        assertEquals(BadgeTone.WARN, bar.tone)
        assertTrue(bar.text.contains("Shizuku 未运行"))
    }

    @Test
    fun buickSafeAreaBadgeMapsAllModes() {
        assertEquals("未启用", PhoneUiFormatter.buickSafeAreaBadge(enabled = false, mode = "auto", hasProfile = true))
        assertEquals("待识别", PhoneUiFormatter.buickSafeAreaBadge(enabled = true, mode = "auto", hasProfile = false))
        assertEquals("自动适配", PhoneUiFormatter.buickSafeAreaBadge(enabled = true, mode = "auto", hasProfile = true))
        assertEquals("舒适边距", PhoneUiFormatter.buickSafeAreaBadge(enabled = true, mode = "relaxed", hasProfile = true))
        assertEquals("手动边距", PhoneUiFormatter.buickSafeAreaBadge(enabled = true, mode = "custom", hasProfile = true))
        assertEquals("此车关闭", PhoneUiFormatter.buickSafeAreaBadge(enabled = true, mode = "off", hasProfile = true))
    }

    @Test
    fun formatDurationPadsMinutesAndSeconds() {
        assertEquals("00:00", PhoneUiFormatter.formatDuration(0L))
        assertEquals("12:34", PhoneUiFormatter.formatDuration((12 * 60 + 34) * 1_000L))
    }
}
