package io.github.shaonialife.cardeck.audio

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * R2 音频 RTP/RTCP 辅助组件（纯 Kotlin，便于单测验证）：
 * 1. [RtpRetransmitCache]：近期已发 RTP 线包环形缓存 + 0xD5 重传请求解析 + 0xD6 重传封装；
 * 2. [AudioFeedbackAnchor]：车机 `/feedback` 音频时钟相位锚点（基于 `rxTs` 去锯齿计算真实缓冲漂移）；
 * 3. [AudioDriftController]：过阻尼 PI 漂移控制器（输出 ±300 ppm 无感微调速率）；
 * 4. [PcmMicroDriftResampler]：流式 s16 立体声线性微重采样器（带前置 headroom 防削波）；
 * 5. [SilenceDriftCatchUp]：静音间隙快追补偿器（大漂移时在静音段增删整帧）；
 * 6. [AudioWallClockPacer]：支持 ppm 微调的单调墙钟节拍器（防管道/调度抖动后的突发灌包）。
 */
internal class RtpRetransmitCache(
    capacity: Int = 256,
) {
    init {
        require(capacity > 0 && (capacity and (capacity - 1)) == 0) {
            "capacity must be a positive power of two, got $capacity"
        }
    }

    private val mask = capacity - 1
    private val seqs = IntArray(capacity) { -1 }
    private val packets = arrayOfNulls<ByteArray>(capacity)

    @Synchronized
    fun put(
        sequence: Int,
        wirePacket: ByteArray,
    ) {
        val seq16 = sequence and 0xFFFF
        val slot = seq16 and mask
        seqs[slot] = seq16
        packets[slot] = wirePacket.copyOf()
    }

    @Synchronized
    fun get(sequence: Int): ByteArray? {
        val seq16 = sequence and 0xFFFF
        val slot = seq16 and mask
        return if (seqs[slot] == seq16) packets[slot]?.copyOf() else null
    }

    @Synchronized
    fun collectRetransmitResponses(
        firstSequence: Int,
        count: Int,
    ): List<ByteArray> {
        val bounded = count.coerceIn(0, MAX_RETRANSMIT_COUNT)
        if (bounded == 0) return emptyList()
        val responses = ArrayList<ByteArray>(bounded)
        for (offset in 0 until bounded) {
            val seq = (firstSequence + offset) and 0xFFFF
            val cached = get(seq) ?: continue
            responses += buildRetransmitResponse(cached)
        }
        return responses
    }

    @Synchronized
    fun clear() {
        seqs.fill(-1)
        packets.fill(null)
    }

    companion object {
        const val PT_RETRANSMIT_REQUEST = 0xD5
        const val PT_RETRANSMIT_RESPONSE = 0xD6
        private const val MAX_RETRANSMIT_COUNT = 64

        /**
         * 解析 AirPlay RTCP 重传请求（8 字节：`[0x80][0xD5][hdrSeq(2B)][firstSeq(2B BE)][count(2B BE)]`）。
         * 非重传请求返回 null。
         */
        fun parseRetransmitRequest(
            packet: ByteArray,
            length: Int = packet.size,
        ): Pair<Int, Int>? {
            if (length < 8 || length > packet.size) return null
            val pt = packet[1].toInt() and 0xFF
            if (pt != PT_RETRANSMIT_REQUEST) return null
            val firstSeq = ((packet[4].toInt() and 0xFF) shl 8) or (packet[5].toInt() and 0xFF)
            val count = ((packet[6].toInt() and 0xFF) shl 8) or (packet[7].toInt() and 0xFF)
            if (count <= 0) return null
            return firstSeq to count.coerceAtMost(MAX_RETRANSMIT_COUNT)
        }

        /**
         * 封装 AirPlay RTCP 重传响应（4 字节头 `[0x80][0xD6][seqHi][seqLo]` + 原始完整 RTP 线包）。
         */
        fun buildRetransmitResponse(rtpWirePacket: ByteArray): ByteArray {
            val response = ByteArray(4 + rtpWirePacket.size)
            response[0] = 0x80.toByte()
            response[1] = PT_RETRANSMIT_RESPONSE.toByte()
            if (rtpWirePacket.size >= 4) {
                response[2] = rtpWirePacket[2]
                response[3] = rtpWirePacket[3]
            }
            rtpWirePacket.copyInto(response, 4)
            return response
        }
    }
}

