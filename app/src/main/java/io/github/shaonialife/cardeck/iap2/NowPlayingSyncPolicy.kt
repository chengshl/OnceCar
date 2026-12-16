package io.github.shaonialife.cardeck.iap2

import kotlin.math.abs

/**
 * 切歌专辑封面状态决策器（纯逻辑，供 Wi-Fi 虚拟 iAP2 与单测共用）：
 * 1. 切到新曲目且封面尚未就绪时，分配新 ftId 并发送 `fileSize=0` 的 File Transfer Setup 清空车机旧图缓存，
 *    避免车机把上一首歌的封面挂在新歌名上；
 * 2. 切歌后短窗口（2.5 秒）内若播放器元数据仍残留上一首歌的相同封面哈希，自动抑制并清缓存，
 *    超过 2.5 秒（同专辑两首歌封面本身相同）再自动放行；
 * 3. 同歌暂停/恢复/进度同步时复用当前 ftId，不重复传图。
 */
internal class NowPlayingArtworkPolicy(
    private val staleArtGuardMs: Long = DEFAULT_STALE_ART_GUARD_MS,
) {
    data class Decision(
        val ftIdForUpdate: Int?,
        val cancelPreviousPacket: ByteArray?,
        val setupPacket: ByteArray?,
        val isClearCache: Boolean = false,
        val suppressedStaleArt: Boolean = false,
        val trackChanged: Boolean = false,
    )

    private var currentTrackKey: String? = null
    private var currentTrackArtworkHash: Int = 0
    private var currentTrackFtId: Int? = null
    private var previousTrackArtworkHash: Int = 0
    private var trackChangedAtMs: Long = 0L
    private var emptyClearSentForTrack: Boolean = false

    fun decide(
        trackKey: String,
        artBytes: ByteArray?,
        forceArtwork: Boolean,
        hasFileTransfer: Boolean,
        fileTransferVersion: Int,
        nowMs: Long,
        sender: Iap2FileTransferSender,
    ): Decision {
        val trackChanged = currentTrackKey != trackKey
        if (trackChanged) {
            if (currentTrackArtworkHash != 0) {
                previousTrackArtworkHash = currentTrackArtworkHash
            }
            currentTrackKey = trackKey
            currentTrackArtworkHash = 0
            currentTrackFtId = null
            trackChangedAtMs = nowMs
            emptyClearSentForTrack = false
        }

        if (!hasFileTransfer) {
            return Decision(
                ftIdForUpdate = null,
                cancelPreviousPacket = null,
                setupPacket = null,
                trackChanged = trackChanged,
            )
        }

        var suppressedStaleArt = false
        var effectiveArt = artBytes?.takeIf { it.isNotEmpty() }
        if (effectiveArt != null) {
            val artHash = artworkHash(effectiveArt)
            val withinStaleWindow = (nowMs - trackChangedAtMs) in 0L until staleArtGuardMs
            if (!forceArtwork &&
                currentTrackArtworkHash == 0 &&
                previousTrackArtworkHash != 0 &&
                artHash == previousTrackArtworkHash &&
                withinStaleWindow
            ) {
                // 播放器切歌瞬间常见先改歌名、Bitmap 仍短暂残留上一首的图：先抑制并清车机缓存
                suppressedStaleArt = true
                effectiveArt = null
            }
        }

        if (effectiveArt != null) {
            val artHash = artworkHash(effectiveArt)
            if (!forceArtwork && artHash == currentTrackArtworkHash && currentTrackFtId != null) {
                return Decision(
                    ftIdForUpdate = currentTrackFtId,
                    cancelPreviousPacket = null,
                    setupPacket = null,
                    trackChanged = trackChanged,
                )
            }
            val prepared =
                sender.prepareTransfer(
                    data = effectiveArt,
                    fileTransferVersion = fileTransferVersion,
                    nowMillis = nowMs,
                )
            currentTrackArtworkHash = artHash
            currentTrackFtId = prepared.ftId
            emptyClearSentForTrack = false
            return Decision(
                ftIdForUpdate = prepared.ftId,
                cancelPreviousPacket = prepared.cancelPreviousPacket,
                setupPacket = prepared.setupPacket,
                trackChanged = trackChanged,
            )
        }

        // 本曲目暂无有效封面（或命中残留旧图抑制）：首次发送 fileSize=0 Setup 通知车机清空旧封面缓存
        if (forceArtwork || !emptyClearSentForTrack) {
            val prepared =
                sender.prepareEmptyTransfer(
                    fileTransferVersion = fileTransferVersion,
                    nowMillis = nowMs,
                )
            currentTrackArtworkHash = 0
            currentTrackFtId = prepared.ftId
            emptyClearSentForTrack = true
            return Decision(
                ftIdForUpdate = prepared.ftId,
                cancelPreviousPacket = prepared.cancelPreviousPacket,
                setupPacket = prepared.setupPacket,
                isClearCache = true,
                suppressedStaleArt = suppressedStaleArt,
                trackChanged = trackChanged,
            )
        }

        return Decision(
            ftIdForUpdate = currentTrackFtId,
            cancelPreviousPacket = null,
            setupPacket = null,
            suppressedStaleArt = suppressedStaleArt,
            trackChanged = trackChanged,
        )
    }

    fun reset() {
        currentTrackKey = null
        currentTrackArtworkHash = 0
        currentTrackFtId = null
        previousTrackArtworkHash = 0
        trackChangedAtMs = 0L
        emptyClearSentForTrack = false
    }

    private fun artworkHash(bytes: ByteArray): Int {
        val raw = bytes.contentHashCode() * 31 + bytes.size
        return if (raw == 0) 1 else raw
    }

    companion object {
        const val DEFAULT_STALE_ART_GUARD_MS = 2_500L
    }
}

