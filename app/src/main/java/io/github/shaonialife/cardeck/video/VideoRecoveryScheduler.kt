package io.github.shaonialife.cardeck.video

/**
 * 切屏解码器恢复调度器：
 * 车机归还屏幕（UNBORROW/UNTAKE）或发来 requestUI 时，除立即在下一帧 IDR 前重发明文
 * VideoConfig（SPS/PPS + Encrypted 标志 + 尺寸）外，延迟 [followUpDelayMs] 再补发一次，
 * 避免车机 Surface/解码器晚于切屏信令重建而错过首组配置帧导致透明/无画面。
 */
internal class VideoRecoveryScheduler(
    private val followUpDelayMs: Long = DEFAULT_FOLLOW_UP_DELAY_MS,
    private val dropNonKeyFrameCapMs: Long = DEFAULT_DROP_NON_KEYFRAME_CAP_MS,
) {
    private var pendingResendConfig = false
    private var pendingResendArmedAtMs = -1L
    private var followUpAtMs = -1L
    private var followUpReason = ""

    @Synchronized
    fun onSyncRequested(
        nowMs: Long,
        resendConfig: Boolean,
        reason: String,
    ) {
        if (!resendConfig) return
        pendingResendConfig = true
        pendingResendArmedAtMs = nowMs
        followUpAtMs = nowMs + followUpDelayMs
        followUpReason = reason
    }

    /**
     * 软恢复等待重发 VideoConfig + IDR 期间，丢弃先到的旧 P 帧，避免车机解码器在参数集前收到非关键帧；
     * 若编码器超过 [dropNonKeyFrameCapMs] 仍未产出关键帧则自动放行，防止永久黑屏。
     */
    @Synchronized
    fun shouldDropNonKeyFrame(nowMs: Long): Boolean {
        if (!pendingResendConfig) return false
        if (pendingResendArmedAtMs >= 0L && nowMs - pendingResendArmedAtMs >= dropNonKeyFrameCapMs) {
            return false
        }
        return true
    }

    @Synchronized
    fun consumeResendConfigOnKeyFrame(): Boolean {
        if (!pendingResendConfig) return false
        pendingResendConfig = false
        pendingResendArmedAtMs = -1L
        return true
    }

    @Synchronized
    fun pollFollowUpReason(nowMs: Long): String? {
        if (followUpAtMs < 0L || nowMs < followUpAtMs) return null
        followUpAtMs = -1L
        pendingResendConfig = true
        pendingResendArmedAtMs = nowMs
        return "$followUpReason(二次补发)"
    }

    @Synchronized
    fun reset() {
        pendingResendConfig = false
        pendingResendArmedAtMs = -1L
        followUpAtMs = -1L
        followUpReason = ""
    }

    companion object {
        const val DEFAULT_FOLLOW_UP_DELAY_MS = 400L
        const val DEFAULT_DROP_NON_KEYFRAME_CAP_MS = 2_000L
    }
}
