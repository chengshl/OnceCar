package io.github.shaonialife.cardeck.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.ParcelFileDescriptor
import io.github.shaonialife.cardeck.shizuku.CarInputClient
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 音频采集源抽象：统一 Shizuku shell `REMOTE_SUBMIX`（首选）与 `AudioPlaybackCapture`（降级）。
 */
internal interface AudioCaptureSource : AutoCloseable {
    val modeName: String

    /**
     * true = 系统在音频路由层已把媒体流导向虚拟混音槽，手机扬声器天然静音，
     * 无需（也不应）强制将 STREAM_MUSIC 音量设为 0。
     */
    val silencesPhoneSpeakerNatively: Boolean

    /**
     * 读取一整帧 PCM（填满 `buffer`）。
     * 返回 `buffer.size` 表示成功；`0` 表示本次未读满可重试；`< 0` 表示管道断开或致命错误。
     */
    fun readFrame(buffer: ByteArray): Int
}

/**
 * 从字节流精确读满整帧 PCM（纯 JVM 实现，供管道采集与单测共用）。
 * 返回 `buffer.size` 或 `-1`（EOF / 管道关闭）。
 */
internal fun readExactPcmFrame(
    input: InputStream,
    buffer: ByteArray,
): Int {
    var offset = 0
    while (offset < buffer.size) {
        val n = input.read(buffer, offset, buffer.size - offset)
        if (n < 0) return -1
        if (n == 0) continue
        offset += n
    }
    return offset
}

/**
 * Shizuku shell 侧 `REMOTE_SUBMIX` + AIDL 管道采集源（首选）：
 * - 绕过第三方 App `allowAudioPlaybackCapture=false` 限制；
 * - 由 AudioFlinger 自动接管媒体输出，避免强制把手机媒体音量设为 0；
 * - 退出或异常时自动关闭管道并通知 shell 侧释放 `AudioRecord`，避免遗留无声。
 */
