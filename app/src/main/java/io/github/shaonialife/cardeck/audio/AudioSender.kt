package io.github.shaonialife.cardeck.audio

import android.content.Context
import android.media.projection.MediaProjection
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import io.github.shaonialife.cardeck.airplay.AirPlayClient
import io.github.shaonialife.cardeck.airplay.AirPlayCrypto
import io.github.shaonialife.cardeck.airplay.TimingServer
import io.github.shaonialife.cardeck.media.MediaSessionsState
import io.github.shaonialife.cardeck.net.CarPlayUdpSocket
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.PortUnreachableException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * CarPlay 主音频发送端（手机 → 车机，RTP over UDP）。
 *
 * R2 能力：
 * 1. 采集源：优先 Shizuku shell `REMOTE_SUBMIX` + AIDL 管道（避免强制手机媒体音量归零、
 *    支持管道断裂自愈），失败或无 Shizuku 时自动降级到 `AudioPlaybackCapture`（保留非零信号确认后再静音手机）；
 * 2. 编解码：支持 `type=102` AAC-LC 裸帧（B233 媒体主通路，不做 s16 换序）与 `type=100` PCM（大端 s16 换序），
 *    首包置 RTP Marker 位；
 * 3. 时钟与容错：支持 `controlPort` 0xD4 同步包、B233 现代被动 RTCP 模式、0xD5/0xD6 重传缓存、
 *    基于 `/feedback` `rxTs` 的去锯齿真实漂移追踪、无感微重采样补偿、静音快追与单调墙钟节拍器。
 */