/** 车机 `/feedback` 中音频流的时钟相位快照。 */
internal data class AudioFeedbackSnapshot(
    val samplesSeen: Int,
    val advancing: Boolean,
    val sampleTime: Double?,
    val sampleTimeDelta: Double,
    val receiverTimestamp: Long?,
    val senderTimestamp: Long,
    val phaseLeadSamples: Long?,
    val phaseLeadMs: Long?,
    val timestampRawNs: Long?,
    /** 去锯齿后的真实相对缓冲漂移（样本数，负值表示车机消耗快于发送端、缓冲下降）。 */
    val trueDriftSamples: Double? = null,
    /** 去锯齿后的真实相对缓冲漂移（毫秒，负值表示缓冲下降）。 */
    val trueDriftMs: Double? = null,
    /** 经低通滤波后的平滑真实漂移（毫秒）。 */
    val filteredDriftMs: Double? = null,
    /** 相邻两次新鲜反馈测得的车机实际播放采样率（Hz）。 */
    val instReceiverSampleRate: Double? = null,
    /** 本次反馈是否为有效新鲜快照（rxTs 与 sampleTime 均推进且未命中异常毛刺拦截）。 */
    val freshValid: Boolean = false,
    /** 相邻两次新鲜反馈的步进秒数（供 PI 控制器按真实 dt 积分）。 */
    val stepSec: Double = 0.0,
)

/**
 * 车机 `/feedback` 相位锚点追踪器：
 * - 记录车机回报的 `sampleTime` / `timestamp` 与发送端 RTP `timestamp` 之间的原始相位关系；
 * - 当传入与 `senderTimestamp` 原子配对的 `senderNanos` 且 `receiverTimestamp` 为 64 位 NTP 戳时，
 *   用相对基线公式消除车机 1.008s 离散快照造成的拍频锯齿与 HTTP RTT 抖动，输出真实缓冲漂移。
 */
