package io.github.shaonialife.cardeck.audio

/**
 * AirPlay 音频同步包（RTCP PT=84 / 0xD4，发往该音频流的 `controlPort`），
 * 建立 RTP 时间戳 ↔ NTP 单调时钟锚点。
 *
 * 线格式（20 字节，无 SSRC）：
 * `[0x80|X(0x10)][0xD4][seq(2B BE)][currentRtpTs(4B BE)][ntp(8B BE)][nextRtpTs(4B BE)]`
 */
object AudioSyncPacket {
    const val SIZE = 20
    private const val PT_SYNC = 0xD4
    private const val BASE_FIRST_BYTE = 0x80
    private const val EXTENSION_BIT = 0x10

    fun build(
        sequence: Int,
        currentRtpTimestamp: Long,
        nextRtpTimestamp: Long,
        ntp: ByteArray,
        first: Boolean,
    ): ByteArray {
        require(ntp.size == 8) { "NTP 时间必须是 8 字节，实际 ${ntp.size}" }
        val packet = ByteArray(SIZE)
        packet[0] = (BASE_FIRST_BYTE or (if (first) EXTENSION_BIT else 0)).toByte()
        packet[1] = PT_SYNC.toByte()
        packet[2] = ((sequence ushr 8) and 0xFF).toByte()
        packet[3] = (sequence and 0xFF).toByte()
        writeBe32(packet, 4, currentRtpTimestamp)
        ntp.copyInto(packet, 8)
        writeBe32(packet, 16, nextRtpTimestamp)
        return packet
    }

    private fun writeBe32(
        target: ByteArray,
        offset: Int,
        value: Long,
    ) {
        val truncated = value.toInt()
        target[offset] = ((truncated ushr 24) and 0xFF).toByte()
        target[offset + 1] = ((truncated ushr 16) and 0xFF).toByte()
        target[offset + 2] = ((truncated ushr 8) and 0xFF).toByte()
        target[offset + 3] = (truncated and 0xFF).toByte()
    }
}
