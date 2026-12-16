package io.github.shaonialife.cardeck.audio

/** 音频负载编码方式：决定采集后如何打包 RTP。 */
enum class AudioCodec {
    /** 裸 PCM（大端 s16），type=100 通路。 */
    PCM,

    /** AAC-LC 裸帧（无 ADTS/AU 头），type=102 通路。 */
    AAC_LC,
}

/**
 * 一次可选的音频档位：流类型 + `audioType` + 格式位 + 采样率 + 延迟 + 编码方式。
 *
 * B233（别克 E5）实车 `/info` 明确声明：
 * - `type=102 / audioType=media / output=0x800000`（AAC-LC 48kHz 立体声）
 * - `type=100 / audioType=media / output=0x8000`（PCM 48kHz 立体声）
 * 优先按车机声明选择高质量媒体档位，失败时自动降级到下一候选档位。
 */
data class AudioProfile(
    /** audioType 原值（media / compatibility / default …），SETUP 里原样回给车机。 */
    val audioType: String,
    /** 音频格式位（PCM48k=1<<15、PCM44.1k=1<<11、AAC-LC44.1k=1<<22、AAC-LC48k=1<<23）。 */
    val formatBit: Long,
    /** 与 [formatBit] 对应的采集采样率——`AudioSender` 必须用同一值采集。 */
    val sampleRate: Int,
    /** SETUP 的 audioLatencyMs（下限 250ms）。 */
    val latencyMs: Long,
    /** RTP 流类型：100=MainAudio（PCM 通路）、102=MainHighAudio（AAC-LC 通路）。 */
    val streamType: Long = 100L,
    /** 负载编码方式。 */
    val codec: AudioCodec = AudioCodec.PCM,
) {
    /** 档位唯一键（含流类型与编码）。 */
    val key: String get() = "$streamType|${audioType.lowercase()}|$formatBit|${codec.name}"

    /** 每包样本帧数（AAC-LC 固定 1024，PCM 按 AirPlay 标准 352）。 */
    val spf: Int get() = if (codec == AudioCodec.AAC_LC) AacLcEncoder.FRAME_SAMPLES else AudioSender.SAMPLES_PER_PACKET

    /** 日志用短标签。 */
    val label: String
        get() = "t$streamType/$audioType/0x${formatBit.toString(16)}(${sampleRate}Hz,${codec.name},${latencyMs}ms)"
}