internal class AudioFeedbackAnchor(
    private val sampleRate: Int,
    private val emaAlpha: Double = 0.10,
    private val warmupStepsRequired: Int = 3,
) {
    private var samplesSeen = 0
    private var lastSampleTime: Double? = null
    private var anchorOffsetSamples: Long? = null

    private var lastFreshRxNtp: Long? = null
    private var lastFreshSampleTime: Double? = null
    private var warmupValidSteps = 0
    private var consecutiveAnomalies = 0

    private var baseTxTs: Long? = null
    private var baseTxNanos: Long? = null
    private var baseRxSampleTime: Double? = null
    private var baseRxNtp: Long? = null

    private var lastTrueDriftSamples: Double? = null
    private var lastTrueDriftMs: Double? = null
    private var filteredDriftMs: Double? = null
    private var lastInstReceiverSampleRate: Double? = null

    @Synchronized
    fun update(
        sampleTime: Double?,
        receiverTimestamp: Long?,
        timestampRawNs: Long?,
        senderTimestamp: Long,
        senderNanos: Long? = null,
    ): AudioFeedbackSnapshot {
        samplesSeen++
        val delta =
            if (sampleTime != null && lastSampleTime != null) {
                sampleTime - lastSampleTime!!
            } else {
                0.0
            }
        if (sampleTime != null) lastSampleTime = sampleTime

        val playoutSample: Long? =
            when {
                sampleTime != null && sampleTime >= 0.0 && (receiverTimestamp == null || receiverTimestamp !in 0L..0xFFFF_FFFFL) ->
                    sampleTime.toLong()

                receiverTimestamp != null && receiverTimestamp in 0L..0xFFFF_FFFFL ->
                    receiverTimestamp

                else -> null
            }
        val phaseLeadSamples =
            playoutSample?.let { playout ->
                if (receiverTimestamp != null && receiverTimestamp in 0L..0xFFFF_FFFFL && playout == receiverTimestamp) {
                    (senderTimestamp.toInt() - playout.toInt()).toLong()
                } else {
                    senderTimestamp - playout
                }
            }
        if (anchorOffsetSamples == null && phaseLeadSamples != null && playoutSample != 0L) {
            anchorOffsetSamples = phaseLeadSamples
        }
        val phaseLeadMs =
            if (phaseLeadSamples != null && sampleRate > 0) {
                phaseLeadSamples * 1_000L / sampleRate
            } else {
                null
            }
        val advancing = delta > 0.0

        var freshValid = false
        var stepSec = 0.0
        val isNtp64 = receiverTimestamp != null && receiverTimestamp !in 0L..0xFFFF_FFFFL
        if (sampleRate > 0 && sampleTime != null && sampleTime > 0.0 && isNtp64 && senderNanos != null) {
            val rxNtp = receiverTimestamp!!
            val prevNtp = lastFreshRxNtp
            val prevSample = lastFreshSampleTime
            if (prevNtp == null || prevSample == null) {
                lastFreshRxNtp = rxNtp
                lastFreshSampleTime = sampleTime
            } else if (rxNtp != prevNtp || sampleTime != prevSample) {
                val dtRx = ntpDiffSeconds(rxNtp, prevNtp)
                val dSamples = sampleTime - prevSample
                val instSr = if (dtRx > 0.0) dSamples / dtRx else Double.NaN
                val stepValid =
                    dtRx in MIN_STEP_SEC..MAX_STEP_SEC &&
                        dSamples > 0.0 &&
                        instSr.isFinite() &&
                        abs(instSr - sampleRate.toDouble()) <= MAX_INST_SR_ERROR_HZ

                if (!stepValid) {
                    if (baseTxTs == null) {
                        // 尚未锁定时遇到异常跳变，直接以当前点重新起算预热，避免卡死
                        lastFreshRxNtp = rxNtp
                        lastFreshSampleTime = sampleTime
                        warmupValidSteps = 0
                    } else {
                        consecutiveAnomalies++
                        if (consecutiveAnomalies >= MAX_CONSECUTIVE_ANOMALIES) {
                            resetDriftBaseline()
                            lastFreshRxNtp = rxNtp
                            lastFreshSampleTime = sampleTime
                        }
                    }
                } else {
                    consecutiveAnomalies = 0
                    lastFreshRxNtp = rxNtp
                    lastFreshSampleTime = sampleTime
                    lastInstReceiverSampleRate = instSr
                    stepSec = dtRx

                    if (baseTxTs == null) {
                        warmupValidSteps++
                        if (warmupValidSteps >= warmupStepsRequired) {
                            baseTxTs = senderTimestamp
                            baseTxNanos = senderNanos
                            baseRxSampleTime = sampleTime
                            baseRxNtp = rxNtp
                            lastTrueDriftSamples = 0.0
                            lastTrueDriftMs = 0.0
                            filteredDriftMs = 0.0
                            freshValid = true
                        }
                    } else {
                        val bTxTs = baseTxTs!!
                        val bTxNanos = baseTxNanos!!
                        val bRxSample = baseRxSampleTime!!
                        val bRxNtp = baseRxNtp!!
                        if (senderNanos >= bTxNanos) {
                            val dTxSamples = (senderTimestamp - bTxTs).toDouble()
                            val dTxSec = (senderNanos - bTxNanos).toDouble() / 1_000_000_000.0
                            val dRxSamples = sampleTime - bRxSample
                            val dRxSec = ntpDiffSeconds(rxNtp, bRxNtp)
                            val trueSamples =
                                (dTxSamples - dRxSamples) - (dTxSec - dRxSec) * sampleRate.toDouble()
                            val trueMs = trueSamples * 1_000.0 / sampleRate.toDouble()
                            val prevFiltered = filteredDriftMs ?: trueMs
                            val nextFiltered = emaAlpha * trueMs + (1.0 - emaAlpha) * prevFiltered
                            lastTrueDriftSamples = trueSamples
                            lastTrueDriftMs = trueMs
                            filteredDriftMs = nextFiltered
                            freshValid = true
                        }
                    }
                }
            }
        }

        return AudioFeedbackSnapshot(
            samplesSeen = samplesSeen,
            advancing = advancing,
            sampleTime = sampleTime,
            sampleTimeDelta = delta,
            receiverTimestamp = receiverTimestamp,
            senderTimestamp = senderTimestamp,
            phaseLeadSamples = phaseLeadSamples,
            phaseLeadMs = phaseLeadMs,
            timestampRawNs = timestampRawNs,
            trueDriftSamples = lastTrueDriftSamples,
            trueDriftMs = lastTrueDriftMs,
            filteredDriftMs = filteredDriftMs,
            instReceiverSampleRate = lastInstReceiverSampleRate,
            freshValid = freshValid,
            stepSec = stepSec,
        )
    }

    /** Layer 2 静音间隙增/删整帧后同步偏移平滑漂移估值，避免 EMA 滞后导致连环触发。 */
    @Synchronized
    fun onSilenceCompensated(deltaSamples: Int) {
        val current = filteredDriftMs ?: return
        if (sampleRate <= 0) return
        val deltaMs = deltaSamples.toDouble() * 1_000.0 / sampleRate.toDouble()
        filteredDriftMs = current + deltaMs
        lastTrueDriftSamples = lastTrueDriftSamples?.plus(deltaSamples.toDouble())
        lastTrueDriftMs = lastTrueDriftMs?.plus(deltaMs)
    }

    @Synchronized
    fun currentFilteredDriftMs(): Double? = filteredDriftMs

    @Synchronized
    fun currentTrueDriftMs(): Double? = lastTrueDriftMs

    @Synchronized
    fun reset() {
        samplesSeen = 0
        lastSampleTime = null
        anchorOffsetSamples = null
        resetDriftBaseline()
    }

    private fun resetDriftBaseline() {
        lastFreshRxNtp = null
        lastFreshSampleTime = null
        warmupValidSteps = 0
        consecutiveAnomalies = 0
        baseTxTs = null
        baseTxNanos = null
        baseRxSampleTime = null
        baseRxNtp = null
        lastTrueDriftSamples = null
        lastTrueDriftMs = null
        filteredDriftMs = null
        lastInstReceiverSampleRate = null
    }

    /**
     * 车机 `/feedback` 相位闭环重锚计算：
     * B233 实车观测到主 RECORD 后 `sampleTime` 直接超前手机 `txTs` 0.9~1.8 秒，
     * 导致车机抖动缓冲把刚收到的音频包全判过期丢弃。
     * 当发送端领先量跌出健康缓冲窗 `[80ms, 650ms]` 时，返回对齐到 `samplesPerPacket`
     * 边界的新目标时间戳（`sampleTime + 250ms`），由发送线程切入并置 RTP Marker 位。
     */
    @Synchronized
    fun recommendedReanchorTimestamp(
        sampleTime: Double?,
        senderTimestamp: Long,
        samplesPerPacket: Int,
        advancing: Boolean,
        targetLeadMs: Long = 250L,
    ): Long? {
        if (sampleTime == null || sampleTime < 0.0 || !advancing || sampleRate <= 0 || samplesPerPacket <= 0) {
            return null
        }
        val playout = sampleTime.toLong()
        val lead = senderTimestamp - playout
        val step = samplesPerPacket.toLong()
        val minLead = (sampleRate * 80L / 1_000L).coerceAtLeast(step * 2L)
        val targetLead = (sampleRate * targetLeadMs / 1_000L).coerceAtLeast(step * 4L)
        val maxLead = (sampleRate * 650L / 1_000L).coerceAtLeast(targetLead * 2L)
        if (lead in minLead..maxLead) return null
        val rawTarget = playout + targetLead
        return ((rawTarget + step - 1L) / step) * step
    }

    @Synchronized
    fun anchorDriftSamples(currentLeadSamples: Long?): Long? {
        val base = anchorOffsetSamples ?: return null
        val cur = currentLeadSamples ?: return null
        return cur - base
    }

    companion object {
        private const val NTP_FRAC_SCALE = 4_294_967_296.0
        private const val MIN_STEP_SEC = 0.2
        private const val MAX_STEP_SEC = 10.0
        private const val MAX_INST_SR_ERROR_HZ = 500.0
        private const val MAX_CONSECUTIVE_ANOMALIES = 5

        /** 计算两个 64 位 NTP 时间戳的有符号差值（秒），天然消除固定纪元偏移。 */
        internal fun ntpDiffSeconds(
            newerNtp: Long,
            olderNtp: Long,
        ): Double {
            val diff = newerNtp - olderNtp
            val secs = diff shr 32
            val frac = (diff and 0xFFFF_FFFFL).toDouble() / NTP_FRAC_SCALE
            return secs.toDouble() + frac
        }
    }
}

