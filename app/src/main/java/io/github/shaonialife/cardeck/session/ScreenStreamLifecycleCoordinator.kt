package io.github.shaonialife.cardeck.session

import io.github.shaonialife.cardeck.util.Bg
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主屏视频流（type=110）与资源归属（`changeModes` / `requestUI`）串行生命周期协调器。
 *
 * 解决 B233 从 360 环视（BORROW→UNBORROW）及原车双层界面（TAKE→requestUI）切回 CarPlay 后
 * 出现透明屏的核心问题：
 * - 车机离开 CarPlay 时会销毁/解绑 CarPlay Activity 的 `SurfaceView` 解码目标；若发送端持续往旧 TCP
 *   流灌帧而不拆流，切回时车机重建的新 `SurfaceView` 收不到新 `SETUP(110)` 绑定，表现为透明。
 * - 本协调器将所有切屏操作串行在独立工作线程上（绝不阻塞 `event-reader`）：
 *   1. 车机接管/借用主屏：仅解绑合成器输出 Surface、静默停编码器并发送单流 `TEARDOWN(type=110)`，
 *      **四块虚拟屏、高德/桌面应用状态、音频流、RTSP 控制/Events/虚拟 iAP2 全部保持存活**；
 *   2. 车机归还或 `requestUI` 切回：先发 `modesChanged(screen=1/1)`，再标准 `SETUP(110)` → 连数据口 →
 *      直接启动新编码器并热切回现有合成器（**不重发会话级 `RECORD`**，防 B233 触发 `screen:TAKE`
 *      与虚拟 iAP2 重置）→ 重发 `hidSetInputMode` 武装触摸。
 */