class AudioSender(
    private val host: String,
    private val dataPort: Int,
    private val streamKey: ByteArray,
    private val log: (String) -> Unit,
    /** 静音手机媒体音量（仅 PlaybackCapture 降级路径使用）。null = 不做（测试用）。 */
    private val context: Context? = null,
    /** 采集采样率（Hz）：必须与 SETUP 协商一致。 */
    private val sampleRate: Int = 48_000,
    /** Physical car Wi-Fi; does not change the VPN/system default route. */
    private val carWifiNetwork: Network? = null,
    private val sourceAddress: InetAddress? = null,
    /** 负载编码：PCM（type=100）或 AAC-LC（type=102）。 */
    private val codec: AudioCodec = AudioCodec.PCM,
    /** RTP 负载类型（与 SETUP 的 stream type 一致：100 或 102）。 */
    private val streamType: Long = 100L,
    /** 车机 SETUP 返回的音频控制端口（>0 时在传统模式下发 0xD4 同步包）。 */
    private val controlPort: Int = 0,
    /** 是否发送传统 0xD4 同步包（B233 type=102/media 现代模式下关闭）。 */
    private val sendLegacyAudioSyncPackets: Boolean = true,
    /** 音频流连接 ID（用于匹配 `/feedback` 应答中的对应流）。 */
    private val streamConnectionId: Long = 0L,
    /** 是否优先使用 Shizuku shell `REMOTE_SUBMIX` 管道采集（默认关闭，改走 PlaybackCapture）。 */
    private val preferShizukuSubmix: Boolean = false,
    /** 音频停止时的外部资源回收回调（如关闭手机本地反向 RTCP 控制端口）。 */
    private val onStopped: (() -> Unit)? = null,
) {
    private data class TxClockPoint(
        val timestamp: Long,
        val nanos: Long,
        val valid: Boolean,
    ) {
        companion object {
            val UNSET = TxClockPoint(0L, 0L, false)
        }
    }

    companion object {
        const val CHANNELS = 2

        /** AirPlay PCM 标准每包样本帧数（352 帧 ≈ 7.33ms @ 48kHz）。 */
        const val SAMPLES_PER_PACKET = 352

        /** 一包 PCM 负载字节数（16bit 立体声）。 */
        const val PACKET_BYTES = SAMPLES_PER_PACKET * CHANNELS * 2

        /** 传统 0xD4 同步包发送间隔（1 秒）。 */
        const val SYNC_INTERVAL_MILLIS = 1_000L

        /** 静音手机后连续全零达到该帧数（AAC ≈ 530ms），判定静音阻断了捕获并自动恢复音量。 */
        internal const val MUTE_SILENCE_GUARD_FRAMES = 25

        /** 断开自动暂停后延迟恢复手机媒体音量的缓冲时长（ms），避免播放器停声前扬声器漏出尾音。 */
        internal const val PAUSE_BEFORE_RESTORE_DELAY_MS = 180L

        private const val RTP_HEADER_LEN = 12
        private const val NONCE_SIZE = 8
        private const val KEY_SAVED_VOLUME = "audio_saved_media_volume"

        /** 跨实例静音代次：防止旧会话延迟恢复音量覆盖新会话的静音状态。 */
        private val volumeGeneration = AtomicLong(0L)

        /** PCM 全零不能作为静音手机的依据；任一非零样本才表示捕获到信号。 */
        internal fun hasCapturedSignal(pcm: ByteArray): Boolean = pcm.any { it != 0.toByte() }

        /**
         * 断开 CarPlay 音频时是否主动暂停手机媒体（类比蓝牙/耳机断开时的 AUDIO_BECOMING_NOISY）：
         * 仅当本轮 CarPlay 音频确实发送过有效声音或静音过手机，且当前检测到媒体仍在播放时返回 true。
         */
        internal fun shouldPauseMediaOnStop(
            hadActiveAudio: Boolean,
            mediaSessionPlaying: Boolean,
            audioManagerMusicActive: Boolean,
        ): Boolean = hadActiveAudio && (mediaSessionPlaying || audioManagerMusicActive)

        /**
         * 静音阻断自愈判定（如 Sony Android 15 将 STREAM_MUSIC 调 0 会连带让 PlaybackCapture 变全零）：
         * 在刚静音后的观察窗口内，若未见到非零信号且连续全零帧数达到阈值，则应立即恢复手机媒体音量。
         */
        internal fun shouldRestoreVolumeAfterMute(
            mutedBySender: Boolean,
            alreadyRestored: Boolean,
            postMuteNonZeroSeen: Boolean,
            postMuteSilentFrames: Int,
            thresholdFrames: Int = MUTE_SILENCE_GUARD_FRAMES,
        ): Boolean =
            mutedBySender &&
                !alreadyRestored &&
                !postMuteNonZeroSeen &&
                postMuteSilentFrames >= thresholdFrames

        /** 计算小端 s16 PCM 峰值（供日志诊断）。 */
        internal fun peakPcm16Le(
            samples: ByteArray,
            length: Int = samples.size,
        ): Int {
            val limit = length.coerceAtMost(samples.size)
            var peak = 0
            var offset = 0
            while (offset + 1 < limit) {
                val word =
                    (samples[offset].toInt() and 0xFF) or
                        ((samples[offset + 1].toInt() and 0xFF) shl 8)
                val signed = if (word >= 0x8000) word - 0x10000 else word
                val magnitude = if (signed == Short.MIN_VALUE.toInt()) 32768 else kotlin.math.abs(signed)
                if (magnitude > peak) peak = magnitude
                offset += 2
            }
            return peak
        }

        /** 小端 s16 → 大端 s16（每两字节换序）。仅 PCM 通路需要，AAC 严禁换序。 */
        fun bigEndianS16(source: ByteArray): ByteArray {
            val out = source.copyOf()
            var index = 0
            while (index + 1 < out.size) {
                val tmp = out[index]
                out[index] = out[index + 1]
                out[index + 1] = tmp
                index += 2
            }
            return out
        }
    }

    private val running = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val volumeLock = Any()

    private var socket: DatagramSocket? = null
    private var syncSocket: DatagramSocket? = null
    private var captureSource: AudioCaptureSource? = null
    private var aacEncoder: AacLcEncoder? = null
    private var thread: Thread? = null
    private var syncThread: Thread? = null

    private val retransmitCache = RtpRetransmitCache(capacity = 256)
    private val feedbackAnchor = AudioFeedbackAnchor(sampleRate)
    private val driftController = AudioDriftController()

    private val ssrc = 0

    @Volatile
    private var sequence = 0

    @Volatile
    private var timestamp = 0L

    @Volatile
    private var lastTxClock: TxClockPoint = TxClockPoint.UNSET

    @Volatile
    private var targetDriftPpm: Double = 0.0

    @Volatile
    private var latestTrueDriftMs: Double? = null

    @Volatile
    private var latestFilteredDriftMs: Double? = null

    @Volatile
    private var nonceCounter = 0L

    private var markerPending = true
    private var selfChecked = false

    private var packetsSent = 0L
    private var bytesSent = 0L
    private var lastLogAt = 0L
    private var lastFeedbackLogAt = 0L
    private var lastReadStallLogAt = 0L
    private var lastEmergencyActive = false
    private var mutedOriginalVolume = -1
    private var mutedGeneration = -1L

    @Volatile
    private var nonZeroSignalSent = false

    private val framePcmBytes: Int
        get() = if (codec == AudioCodec.AAC_LC) AacLcEncoder.pcmBytes(CHANNELS) else PACKET_BYTES

    private val samplesPerPacket: Int
        get() = if (codec == AudioCodec.AAC_LC) AacLcEncoder.FRAME_SAMPLES else SAMPLES_PER_PACKET

    val isRunning: Boolean get() = running.get()

    /** 当前活跃采集模式（用于日志与状态展示）。 */
    @Volatile
    var activeCaptureMode: String = "idle"
        private set

    /** 响应车机发往手机本地反向控制端口的 RTCP 0xD5 重传请求。 */
    internal fun handleRetransmitRequest(
        firstSeq: Int,
        count: Int,
    ): List<ByteArray> = retransmitCache.collectRetransmitResponses(firstSeq, count)

    /** 接收车机 `/feedback` 音频时钟回报，维护去锯齿真实漂移并驱动无感微重采样补偿。 */
    internal fun onReceiverFeedback(reports: List<AirPlayClient.FeedbackStreamReport>) {
        if (!running.get()) return
        val matched =
            reports.firstOrNull { report ->
                (streamConnectionId != 0L && report.streamConnectionId == streamConnectionId) ||
                    report.type == streamType
            } ?: return
        val txClock = lastTxClock
        val snap =
            feedbackAnchor.update(
                sampleTime = matched.sampleTime,
                receiverTimestamp = matched.timestamp,
                timestampRawNs = matched.timestampRawNs,
                senderTimestamp = if (txClock.valid) txClock.timestamp else timestamp,
                senderNanos = if (txClock.valid) txClock.nanos else null,
            )
        if (snap.freshValid && snap.filteredDriftMs != null) {
            latestTrueDriftMs = snap.trueDriftMs
            latestFilteredDriftMs = snap.filteredDriftMs
            targetDriftPpm = driftController.update(snap.filteredDriftMs, snap.stepSec, snap.trueDriftMs)
            val emergencyNow = driftController.emergencyActive
            if (emergencyNow != lastEmergencyActive) {
                lastEmergencyActive = emergencyNow
                val trueText = snap.trueDriftMs?.let { String.format(Locale.US, "%+.1fms", it) } ?: "?"
                val filtText = String.format(Locale.US, "%+.1fms", snap.filteredDriftMs)
                val ppmText = String.format(Locale.US, "%+.1f", targetDriftPpm)
                log(
                    if (emergencyNow) {
                        "AUDIO: 触发大漂移应急快追（trueDrift=$trueText filtDrift=$filtText ppm=$ppmText，不重置 M=1）"
                    } else {
                        "AUDIO: 退出大漂移应急快追，恢复无感微调（trueDrift=$trueText filtDrift=$filtText ppm=$ppmText）"
                    },
                )
            }
        } else if (snap.filteredDriftMs == null) {
            latestTrueDriftMs = null
            latestFilteredDriftMs = null
            driftController.reset()
            targetDriftPpm = 0.0
            lastEmergencyActive = false
        }
        val now = android.os.SystemClock.uptimeMillis()
        // 严禁播放途中改写 txTs 或重复置 M=1（#11999 实车证实反复重锚会重置车机抖动缓冲）；
        // 仅通过 PCM 微重采样 + 静音间隙快追维持真实缓冲水位稳定。
        val drift = feedbackAnchor.anchorDriftSamples(snap.phaseLeadSamples)
        if (snap.samplesSeen <= 3 || now - lastFeedbackLogAt >= 30_000L) {
            lastFeedbackLogAt = now
            val trueDriftText = snap.trueDriftMs?.let { String.format(Locale.US, "%+.1fms", it) } ?: "?"
            val filtDriftText = snap.filteredDriftMs?.let { String.format(Locale.US, "%+.1fms", it) } ?: "?"
            val instSrText = snap.instReceiverSampleRate?.let { String.format(Locale.US, "%.1f", it) } ?: "?"
            val ppmText = String.format(Locale.US, "%+.1f", targetDriftPpm)
            log(
                "AUDIO: feedback 相位 #${snap.samplesSeen} type=${matched.type} sr=${matched.sampleRate} " +
                    "sampleTime=${snap.sampleTime} (+${String.format(Locale.US, "%.3f", snap.sampleTimeDelta)}) " +
                    "rxTs=${snap.receiverTimestamp} txTs=${snap.senderTimestamp} " +
                    "lead=${snap.phaseLeadSamples ?: "?"} (${snap.phaseLeadMs ?: "?"}ms) " +
                    "drift=${drift ?: 0} trueDrift=$trueDriftText filtDrift=$filtDriftText " +
                    "instSr=$instSrText ppm=$ppmText advancing=${snap.advancing}",
            )
        }
    }

    private fun readPhoneMediaVolume(): Int {
        val ctx = context ?: return -1
        return runCatching {
            val manager = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            manager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        }.getOrDefault(-1)
    }

    private fun mutePhoneMedia() {
        val ctx = context ?: return
        try {
            val manager =
                ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (mutedOriginalVolume >= 0) return
            val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val saved = prefs.getInt(KEY_SAVED_VOLUME, -1)
            val current = manager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            val restoreTarget =
                when {
                    saved > 0 -> saved
                    current > 0 -> current
                    else -> -1
                }
            if (restoreTarget > 0) {
                prefs.edit().putInt(KEY_SAVED_VOLUME, restoreTarget).apply()
            }
            mutedOriginalVolume = restoreTarget
            mutedGeneration = volumeGeneration.incrementAndGet()
            manager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 0, 0)
            val after = manager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            log(
                "AUDIO: 已静音手机媒体输出（原音量 ${if (restoreTarget > 0) restoreTarget else "未知"}，" +
                    "断开后恢复）——回读音量=$after" +
                    if (after != 0) "（⚠ 静音未生效，手机仍会外放）" else "",
            )
        } catch (error: Exception) {
            log("AUDIO: 静音手机媒体失败 - ${error.message}")
        }
    }

    private fun restorePhoneMedia(expectedGen: Long? = null) {
        val ctx = context ?: return
        if (expectedGen != null && volumeGeneration.get() != expectedGen) {
            log("AUDIO: 检测到新会话已接管静音，跳过旧会话延迟音量恢复")
            mutedOriginalVolume = -1
            mutedGeneration = -1L
            return
        }
        try {
            val manager =
                ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val target =
                when {
                    mutedOriginalVolume > 0 -> mutedOriginalVolume
                    else -> prefs.getInt(KEY_SAVED_VOLUME, -1)
                }
            if (target > 0) {
                manager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, target, 0)
                log("AUDIO: 已恢复手机媒体音量（$target）")
            }
            prefs.edit().remove(KEY_SAVED_VOLUME).apply()
        } catch (_: Exception) {
        }
        mutedOriginalVolume = -1
        mutedGeneration = -1L
    }

    /**
     * 断开 CarPlay 音频前主动暂停正在播放的手机媒体：
     * Wi-Fi AirPlay 断开不会触发系统的 AUDIO_BECOMING_NOISY，需在恢复音量前显式暂停，
     * 避免手机恢复音量后继续外放音乐。始终使用明确的 PAUSE 指令（绝不发 PLAY_PAUSE 切换键）。
     */
    private fun pausePhoneMediaIfPlaying(): Boolean {
        val ctx = context ?: return false
        val hadActiveAudio = nonZeroSignalSent || mutedOriginalVolume >= 0
        val sessionPlaying = MediaSessionsState.nowPlaying?.playing == true
        val manager =
            runCatching {
                ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            }.getOrNull() ?: return false
        val musicActive = runCatching { manager.isMusicActive }.getOrDefault(false)
        if (!shouldPauseMediaOnStop(hadActiveAudio, sessionPlaying, musicActive)) {
            return false
        }
        val controlled =
            if (sessionPlaying) {
                runCatching {
                    MediaSessionsState.dispatchControl(MediaSessionsState.ControlAction.PAUSE)
                }.getOrDefault(false)
            } else {
                false
            }
        if (!controlled) {
            runCatching {
                manager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                manager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
            }
        }
        log(
            "AUDIO: 断开连接前已自动暂停手机媒体播放（via=${if (controlled) "MediaController" else "KEYCODE_MEDIA_PAUSE"} " +
                "sessionPlaying=$sessionPlaying musicActive=$musicActive）",
        )
        return true
    }

    private fun restorePhoneMediaAfterPause(
        pausedMedia: Boolean,
        expectedGen: Long?,
    ) {
        if (!pausedMedia) {
            synchronized(volumeLock) {
                if (mutedOriginalVolume >= 0) {
                    restorePhoneMedia(expectedGen)
                }
            }
            return
        }
        val onMainThread =
            runCatching {
                Looper.myLooper() == Looper.getMainLooper()
            }.getOrDefault(false)
        if (onMainThread) {
            val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
            if (mainLooper != null) {
                Handler(mainLooper).postDelayed(
                    {
                        synchronized(volumeLock) {
                            if (mutedOriginalVolume >= 0) {
                                restorePhoneMedia(expectedGen)
                            }
                        }
                    },
                    PAUSE_BEFORE_RESTORE_DELAY_MS,
                )
                return
            }
        }
        runCatching { Thread.sleep(PAUSE_BEFORE_RESTORE_DELAY_MS) }
        synchronized(volumeLock) {
            if (mutedOriginalVolume >= 0) {
                restorePhoneMedia(expectedGen)
            }
        }
    }

    /**
     * 启动音频采集与推流。
     * [projection] 可为空：当 Shizuku `REMOTE_SUBMIX` 可用时无需 MediaProjection；
     * 若 submix 不可用且 [projection] 非空，则自动降级到 `AudioPlaybackCapture`。
     */
    fun start(projection: MediaProjection? = null): Boolean {
        if (running.get()) return true
        return try {
            val binder: ((DatagramSocket) -> Unit)? =
                carWifiNetwork?.let { network -> { udp -> network.bindSocket(udp) } }
            val client =
                CarPlayUdpSocket.open(binder, "audio", log, sourceAddress, carWifiNetwork != null).socket
            socket = client
            client.connect(InetAddress.getByName(host), dataPort)

            if (codec == AudioCodec.AAC_LC) {
                val encoder = AacLcEncoder(sampleRate, CHANNELS, wrapAdts = false, log = log)
                if (!encoder.start()) {
                    client.close()
                    socket = null
                    return false
                }
                aacEncoder = encoder
            }

            val source = openCaptureSource(projection)
            if (source == null) {
                aacEncoder?.stop()
                aacEncoder = null
                client.close()
                socket = null
                return false
            }
            captureSource = source
            activeCaptureMode = source.modeName
            nonZeroSignalSent = false
            lastTxClock = TxClockPoint.UNSET
            targetDriftPpm = 0.0
            latestTrueDriftMs = null
            latestFilteredDriftMs = null
            feedbackAnchor.reset()
            driftController.reset()
            stopped.set(false)
            running.set(true)

            if (source.silencesPhoneSpeakerNatively) {
                log("AUDIO: 当前使用 ${source.modeName}，保留手机媒体音量不归零")
            } else {
                log("AUDIO: 当前使用 ${source.modeName}，等待首个非零 PCM 包发送成功后再静音手机；全零期间保留手机输出")
            }
            log(
                "AUDIO: 已启动（采集=${source.modeName} ${sampleRate}Hz 立体声 → $host:$dataPort，" +
                    "通路=t$streamType/${codec.name}，每包 $samplesPerPacket 帧）",
            )

            startSyncLoop()

            thread =
                Thread({ runCaptureLoop(projection) }, "audio-capture").apply {
                    isDaemon = true
                    start()
                }
            true
        } catch (error: Exception) {
            log("AUDIO: 启动失败 - ${error.message}")
            stop()
            false
        }
    }

    private fun openCaptureSource(projection: MediaProjection?): AudioCaptureSource? {
        val ctx = context
        if (preferShizukuSubmix && ctx != null) {
            ShellSubmixCaptureSource.open(ctx, sampleRate, CHANNELS, framePcmBytes, log)?.let { return it }
            log("AUDIO: Shizuku REMOTE_SUBMIX 不可用，尝试降级到 PlaybackCapture")
        }
        if (projection != null) {
            PlaybackCaptureSource.open(projection, sampleRate, CHANNELS, framePcmBytes, log)?.let { return it }
        } else {
            log("AUDIO: 无可用 MediaProjection，无法降级到 PlaybackCapture")
        }
        return null
    }

    fun stop() {
        running.set(false)
        if (!stopped.compareAndSet(false, true)) return
        runCatching { captureSource?.close() }
        captureSource = null
        activeCaptureMode = "stopped"
        aacEncoder?.stop()
        aacEncoder = null
        runCatching { socket?.close() }
        socket = null
        runCatching { syncSocket?.close() }
        syncSocket = null
        retransmitCache.clear()
        feedbackAnchor.reset()
        driftController.reset()
        lastTxClock = TxClockPoint.UNSET
        targetDriftPpm = 0.0
        latestTrueDriftMs = null
        latestFilteredDriftMs = null
        syncThread = null
        thread = null
        val pausedMedia = pausePhoneMediaIfPlaying()
        val pendingRestoreGen =
            synchronized(volumeLock) {
                if (mutedOriginalVolume >= 0) mutedGeneration else null
            }
        if (pendingRestoreGen != null) {
            restorePhoneMediaAfterPause(
                pausedMedia = pausedMedia,
                expectedGen = pendingRestoreGen.takeIf { it > 0L },
            )
        }
        runCatching { onStopped?.invoke() }
        log("AUDIO: 已停止（共发 $packetsSent 包 / ${bytesSent / 1024}KB）")
    }

    private fun startSyncLoop() {
        if (!sendLegacyAudioSyncPackets) {
            log(
                "AUDIO: B233 现代时钟模式（t$streamType/${codec.name}），" +
                    "跳过传统 0xD4 主动发包（车机 controlPort=$controlPort，由本地反向端口响应重传）",
            )
            return
        }
        if (controlPort <= 0) {
            log("AUDIO: 车机未下发 controlPort——不发 0xD4 同步包")
            return
        }
        val binder: ((DatagramSocket) -> Unit)? =
            carWifiNetwork?.let { network -> { udp -> network.bindSocket(udp) } }
        val client =
            try {
                CarPlayUdpSocket
                    .open(binder, "audio-sync", log, sourceAddress, carWifiNetwork != null)
                    .socket
                    .apply { connect(InetAddress.getByName(host), controlPort) }
            } catch (error: Exception) {
                log("AUDIO: 同步包套接字创建失败 - ${error.message}")
                return
            }
        syncSocket = client
        log("AUDIO: 0xD4 同步包已启用 → $host:$controlPort（每 ${SYNC_INTERVAL_MILLIS}ms 一个）")
        val worker =
            Thread(
                {
                    var syncSequence = 0
                    var first = true
                    try {
                        while (running.get() && !client.isClosed) {
                            val next = timestamp
                            if (next == 0L) {
                                Thread.sleep(25L)
                                continue
                            }
                            val current = (next - samplesPerPacket).coerceAtLeast(0L)
                            val ntp = TimingServer.ntpFromNanos(System.nanoTime())
                            val packet = AudioSyncPacket.build(syncSequence, current, next, ntp, first)
                            client.send(DatagramPacket(packet, packet.size))
                            syncSequence = (syncSequence + 1) and 0xFFFF
                            if (first) {
                                first = false
                                log("AUDIO: 首个 0xD4 同步包已发出（X=1）ts=$current→$next")
                            }
                            Thread.sleep(SYNC_INTERVAL_MILLIS)
                        }
                    } catch (error: Exception) {
                        if (running.get()) {
                            val refused =
                                error is PortUnreachableException ||
                                    error.message.orEmpty().contains("ECONNREFUSED", ignoreCase = true)
                            log(
                                "AUDIO: 0xD4 同步包线程停止（保留 RTP 与视频会话）- ${error.message}" +
                                    if (refused) "（车机拒绝 controlPort=$controlPort）" else "",
                            )
                        }
                    }
                },
                "audio-sync",
            )
        worker.isDaemon = true
        worker.start()
        syncThread = worker
    }

    private fun runCaptureLoop(fallbackProjection: MediaProjection?) {
        val frameBytes = framePcmBytes
        val pcm = ByteArray(frameBytes)
        val zeroFrame = ByteArray(frameBytes)
        // AudioRecord(READ_BLOCKING) 本身已按硬件 48kHz 时钟节拍阻塞；
        // 将 minSleepNanos 放宽至 15ms，仅拦截异常突发连发，并与微重采样器同频步进。
        val pacer =
            AudioWallClockPacer(
                sampleRate = sampleRate,
                samplesPerPacket = samplesPerPacket,
                minSleepNanos = 15_000_000L,
            )
        val resampler =
            PcmMicroDriftResampler(
                frameSamples = samplesPerPacket,
                headroomScaleQ15 = PcmMicroDriftResampler.DEFAULT_HEADROOM_SCALE_Q15,
            )
        val silenceCatchUp = SilenceDriftCatchUp()
        val diagnosticStride = if (codec == AudioCodec.AAC_LC) 600 else 1875
        val startedAt = android.os.SystemClock.uptimeMillis()
        var signalConfirmed = false
        var mutedBySender = false
        var muteRestoredForZeroCapture = false
        var postMuteNonZeroSeen = false
        var postMuteSilentFrames = 0
        var submixRecoveries = 0
        var windowMaxPeak = 0

        fun encodeAndSendFrame(
            frame: ByteArray,
            size: Int,
            applyPacer: Boolean,
        ): Boolean {
            val outPeak = peakPcm16Le(frame, size)
            if (outPeak > windowMaxPeak) windowMaxPeak = outPeak
            val payloads: List<ByteArray> =
                if (codec == AudioCodec.AAC_LC) {
                    val encoder = aacEncoder ?: return false
                    encoder.encode(frame, size)
                } else {
                    listOf(frame)
                }
            if (payloads.isEmpty()) return true
            if (!selfChecked && outPeak > 0) {
                selfChecked = true
                verifyEncodedFrame(payloads.first(), outPeak)
            }
            for (payload in payloads) {
                if (applyPacer) {
                    val sleepNs = pacer.nextSleepNanos(System.nanoTime(), targetDriftPpm)
                    if (sleepNs > 0L) {
                        val sleepMs = sleepNs / 1_000_000L
                        val remNs = (sleepNs % 1_000_000L).toInt()
                        try {
                            Thread.sleep(sleepMs, remNs)
                        } catch (_: InterruptedException) {
                            return false
                        }
                    }
                }
                if (!sendPayload(payload)) return false
            }
            return true
        }

        try {
            while (running.get()) {
                val source = captureSource ?: break
                val readStartNs = System.nanoTime()
                val read = source.readFrame(pcm)
                val readElapsedMs = (System.nanoTime() - readStartNs) / 1_000_000L
                if (read > 0 && readElapsedMs >= 120L) {
                    val stallNow = android.os.SystemClock.uptimeMillis()
                    if (stallNow - lastReadStallLogAt >= 10_000L) {
                        lastReadStallLogAt = stallNow
                        log("AUDIO: 采集读帧阻塞 ${readElapsedMs}ms（mode=${source.modeName} seq=$sequence）")
                    }
                }
                if (read == 0) continue
                if (read < 0) {
                    if (!running.get()) break
                    // Shizuku submix 管道断裂自愈：允许重连一次，失败则降级到 PlaybackCapture
                    if (source is ShellSubmixCaptureSource) {
                        runCatching { source.close() }
                        captureSource = null
                        val recovered =
                            if (submixRecoveries < 1 && context != null) {
                                submixRecoveries++
                                log("AUDIO: 检测到 Shizuku submix 管道中断，尝试第 $submixRecoveries 次自愈重建…")
                                ShellSubmixCaptureSource.open(context, sampleRate, CHANNELS, frameBytes, log)
                            } else {
                                null
                            }
                        val nextSource =
                            recovered
                                ?: fallbackProjection?.let { proj ->
                                    log("AUDIO: Shizuku submix 自愈未恢复，降级切换到 PlaybackCapture")
                                    PlaybackCaptureSource.open(proj, sampleRate, CHANNELS, frameBytes, log)
                                }
                        if (nextSource != null && running.get()) {
                            captureSource = nextSource
                            activeCaptureMode = nextSource.modeName
                            pacer.reset()
                            resampler.reset()
                            silenceCatchUp.reset()
                            feedbackAnchor.reset()
                            driftController.reset()
                            targetDriftPpm = 0.0
                            lastEmergencyActive = false
                            latestTrueDriftMs = null
                            latestFilteredDriftMs = null
                            continue
                        }
                    }
                    log("AUDIO: 采集源终止且无可用恢复源，结束音频推流")
                    break
                }

                val samplePeak = peakPcm16Le(pcm, read)
                if (mutedBySender && !muteRestoredForZeroCapture) {
                    if (samplePeak > 0) {
                        postMuteNonZeroSeen = true
                    } else {
                        postMuteSilentFrames++
                        if (shouldRestoreVolumeAfterMute(
                                mutedBySender = mutedBySender,
                                alreadyRestored = muteRestoredForZeroCapture,
                                postMuteNonZeroSeen = postMuteNonZeroSeen,
                                postMuteSilentFrames = postMuteSilentFrames,
                            )
                        ) {
                            muteRestoredForZeroCapture = true
                            synchronized(volumeLock) {
                                if (running.get()) {
                                    log(
                                        "AUDIO: 检测到静音手机后连续 $postMuteSilentFrames 帧全零（本机音量归零会阻断捕获），" +
                                            "已自动恢复手机媒体音量以保车机音频",
                                    )
                                    restorePhoneMedia()
                                }
                            }
                        }
                    }
                }
                if (sequence < 3 || sequence % diagnosticStride == 0) {
                    var nonZero = 0
                    var index = 0
                    while (index + 1 < read) {
                        if (pcm[index] != 0.toByte() || pcm[index + 1] != 0.toByte()) nonZero++
                        index += 2
                    }
                    val percent = nonZero * 100 / (read / 2).coerceAtLeast(1)
                    log(
                        "AUDIO: 采集样本[${source.modeName}] seq=$sequence 非零$percent% 峰值=$samplePeak" +
                            if (samplePeak == 0) "（全零：当前无声音播放或音频走了其他路由）" else "",
                    )
                }

                val currentPpm = targetDriftPpm
                val catchUpAction =
                    silenceCatchUp.evaluate(
                        isSilentFrame = samplePeak == 0,
                        trueDriftMs = latestTrueDriftMs,
                        filteredDriftMs = latestFilteredDriftMs,
                        nowNanos = System.nanoTime(),
                    )
                if (catchUpAction == SilenceCatchUpAction.DROP_SILENCE_FRAME) {
                    pacer.advanceWithoutSend(currentPpm)
                    feedbackAnchor.onSilenceCompensated(-samplesPerPacket)
                    latestTrueDriftMs = feedbackAnchor.currentTrueDriftMs()
                    latestFilteredDriftMs = feedbackAnchor.currentFilteredDriftMs()
                    continue
                }

                var sendFailed = false
                var frameIndexInCall = 0
                resampler.process(pcm, read, currentPpm) { readyFrame, readyBytes ->
                    if (!sendFailed) {
                        // 微重采样每 ~10 分钟补出的第 2 帧跳过节拍器睡眠，避免阻塞采集线程导致 AudioRecord 环形缓冲堆积
                        val applyPacer = frameIndexInCall == 0
                        frameIndexInCall++
                        if (!encodeAndSendFrame(readyFrame, readyBytes, applyPacer = applyPacer)) {
                            sendFailed = true
                        }
                    }
                }
                if (sendFailed) break

                if (catchUpAction == SilenceCatchUpAction.INSERT_SILENCE_FRAME) {
                    if (!encodeAndSendFrame(zeroFrame, frameBytes, applyPacer = false)) break
                    feedbackAnchor.onSilenceCompensated(+samplesPerPacket)
                    latestTrueDriftMs = feedbackAnchor.currentTrueDriftMs()
                    latestFilteredDriftMs = feedbackAnchor.currentFilteredDriftMs()
                }

                if (!signalConfirmed && hasCapturedSignal(pcm)) {
                    signalConfirmed = true
                    nonZeroSignalSent = true
                    if (!source.silencesPhoneSpeakerNatively) {
                        synchronized(volumeLock) {
                            if (running.get()) {
                                log("AUDIO: 首个非零 PCM 包已发送（mode=${source.modeName} peak=$samplePeak，尝试静音手机并监测捕获是否持续非零）")
                                mutePhoneMedia()
                                mutedBySender = mutedOriginalVolume >= 0
                            }
                        }
                    } else {
                        log("AUDIO: 首个非零 PCM 音频包已发送（Shizuku submix，峰值=$samplePeak，保持手机媒体音量不变）")
                    }
                }

                val now = android.os.SystemClock.uptimeMillis()
                val logInterval = if (now - startedAt <= 30_000L) 5_000L else 30_000L
                if (now - lastLogAt >= logInterval) {
                    lastLogAt = now
                    val ppmText = String.format(Locale.US, "%+.1f", targetDriftPpm)
                    log(
                        "AUDIO: 推流中（mode=$activeCaptureMode t$streamType/${codec.name} " +
                            "累计 $packetsSent 包，${bytesSent / 1024}KB，seq=$sequence ts=$timestamp " +
                            "windowPeak=$windowMaxPeak phoneVol=${readPhoneMediaVolume()} " +
                            "pacerRebase=${pacer.rebaseCount} " +
                            "comp=+${resampler.insertedFrames}/-${resampler.droppedFrames} " +
                            "sil=+${silenceCatchUp.insertedFrames}/-${silenceCatchUp.droppedFrames} " +
                            "ppm=$ppmText）",
                    )
                    windowMaxPeak = 0
                }
            }
        } catch (error: Throwable) {
            log("AUDIO: 采集线程异常退出 - ${error.message}")
        } finally {
            stop()
        }
    }

    private fun sendPayload(payload: ByteArray): Boolean {
        val currentSeq = sequence
        val wire = sealPacket(payload, currentSeq, timestamp, nonceCounter, markerPending)
        markerPending = false
        retransmitCache.put(currentSeq, wire)
        sequence = (currentSeq + 1) and 0xFFFF
        val nextTimestamp = timestamp + samplesPerPacket
        timestamp = nextTimestamp
        nonceCounter++
        val client = socket ?: return false
        return try {
            client.send(DatagramPacket(wire, wire.size))
            lastTxClock = TxClockPoint(timestamp = nextTimestamp, nanos = System.nanoTime(), valid = true)
            packetsSent++
            bytesSent += wire.size
            true
        } catch (error: IOException) {
            log("AUDIO: UDP 发送失败 - ${error.message}")
            false
        }
    }

    private fun verifyEncodedFrame(
        frame: ByteArray,
        pcmPeak: Int,
    ) {
        if (codec == AudioCodec.PCM) {
            log("AUDIO: PCM 首帧非零自检 ${frame.size}B peak=$pcmPeak")
            return
        }
        val payload = frame.copyOf()
        Thread(
            {
                try {
                    val result = AacLcEncoder.decodePeak(payload, sampleRate, CHANNELS)
                    if (result == null) {
                        log("AUDIO: AAC 自检未解出样本（首帧 ${payload.size}B），继续推流")
                        return@Thread
                    }
                    val (peak, samples) = result
                    log(
                        "AUDIO: AAC 自检首帧 ${payload.size}B 本机解码 $samples 样本 峰值=$peak" +
                            if (peak > 0) "（✓ 比特流有效且非静音）" else "（⚠ 解码全零）",
                    )
                } catch (error: Exception) {
                    log("AUDIO: AAC 自检异常 - ${error.message}")
                }
            },
            "audio-selfcheck",
        ).apply {
            isDaemon = true
            start()
        }
    }

    /** 组一个 RTP 包：PCM 换序大端 / AAC 原样裸帧 → ChaCha20 密封 → [头][密文+tag][nonce8]。 */
    internal fun sealPacket(
        pcm: ByteArray,
        sequence: Int,
        timestamp: Long,
        nonceCounter: Long,
        marker: Boolean = false,
    ): ByteArray {
        val header = buildRtpHeader(sequence, timestamp, marker)
        val aad = header.copyOfRange(4, RTP_HEADER_LEN)
        val wirePayload = if (codec == AudioCodec.AAC_LC) pcm else bigEndianS16(pcm)
        val sealed = AirPlayCrypto.chachaSeal(streamKey, AirPlayCrypto.nonce64(nonceCounter), wirePayload, aad)
        val wire = ByteArray(RTP_HEADER_LEN + sealed.size + NONCE_SIZE)
        header.copyInto(wire, 0)
        sealed.copyInto(wire, RTP_HEADER_LEN)
        for (index in 0 until NONCE_SIZE) {
            wire[wire.size - NONCE_SIZE + index] =
                ((nonceCounter ushr (8 * index)) and 0xFF).toByte()
        }
        return wire
    }

    private fun buildRtpHeader(
        sequence: Int,
        timestamp: Long,
        marker: Boolean = false,
    ): ByteArray {
        val header = ByteArray(RTP_HEADER_LEN)
        header[0] = 0x80.toByte()
        header[1] = ((if (marker) 0x80 else 0) or (streamType.toInt() and 0x7F)).toByte()
        header[2] = ((sequence ushr 8) and 0xFF).toByte()
        header[3] = (sequence and 0xFF).toByte()
        val ts = timestamp.toInt()
        header[4] = ((ts ushr 24) and 0xFF).toByte()
        header[5] = ((ts ushr 16) and 0xFF).toByte()
        header[6] = ((ts ushr 8) and 0xFF).toByte()
        header[7] = (ts and 0xFF).toByte()
        header[8] = ((ssrc ushr 24) and 0xFF).toByte()
        header[9] = ((ssrc ushr 16) and 0xFF).toByte()
        header[10] = ((ssrc ushr 8) and 0xFF).toByte()
        header[11] = (ssrc and 0xFF).toByte()
        return header
    }
}
