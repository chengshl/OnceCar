package io.github.shaonialife.cardeck.audio

/**
 * 别克 B233 音频时钟与 RTCP 控制策略。
 *
 * B233 在 `type=102 / audioType=media`（AAC-LC 48kHz）上采用现代发送端时钟模式：
 * - 在音频 SETUP 中声明 `supportsHighAccuracyTimestamps=true` 与手机本地反向 `controlPort`；
 * - 手机本地反向控制端口被动响应车机发来的 RTCP 重传请求（0xD5 → 0xD6），
 *   不主动向车机返回的控制端口猛发传统 0xD4（实车观测 B233 对该端口返回 ICMP Port Unreachable）。
 * - PCM（type=100）及其他非 B233 车机保留传统 0xD4 同步包，且遇到端口拒绝仅停止同步线程，不拆健康 RTP/视频会话。
 */
internal object BuickAudioTimingPolicy {
    /**
     * 音频档位排序策略：
     * - 别克 B233 已实证 `type=102/media/AAC-LC 48kHz` 在完整资源状态机 + 后置 RECORD + 初始 0xD4 同步下
     *   可连续稳定出声 3956 秒；优先 102/AAC-LC，100/PCM 48kHz 保留为次选回退。
     */
    fun orderCandidates(
        isBuickB233: Boolean,
        aac: List<AudioProfile>,
        pcm: List<AudioProfile>,
    ): List<AudioProfile> = (aac + pcm).distinctBy { it.key }

    /** SETUP 中对 B233 type=102/media 声明 supportsHighAccuracyTimestamps=true。 */
    fun useModernSenderTiming(
        isBuickB233: Boolean,
        profile: AudioProfile,
    ): Boolean =
        isBuickB233 &&
            profile.streamType == 102L &&
            profile.codec == AudioCodec.AAC_LC &&
            profile.audioType.equals("media", ignoreCase = true)

    fun keepRtpAfterSyncPortRefused(
        isBuickB233: Boolean,
        codec: AudioCodec,
    ): Boolean = isBuickB233 && codec == AudioCodec.AAC_LC
}