/**
 * 分段自适应时钟漂移控制器：
 * - 稳态区（`|filteredDriftMs| <= emergencyThresholdMs`，默认 80ms）：
 *   过阻尼 PI 输出限幅在 `±300 ppm`（约 ±0.52 音分，人耳不可察觉），专门抵消长会话晶振温漂；
 * - 应急快追区（`|filteredDriftMs| > emergencyThresholdMs` 且实测 `trueDriftMs` 同向偏离）：
 *   冻结积分器防退出过冲，按超限幅度放大补偿至 `±15000 ppm`（严重欠载 `<= -180ms` 时最高 `+30000 ppm`，
 *   约 30ms/s），在数秒至十余秒内将跌穿车机 250ms 抖动缓冲的水位平滑拉回，避免死等 15~20 分钟无声且不触发 M=1。
 */
internal class AudioDriftController(
    private val kpPpmPerMs: Double = 12.0,
    private val kiPpmPerMsSec: Double = 0.025,
    private val maxIntegratorPpm: Double = 200.0,
    private val maxOutputPpm: Double = 300.0,
    private val emergencyThresholdMs: Double = 80.0,
    private val emergencyKpPpmPerMs: Double = 250.0,
    private val emergencyMaxPpm: Double = 15_000.0,
    private val severeUnderrunThresholdMs: Double = 180.0,
    private val severeUnderrunMaxPpm: Double = MAX_SUPPORTED_PPM,
) {
    private var integratorPpm: Double = 0.0

    @Volatile
    var currentPpm: Double = 0.0
        private set

    @Volatile
    var emergencyActive: Boolean = false
        private set

    @Synchronized
    fun update(
        filteredDriftMs: Double,
        dtSec: Double,
        trueDriftMs: Double? = null,
    ): Double {
        if (!filteredDriftMs.isFinite() || !dtSec.isFinite() || dtSec <= 0.0) {
            return currentPpm
        }
        val clampedDt = dtSec.coerceAtMost(10.0)
        val errorMs = -filteredDriftMs
        val absFiltered = abs(filteredDriftMs)
        val trueAligned =
            trueDriftMs == null ||
                (
                    trueDriftMs.isFinite() &&
                        trueDriftMs * filteredDriftMs > 0.0 &&
                        abs(trueDriftMs) >= emergencyThresholdMs * 0.5
                )

        if (absFiltered > emergencyThresholdMs && trueAligned) {
            // 应急快追期间冻结积分器，防止退出大漂移区后积分器过冲
            emergencyActive = true
            val excessMs = absFiltered - emergencyThresholdMs
            val severeUnderrun =
                filteredDriftMs <= -severeUnderrunThresholdMs &&
                    (trueDriftMs == null || trueDriftMs <= -severeUnderrunThresholdMs * 0.75)
            val capPpm = if (severeUnderrun) severeUnderrunMaxPpm else emergencyMaxPpm
            val mag = (maxOutputPpm + excessMs * emergencyKpPpmPerMs).coerceAtMost(capPpm)
            currentPpm = if (errorMs >= 0.0) mag else -mag
            return currentPpm
        }

        emergencyActive = false
        val candidateIntegrator =
            (integratorPpm + kiPpmPerMsSec * errorMs * clampedDt)
                .coerceIn(-maxIntegratorPpm, maxIntegratorPpm)
        val rawOutput = kpPpmPerMs * errorMs + candidateIntegrator
        val saturated = rawOutput > maxOutputPpm || rawOutput < -maxOutputPpm
        val pushingFurtherIntoSaturation =
            (rawOutput > maxOutputPpm && errorMs > 0.0) ||
                (rawOutput < -maxOutputPpm && errorMs < 0.0)
        if (!saturated || !pushingFurtherIntoSaturation) {
            integratorPpm = candidateIntegrator
        }
        currentPpm = (kpPpmPerMs * errorMs + integratorPpm).coerceIn(-maxOutputPpm, maxOutputPpm)
        return currentPpm
    }

    @Synchronized
    fun reset() {
        integratorPpm = 0.0
        currentPpm = 0.0
        emergencyActive = false
    }

    companion object {
        /** 重采样器与节拍器共同支持的应急微调上限（±30000 ppm = ±3.0%，即 ±30ms/s）。 */
        const val MAX_SUPPORTED_PPM = 30_000.0
    }
}