internal class ShellSubmixCaptureSource(
    private val pfd: ParcelFileDescriptor,
    private val onStopRemote: () -> Unit,
    private val log: (String) -> Unit,
) : AudioCaptureSource {
    override val modeName: String = "shizuku-submix"
    override val silencesPhoneSpeakerNatively: Boolean = true

    private val closed = AtomicBoolean(false)
    private val input = ParcelFileDescriptor.AutoCloseInputStream(pfd)

    override fun readFrame(buffer: ByteArray): Int {
        if (closed.get()) return -1
        return try {
            readExactPcmFrame(input, buffer)
        } catch (error: IOException) {
            if (!closed.get()) {
                log("AUDIO: Shizuku submix 管道读取中断 - ${error.message}")
            }
            -1
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { input.close() }
        runCatching { pfd.close() }
        runCatching { onStopRemote() }
    }

    companion object {
        fun open(
            context: Context,
            sampleRate: Int,
            channels: Int,
            frameBytes: Int,
            log: (String) -> Unit,
        ): ShellSubmixCaptureSource? {
            val pfd = CarInputClient.startAudioCapture(context, sampleRate, channels, frameBytes)
            if (pfd == null) {
                log("AUDIO: Shizuku REMOTE_SUBMIX 启动失败（diag=${CarInputClient.audioCaptureDiag()}）")
                return null
            }
            log("AUDIO: ✓ 已接通 Shizuku REMOTE_SUBMIX + AIDL 管道（${sampleRate}Hz ${channels}ch 帧=${frameBytes}B；不强制媒体音量归零）")
            return ShellSubmixCaptureSource(
                pfd = pfd,
                onStopRemote = { CarInputClient.stopAudioCapture() },
                log = log,
            )
        }
    }
}

/**
 * 从 `AudioRecord` 精确读满一整帧 PCM（纯 Kotlin，便于单测验证）：
 * - 当底层返回分片字节（`0 < n < remaining`）时继续补读，不再丢弃半帧导致发包时钟落后；
 * - 返回 `buffer.size` 表示读满，`0` 表示本次未读到任何字节，`n < 0` 表示底层错误码。
 */
internal fun readExactAudioRecordFrame(
    buffer: ByteArray,
    onPartialRead: (() -> Unit)? = null,
    readChunk: (ByteArray, Int, Int) -> Int,
): Int {
    var offset = 0
    var zeroReads = 0
    while (offset < buffer.size) {
        val n = readChunk(buffer, offset, buffer.size - offset)
        if (n < 0) return n
        if (n == 0) {
            if (offset == 0) return 0
            zeroReads++
            if (zeroReads >= 8) return 0
            continue
        }
        zeroReads = 0
        if (offset == 0 && n < buffer.size) {
            onPartialRead?.invoke()
        }
        offset += n
    }
    return offset
}

/**
 * `AudioPlaybackCapture` 采集源（降级回退，依赖 MediaProjection 授权）。
 */
internal class PlaybackCaptureSource private constructor(
    private val recorder: AudioRecord,
    private val log: (String) -> Unit,
) : AudioCaptureSource {
    override val modeName: String = "playback-capture"
    override val silencesPhoneSpeakerNatively: Boolean = false

    private val closed = AtomicBoolean(false)
    private var readFailures = 0
    private var partialReadCount = 0

    override fun readFrame(buffer: ByteArray): Int {
        if (closed.get()) return -1
        val read =
            try {
                readExactAudioRecordFrame(
                    buffer = buffer,
                    onPartialRead = {
                        partialReadCount++
                        if (partialReadCount == 1 || partialReadCount % 50 == 0) {
                            log("AUDIO: PlaybackCapture 分片读取已自动拼帧（累计 $partialReadCount 次）")
                        }
                    },
                ) { dst, off, len ->
                    recorder.read(dst, off, len, AudioRecord.READ_BLOCKING)
                }
            } catch (error: Exception) {
                if (!closed.get()) log("AUDIO: PlaybackCapture 读取异常 - ${error.message}")
                return -1
            }
        if (read < 0) {
            readFailures++
            if (readFailures == 1 || readFailures % 100 == 0) {
                log("AUDIO: PlaybackCapture 错误码 $read（连续 $readFailures 次）")
            }
            if (readFailures > 500) return -1
            Thread.sleep(500L)
            return 0
        }
        if (read < buffer.size) return 0
        readFailures = 0
        return read
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { recorder.stop() }
        runCatching { recorder.release() }
    }

    companion object {
        private const val MIN_BUFFER_FRAMES = 16

        /** 计算 PlaybackCapture 环形缓冲大小（至少 16 帧 ≈341ms，并向上对齐整帧，防止短时调度卡顿 overrun 丢帧）。 */
        internal fun recommendedBufferBytes(
            frameBytes: Int,
            minRecordBufferBytes: Int,
        ): Int {
            val safeFrame = frameBytes.coerceAtLeast(1)
            val floorBytes = safeFrame * MIN_BUFFER_FRAMES
            val target = maxOf(floorBytes, minRecordBufferBytes.coerceAtLeast(0) * 2)
            return ((target + safeFrame - 1) / safeFrame) * safeFrame
        }

        @SuppressLint("MissingPermission")
        fun open(
            projection: MediaProjection,
            sampleRate: Int,
            channels: Int,
            frameBytes: Int,
            log: (String) -> Unit,
        ): PlaybackCaptureSource? {
            return try {
                val builder = AudioPlaybackCaptureConfiguration.Builder(projection)
                listOf(
                    AudioAttributes.USAGE_MEDIA,
                    AudioAttributes.USAGE_GAME,
                    AudioAttributes.USAGE_UNKNOWN,
                    AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE,
                    AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                ).forEach { usage ->
                    runCatching { builder.addMatchingUsage(usage) }
                }
                val channelMask =
                    if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
                val audioFormat =
                    AudioFormat
                        .Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
                val bufferBytes = recommendedBufferBytes(frameBytes, minBuf)
                val recorder =
                    AudioRecord
                        .Builder()
                        .setAudioPlaybackCaptureConfig(builder.build())
                        .setAudioFormat(audioFormat)
                        .setBufferSizeInBytes(bufferBytes)
                        .build()
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    log("AUDIO: PlaybackCapture AudioRecord 初始化失败（state=${recorder.state}）")
                    runCatching { recorder.release() }
                    return null
                }
                recorder.startRecording()
                log(
                    "AUDIO: ✓ 已接通 PlaybackCapture 降级采集（${sampleRate}Hz ${channels}ch " +
                        "帧=${frameBytes}B 缓冲=${bufferBytes}B）",
                )
                PlaybackCaptureSource(recorder, log)
            } catch (error: SecurityException) {
                log("AUDIO: PlaybackCapture 缺少 RECORD_AUDIO 权限 - ${error.message}")
                null
            } catch (error: Exception) {
                log("AUDIO: PlaybackCapture 启动失败 - ${error.message}")
                null
            }
        }
    }
}