/**
 * 播放进度同步门控（纯逻辑，供 AirPlaySessionRunner 与单测共用）：
 * - 曲目/播放态/时长/封面变化：立即同步；
 * - 播放中发生拖动进度条（Seek，误差 ≥1.5 秒）：立即同步；
 * - 播放中每 3 秒发一次轻量进度心跳，防止车机本地进度条停在 0 或脱节。
 */
internal class NowPlayingProgressGate(
    private val seekThresholdMs: Long = DEFAULT_SEEK_THRESHOLD_MS,
    private val progressHeartbeatMs: Long = DEFAULT_PROGRESS_HEARTBEAT_MS,
) {
    enum class Reason {
        NONE,
        METADATA_OR_STATE,
        SEEK,
        PERIODIC_PROGRESS,
    }

    private var lastDigest: String? = null
    private var lastPlaying: Boolean = false
    private var lastPosMs: Long = 0L
    private var lastSentAtMs: Long = 0L

    fun evaluate(
        digest: String,
        playing: Boolean,
        positionMs: Long,
        nowElapsedMs: Long,
    ): Reason {
        if (digest != lastDigest) {
            lastDigest = digest
            lastPlaying = playing
            lastPosMs = positionMs
            lastSentAtMs = nowElapsedMs
            return Reason.METADATA_OR_STATE
        }
        if (!playing) return Reason.NONE
        val elapsedSinceLast = (nowElapsedMs - lastSentAtMs).coerceAtLeast(0L)
        val expectedPos = if (lastPlaying) lastPosMs + elapsedSinceLast else lastPosMs
        if (abs(positionMs - expectedPos) >= seekThresholdMs) {
            lastPlaying = true
            lastPosMs = positionMs
            lastSentAtMs = nowElapsedMs
            return Reason.SEEK
        }
        if (elapsedSinceLast >= progressHeartbeatMs) {
            lastPlaying = true
            lastPosMs = positionMs
            lastSentAtMs = nowElapsedMs
            return Reason.PERIODIC_PROGRESS
        }
        return Reason.NONE
    }

    fun reset() {
        lastDigest = null
        lastPlaying = false
        lastPosMs = 0L
        lastSentAtMs = 0L
    }

    companion object {
        const val DEFAULT_SEEK_THRESHOLD_MS = 1_500L
        const val DEFAULT_PROGRESS_HEARTBEAT_MS = 3_000L
    }
}