/**
 * 流式 s16 立体声 PCM 微重采样器（零 GC 热路径）：
 * - 按 `ppm`（±300 ppm）通过线性插值平滑增减采样，消除手机采集晶振与车机 DAC 之间的长会话累积漂移；
 * - 固定累积到 [frameSamples] 整帧输出（AAC-LC=1024，PCM=352），保持 RTP 时间戳严格连续且不触发 M=1；
 * - 可选定点 [headroomScaleQ15]（默认 27853 ≈ 0.85 / -1.4 dB）预留编码余量，防满幅 PCM 送入 AAC 爆音。
 */
internal class PcmMicroDriftResampler(
    private val frameSamples: Int = 1024,
    private val headroomScaleQ15: Int = DEFAULT_HEADROOM_SCALE_Q15,
) {
    private val outPcm = ByteArray(frameSamples * BYTES_PER_STEREO_FRAME)
    private var outFrames = 0
    private var hasPrev = false
    private var prevL = 0
    private var prevR = 0
    private var phase = 0.0

    var insertedFrames: Long = 0L
        private set
    var droppedFrames: Long = 0L
        private set

    fun process(
        input: ByteArray,
        bytes: Int,
        ppm: Double,
        onFrameReady: (ByteArray, Int) -> Unit,
    ) {
        val clampedPpm = if (ppm.isFinite()) ppm.coerceIn(-MAX_PPM, MAX_PPM) else 0.0
        val step = 1.0 / (1.0 + clampedPpm * 1e-6)
        val inFrames = bytes.coerceAtMost(input.size) / BYTES_PER_STEREO_FRAME
        if (inFrames <= 0) return

        var emittedThisCall = 0
        for (i in 0 until inFrames) {
            val off = i * BYTES_PER_STEREO_FRAME
            val curL = ((input[off].toInt() and 0xFF) or (input[off + 1].toInt() shl 8)).toShort().toInt()
            val curR = ((input[off + 2].toInt() and 0xFF) or (input[off + 3].toInt() shl 8)).toShort().toInt()
            if (!hasPrev) {
                prevL = curL
                prevR = curR
                hasPrev = true
            }
            while (phase < 1.0) {
                val rawL =
                    if (phase == 0.0) {
                        prevL
                    } else {
                        prevL + ((curL - prevL) * phase).roundToInt()
                    }
                val rawR =
                    if (phase == 0.0) {
                        prevR
                    } else {
                        prevR + ((curR - prevR) * phase).roundToInt()
                    }
                val l = ((rawL * headroomScaleQ15) shr 15).coerceIn(-32_768, 32_767)
                val r = ((rawR * headroomScaleQ15) shr 15).coerceIn(-32_768, 32_767)
                val dst = outFrames * BYTES_PER_STEREO_FRAME
                outPcm[dst] = (l and 0xFF).toByte()
                outPcm[dst + 1] = ((l shr 8) and 0xFF).toByte()
                outPcm[dst + 2] = (r and 0xFF).toByte()
                outPcm[dst + 3] = ((r shr 8) and 0xFF).toByte()
                outFrames++
                if (outFrames == frameSamples) {
                    onFrameReady(outPcm, outPcm.size)
                    outFrames = 0
                    emittedThisCall++
                }
                phase += step
            }
            phase -= 1.0
            prevL = curL
            prevR = curR
        }
        if (emittedThisCall > 1) {
            insertedFrames += (emittedThisCall - 1).toLong()
        } else if (emittedThisCall == 0) {
            droppedFrames++
        }
    }

    fun reset() {
        outFrames = 0
        hasPrev = false
        prevL = 0
        prevR = 0
        phase = 0.0
    }

    companion object {
        private const val BYTES_PER_STEREO_FRAME = 4
        private const val MAX_PPM = AudioDriftController.MAX_SUPPORTED_PPM

        /** 0.85 * 32768 ≈ -1.41 dB，为 AAC-LC 预留编码余量避免满幅 32768 削波爆音。 */
        const val DEFAULT_HEADROOM_SCALE_Q15 = 27_853
    }
}

