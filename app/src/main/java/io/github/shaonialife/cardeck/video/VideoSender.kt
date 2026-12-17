package io.github.shaonialife.cardeck.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Network
import android.view.Surface
import io.github.shaonialife.cardeck.airplay.AirPlayCrypto
import io.github.shaonialife.cardeck.airplay.BinaryPlist
import io.github.shaonialife.cardeck.airplay.StreamFrameCipher
import io.github.shaonialife.cardeck.net.CarPlayNetworkSockets
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * CarPlay 主屏视频发送端（Phase 2-C2）。
 *
 * 线格式（对照 DiPlay ScreenStream.kt）：
 *  - 每条消息 = 128 字节头 + body；头部 = [0..3] u32LE body 长度、[4] opcode、
 *    [8..15] NTP 32.32 LE 发送时间；整头作帧加密 AAD，其余字节为零
 *  - opcode 1 = VideoConfig：明文 avcC 记录（looksLikeAvcC 判定）
 *  - opcode 0 = VideoFrame：ChaCha20-Poly1305 密封的「4 字节 BE 长度前缀 NAL 序列」，
 *    nonce = nonce64(帧计数)，计数按帧顺序从 0 递增
 *
 * 视频源：MediaCodec Surface 输入（H.264 硬编码），内容由画面源渲染
 * （隐形屏模式的 DualDisplayComposer 输入 Surface）。
 */
