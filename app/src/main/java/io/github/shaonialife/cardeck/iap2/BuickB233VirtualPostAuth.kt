package io.github.shaonialife.cardeck.iap2

import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Buick B233 post-authentication Wi-Fi iAP2 messages.
 *
 * Unlike the Audi-specific upstream MIB3 burst, only send message IDs explicitly
 * advertised as receivable in the virtual link's 0x1D01 param 7. This keeps the
 * proven Buick AirPlay / video handshake intact while testing the 30s teardown.
 */
internal object BuickB233VirtualPostAuth {
    private const val WIRELESS_SESSION_ID = 0x4E0C
    private const val AUX_STATUS = 0xA100
    private const val DEVICE_LANGUAGE = 0x4E0A
    private const val DEVICE_TIME = 0x4E0B
    private const val DEVICE_INFO = 0x4E09

    fun receiveIds(param7: ByteArray?): Set<Int> {
        if (param7 == null || param7.size % 2 != 0) return emptySet()
        return param7.asList().chunked(2).map { bytes ->
            ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        }.toSet()
    }

    fun burst(
        acceptedIds: Set<Int>,
        atMillis: Long = System.currentTimeMillis(),
        sessionId: String = UUID.randomUUID().toString().uppercase(Locale.ROOT),
    ): List<Pair<Int, ByteArray>> {
        val candidates = listOf(
            WIRELESS_SESSION_ID to Iap2Csm.param(0, sessionId.toByteArray(Charsets.UTF_8)),
            AUX_STATUS to Iap2Csm.param(0x0006, ByteArray(0)),
            DEVICE_LANGUAGE to Iap2Csm.param(0, "zh".toByteArray(Charsets.UTF_8)),
            DEVICE_TIME to deviceTimeParams(atMillis),
            DEVICE_INFO to Iap2Csm.param(0, "iPhone".toByteArray(Charsets.UTF_8)),
        )
        return candidates.filter { (id, _) -> id in acceptedIds }
    }

    /**
     * B233 虚拟 iAP2 在音频初始化期间可能不回 0x5001 / 0x4171 链路层 ACK；
     * 这两条属于可选状态通知，走 best-effort（awaitAck=false），避免 4s×5=20s 本地重传看门狗杀掉整链。
     */
    fun shouldAwaitVirtualCsmAck(
        isBuickB233: Boolean,
        messageId: Int,
    ): Boolean = !isBuickB233 || (messageId != 0x5001 && messageId != 0x4171)

    /** 常用音乐包名 → 车机媒体卡片展示名。 */
    fun displayAppName(pkg: String?): String =
        when (pkg) {
            "com.tencent.qqmusic" -> "QQ音乐"
            "com.netease.cloudmusic" -> "网易云音乐"
            "com.kugou.android" -> "酷狗音乐"
            "com.kuwo.player" -> "酷我音乐"
            "com.apple.android.music" -> "Apple Music"
            "com.spotify.music" -> "Spotify"
            "com.ximalaya.ting.android" -> "喜马拉雅"
            else -> "CarPlay 音乐"
        }

    /**
     * 构造 0x5001 NowPlayingUpdate 载荷体（MediaItemAttributes + PlaybackAttributes）。
     * 无曲目且未播放时回退至已验证空态帧；播放/暂停时写入真实歌名、歌手、时长、进度、状态与应用名，
     * 并在 [artworkFileTransferId] 非空时写入 param 0x001A（MediaItemArtworkFileTransferIdentifier）
     * 关联 File Transfer 会话上传的专辑封面 JPEG。
     */
    fun encodeNowPlayingUpdate(
        title: String?,
        artist: String?,
        playing: Boolean,
        durationMs: Long = 0L,
        positionMs: Long = 0L,
        appName: String? = null,
        bundleId: String? = null,
        artworkFileTransferId: Int? = null,
    ): ByteArray {
        val cleanTitle = sanitizeNul(title)
        val cleanArtist = sanitizeNul(artist)
        if (cleanTitle.isEmpty() && cleanArtist.isEmpty() && !playing) {
            return IDLE_NOW_PLAYING_BODY.copyOf()
        }
        val persistentId = persistentTrackId(cleanTitle, cleanArtist)
        val safeDuration = durationMs.coerceIn(0L, 0xFFFF_FFFFL)
        val safePosition = positionMs.coerceIn(0L, if (safeDuration > 0L) safeDuration else 0xFFFF_FFFFL)
        val statusByte = if (playing) 1 else 2 // 0=Stopped, 1=Playing, 2=Paused
        val cleanAppName = sanitizeNul(appName).ifEmpty { "CarPlay 音乐" }
        val cleanBundleId = sanitizeNul(bundleId).ifEmpty { "com.apple.Music" }

        val mediaChildren =
            buildList {
                add(Iap2Csm.param(0, u64Bytes(persistentId)))
                add(Iap2Csm.string(1, cleanTitle))
                add(Iap2Csm.u32(4, safeDuration))
                add(Iap2Csm.string(6, ""))
                add(Iap2Csm.string(12, cleanArtist))
                add(Iap2Csm.string(16, ""))
                add(Iap2Csm.string(18, ""))
                artworkFileTransferId?.let { ftId ->
                    add(Iap2Csm.u8(26, ftId and 0xFF))
                }
            }
        val mediaItemGroup = Iap2Csm.group(0, *mediaChildren.toTypedArray())
        val playbackGroup =
            Iap2Csm.group(
                1,
                Iap2Csm.u8(0, statusByte),
                Iap2Csm.u32(1, safePosition),
                Iap2Csm.u8(5, 0),
                Iap2Csm.u8(6, 0),
                Iap2Csm.string(7, cleanAppName),
                Iap2Csm.string(16, cleanBundleId),
            )
        return mediaItemGroup + playbackGroup
    }