internal enum class SilenceCatchUpAction {
    NONE,
    INSERT_SILENCE_FRAME,
    DROP_SILENCE_FRAME,
}

/**
 * Layer 2 静音间隙快追补偿器：
 * 当系统卡顿或切屏造成瞬时真实漂移超过 ±40ms 且当前处于连续全零静音段（切歌/暂停）时，
 * 按漂移分级安全增/删全零 PCM 帧，无感快速收敛水位且不触发 M=1：
 * - 普通偏离（`40ms <= |drift| < 120ms`）：默认每 500ms 最多补偿 1 帧（≈42ms/s）；
 * - 严重偏离（`|drift| >= 120ms`）：冷却缩至 50ms（≈400ms/s），在切歌/暂停 1 秒内即可抹平 360ms 欠载。
 */
internal class SilenceDriftCatchUp(
    private val thresholdMs: Double = 40.0,
    private val minConsecutiveSilentFrames: Int = 5,
    private val cooldownNanos: Long = 500_000_000L,
    private val severeThresholdMs: Double = 120.0,
    private val severeCooldownNanos: Long = 50_000_000L,
) {
    private var consecutiveSilentFrames = 0
    private var lastActionNanos = Long.MIN_VALUE

    var insertedFrames: Long = 0L
        private set
    var droppedFrames: Long = 0L
        private set

    fun evaluate(
        isSilentFrame: Boolean,
        trueDriftMs: Double?,
        filteredDriftMs: Double?,
        nowNanos: Long,
    ): SilenceCatchUpAction {
        if (!isSilentFrame) {
            consecutiveSilentFrames = 0
            return SilenceCatchUpAction.NONE
        }
        consecutiveSilentFrames++
        if (consecutiveSilentFrames < minConsecutiveSilentFrames) return SilenceCatchUpAction.NONE
        if (trueDriftMs == null || filteredDriftMs == null) return SilenceCatchUpAction.NONE
        if (!trueDriftMs.isFinite() || !filteredDriftMs.isFinite()) return SilenceCatchUpAction.NONE
        val isSevere =
            (trueDriftMs <= -severeThresholdMs && filteredDriftMs <= -severeThresholdMs) ||
                (trueDriftMs >= severeThresholdMs && filteredDriftMs >= severeThresholdMs)
        val effectiveCooldown = if (isSevere) minOf(cooldownNanos, severeCooldownNanos) else cooldownNanos
        if (lastActionNanos != Long.MIN_VALUE && nowNanos - lastActionNanos < effectiveCooldown) {
            return SilenceCatchUpAction.NONE
        }
        return when {
            trueDriftMs <= -thresholdMs && filteredDriftMs <= -thresholdMs -> {
                lastActionNanos = nowNanos
                insertedFrames++
                SilenceCatchUpAction.INSERT_SILENCE_FRAME
            }

            trueDriftMs >= thresholdMs && filteredDriftMs >= thresholdMs -> {
                lastActionNanos = nowNanos
                droppedFrames++
                SilenceCatchUpAction.DROP_SILENCE_FRAME
            }

            else -> SilenceCatchUpAction.NONE
        }
    }

    fun reset() {
        consecutiveSilentFrames = 0
        lastActionNanos = Long.MIN_VALUE
    }
}