class VideoSender(
    private val host: String,
    private val dataPort: Int,
    /**
     * 帧加密方式（catplay `ScreenFrameCodec` 三种形态）：
     *  - ChaCha：已配对（pair-verify 派生流密钥）
     *  - AesCtr：未配对会话（`et=NONE`，AES-128-CTR + 全零会话密钥）
     */
    private val frameCipher: StreamFrameCipher,
    /** H.264 4:2:0 要求偶数尺寸——奇数高度会让编码器在首帧输入时进错误态（125% 缩放实测踩坑）。 */
    width: Int,
    height: Int,
    /** 目标帧率（30/60）：编码器元数据 + 60fps 提码率；实际节奏由合成器驱动。 */
    private val targetFps: Int = 30,
    private val log: (String) -> Unit,
    /** 推流自然结束（对端断开等）时回调——CarPlay 会话真实结束的信号。 */
    private val onEnded: (() -> Unit)? = null,
    /**
     * 屏幕流内 keepAlive 帧是否携带统计体（车机 /info 的 `keepAliveSendStatsAsBody`）。
     * 奥迪 MMI 3315 声明 true → opcode=5 + bplist 统计体；否则 opcode=2 空帧。
     * 真 iPhone/catplay 在视频持续推流时**仍然每秒发一次**——它不是视频流量的备份，
     * 而是接收端屏幕上独立的存活信号（2026-10-19 奥迪 3315 两轮实测：缺它时
     * RECORD 后 10.2s 整轮被 reset，视频/feedback/事件通道全都健康）。
     */
    private val keepAliveWithStats: Boolean = false,
    /** Physical car Wi-Fi, independent of the VPN default route. */
    private val carWifiNetwork: Network? = null,
    private val sourceAddress: InetAddress? = null,
    private val stalledStreamTimeoutMs: Long = 0L,
) {
    private val width: Int = (width / 2) * 2
    private val height: Int = (height / 2) * 2
    @Volatile private var socket: Socket? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private val running = AtomicBoolean(false)
    @Volatile private var suppressOnEndedCallback = false
    private val lastStreamWriteAt = AtomicLong(0L)
    private val recoveryScheduler = VideoRecoveryScheduler()
    @Volatile private var lastAvccBody: ByteArray? = null
    private var frameCounter = 0L
    private var configSent = false

    /** AES-CTR 密钥流实例：状态必须跨帧连续（每帧新建会导致对端解出乱码）。 */
    private val aesStream: AirPlayCrypto.Aes128CtrStream? =
        (frameCipher as? StreamFrameCipher.AesCtr)?.let { AirPlayCrypto.Aes128CtrStream(it.key, it.iv) }

    /** 上一次屏幕流 keepAlive 的时刻（uptimeMillis；0 = 尚未发过）。 */
    private var lastKeepAliveAt = 0L

    /** 两次 keepAlive 之间的帧数/字节数（统计体用，catplay ScreenSenderStats 同义）。 */
    private var framesSinceKeepAlive = 0
    private var bytesSinceKeepAlive = 0L
    private var keepAliveCount = 0L

    @Volatile
    private var framesSent = 0L

    /** 推流是否活跃（静默降噪守卫判断用：start 失败时保持 false）。 */
    val isRunning: Boolean get() = running.get()

    /** 已发送帧总数（英雄卡实时帧率 = 1s 轮询取差值）。 */
    val framesSentTotal: Long get() = framesSent

    /**
     * 提前建立屏幕数据端口 TCP 连接（幂等）。
     *
     * 车机看门狗（2026-10-17 奥迪实测）：屏幕流 SETUP 之后 ~2s 内数据端口必须连上，
     * 否则直接 reset 控制通道拆掉整轮会话。音频 SETUP 本身要 ~2.1s，若排在它后面，
     * 端口连接必然迟到——所以协商音频前先调本方法。catplay 亦然（视频 SETUP 后立即
     * finish_tx 连流，再协商音频）。
     */
    fun openDataPort(): Boolean {
        val existing = socket
        if (existing != null && !existing.isClosed) return true
        return try {
            val client = CarPlayNetworkSockets.connectTcp(
                carWifiNetwork,
                InetAddress.getByName(host),
                dataPort,
                5_000,
                log,
                sourceAddress,
            )
            client.tcpNoDelay = true
            socket = client
            log("VIDEO: 数据端口已连通 $host:$dataPort（等 RECORD 后启动编码器）")
            true
        } catch (error: Exception) {
            log("VIDEO: 数据端口连接失败 - ${error.message}")
            false
        }
    }

    /**
     * 启动编码与推流。编码器输入 Surface 通过 [onSurfaceReady] 交给调用方渲染
     * （隐形屏模式下由 DualDisplayComposer 的合成画布填充）。
     */
    fun start(onSurfaceReady: (Surface) -> Unit): Boolean {
        if (running.get()) return true
        return try {
            if (!openDataPort()) {
                stop()
                return false
            }
            val profile = computeEncoderProfile(width, height, targetFps)
            val configured = configureVideoEncoder(profile)
            val codec = configured.codec
            encoder = codec
            val surface = codec.createInputSurface()
            inputSurface = surface
            codec.start()
            log(
                "VIDEO: 启动编码器 ${width}x$height@${profile.frameRate} " +
                    "%.1fMbps".format(Locale.US, profile.bitrateBps / 1_000_000.0) +
                    " gop=${profile.iFrameIntervalSec}s" +
                    " mode=${if (configured.appliedVbr) "VBR" else "default"}" +
                    " qp=${
                        if (configured.appliedQpBounds) {
                            "I:${profile.minQpI}..${profile.maxQp}/P:${profile.minQpP}..${profile.maxQp}"
                        } else {
                            "auto"
                        }
                    }" +
                    " codec=${configured.codecName}（端口已连通）",
            )
            running.set(true)
            lastStreamWriteAt.set(android.os.SystemClock.uptimeMillis())
            lastKeepAliveAt = android.os.SystemClock.uptimeMillis()

            onSurfaceReady(surface)

            Thread({ drainEncoder() }, "video-drain").apply {
                isDaemon = true
                start()
            }
            val ownedSocket = socket
            if (stalledStreamTimeoutMs > 0 && ownedSocket != null) {
                Thread({ watchStreamStall(ownedSocket) }, "video-stall-t32").apply {
                    isDaemon = true
                    start()
                }
            }
            true
        } catch (error: Exception) {
            log("VIDEO: 启动失败 - ${error.message}")
            stop()
            false
        }
    }

    private data class ConfiguredEncoder(
        val codec: MediaCodec,
        val codecName: String,
        val appliedVbr: Boolean,
        val appliedQpBounds: Boolean,
    )

    private fun buildVideoFormat(
        profile: EncoderProfile,
        useVbr: Boolean,
        useQpBounds: Boolean,
    ): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, profile.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, profile.frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, profile.iFrameIntervalSec)
            if (useVbr) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, profile.bitrateMode)
            }
            if (useQpBounds) {
                setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, profile.minQpI)
                setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, profile.maxQp)
                setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, profile.minQpP)
                setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, profile.maxQp)
            }
        }

    /**
     * 配置 H.264 硬编码器：优先启用 VBR 与 QP 下限，防止静止桌面/停靠页把码率预算全砸进超大 I 帧；
     * 若个别 ROM 编码器拒绝增强参数，自动释放并重建实例回退至基础编码配置，保证不断链。
     */
    private fun configureVideoEncoder(profile: EncoderProfile): ConfiguredEncoder {
        val primary = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val primaryName = runCatching { primary.name }.getOrDefault("avc")
        val caps =
            runCatching { primary.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }
                .getOrNull()
        val vbrSupported =
            caps?.encoderCapabilities?.isBitrateModeSupported(profile.bitrateMode) == true
        val qpBoundsSupported =
            caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_QpBounds) == true

        val tunedFormat = buildVideoFormat(profile, useVbr = vbrSupported, useQpBounds = qpBoundsSupported)
        return try {
            primary.configure(tunedFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            ConfiguredEncoder(
                codec = primary,
                codecName = primaryName,
                appliedVbr = vbrSupported,
                appliedQpBounds = qpBoundsSupported,
            )
        } catch (error: Exception) {
            if (!vbrSupported && !qpBoundsSupported) {
                runCatching { primary.release() }
                throw error
            }
            log("VIDEO: VBR/QP 编码增强参数被拒绝（$primaryName），回退基础配置 - ${error.message}")
            runCatching { primary.release() }
            val fallback = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val fallbackName = runCatching { fallback.name }.getOrDefault(primaryName)
            try {
                fallback.configure(
                    buildVideoFormat(profile, useVbr = false, useQpBounds = false),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
                ConfiguredEncoder(
                    codec = fallback,
                    codecName = fallbackName,
                    appliedVbr = false,
                    appliedQpBounds = false,
                )
            } catch (fallbackError: Exception) {
                runCatching { fallback.release() }
                throw fallbackError
            }
        }
    }

    /**
     * 主动请求编码器立即输出一帧 IDR 关键帧（360 环视退出、车机切回 CarPlay 或建链首帧确认用）。
     * [resendConfig]=true 时在下一帧 IDR 之前重发一次明文 VideoConfig（SPS/PPS），
     * 并安排一次延迟二次补发以覆盖车机 Surface/解码器晚于信令重建的窗口。
     */
    fun requestSyncFrame(
        resendConfig: Boolean = false,
        reason: String = "切屏恢复",
    ) {
        if (!running.get()) return
        recoveryScheduler.onSyncRequested(
            nowMs = android.os.SystemClock.uptimeMillis(),
            resendConfig = resendConfig,
            reason = reason,
        )
        val codec = encoder ?: return
        submitSyncFrameRequest(codec, resendConfig = resendConfig, reason = reason)
    }

    private fun submitSyncFrameRequest(
        codec: MediaCodec,
        resendConfig: Boolean,
        reason: String,
    ) {
        val params =
            android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
        runCatching { codec.setParameters(params) }
            .onSuccess { log("VIDEO: 已请求同步关键帧（reason=$reason resendConfig=$resendConfig）") }
            .onFailure { log("VIDEO: 请求同步关键帧失败（reason=$reason）- ${it.message}") }
    }

    private fun maybeTriggerRecoveryFollowUp(codec: MediaCodec) {
        if (!running.get()) return
        val reason = recoveryScheduler.pollFollowUpReason(android.os.SystemClock.uptimeMillis()) ?: return
        submitSyncFrameRequest(codec, resendConfig = true, reason = reason)
    }

    /**
     * 车机接管/借用主屏期间的主动暂停停止：
     * 停掉本轮编码器与视频 TCP 连接，但抑制 [onEnded] 回调，不触发整条 CarPlay 会话退役。
     */
    fun stopSilently() {
        suppressOnEndedCallback = true
        stop()
    }

    fun stop() {
        running.set(false)
        recoveryScheduler.reset()
        lastAvccBody = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { socket?.close() }
        socket = null
    }

    // ---- 编码输出 → 协议封装发送 ----

    /** Only close the socket owned by this watcher; onEnded performs normal session cleanup. */
    private fun watchStreamStall(owned: Socket) {
        try {
            while (running.get() && socket === owned && !owned.isClosed) {
                Thread.sleep(2_000L)
                val now = android.os.SystemClock.uptimeMillis()
                val last = lastStreamWriteAt.get()
                if (socket !== owned || owned.isClosed ||
                    !VideoStreamStallPolicy.isStalled(now, last, stalledStreamTimeoutMs, running.get())) continue
                log("VIDEO T32: video TCP ${now - last}ms without successful write; closing owned socket")
                runCatching { owned.close() }
                return
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun markStreamWriteSuccess() {
        lastStreamWriteAt.set(android.os.SystemClock.uptimeMillis())
    }

    private fun drainEncoder() {
        try {
            val codec = encoder ?: throw java.io.IOException("video encoder unavailable")
            val rawOutput = socket?.getOutputStream() ?: throw java.io.IOException("video socket unavailable")
            // 缓冲输出：合并 128B 帧头与加密帧体为单次内核写入，避免 tcpNoDelay 下每帧拆成两包
            val output = java.io.BufferedOutputStream(rawOutput, 65_536)
            val bufferInfo = MediaCodec.BufferInfo()
            while (running.get()) {
                val index =
                    try {
                        codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    } catch (error: Exception) {
                        // 编码器进错误态（如非法尺寸首帧）：必须留痕——静默 break 曾让
                        // 「零帧推流 4 秒后断开」无从排查（接收端只见 peer EOF）
                        log("VIDEO: 编码器取帧异常，停止推流 - ${error.message}")
                        break
                    }
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        maybeTriggerRecoveryFollowUp(codec)
                        maybeSendKeepAlive(output)
                        continue
                    }

                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index) ?: continue
                        if (bufferInfo.size > 0) {
                            buffer.position(bufferInfo.offset)
                            buffer.limit(bufferInfo.offset + bufferInfo.size)
                        }
                        val flags = bufferInfo.flags
                        if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            sendVideoConfig(buffer, bufferInfo.size, output)
                        } else if (bufferInfo.size > 0) {
                            sendVideoFrame(buffer, bufferInfo.size, flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0, output)
                        }
                        codec.releaseOutputBuffer(index, false)
                        maybeTriggerRecoveryFollowUp(codec)
                        maybeSendKeepAlive(output)
                    }
                }
            }
        } catch (error: Exception) {
            // 视频数据口断开（如接收端屏幕关闭收摊会话）：只终止推流，绝不冒泡——
            // 后台线程未捕获异常会杀死整个进程（曾导致锁屏后 app 消失）
            if (suppressOnEndedCallback) {
                log("VIDEO: 主屏视频流按归属变更主动暂停（等待车机切回重建）")
            } else {
                log("VIDEO: 推流中止 - ${error.message}（等待接收端恢复后重连）")
            }
        } finally {
            stop()
            // 仅非主动暂停退出时上报会话结束信号，避免切屏单流 TEARDOWN 误杀整条 CarPlay 会话
            if (!suppressOnEndedCallback) {
                runCatching { onEnded?.invoke() }
            }
        }
    }

    /**
     * 屏幕流 keepAlive 帧（catplay `ScreenTransmitSession::create_keep_alive`，1s 间隔）。
     *
     * 与 UDP keepAlive / RTSP feedback 是三条相互独立的存活信号；接收端（奥迪 3315）
     * 只看视频帧不够——缺这条时 RECORD 后约 10s 会 reset 整轮会话（2026-10-19 两轮
     * 实测）。帧是**明文**的（catplay 仅对 opcode=VideoFrame 加密），因此不消耗 ChaCha
     * 帧计数；带统计体时 opcode=5，并把 body 长度写进头部 params[14] 的后 4 字节
     * （f32 LE），与 catplay 逐字节一致。
     */
    private fun maybeSendKeepAlive(output: java.io.OutputStream) {
        if (!running.get()) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastKeepAliveAt < KEEPALIVE_INTERVAL_MS) return
        val elapsedNanos = (now - lastKeepAliveAt).coerceAtLeast(1L) * 1_000_000.0
        val frames = framesSinceKeepAlive
        val bytes = bytesSinceKeepAlive
        val framesPerSecond = (frames * 1_000_000_000.0 / elapsedNanos).toInt()
        val bytesPerSecond = bytes * 1_000_000_000.0 / elapsedNanos
        framesSinceKeepAlive = 0
        bytesSinceKeepAlive = 0
        lastKeepAliveAt = now
        keepAliveCount++
        val frame = buildKeepAliveFrame(keepAliveWithStats, frames, bytesPerSecond, framesPerSecond)
        output.write(frame)
        output.flush()
        markStreamWriteSuccess()
        if (keepAliveCount <= 3 || keepAliveCount % 30 == 0L) {
            log(
                "VIDEO: keepAlive #$keepAliveCount " +
                    "opcode=${if (keepAliveWithStats) OP_KEEP_ALIVE_WITH_BODY else OP_KEEP_ALIVE} " +
                    "body=${frame.size - HEADER_LEN}B fps=$framesPerSecond",
            )
        }
    }

    private fun sendVideoConfig(
        buffer: java.nio.ByteBuffer,
        size: Int,
        output: java.io.OutputStream,
    ) {
        val annexB = ByteArray(size)
        buffer.get(annexB)
        val nalUnits = splitAnnexB(annexB)
        val sps = nalUnits.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 }
        val pps = nalUnits.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 8 }
        if (sps == null || pps == null) {
            log("VIDEO: csd 缺少 SPS/PPS（${nalUnits.size} 个 NAL），跳过 config")
            return
        }
        val avcc = ByteArrayOutputStream(8 + sps.size + pps.size)
        avcc.write(1)
        avcc.write(sps[1].toInt()) // profile
        avcc.write(sps[2].toInt()) // compat
        avcc.write(sps[3].toInt()) // level
        avcc.write(0xFF) // 6 位保留 + 2 位长度尺寸-1（4 字节）
        avcc.write(0xE1) // 3 位保留 + 5 位 SPS 数
        avcc.write((sps.size ushr 8) and 0xFF)
        avcc.write(sps.size and 0xFF)
        avcc.write(sps)
        avcc.write(1)
        avcc.write((pps.size ushr 8) and 0xFF)
        avcc.write(pps.size and 0xFF)
        avcc.write(pps)
        val body = avcc.toByteArray()
        // 头部必须与 catplay `ScreenFrame::config` 一致，否则部分车机（Audi/DELPHI 实测：
        // 连接与触摸都正常、车机屏全黑）会把后续加密帧按明文 NAL 解析 → 解码失败：
        //  - small_param[1] |= ScreenFlag::Encrypted(0x04)：声明「视频帧是加密的」
        //  - params[1] = (width, height) 两个 f32 LE：车机据此建立解码器画布
        //  - params[0] 归零（catplay 的 config 不带 PTS；只有 VideoFrame 才写 params[0]）
        // 旧实现三项都没写——DiPlay/WinPlay 只读 body、不校验头，所以测试台一直正常，
        // 真车（Audi 4851）却黑屏（2026-10-19 用户日志）。
        val header = buildVideoConfigHeader(body.size, width, height)
        output.write(header)
        output.write(body)
        output.flush()
        markStreamWriteSuccess()
        lastAvccBody = body
        configSent = true
        log(
            "VIDEO: ✓ VideoConfig 已发送 avcC=${body.size}B（SPS ${sps.size}B/PPS ${pps.size}B，" +
                "profile=${sps[1].toInt() and 0xFF} level=${sps[3].toInt() and 0xFF} " +
                "flags=0x%02x ${width}x$height）".format(header[6].toInt() and 0xFF) +
                "\n  ↳ 头部前 24 字节=" + header.take(24).joinToString(" ") { "%02x".format(it) },
        )
    }

    private fun sendVideoFrame(
        buffer: java.nio.ByteBuffer,
        size: Int,
        keyFrame: Boolean,
        output: java.io.OutputStream,
    ) {
        if (!configSent) {
            log("VIDEO: 丢弃一帧（config 尚未发送）")
            return
        }
        if (!keyFrame && recoveryScheduler.shouldDropNonKeyFrame(android.os.SystemClock.uptimeMillis())) {
            return
        }
        val annexB = ByteArray(size)
        buffer.get(annexB)
        val plain = packAnnexBToAvcc(annexB)
        if (plain.isEmpty()) return

        if (keyFrame && recoveryScheduler.consumeResendConfigOnKeyFrame()) {
            lastAvccBody?.let { avcc ->
                val cfgHeader = buildVideoConfigHeader(avcc.size, width, height)
                output.write(cfgHeader)
                output.write(avcc)
                log("VIDEO: 关键帧前重发 VideoConfig avcC=${avcc.size}B（切屏解码器恢复）")
            }
        }

        // 加密方式按会话的 et 选择（catplay ScreenFrameCodec）：
        //  - ChaCha：header 作 AAD，body 长度含 16B tag；
        //  - AES-128-CTR：无 tag、不改长度，密钥流跨帧连续。
        // keepAlive/config 帧在两种模式下都不加密。头只能构造一次——ChaCha 的 AAD
        // 必须是最终发出的那 128 字节（重复构造会带不同时间戳，对端解密必然失败）。
        val header =
            buildHeader(
                OP_FRAME,
                if (frameCipher is StreamFrameCipher.ChaCha) plain.size + TAG_SIZE else plain.size,
            )
        val sealed =
            when (val cipher = frameCipher) {
                is StreamFrameCipher.ChaCha ->
                    AirPlayCrypto.chachaSeal(cipher.key, AirPlayCrypto.nonce64(frameCounter), plain, header)
                is StreamFrameCipher.AesCtr -> {
                    aesStream?.applyKeystream(plain)
                    plain
                }
            }
        frameCounter++
        output.write(header)
        output.write(sealed)
        output.flush()
        markStreamWriteSuccess()
        framesSent++
        framesSinceKeepAlive++
        bytesSinceKeepAlive += plain.size.toLong()
        if (keyFrame || framesSent <= 3 || framesSent % 150 == 0L) {
            log("VIDEO: 帧 #$framesSent ${plain.size}B${if (keyFrame) " (key)" else ""} 已发送")
        }
    }

    /** 128 字节消息头：u32LE body 长度、opcode、NTP 32.32 LE 时间戳，其余为零。 */
    private fun buildHeader(
        opcode: Int,
        bodyLength: Int,
    ): ByteArray {
        val header = ByteArray(HEADER_LEN)
        header[0] = (bodyLength and 0xFF).toByte()
        header[1] = ((bodyLength ushr 8) and 0xFF).toByte()
        header[2] = ((bodyLength ushr 16) and 0xFF).toByte()
        header[3] = ((bodyLength ushr 24) and 0xFF).toByte()
        header[4] = opcode.toByte()
        val nanos = System.nanoTime()
        val seconds = nanos / 1_000_000_000L
        val fraction = ((nanos % 1_000_000_000L) shl 32) / 1_000_000_000L
        val ntp = (seconds shl 32) or fraction
        for (index in 0 until 8) {
            header[8 + index] = ((ntp ushr (8 * index)) and 0xFF).toByte()
        }
        return header
    }

    private fun writeMessage(
        opcode: Int,
        body: ByteArray,
        declaredLength: Int,
        output: java.io.OutputStream,
    ) {
        output.write(buildHeader(opcode, declaredLength))
        output.write(body)
        output.flush()
    }

    /** 按 00 00 00 01 / 00 00 01 起始码切分 AnnexB 码流为 NAL 列表。 */
    private fun splitAnnexB(bytes: ByteArray): List<ByteArray> {
        val units = ArrayList<ByteArray>()
        val starts = ArrayList<Int>()
        var index = 0
        while (index + 3 < bytes.size) {
            if (bytes[index] == 0.toByte() && bytes[index + 1] == 0.toByte()) {
                if (bytes[index + 2] == 1.toByte()) {
                    starts += index
                    index += 3
                    continue
                }
                if (index + 3 < bytes.size && bytes[index + 2] == 0.toByte() && bytes[index + 3] == 1.toByte()) {
                    starts += index
                    index += 4
                    continue
                }
            }
            index++
        }
        if (starts.isEmpty()) {
            if (bytes.isNotEmpty()) units += bytes
            return units
        }
        for (unit in 0 until starts.size) {
            val start = starts[unit]
            val prefix = if (bytes[start + 2] == 1.toByte()) 3 else 4
            val bodyStart = start + prefix
            val bodyEnd = if (unit + 1 < starts.size) starts[unit + 1] else bytes.size
            if (bodyEnd > bodyStart) units += bytes.copyOfRange(bodyStart, bodyEnd)
        }
        return units
    }

    companion object {
        private const val HEADER_LEN = 128
        private const val OP_FRAME = 0
        private const val OP_CONFIG = 1
        private const val OP_KEEP_ALIVE = 2
        private const val OP_KEEP_ALIVE_WITH_BODY = 5
        private const val TAG_SIZE = 16

        /**
         * 头部位标志（catplay `ScreenFlag`）：写进 `small_param[1]`（头部偏移 6）。
         * `Encrypted = 1<<2`：视频帧是 ChaCha 密封的；VideoConfig 里必须声明，
         * 否则车机按明文 NAL 解析 → 解码失败黑屏（会话与触摸仍正常）。
         */
        private const val SCREEN_FLAG_ENCRYPTED = 0x04

        /** VideoConfig 头部 `params[1]` 的偏移：8 + 1×8，两个 f32 LE = 宽、高。 */
        private const val CONFIG_WIDTH_HEIGHT_OFFSET = 16

        /** 屏幕流 keepAlive 间隔（catplay `DEFAULT_KEEP_ALIVE` = 1s）。 */
        private const val KEEPALIVE_INTERVAL_MS = 1_000L

        /**
         * 周期关键帧间隔（秒）。切屏恢复仍由 [requestSyncFrame] 立即强制出 IDR，
         * 将常规 GOP 从 1s 放宽至 2s 可把静止页周期 I 帧冲击频率直接减半。
         */
        internal const val DEFAULT_I_FRAME_INTERVAL_SEC = 2

        /**
         * QP 下限与上限（Android 12+ 标准 Codec2 键）。
         * 实车依据（2026-12-17 别克 E5 B233 + 索尼 Xperia 1 V）：9Mbps + 未设 VBR/QP 下限时，
         * 静止桌面 30fps 心跳 P 帧极小，码控为凑满目标码率将 QP 一路压到近无损，
         * 导致同一静态桌面 I 帧从首帧 24KB 膨胀 11 倍至 274~294KB（每 2 秒一帧），持续压迫车机解码器。
         * 限制 I 帧最小 QP=22、P 帧最小 QP=20 可在保持文字/地图清晰度的同时将静态 I 帧峰值压低数倍。
         */
        internal const val MIN_QP_I_FRAME = 22
        internal const val MIN_QP_P_FRAME = 20
        internal const val MAX_QP_FRAME = 42

        /** 编码器码控与关键帧参数（纯数据结构，便于单测锁住码率与 QP 边界）。 */
        internal data class EncoderProfile(
            val bitrateBps: Int,
            val frameRate: Int,
            val iFrameIntervalSec: Int,
            val bitrateMode: Int,
            val minQpI: Int,
            val minQpP: Int,
            val maxQp: Int,
        )

        /**
         * 按分辨率与目标帧率计算均衡的 VBR 编码配置：
         * - 30fps 基线按 4 bit/pixel 落在 2~6 Mbps，60fps 上浮 1.35× 且封顶 8 Mbps；
         * - 别克 E5（1972×520@60）从原先 9.2 Mbps 降至 5.5 Mbps VBR + GOP 2s + QP 下限，
         *   兼顾高动态导航清晰度与车机解码缓冲稳态。
         */
        internal fun computeEncoderProfile(
            width: Int,
            height: Int,
            targetFps: Int,
        ): EncoderProfile {
            val safeFps = targetFps.coerceIn(15, 60)
            val pixels = width.coerceAtLeast(2).toLong() * height.coerceAtLeast(2).toLong()
            val baseBitrate = (pixels * 4L).coerceIn(2_000_000L, 6_000_000L)
            val scaledBitrate =
                if (safeFps >= 60) {
                    (baseBitrate * 135L / 100L).coerceAtMost(8_000_000L)
                } else {
                    baseBitrate
                }
            return EncoderProfile(
                bitrateBps = scaledBitrate.toInt(),
                frameRate = safeFps,
                iFrameIntervalSec = DEFAULT_I_FRAME_INTERVAL_SEC,
                bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                minQpI = MIN_QP_I_FRAME,
                minQpP = MIN_QP_P_FRAME,
                maxQp = MAX_QP_FRAME,
            )
        }

        /**
         * 将 AnnexB 码流一次性打包为 4 字节大端长度前缀的 AVCC 序列（零中间 NAL 拷贝）。
         */
        internal fun packAnnexBToAvcc(bytes: ByteArray): ByteArray {
            if (bytes.isEmpty()) return ByteArray(0)
            val bodyStarts = IntArray(8)
            val bodyEnds = IntArray(8)
            var count = 0

            fun record(
                start: Int,
                end: Int,
            ) {
                if (end <= start) return
                if (count < bodyStarts.size) {
                    bodyStarts[count] = start
                    bodyEnds[count] = end
                    count++
                }
            }

            // 常规视频帧只有 1~3 个 NAL；超 8 个时回退动态列表
            var extraStarts: ArrayList<Int>? = null
            var extraEnds: ArrayList<Int>? = null
            var currentStart = -1
            var i = 0
            while (i + 2 < bytes.size) {
                if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) {
                    val prefix =
                        when {
                            bytes[i + 2] == 1.toByte() -> 3
                            i + 3 < bytes.size && bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte() -> 4
                            else -> 0
                        }
                    if (prefix > 0) {
                        if (currentStart >= 0 && i > currentStart) {
                            if (count < bodyStarts.size && extraStarts == null) {
                                record(currentStart, i)
                            } else {
                                if (extraStarts == null) {
                                    extraStarts = ArrayList(count + 4)
                                    extraEnds = ArrayList(count + 4)
                                    for (k in 0 until count) {
                                        extraStarts.add(bodyStarts[k])
                                        extraEnds.add(bodyEnds[k])
                                    }
                                }
                                extraStarts.add(currentStart)
                                extraEnds!!.add(i)
                            }
                        }
                        currentStart = i + prefix
                        i += prefix
                        continue
                    }
                }
                i++
            }
            if (currentStart < 0) {
                val out = ByteArray(4 + bytes.size)
                out[0] = ((bytes.size ushr 24) and 0xFF).toByte()
                out[1] = ((bytes.size ushr 16) and 0xFF).toByte()
                out[2] = ((bytes.size ushr 8) and 0xFF).toByte()
                out[3] = (bytes.size and 0xFF).toByte()
                System.arraycopy(bytes, 0, out, 4, bytes.size)
                return out
            }
            if (bytes.size > currentStart) {
                if (count < bodyStarts.size && extraStarts == null) {
                    record(currentStart, bytes.size)
                } else {
                    if (extraStarts == null) {
                        extraStarts = ArrayList(count + 1)
                        extraEnds = ArrayList(count + 1)
                        for (k in 0 until count) {
                            extraStarts.add(bodyStarts[k])
                            extraEnds.add(bodyEnds[k])
                        }
                    }
                    extraStarts.add(currentStart)
                    extraEnds!!.add(bytes.size)
                }
            }
            val totalNals = extraStarts?.size ?: count
            if (totalNals == 0) return ByteArray(0)
            var totalSize = 0
            for (k in 0 until totalNals) {
                val s = extraStarts?.get(k) ?: bodyStarts[k]
                val e = extraEnds?.get(k) ?: bodyEnds[k]
                totalSize += 4 + (e - s)
            }
            val out = ByteArray(totalSize)
            var pos = 0
            for (k in 0 until totalNals) {
                val s = extraStarts?.get(k) ?: bodyStarts[k]
                val e = extraEnds?.get(k) ?: bodyEnds[k]
                val len = e - s
                out[pos] = ((len ushr 24) and 0xFF).toByte()
                out[pos + 1] = ((len ushr 16) and 0xFF).toByte()
                out[pos + 2] = ((len ushr 8) and 0xFF).toByte()
                out[pos + 3] = (len and 0xFF).toByte()
                System.arraycopy(bytes, s, out, pos + 4, len)
                pos += 4 + len
            }
            return out
        }

        /**
         * 构造屏幕流 keepAlive 帧（明文头 + 可选 bplist 统计体）。
         *
         * 拆成纯函数是为了单测：帧格式一旦写错（opcode/body 长度字段/统计体键名），
         * 接收端会静默忽略而不报错——现象仍是 10 秒后被拆链，排查成本极高。
         */
        internal fun buildKeepAliveFrame(
            withStats: Boolean,
            frames: Int,
            bytesPerSecond: Double,
            framesPerSecond: Int,
        ): ByteArray {
            val body =
                if (withStats) {
                    // 字段名对照 catplay ScreenSenderStats（serde camelCase）
                    BinaryPlist.encode(
                        linkedMapOf(
                            "txUsageAvg" to bytesPerSecond,
                            "encoderCurrentFPS" to framesPerSecond.toLong(),
                            "sentFramesAvg" to frames.toLong(),
                            "queuedFramesAvg" to 0L,
                            "lossAvg" to 0.0,
                        ),
                    )
                } else {
                    ByteArray(0)
                }
            val header = ByteArray(HEADER_LEN)
            // 头部布局：u32LE body 长度、u8 opcode、3 字节小参数、15 × 8 字节参数
            header[0] = (body.size and 0xFF).toByte()
            header[1] = ((body.size ushr 8) and 0xFF).toByte()
            header[2] = ((body.size ushr 16) and 0xFF).toByte()
            header[3] = ((body.size ushr 24) and 0xFF).toByte()
            header[4] = (if (body.isEmpty()) OP_KEEP_ALIVE else OP_KEEP_ALIVE_WITH_BODY).toByte()
            if (body.isNotEmpty()) {
                // params[14]（偏移 8+14*8=120）：前 4 字节 0.0f，后 4 字节 body 长度 f32 LE
                writeLittleEndianFloat(header, 120, 0f)
                writeLittleEndianFloat(header, 124, body.size.toFloat())
            }
            return if (body.isEmpty()) header else header + body
        }

        /**
         * VideoConfig 帧头（catplay `ScreenFrame::config` 逐字节对齐）：
         *  - `small_param[1]`（偏移 6）置 Encrypted(0x04) —— 声明后续视频帧是密封的
         *  - `params[1]`（偏移 16）= 宽、高两个 f32 LE —— 车机据此建解码器画布
         *  - `params[0]`（偏移 8..16）保持 0 —— config 不带 PTS
         *
         * 拆成纯函数是为了单测：真车（Audi 4851）缺这两项时**会话不断、触摸正常、屏全黑**，
         * 日志里看不出任何错误，极难排查。
         */
        internal fun buildVideoConfigHeader(
            bodySize: Int,
            width: Int,
            height: Int,
        ): ByteArray {
            val header = ByteArray(HEADER_LEN)
            header[0] = (bodySize and 0xFF).toByte()
            header[1] = ((bodySize ushr 8) and 0xFF).toByte()
            header[2] = ((bodySize ushr 16) and 0xFF).toByte()
            header[3] = ((bodySize ushr 24) and 0xFF).toByte()
            header[4] = OP_CONFIG.toByte()
            header[6] = SCREEN_FLAG_ENCRYPTED.toByte()
            for (index in 0 until 4) {
                val widthBits = width.toFloat().toRawBits()
                header[CONFIG_WIDTH_HEIGHT_OFFSET + index] = ((widthBits ushr (8 * index)) and 0xFF).toByte()
                val heightBits = height.toFloat().toRawBits()
                header[CONFIG_WIDTH_HEIGHT_OFFSET + 4 + index] = ((heightBits ushr (8 * index)) and 0xFF).toByte()
            }
            return header
        }

        private fun writeLittleEndianFloat(
            target: ByteArray,
            offset: Int,
            value: Float,
        ) {
            val bits = value.toRawBits()
            for (index in 0 until 4) {
                target[offset + index] = ((bits ushr (8 * index)) and 0xFF).toByte()
            }
        }
    }
}
