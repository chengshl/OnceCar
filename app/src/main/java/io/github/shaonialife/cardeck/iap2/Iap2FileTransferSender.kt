package io.github.shaonialife.cardeck.iap2

/**
 * iAP2 File Transfer 会话发送状态机（支持 v1/v2，面向 NowPlaying 专辑封面 JPEG 传输）。
 *
 * 协议线格式（Apple Accessory Interface Specification R32 · File Transfer Session）：
 * - 头部 2 字节：`[ftId (u8)][packetType (u8)]`
 * - `Setup (0x04)`：
 *   - v2（B233 声明 `SessionDescriptor(id=2, kind=1, version=2)`）：
 *     `[ftId][0x04][fileSize (u64 BE)][fileType (u16 BE = 0x0002 NowPlayingArtworkData)]`（12B）
 *   - v1：`[ftId][0x04][fileSize (u64 BE)]`（10B）
 * - 车机回 `Start (0x01)` 后按块发送数据：
 *   - 单片：`FirstAndOnlyData (0xC0)`
 *   - 多片：`FirstData (0x80)` → `Data (0x00)` × N → `LastData (0x40)`
 * - 车机收齐后回 `Success (0x05)`，拒绝/取消回 `Cancel (0x02)` 或 `Failure (0x06)`。
 */
