package io.github.shaonialife.cardeck.bt

/**
 * 蓝牙 RFCOMM 重连与车机链路异常退避策略（纯逻辑，供 JVM 单测锁定）。
 *
 * 覆盖两类典型车机异常态：
 *  1. 0x4300 后连续回发 DETECT 重置链路（车机持久化配对/CarPlay 开关锁定）；
 *  2. RFCOMM 已建立但 iAP2 SYN 阶段 0 字节无响应超时（车机进程僵死或被其他 CarPlay 手机占坑）。
 *
 * 策略：
 *  - GM/Buick 车系始终不踢 HFP/A2DP；其它车机任一异常连续 3 次后停踢；
 *  - 任一异常连续 3 次后按 30s → 60s → 120s 指数退避，且同类型异常周期内仅触发一次 UI 告警弹窗。
 */
internal class CarPlayReconnectBackoffPolicy {
    data class ResetAction(
        val consecutiveCount: Int,
        val retryDelayMillis: Long,
        val suppressProfileDisconnect: Boolean,
        val shouldAlertUser: Boolean,
    )

    @Volatile
    var consecutiveDetectResets: Int = 0
        private set

    @Volatile
    var consecutiveSilentTimeouts: Int = 0
        private set

    @Volatile
    private var alertedDetectInStreak: Boolean = false

    @Volatile
    private var alertedSilentInStreak: Boolean = false

    val isInAlertBackoff: Boolean
        get() =
            consecutiveDetectResets >= DETECT_RESET_ALERT_THRESHOLD ||
                consecutiveSilentTimeouts >= DETECT_RESET_ALERT_THRESHOLD

    @Synchronized
    fun shouldDisconnectProfiles(deviceName: String?): Boolean {
        if (isGmHeadUnit(deviceName)) return false
        return !isInAlertBackoff
    }

    @Synchronized
    fun recordDetectReset(): ResetAction {
        consecutiveSilentTimeouts = 0
        alertedSilentInStreak = false
        consecutiveDetectResets += 1
        val count = consecutiveDetectResets
        val suppressProfiles = count >= DETECT_RESET_ALERT_THRESHOLD
        val retryDelay = backoffDelayFor(count)
        val shouldAlert = suppressProfiles && !alertedDetectInStreak
        if (shouldAlert) alertedDetectInStreak = true
        return ResetAction(
            consecutiveCount = count,
            retryDelayMillis = retryDelay,
            suppressProfileDisconnect = suppressProfiles,
            shouldAlertUser = shouldAlert,
        )
    }

    @Synchronized
    fun recordSilentHandshakeTimeout(): ResetAction {
        consecutiveDetectResets = 0
        alertedDetectInStreak = false
        consecutiveSilentTimeouts += 1
        val count = consecutiveSilentTimeouts
        val suppressProfiles = count >= DETECT_RESET_ALERT_THRESHOLD
        val retryDelay = backoffDelayFor(count)
        val shouldAlert = suppressProfiles && !alertedSilentInStreak
        if (shouldAlert) alertedSilentInStreak = true
        return ResetAction(
            consecutiveCount = count,
            retryDelayMillis = retryDelay,
            suppressProfileDisconnect = suppressProfiles,
            shouldAlertUser = shouldAlert,
        )
    }

    @Synchronized
    fun recordNormalFailure(
        isGmHeadUnit: Boolean,
        gmAttempts: Int,
    ): Long {
        if (!isGmHeadUnit) return DEFAULT_RETRY_DELAY_MILLIS
        return when {
            gmAttempts <= 1 -> 6_000L
            gmAttempts == 2 -> 15_000L
            gmAttempts == 3 -> 30_000L
            else -> 120_000L
        }
    }

    @Synchronized
    fun recordSuccess() {
        clearAllStreaks()
    }

    @Synchronized
    fun reset() {
        clearAllStreaks()
    }

    private fun clearAllStreaks() {
        consecutiveDetectResets = 0
        consecutiveSilentTimeouts = 0
        alertedDetectInStreak = false
        alertedSilentInStreak = false
    }

    private fun backoffDelayFor(count: Int): Long =
        if (count < DETECT_RESET_ALERT_THRESHOLD) {
            if (count == 1) 6_000L else 15_000L
        } else {
            val idx = (count - DETECT_RESET_ALERT_THRESHOLD).coerceIn(0, DETECT_BACKOFF_MILLIS.lastIndex)
            DETECT_BACKOFF_MILLIS[idx]
        }

    companion object {
        const val DETECT_RESET_ALERT_THRESHOLD = 3
        const val DEFAULT_RETRY_DELAY_MILLIS = 3_000L
        val DETECT_BACKOFF_MILLIS = longArrayOf(30_000L, 60_000L, 120_000L)

        private val GM_HEAD_UNIT_MARKERS = listOf("buick", "cadillac", "chevrolet", "gmc")

        fun isGmHeadUnit(deviceName: String?): Boolean {
            if (deviceName.isNullOrBlank()) return false
            val lower = deviceName.lowercase()
            return GM_HEAD_UNIT_MARKERS.any { lower.contains(it) }
        }
    }
}
