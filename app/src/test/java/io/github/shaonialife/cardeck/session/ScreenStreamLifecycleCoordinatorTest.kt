package io.github.shaonialife.cardeck.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class ScreenStreamLifecycleCoordinatorTest {
    private val directExecutor = Executor { runnable -> runnable.run() }

    private class FakeOps(
        var alive: Boolean = true,
        var phoneOwnsScreen: Boolean = true,
        var borrowedByCar: Boolean = false,
        var setupResults: ArrayDeque<Boolean> = ArrayDeque(listOf(true)),
        var onSetupHook: (() -> Unit)? = null,
    ) : ScreenStreamLifecycleCoordinator.Ops {
        val events = mutableListOf<String>()

        override fun isSessionAlive(): Boolean = alive

        override fun isScreenOwnedByPhone(): Boolean = phoneOwnsScreen

        override fun resourceSummary(): String =
            when {
                phoneOwnsScreen -> "screen=1/1 audio=1/1"
                borrowedByCar -> "screen=2/1 audio=1/1"
                else -> "screen=2/2 audio=1/1"
            }

        override fun claimScreenFromRequestUi(): Boolean {
            phoneOwnsScreen = true
            borrowedByCar = false
            events += "claimScreen"
            return true
        }

        override fun claimScreenIfNotBorrowed(): Boolean {
            if (!phoneOwnsScreen && borrowedByCar) {
                events += "claimNotBorrowed:rejected"
                return false
            }
            phoneOwnsScreen = true
            borrowedByCar = false
            events += "claimNotBorrowed:ok"
            return true
        }

        override fun publishModesChanged(reason: String): Boolean {
            events += "modesChanged:$reason"
            return true
        }

        override fun detachComposerOutput(): Boolean {
            events += "detachComposer"
            return true
        }

        override fun stopCurrentVideoSilently() {
            events += "stopVideoSilently"
        }

        override fun teardownScreenStream(): Boolean {
            events += "teardown110"
            return true
        }

        override fun setupAndStartScreenStream(): Boolean {
            events += "setupAndStart110"
            onSetupHook?.invoke()
            return if (setupResults.isEmpty()) true else setupResults.removeFirst()
        }

        override fun rearmHidInputModes() {
            events += "rearmHid"
        }

        override fun requestSoftRecovery(
            resendConfig: Boolean,
            reason: String,
        ) {
            events += "softRecovery:$resendConfig:$reason"
        }
    }

    @Test
    fun nativeCarTakeRetiresStreamAndRequestUiRebuildsAfterModesChanged() {
        val ops = FakeOps()
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = {},
                executor = directExecutor,
                sleepMs = {},
            )
        coordinator.activate(initialStreamActive = true)
        assertTrue(coordinator.isStreamActive())

        // 切回原车双层界面（changeModes TAKE）→ 解绑合成器、静默停编码器、单流 TEARDOWN(110)
        ops.phoneOwnsScreen = false
        coordinator.onChangeModesApplied(
            wasScreenPhone = true,
            nowScreenPhone = false,
            detail = "req=[screen:TAKE] → screen=2/2 audio=1/1",
        )
        assertFalse(coordinator.isStreamActive())
        assertTrue(coordinator.isPausedByCar())
        assertEquals(
            listOf(
                "modesChanged:响应changeModes",
                "detachComposer",
                "stopVideoSilently",
                "teardown110",
            ),
            ops.events,
        )

        // 再点击 CarPlay 切回（requestUI）→ 先 claim + modesChanged，再重建 SETUP(110)/RECORD + 重武装 HID
        ops.events.clear()
        coordinator.onRequestUi()
        assertTrue(coordinator.isStreamActive())
        assertFalse(coordinator.isPausedByCar())
        assertEquals(
            listOf(
                "claimScreen",
                "modesChanged:响应requestUI",
                "setupAndStart110",
                "rearmHid",
            ),
            ops.events,
        )
    }

    @Test
    fun camera360BorrowAndUnborrowCycleTeardownAndRebuildsScreenStream() {
        val ops = FakeOps()
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = {},
                executor = directExecutor,
                sleepMs = {},
            )
        coordinator.activate(initialStreamActive = true)

        // 360 借屏（BORROW）
        ops.phoneOwnsScreen = false
        coordinator.onChangeModesApplied(
            wasScreenPhone = true,
            nowScreenPhone = false,
            detail = "req=[screen:BORROW] → screen=2/1 audio=1/1",
        )
        assertFalse(coordinator.isStreamActive())

        // 360 退出还屏（UNBORROW）
        ops.events.clear()
        ops.phoneOwnsScreen = true
        coordinator.onChangeModesApplied(
            wasScreenPhone = false,
            nowScreenPhone = true,
            detail = "req=[screen:UNBORROW] → screen=1/1 audio=1/1",
        )
        assertTrue(coordinator.isStreamActive())
        assertEquals(
            listOf(
                "modesChanged:响应changeModes",
                "setupAndStart110",
                "rearmHid",
            ),
            ops.events,
        )
    }

    @Test
    fun transientResumeFailureRetriesOnceAndCarTakeDuringSetupRetiresAgain() {
        // 首次重建失败、第二次重试成功，且在第二次重建期间车机再次占屏 → 立即重新退役流
        val ops =
            FakeOps(
                phoneOwnsScreen = false,
                setupResults = ArrayDeque(listOf(false, true)),
            )
        var setupCount = 0
        ops.onSetupHook = {
            setupCount++
            if (setupCount == 2) {
                ops.phoneOwnsScreen = false
            }
        }
        val sleeps = mutableListOf<Long>()
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = {},
                maxResumeAttempts = 2,
                retryDelayMs = 250L,
                executor = directExecutor,
                sleepMs = { sleeps += it },
            )
        coordinator.activate(initialStreamActive = false)

        coordinator.onRequestUi()
        assertEquals(listOf(250L), sleeps)
        assertFalse(coordinator.isStreamActive())
        assertTrue(coordinator.isPausedByCar())
        assertEquals(
            listOf(
                "claimScreen",
                "modesChanged:响应requestUI",
                "setupAndStart110",
                "setupAndStart110",
                "rearmHid",
                "detachComposer",
                "stopVideoSilently",
                "teardown110",
            ),
            ops.events,
        )
    }

    @Test
    fun unexpectedVideoEndSuppressedWhileCarOwnsScreenAndAllowedWhenPhoneOwns() {
        val ops = FakeOps(phoneOwnsScreen = false)
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = {},
                executor = directExecutor,
                sleepMs = {},
            )
        coordinator.activate(initialStreamActive = true)
        ops.events.clear()

        // 车机占屏期间若车机先关视频口：抑制整会话退役，仅保留待重建状态
        assertTrue(coordinator.handleUnexpectedVideoEnd(isCurrentSender = true))
        assertFalse(coordinator.isStreamActive())
        assertTrue(ops.events.contains("detachComposer"))

        // 恢复后若手机持有屏幕时视频口异常断开：不抑制，交由外层执行会话收尾
        ops.events.clear()
        coordinator.onRequestUi()
        assertTrue(coordinator.isStreamActive())
        assertFalse(coordinator.handleUnexpectedVideoEnd(isCurrentSender = true))

        // 已被替换的旧发送端回调一律抑制
        assertTrue(coordinator.handleUnexpectedVideoEnd(isCurrentSender = false))
    }

    @Test
    fun duplicateRequestUiWhileAlreadyStreamingUsesSoftRecoveryWithoutTeardown() {
        val ops = FakeOps(phoneOwnsScreen = true)
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = {},
                executor = directExecutor,
                sleepMs = {},
            )
        coordinator.activate(initialStreamActive = true)
        ops.events.clear()

        coordinator.onRequestUi()
        assertTrue(coordinator.isStreamActive())
        assertEquals(
            listOf(
                "claimScreen",
                "modesChanged:响应requestUI",
                "softRecovery:true:requestUI重绘",
                "rearmHid",
            ),
            ops.events,
        )
    }

    @Test
    fun repeatedBorrowAndTakeResumesUseSetupOnlyWithoutSessionRecord() {
        val ops = FakeOps()
        val logs = mutableListOf<String>()
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = { logs += it },
                executor = directExecutor,
                sleepMs = {},
            )
        coordinator.activate(initialStreamActive = true)

        // 第一轮：360 BORROW → UNBORROW
        ops.phoneOwnsScreen = false
        coordinator.onChangeModesApplied(true, false, "req=[screen:BORROW] → screen=2/1 audio=1/1")
        ops.phoneOwnsScreen = true
        coordinator.onChangeModesApplied(false, true, "req=[screen:UNBORROW] → screen=1/1 audio=1/1")
        assertTrue(coordinator.isStreamActive())
        assertFalse(coordinator.isPausedByCar())

        // 第二轮：原车 TAKE → requestUI
        ops.phoneOwnsScreen = false
        coordinator.onChangeModesApplied(true, false, "req=[screen:TAKE] → screen=2/2 audio=1/1")
        coordinator.onRequestUi()
        assertTrue(coordinator.isStreamActive())
        assertFalse(coordinator.isPausedByCar())

        val resumeLogs = logs.filter { it.contains("重建主屏视频流第") }
        assertEquals(2, resumeLogs.size)
        assertTrue(resumeLogs.all { it.contains("SETUP(110) → TCP → 推流（不重发会话级 RECORD）") })
        assertTrue(resumeLogs.none { it.contains("TCP → RECORD") })
    }

    @Test
    fun reassertInitialScreenReclaimsPermanentTakeAndRebuildsWithoutRecord() {
        val ops = FakeOps()
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = {},
                executor = directExecutor,
                sleepMs = {},
            )
        coordinator.activate(initialStreamActive = true)

        // 模拟初连/音频 RECORD 期间车机先行发送 TAKE（2/2）导致主屏流已暂拆
        ops.phoneOwnsScreen = false
        ops.borrowedByCar = false
        coordinator.onChangeModesApplied(true, false, "req=[screen:TAKE] → screen=2/2 audio=1/1")
        assertFalse(coordinator.isStreamActive())
        assertTrue(coordinator.isPausedByCar())

        // 建链就绪确认主屏：必须主动声明 1/1 并重建主屏流（不能因 streamActive=false 跳过）
        ops.events.clear()
        coordinator.reassertInitialScreen(reason = "建链就绪切屏", armGraceWindow = true)
        assertTrue(coordinator.isStreamActive())
        assertFalse(coordinator.isPausedByCar())
        assertEquals(
            listOf(
                "claimNotBorrowed:ok",
                "modesChanged:建链就绪切屏",
                "setupAndStart110",
                "rearmHid",
            ),
            ops.events,
        )
    }

    @Test
    fun reassertInitialScreenRespectsTemporary360Borrow() {
        val ops = FakeOps()
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = {},
                executor = directExecutor,
                sleepMs = {},
            )
        coordinator.activate(initialStreamActive = true)

        // 建链瞬间若车机正在倒车影像/360（2/1 BORROW），绝不抢屏
        ops.phoneOwnsScreen = false
        ops.borrowedByCar = true
        coordinator.onChangeModesApplied(true, false, "req=[screen:BORROW] → screen=2/1 audio=1/1")
        assertFalse(coordinator.isStreamActive())

        ops.events.clear()
        coordinator.reassertInitialScreen(reason = "建链就绪切屏", armGraceWindow = true)
        assertFalse(coordinator.isStreamActive())
        assertTrue(coordinator.isPausedByCar())
        assertEquals(listOf("claimNotBorrowed:rejected"), ops.events)
    }

    @Test
    fun delayedTakeWithinInitialGraceWindowAutoReclaimsOnceAndLaterUserTakeYields() {
        val ops = FakeOps()
        var nowMs = 1_000L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = {},
                executor = directExecutor,
                sleepMs = {},
                initialReclaimGraceMs = 2_500L,
                initialReclaimDelayMs = 350L,
                clockMs = { nowMs },
                scheduleDelayed = { delay, task -> scheduled += delay to task },
            )
        coordinator.activate(initialStreamActive = true)
        coordinator.reassertInitialScreen(reason = "建链就绪切屏", armGraceWindow = true)

        // 音频 RECORD 后 300ms 车机发来反手 TAKE → 拆流并预约 350ms 后单次自动拉起
        ops.events.clear()
        nowMs = 1_300L
        ops.phoneOwnsScreen = false
        ops.borrowedByCar = false
        coordinator.onChangeModesApplied(true, false, "req=[screen:TAKE] → screen=2/2 audio=1/1")
        assertFalse(coordinator.isStreamActive())
        assertEquals(1, scheduled.size)
        assertEquals(350L, scheduled[0].first)

        // 350ms 后自动拉起完成
        ops.events.clear()
        scheduled[0].second.invoke()
        assertTrue(coordinator.isStreamActive())
        assertFalse(coordinator.isPausedByCar())
        assertEquals(
            listOf(
                "claimNotBorrowed:ok",
                "modesChanged:建链后自动拉起主屏",
                "setupAndStart110",
                "rearmHid",
            ),
            ops.events,
        )

        // 此后用户主动切回原车（TAKE）→ 正常让屏，不再自动抢回
        scheduled.clear()
        ops.phoneOwnsScreen = false
        coordinator.onChangeModesApplied(true, false, "req=[screen:TAKE] → screen=2/2 audio=1/1")
        assertFalse(coordinator.isStreamActive())
        assertTrue(coordinator.isPausedByCar())
        assertTrue(scheduled.isEmpty())
    }

    @Test
    fun borrowWithinInitialGraceWindowNeverTriggersAutoReclaim() {
        val ops = FakeOps()
        var nowMs = 1_000L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        val coordinator =
            ScreenStreamLifecycleCoordinator(
                ops = ops,
                log = {},
                executor = directExecutor,
                sleepMs = {},
                initialReclaimGraceMs = 2_500L,
                initialReclaimDelayMs = 350L,
                clockMs = { nowMs },
                scheduleDelayed = { delay, task -> scheduled += delay to task },
            )
        coordinator.activate(initialStreamActive = true)
        coordinator.reassertInitialScreen(reason = "建链就绪切屏", armGraceWindow = true)

        nowMs = 1_200L
        ops.phoneOwnsScreen = false
        ops.borrowedByCar = true
        coordinator.onChangeModesApplied(true, false, "req=[screen:BORROW] → screen=2/1 audio=1/1")
        assertFalse(coordinator.isStreamActive())
        assertTrue(scheduled.isEmpty())
    }
}
