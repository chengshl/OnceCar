package io.github.shaonialife.cardeck.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaProjectionSlotTest {
    private class FakeProjection(val id: Int) {
        var stoppedCount: Int = 0
            private set

        fun stop() {
            stoppedCount++
        }
    }

    @Test
    fun invalidateClearsReferenceSynchronouslyAndStopsProjectionOnce() {
        val slot = MediaProjectionSlot<FakeProjection>()
        val p1 = FakeProjection(1)
        slot.install(p1) { it.stop() }
        assertSame(p1, slot.current)

        assertTrue(slot.invalidate { it.stop() })
        assertNull(slot.current)
        assertEquals(1, p1.stoppedCount)

        // 重复失效为幂等空操作
        assertFalse(slot.invalidate { it.stop() })
        assertEquals(1, p1.stoppedCount)
    }

    @Test
    fun staleOnStopCallbackDoesNotClobberNewlyInstalledProjection() {
        val slot = MediaProjectionSlot<FakeProjection>()
        val oldProj = FakeProjection(1)
        val newProj = FakeProjection(2)

        slot.install(oldProj) { it.stop() }
        assertTrue(slot.invalidate { it.stop() })
        assertNull(slot.current)

        // 模拟用户断开后立刻重新授权并安装了新投影
        slot.install(newProj) { it.stop() }
        assertSame(newProj, slot.current)

        // 旧投影的迟到 onStop() 回调不得误清当前新投影
        assertFalse(slot.onSystemStopped(oldProj))
        assertSame(newProj, slot.current)

        // 当前有效投影本身被系统终止时正常清零
        assertTrue(slot.onSystemStopped(newProj))
        assertNull(slot.current)
    }

    @Test
    fun installingReplacementStopsPreviousProjection() {
        val slot = MediaProjectionSlot<FakeProjection>()
        val first = FakeProjection(1)
        val second = FakeProjection(2)

        slot.install(first) { it.stop() }
        slot.install(second) { it.stop() }

        assertSame(second, slot.current)
        assertEquals(1, first.stoppedCount)
        assertEquals(0, second.stoppedCount)
        assertFalse(slot.onSystemStopped(first))
        assertSame(second, slot.current)
    }
}