/**
 * 单调墙钟发送节拍器：
 * - 按 `samplesPerPacket / (sampleRate * (1 + ratePpm * 1e-6))` 增量步进维持稳定发送节奏，
 *   与 [PcmMicroDriftResampler] 协同工作，不反杀微漂移补偿帧；
 * - 仅当领先超过 [minSleepNanos]（默认 2ms）时建议 sleep，避免微抖动带来多余上下文切换；
 * - 当落后超过 [maxLagNanos]（默认 250ms）时重置锚点，避免管道阻塞恢复后瞬间灌包冲爆车机抖动缓冲。
 */
internal class AudioWallClockPacer(
    sampleRate: Int,
    samplesPerPacket: Int,
    private val minSleepNanos: Long = 2_000_000L,
    private val maxLagNanos: Long = 250_000_000L,
) {
    val frameDurationNanos: Long =
        (samplesPerPacket.toLong() * 1_000_000_000L) / sampleRate.coerceAtLeast(1)

    private val exactFrameDurationNanos: Double =
        samplesPerPacket.toDouble() * 1_000_000_000.0 / sampleRate.coerceAtLeast(1).toDouble()

    private var nextTargetNanos: Long = -1L
    private var lastCallNanos: Long = -1L
    private var fracNanos: Double = 0.0

    var rebaseCount: Int = 0
        private set

    fun nextSleepNanos(
        nowNanos: Long,
        ratePpm: Double = 0.0,
    ): Long {
        val stepNanos = stepDurationNanos(ratePpm)
        if (nextTargetNanos < 0L) {
            nextTargetNanos = nowNanos
            lastCallNanos = nowNanos
            fracNanos = 0.0
            advanceTarget(stepNanos)
            return 0L
        }
        val interArrival = nowNanos - lastCallNanos
        lastCallNanos = nowNanos
        val delta = nextTargetNanos - nowNanos
        if (delta < -maxLagNanos) {
            nextTargetNanos = nowNanos
            fracNanos = 0.0
            advanceTarget(stepNanos)
            rebaseCount++
            return 0L
        }
        // 非突发正常到达（相邻两包真实间隔 >= 90% 帧长）时吸收采集晶振与系统单调钟之间的
        // 几十 ppm 长期微差，防止长会话累积虚假正向 delta 反杀 AudioRecord。
        if (interArrival >= (stepNanos * 0.9).toLong()) {
            if (delta in 1L until minSleepNanos || delta < 0L) {
                nextTargetNanos = nowNanos
                fracNanos = 0.0
            }
        }
        val effectiveDelta = nextTargetNanos - nowNanos
        advanceTarget(stepNanos)
        return if (effectiveDelta >= minSleepNanos) effectiveDelta else 0L
    }

    /** 静音快追主动丢弃 1 帧时步进目标时刻，保持墙钟与采集节拍对齐。 */
    fun advanceWithoutSend(ratePpm: Double = 0.0) {
        if (nextTargetNanos >= 0L) {
            advanceTarget(stepDurationNanos(ratePpm))
        }
    }

    fun reset() {
        nextTargetNanos = -1L
        lastCallNanos = -1L
        fracNanos = 0.0
    }

    private fun stepDurationNanos(ratePpm: Double): Double {
        val clamped =
            if (ratePpm.isFinite()) {
                ratePpm.coerceIn(-AudioDriftController.MAX_SUPPORTED_PPM, AudioDriftController.MAX_SUPPORTED_PPM)
            } else {
                0.0
            }
        return exactFrameDurationNanos / (1.0 + clamped * 1e-6)
    }

    private fun advanceTarget(stepNanos: Double) {
        val total = fracNanos + stepNanos
        val whole = floor(total).toLong()
        nextTargetNanos += whole
        fracNanos = total - whole.toDouble()
    }

    companion object {
        fun absDriftMs(
            samples: Long,
            sampleRate: Int,
        ): Long = if (sampleRate > 0) abs(samples) * 1_000L / sampleRate else 0L
    }
}