internal class ScreenStreamLifecycleCoordinator(
    private val ops: Ops,
    private val log: (String) -> Unit,
    private val maxResumeAttempts: Int = DEFAULT_MAX_RESUME_ATTEMPTS,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    executor: Executor? = null,
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    private val initialReclaimGraceMs: Long = DEFAULT_INITIAL_RECLAIM_GRACE_MS,
    private val initialReclaimDelayMs: Long = DEFAULT_INITIAL_RECLAIM_DELAY_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val scheduleDelayed: (Long, () -> Unit) -> Unit = { delayMs, task ->
        Bg.run("screen-initial-reclaim") {
            try {
                if (delayMs > 0L) Thread.sleep(delayMs)
                task()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    },
) {
    interface Ops {
        fun isSessionAlive(): Boolean

        fun isScreenOwnedByPhone(): Boolean

        fun resourceSummary(): String

        fun claimScreenFromRequestUi(): Boolean

        fun claimScreenIfNotBorrowed(): Boolean

        fun publishModesChanged(reason: String): Boolean

        fun detachComposerOutput(): Boolean

        fun stopCurrentVideoSilently()

        fun teardownScreenStream(): Boolean

        fun setupAndStartScreenStream(): Boolean

        fun rearmHidInputModes()

        fun requestSoftRecovery(
            resendConfig: Boolean,
            reason: String,
        )
    }

    private val ownedExecutor: ExecutorService? =
        if (executor == null) {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "carplay-screen-lifecycle").apply { isDaemon = true }
            }
        } else {
            null
        }
    private val worker: Executor = executor ?: ownedExecutor!!

    private val closed = AtomicBoolean(false)

    @Volatile
    private var activated = false

    @Volatile
    private var streamActive = false

    @Volatile
    private var pausedByCar = false

    private var initialReclaimArmedUntilMs = 0L
    private var initialReclaimScheduled = false
    private var initialReclaimUsed = false

    fun isStreamActive(): Boolean = streamActive

    fun isPausedByCar(): Boolean = pausedByCar

    /** 首次 RECORD + VideoSender 启动完成后接管主屏流生命周期。 */
    fun activate(initialStreamActive: Boolean = true) {
        post {
            activated = true
            streamActive = initialStreamActive
            pausedByCar = !initialStreamActive
            if (streamActive && !ops.isScreenOwnedByPhone()) {
                retireScreenStream("建链激活时车机已占屏")
            }
        }
    }

    /**
     * 建链及音频激活后确认并拉起主屏（解决 B233 刚连上或音频补发 RECORD 后停在原车界面的问题）。
     *
     * - 若主屏已被车机永久占屏（2/2，非 360/倒车 2/1 借屏），主动声明 1/1 并按单流路径重建（不重发 RECORD）；
     * - 若此时仍在手机持屏，确认归属并开启一次性短暂宽限窗，兜底音频 RECORD 后异步到达的 `screen:TAKE`；
     * - 严格单次且不抢占临时借屏（2/1），不影响后续正常切回原车或 360 环视。
     */
    fun reassertInitialScreen(
        reason: String,
        armGraceWindow: Boolean = true,
    ) {
        post {
            if (!ops.isSessionAlive() || !activated) return@post
            if (ops.isScreenOwnedByPhone()) {
                ops.publishModesChanged(reason)
                if (!streamActive) {
                    resumeScreenStream(reason)
                } else {
                    ops.requestSoftRecovery(resendConfig = true, reason = reason)
                }
                if (armGraceWindow && !initialReclaimUsed && initialReclaimGraceMs > 0L) {
                    initialReclaimArmedUntilMs = clockMs() + initialReclaimGraceMs
                }
                return@post
            }
            reclaimPermanentTakeIfAllowed(reason)
        }
    }

    /**
     * Events 通道已同步返回 `changeModes` 授权应答后调用（非阻塞投递到串行工作线程）。
     */
    fun onChangeModesApplied(
        wasScreenPhone: Boolean,
        nowScreenPhone: Boolean,
        detail: String,
    ) {
        post {
            if (!ops.isSessionAlive()) return@post
            ops.publishModesChanged("响应changeModes")
            if (!activated) return@post

            val ownedNow = ops.isScreenOwnedByPhone()
            when {
                !ownedNow && streamActive -> {
                    retireScreenStream(detail)
                    if (ops.isSessionAlive() && ops.isScreenOwnedByPhone() && !streamActive) {
                        resumeScreenStream("让屏期间归属已切回")
                    } else if (shouldAutoReclaimInitialTake(detail)) {
                        scheduleInitialReclaimAfterSettle()
                    }
                }

                ownedNow && !streamActive -> {
                    resumeScreenStream("changeModes屏幕归还")
                }

                ownedNow && streamActive && !wasScreenPhone && nowScreenPhone -> {
                    ops.requestSoftRecovery(resendConfig = true, reason = "changeModes屏幕归还")
                    ops.rearmHidInputModes()
                }
            }
        }
    }

    /**
     * 收到车机 `requestUI`（点击 CarPlay 图标或原车界面/360 切回）后调用（非阻塞投递）。
     */
    fun onRequestUi() {
        post {
            if (!ops.isSessionAlive()) return@post
            initialReclaimUsed = true
            initialReclaimArmedUntilMs = 0L
            val wasOwned = ops.isScreenOwnedByPhone()
            val claimed = ops.claimScreenFromRequestUi()
            log(
                "EVENT: 车机请求 requestUI claimedScreen=$claimed alreadyScreen=$wasOwned " +
                    "streamActive=$streamActive state=${ops.resourceSummary()}",
            )
            ops.publishModesChanged("响应requestUI")
            if (!activated) return@post

            if (!streamActive) {
                resumeScreenStream("requestUI切回")
            } else {
                ops.requestSoftRecovery(
                    resendConfig = true,
                    reason = if (wasOwned) "requestUI重绘" else "requestUI切回",
                )
                ops.rearmHidInputModes()
            }
        }
    }

    /**
     * 视频推流线程意外结束时判断：是否应抑制整会话退役（仅将主屏流标为待重建）。
     *
     * 当车机在发送 `TAKE`/`BORROW` 的同时先一步关断视频数据端口时，若直接触发 `onStreamEnded()`
     * 会误杀整条 CarPlay 会话（连带断开音频与控制通道）。此时应保留控制与音频，静待下次切回重建。
     */
    fun handleUnexpectedVideoEnd(isCurrentSender: Boolean): Boolean {
        if (closed.get()) return true
        if (!isCurrentSender) return true
        if (pausedByCar || !ops.isScreenOwnedByPhone()) {
            pausedByCar = true
            streamActive = false
            log("SCREEN-LIFECYCLE: 车机占屏期间视频数据口已关闭（保留控制与音频会话，等待切回重建）")
            post {
                if (!streamActive && ops.isSessionAlive()) {
                    ops.detachComposerOutput()
                }
            }
            return true
        }
        return false
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        activated = false
        streamActive = false
        pausedByCar = false
        ownedExecutor?.shutdownNow()
    }

    private fun shouldAutoReclaimInitialTake(detail: String): Boolean =
        ops.isSessionAlive() &&
            !initialReclaimUsed &&
            !initialReclaimScheduled &&
            !detail.contains("BORROW") &&
            clockMs() <= initialReclaimArmedUntilMs

    private fun scheduleInitialReclaimAfterSettle() {
        initialReclaimScheduled = true
        initialReclaimUsed = true
        initialReclaimArmedUntilMs = 0L
        log("SCREEN-LIFECYCLE: 建链宽限期内收到车机 TAKE，${initialReclaimDelayMs}ms 后自动拉起主屏")
        scheduleDelayed(initialReclaimDelayMs) {
            post {
                initialReclaimScheduled = false
                if (!ops.isSessionAlive() || !activated || ops.isScreenOwnedByPhone() || streamActive) {
                    return@post
                }
                reclaimPermanentTakeIfAllowed("建链后自动拉起主屏")
            }
        }
    }

    private fun reclaimPermanentTakeIfAllowed(reason: String) {
        if (!ops.isSessionAlive() || !activated) return
        if (ops.isScreenOwnedByPhone()) {
            if (!streamActive) resumeScreenStream(reason)
            return
        }
        val claimed = ops.claimScreenIfNotBorrowed()
        if (!claimed) {
            log("SCREEN-LIFECYCLE: 跳过自动拉起主屏（$reason，车机临时借屏中 state=${ops.resourceSummary()}）")
            return
        }
        initialReclaimUsed = true
        initialReclaimArmedUntilMs = 0L
        log("SCREEN-LIFECYCLE: 建链阶段主屏被车机占用，自动声明主屏并拉起 CarPlay（$reason state=${ops.resourceSummary()}）")
        ops.publishModesChanged(reason)
        if (!streamActive) {
            resumeScreenStream(reason)
        } else {
            ops.requestSoftRecovery(resendConfig = true, reason = reason)
            ops.rearmHidInputModes()
        }
    }

    private fun retireScreenStream(reason: String) {
        log("SCREEN-LIFECYCLE: 车机占用主屏（$reason）→ 解绑合成器并单流 TEARDOWN(type=110)，保留虚拟屏与音频")
        pausedByCar = true
        streamActive = false
        val detached = ops.detachComposerOutput()
        ops.stopCurrentVideoSilently()
        val tornDown = ops.teardownScreenStream()
        log("SCREEN-LIFECYCLE: 主屏流已暂停 composerDetached=$detached teardownOk=$tornDown")
    }

    private fun resumeScreenStream(reason: String) {
        if (!ops.isSessionAlive() || !ops.isScreenOwnedByPhone() || streamActive) return
        val attempts = maxResumeAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            if (!ops.isSessionAlive() || !ops.isScreenOwnedByPhone()) {
                log("SCREEN-LIFECYCLE: 主屏重建前归属再次切给车机，取消重建（$reason）")
                return
            }
            log("SCREEN-LIFECYCLE: 重建主屏视频流第 $attempt/$attempts 次（$reason）— SETUP(110) → TCP → 推流（不重发会话级 RECORD）")
            val started = ops.setupAndStartScreenStream()
            if (started) {
                streamActive = true
                pausedByCar = false
                ops.rearmHidInputModes()
                log("SCREEN-LIFECYCLE: ✓ 主屏视频流重建完成（$reason），已重发 HID 输入模式")
                if (ops.isSessionAlive() && !ops.isScreenOwnedByPhone()) {
                    retireScreenStream("重建期间车机再次占屏")
                }
                return
            }
            if (attempt < attempts && retryDelayMs > 0L && ops.isSessionAlive() && ops.isScreenOwnedByPhone()) {
                try {
                    sleepMs(retryDelayMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
        log("SCREEN-LIFECYCLE: ⚠ 主屏视频流重建失败（$reason），保留控制与音频会话等待下次 requestUI")
    }

    private fun post(action: () -> Unit) {
        if (closed.get()) return
        try {
            worker.execute {
                if (closed.get()) return@execute
                try {
                    action()
                } catch (error: Exception) {
                    if (!closed.get()) {
                        log("SCREEN-LIFECYCLE: 切屏处理异常 - ${error.javaClass.simpleName}: ${error.message}")
                    }
                }
            }
        } catch (_: Exception) {
            // 协调器已关闭时的拒绝投递安全忽略
        }
    }

    companion object {
        const val DEFAULT_MAX_RESUME_ATTEMPTS = 2
        const val DEFAULT_RETRY_DELAY_MS = 250L
        const val DEFAULT_INITIAL_RECLAIM_GRACE_MS = 2_500L
        const val DEFAULT_INITIAL_RECLAIM_DELAY_MS = 350L
    }
}