internal class Iap2FileTransferSender(
    private val chunkBytes: Int = DEFAULT_CHUNK_BYTES,
) {
    enum class State {
        WAIT_START,
        SENDING,
        PAUSED,
        WAIT_COMPLETE,
    }

    data class PreparedTransfer(
        val ftId: Int,
        val cancelPreviousPacket: ByteArray?,
        val setupPacket: ByteArray,
    )

    data class InboundPacket(
        val ftId: Int,
        val type: Int,
    )

    data class PeerEventResult(
        val ftId: Int,
        val type: Int,
        val summary: String,
        val readyToSend: Boolean = false,
        val completed: Boolean = false,
        val aborted: Boolean = false,
    )

    private class ActiveTransfer(
        val ftId: Int,
        val data: ByteArray,
        var offset: Int = 0,
        var chunksSent: Int = 0,
        var state: State = State.WAIT_START,
        var lastActivityMs: Long = 0L,
    )

    private var nextFtId: Int = MIN_FT_ID
    private var active: ActiveTransfer? = null

    val isSending: Boolean get() = active?.state == State.SENDING
    val activeFtId: Int? get() = active?.ftId
    val activeState: State? get() = active?.state

    var completedCount: Int = 0
        private set

    fun prepareTransfer(
        data: ByteArray,
        fileTransferVersion: Int,
        nowMillis: Long,
        fileType: Int = FILE_TYPE_NOW_PLAYING_ARTWORK,
    ): PreparedTransfer {
        val cancelPrevious = active?.let { encodeCancel(it.ftId) }
        val ftId = allocateId()
        active =
            ActiveTransfer(
                ftId = ftId,
                data = data.copyOf(),
                state = State.WAIT_START,
                lastActivityMs = nowMillis,
            )
        return PreparedTransfer(
            ftId = ftId,
            cancelPreviousPacket = cancelPrevious,
            setupPacket = encodeSetup(ftId, data.size.toLong(), fileTransferVersion, fileType),
        )
    }

    /**
     * 生成 `fileSize=0` 的空文件 Setup（通知车机清空当前专辑封面缓存）。
     * 按 iAP2 File Transfer 规范，0 字节 Setup 无需等待 Start 或发送数据分片，不占用活动传输槽位。
     */
    fun prepareEmptyTransfer(
        fileTransferVersion: Int,
        nowMillis: Long,
        fileType: Int = FILE_TYPE_NOW_PLAYING_ARTWORK,
    ): PreparedTransfer {
        val cancelPrevious = active?.let { encodeCancel(it.ftId) }
        active = null
        val ftId = allocateId()
        return PreparedTransfer(
            ftId = ftId,
            cancelPreviousPacket = cancelPrevious,
            setupPacket = encodeSetup(ftId, 0L, fileTransferVersion, fileType),
        )
    }

    fun onPeerPacket(
        bytes: ByteArray,
        nowMillis: Long,
    ): PeerEventResult? {
        val parsed = parseInbound(bytes) ?: return null
        val current = active
        if (current == null || current.ftId != parsed.ftId) {
            return PeerEventResult(
                ftId = parsed.ftId,
                type = parsed.type,
                summary =
                    "忽略非当前传输报文 ftId=0x%02x type=0x%02x (active=%s)".format(
                        parsed.ftId,
                        parsed.type,
                        current?.ftId?.let { "0x%02x".format(it) } ?: "none",
                    ),
            )
        }
        current.lastActivityMs = nowMillis
        return when (parsed.type) {
            TYPE_START -> {
                current.state = State.SENDING
                PeerEventResult(
                    ftId = parsed.ftId,
                    type = parsed.type,
                    summary = "车机 Start ftId=0x%02x，开始分片发送 ${current.data.size}B".format(parsed.ftId),
                    readyToSend = true,
                )
            }

            TYPE_PAUSE, TYPE_WAIT -> {
                current.state = State.PAUSED
                PeerEventResult(
                    ftId = parsed.ftId,
                    type = parsed.type,
                    summary = "车机暂停/等待 ftId=0x%02x type=0x%02x".format(parsed.ftId, parsed.type),
                )
            }

            TYPE_SUCCESS -> {
                active = null
                completedCount++
                PeerEventResult(
                    ftId = parsed.ftId,
                    type = parsed.type,
                    summary =
                        "✓ 车机确认专辑图接收成功 ftId=0x%02x (${current.data.size}B, ${current.chunksSent}片)".format(
                            parsed.ftId,
                        ),
                    completed = true,
                )
            }

            TYPE_CANCEL, TYPE_FAILURE -> {
                active = null
                PeerEventResult(
                    ftId = parsed.ftId,
                    type = parsed.type,
                    summary = "车机取消/拒绝专辑图 ftId=0x%02x type=0x%02x".format(parsed.ftId, parsed.type),
                    aborted = true,
                )
            }

            else ->
                PeerEventResult(
                    ftId = parsed.ftId,
                    type = parsed.type,
                    summary = "未知文件传输控制包 ftId=0x%02x type=0x%02x".format(parsed.ftId, parsed.type),
                )
        }
    }

    /**
     * 弹出下一片待发数据帧（含 2B 头）；非 `SENDING` 态返回 null。
     * 返回 `(chunkBytes, finishedSummary)`，其中 `finishedSummary` 仅在发出最后一片时非空。
     */
    fun pollNextChunk(
        maxPayloadBytes: Int,
        nowMillis: Long,
    ): Pair<ByteArray, String?>? {
        val current = active ?: return null
        if (current.state != State.SENDING) return null
        if (current.data.isEmpty()) {
            current.state = State.WAIT_COMPLETE
            return null
        }
        val maxDataLen = (maxPayloadBytes - HEADER_BYTES).coerceAtLeast(64)
        val effectiveChunk = minOf(chunkBytes, maxDataLen)
        val isFirst = current.offset == 0
        val remaining = current.data.size - current.offset
        val len = minOf(effectiveChunk, remaining)
        val isLast = current.offset + len >= current.data.size
        val packet = encodeDataChunk(current.ftId, current.data, current.offset, len, isFirst, isLast)
        current.offset += len
        current.chunksSent++
        current.lastActivityMs = nowMillis
        val finishedLog =
            if (isLast) {
                current.state = State.WAIT_COMPLETE
                "已发完专辑图 ftId=0x%02x 共 ${current.chunksSent} 片 (${current.data.size}B)，等待车机 Success".format(
                    current.ftId,
                )
            } else {
                null
            }
        return packet to finishedLog
    }

    /** 清理长时间无响应的挂起传输，防止状态永久占坑。 */
    fun expireStale(
        nowMillis: Long,
        timeoutMillis: Long = STALE_TIMEOUT_MS,
    ): Int? {
        val current = active ?: return null
        if (nowMillis - current.lastActivityMs < timeoutMillis) return null
        val expiredId = current.ftId
        active = null
        return expiredId
    }

    fun reset() {
        active = null
    }

    private fun allocateId(): Int {
        val id = nextFtId
        nextFtId = if (nextFtId >= MAX_FT_ID) MIN_FT_ID else nextFtId + 1
        return id
    }

    companion object {
        const val HEADER_BYTES = 2
        const val DEFAULT_CHUNK_BYTES = 1024
        const val MIN_FT_ID = 0x80
        const val MAX_FT_ID = 0xFF
        const val STALE_TIMEOUT_MS = 15_000L

        const val TYPE_DATA = 0x00
        const val TYPE_START = 0x01
        const val TYPE_CANCEL = 0x02
        const val TYPE_PAUSE = 0x03
        const val TYPE_SETUP = 0x04
        const val TYPE_SUCCESS = 0x05
        const val TYPE_FAILURE = 0x06
        const val TYPE_WAIT = 0x07
        const val TYPE_LAST_DATA = 0x40
        const val TYPE_FIRST_DATA = 0x80
        const val TYPE_FIRST_AND_ONLY_DATA = 0xC0

        const val FILE_TYPE_NOW_PLAYING_ARTWORK = 0x0002

        fun encodeSetup(
            ftId: Int,
            fileSize: Long,
            fileTransferVersion: Int = 2,
            fileType: Int = FILE_TYPE_NOW_PLAYING_ARTWORK,
        ): ByteArray {
            val includeType = fileTransferVersion >= 2
            val out = ByteArray(if (includeType) 12 else 10)
            out[0] = (ftId and 0xFF).toByte()
            out[1] = TYPE_SETUP.toByte()
            for (i in 0 until 8) {
                out[2 + i] = ((fileSize ushr ((7 - i) * 8)) and 0xFF).toByte()
            }
            if (includeType) {
                out[10] = ((fileType ushr 8) and 0xFF).toByte()
                out[11] = (fileType and 0xFF).toByte()
            }
            return out
        }

        fun encodeCancel(ftId: Int): ByteArray =
            byteArrayOf((ftId and 0xFF).toByte(), TYPE_CANCEL.toByte())

        fun encodeDataChunk(
            ftId: Int,
            data: ByteArray,
            offset: Int,
            length: Int,
            isFirst: Boolean,
            isLast: Boolean,
        ): ByteArray {
            val type =
                (if (isFirst) TYPE_FIRST_DATA else 0) or
                    (if (isLast) TYPE_LAST_DATA else 0)
            val out = ByteArray(HEADER_BYTES + length)
            out[0] = (ftId and 0xFF).toByte()
            out[1] = type.toByte()
            data.copyInto(out, HEADER_BYTES, offset, offset + length)
            return out
        }

        fun parseInbound(bytes: ByteArray): InboundPacket? {
            if (bytes.size < HEADER_BYTES) return null
            return InboundPacket(
                ftId = bytes[0].toInt() and 0xFF,
                type = bytes[1].toInt() and 0xFF,
            )
        }
    }
}
