package io.github.shaonialife.cardeck.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuGuidanceTest {
    @Test
    fun notRunningTellsUserToStartService() {
        val guidance = ShizukuGate.guidanceOf(ShizukuGate.State.NOT_RUNNING)
        assertTrue(guidance.title.contains("未运行"))
        assertEquals("打开 Shizuku", guidance.primaryLabel)
        assertTrue(guidance.message.contains("启动"))
    }

    @Test
    fun unauthorizedTellsUserToGrant() {
        val guidance = ShizukuGate.guidanceOf(ShizukuGate.State.UNAUTHORIZED)
        assertTrue(guidance.title.contains("未授权"))
        assertEquals("请求授权", guidance.primaryLabel)
        assertTrue(guidance.message.contains("允许"))
    }

    @Test
    fun notInstalledHasNoFakeAction() {
        val guidance = ShizukuGate.guidanceOf(ShizukuGate.State.NOT_INSTALLED)
        assertTrue(guidance.title.contains("安装"))
        assertNull(guidance.primaryLabel)
        assertTrue(guidance.message.contains("Shizuku"))
        assertTrue(guidance.message.contains("Sui"))
        assertTrue(guidance.message.contains("Shizuku+"))
    }

    @Test
    fun eachStateExplainsConsequenceOthersDoNotAllLookSame() {
        val titles =
            listOf(
                ShizukuGate.State.NOT_INSTALLED,
                ShizukuGate.State.NOT_RUNNING,
                ShizukuGate.State.UNAUTHORIZED,
            ).map { ShizukuGate.guidanceOf(it).title }
        assertEquals(titles.size, titles.toSet().size)
        listOf(
            ShizukuGate.State.NOT_RUNNING,
            ShizukuGate.State.UNAUTHORIZED,
        ).forEach {
            assertTrue(ShizukuGate.guidanceOf(it).message.contains("失败"))
        }
    }

    @Test
    fun readyHasGuidanceObject() {
        val guidance = ShizukuGate.guidanceOf(ShizukuGate.State.READY)
        assertNotNull(guidance)
        assertNull(guidance.primaryLabel)
    }

    @Test
    fun fallbackImplementationListCoversOfficialSuiAndPlus() {
        val pkgs = ShizukuGate.KNOWN_IMPLEMENTATIONS
        assertEquals(pkgs.size, pkgs.toSet().size)
        assertEquals("moe.shizuku.privileged.api", pkgs[0])
        assertTrue(pkgs.contains("moe.shizuku.privilegedapi"))
        assertTrue(pkgs.contains("af.shizuku.plus.api"))
    }

    @Test
    fun rebindStateMachineAvoidsPrematureUnbindChurn() {
        assertTrue(shouldRebind(binding = false, waitedMs = 0L, stuckTimeoutMs = 8_000L))
        assertFalse(shouldRebind(binding = true, waitedMs = 1_500L, stuckTimeoutMs = 8_000L))
        assertTrue(shouldRebind(binding = true, waitedMs = 8_000L, stuckTimeoutMs = 8_000L))
    }
}
