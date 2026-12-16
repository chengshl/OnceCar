package io.github.shaonialife.cardeck.airplay

import java.util.UUID

/** Per-transport state; retired sessions keep their own instance. No Android dependency. */
internal class AirPlayLinkHealth {
    val id: String = UUID.randomUUID().toString().take(8)

    data class Snapshot(
        val feedbackRunning: Boolean,
        val feedbackSent: Long,
        val lastGapMs: Long,
        val feedbackFailures: Int,
        val eventUnavailable: Boolean,
    )

    private var running = false
    private var started = false
    private var sent = 0L
    private var lastSent: Long? = null
    private var gap = 0L
    private var failures = 0
    private var eventUnavailable = false

    @Synchronized
    fun startFeedback(): Boolean {
        if (running) return false
        started = true
        running = true
        return true
    }

    @Synchronized
    fun stopFeedback() {
        running = false
    }

    @Synchronized
    fun feedbackSent(now: Long) {
        gap = lastSent?.let { (now - it).coerceAtLeast(0L) } ?: 0L
        lastSent = now
        sent++
    }

    @Synchronized
    fun feedbackResult(ok: Boolean): Int {
        failures = if (ok) 0 else (failures + 1).coerceAtMost(1_000_000)
        return failures
    }

    @Synchronized
    fun eventConnected() {
        eventUnavailable = false
    }

    @Synchronized
    fun eventLost() {
        eventUnavailable = true
    }

    @Synchronized
    fun snapshot() = Snapshot(running, sent, gap, failures, eventUnavailable)

    @Synchronized
    fun warning(): String? {
        val heartbeatUnhealthy = (started && !running) || failures >= 3
        return when {
            eventUnavailable && heartbeatUnhealthy -> "事件通道及心跳异常 · 建议断开后重连"
            eventUnavailable -> "事件通道异常 · 车机交互可能受影响，建议重连"
            heartbeatUnhealthy -> "AirPlay 心跳异常 · 正在检测链路"
            else -> null
        }
    }
}