    /**
     * Reactive replies only: the receiver must first request a subscription.
     * Empty payloads match the upstream's documented MIB3 initial/idle state,
     * but do not send any Audi-only unsolicited location/status traffic.
     */
    fun replyToSubscription(requestId: Int): Pair<Int, ByteArray>? = when (requestId) {
        0x5000 -> 0x5001 to IDLE_NOW_PLAYING_BODY.copyOf()

        0x4157 -> 0x4158 to rawBody(
            "404000644158000500000100050001060005000200000e0004e697a053494de58da1" +
                "00000500050100050006010005000700000500080000050009000005000a000005" +
                "000b000005000c010005000d000005000e000005000f0000050010000005001100",
        )

        0x4154 -> 0x4155 to Iap2Csm.param(0x0002, byteArrayOf(0))
        0x4170 -> 0x4171 to (
            Iap2Csm.param(0x0000, byteArrayOf(0)) +
                Iap2Csm.param(0x0002, byteArrayOf(0, 0)) +
                Iap2Csm.param(0x0005, byteArrayOf(0)) +
                Iap2Csm.param(0x0007, byteArrayOf(0, 0))
        )

        else -> null
    }

    private val IDLE_NOW_PLAYING_BODY: ByteArray =
        rawBody(
            "404000555001002a00000005000100000800040000000000050006000005000c0000" +
                "0500100000050012000005001a8000250001000500000000080001000000000005" +
                "000500000500060000050007000005001000",
        )

    private fun sanitizeNul(value: String?): String =
        value.orEmpty().replace("\u0000", "").trim().take(160)

    private fun persistentTrackId(
        title: String,
        artist: String,
    ): Long {
        val raw = "$title|$artist"
        var hash = 0x100000001B3L
        for (ch in raw) {
            hash = (hash xor ch.code.toLong()) * 0x100000001B3L
        }
        return if (hash == 0L) 1L else hash
    }

    private fun u64Bytes(value: Long): ByteArray =
        ByteArray(8) { i -> (value ushr ((7 - i) * 8)).toByte() }

    private fun rawBody(frameHex: String): ByteArray {
        val bytes = ByteArray(frameHex.length / 2) { i ->
            frameHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        require(bytes.size >= Iap2Csm.HEADER_BYTES)
        val declaredLength = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        require(declaredLength == bytes.size) { "Invalid upstream CSM frame length" }
        return bytes.copyOfRange(Iap2Csm.HEADER_BYTES, bytes.size)
    }

    private fun deviceTimeParams(atMillis: Long): ByteArray {
        val zone = TimeZone.getDefault()
        val offsetMin = zone.getOffset(atMillis) / 60_000
        val daylight = if (zone.inDaylightTime(java.util.Date(atMillis))) 1 else 0
        val seconds = atMillis / 1000L
        val timeBytes = ByteArray(8) { i -> (seconds ushr ((7 - i) * 8)).toByte() }
        val offsetBytes = byteArrayOf((offsetMin shr 8).toByte(), offsetMin.toByte())
        return Iap2Csm.param(0, timeBytes) +
            Iap2Csm.param(1, offsetBytes) +
            Iap2Csm.param(2, byteArrayOf(daylight.toByte()))
    }
}
