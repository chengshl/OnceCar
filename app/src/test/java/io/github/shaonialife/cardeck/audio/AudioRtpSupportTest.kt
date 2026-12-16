package io.github.shaonialife.cardeck.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AudioRtpSupportTest {
    @Test
    fun retransmitCacheStoresWrapsAndBuilds0xD6Responses() {
        val cache = RtpRetransmitCache(capacity = 16)
        val pkt1 = byteArrayOf(0x80.toByte(), 102, 0xFF.toByte(), 0xFF.toByte(), 1, 2, 3, 4)
        val pkt2 = byteArrayOf(0x80.toByte(), 102, 0x00, 0x00, 5, 6, 7, 8)
        cache.put(0xFFFF, pkt1)
        cache.put(0x0000, pkt2)

        val responses = cache.collectRetransmitResponses(firstSequence = 0xFFFF, count = 2)
        assertEquals(2, responses.size)
        assertEquals(0x80, responses[0][0].toInt() and 0xFF)
        assertEquals(0xD6, responses[0][1].toInt() and 0xFF)
        assertEquals(0xFF, responses[0][2].toInt() and 0xFF)
        assertEquals(0xFF, responses[0][3].toInt() and 0xFF)
        assertArrayEquals(pkt1, responses[0].copyOfRange(4, responses[0].size))
        assertArrayEquals(pkt2, responses[1].copyOfRange(4, responses[1].size))
    }

    @Test
    fun parseRetransmitRequestValidatesPtAndLength() {
        val valid = byteArrayOf(0x80.toByte(), 0xD5.toByte(), 0, 1, 0x01, 0x23, 0x00, 0x04)
        assertEquals(0x0123 to 4, RtpRetransmitCache.parseRetransmitRequest(valid))

        val wrongPt = byteArrayOf(0x80.toByte(), 0xD4.toByte(), 0, 1, 0x01, 0x23, 0x00, 0x04)
        assertNull(RtpRetransmitCache.parseRetransmitRequest(wrongPt))

        val tooShort = byteArrayOf(0x80.toByte(), 0xD5.toByte(), 0, 1)
        assertNull(RtpRetransmitCache.parseRetransmitRequest(tooShort))
    }

    @Test
    fun feedbackAnchorTracksAdvancingAndLead() {
        val anchor = AudioFeedbackAnchor(sampleRate = 48_000)
        val first = anchor.update(sampleTime = 1.0, receiverTimestamp = 48_000L, timestampRawNs = 100L, senderTimestamp = 52_800L)
        assertEquals(1, first.samplesSeen)
        assertFalse(first.advancing)
        assertEquals(4_800L, first.phaseLeadSamples)
        assertEquals(100L, first.phaseLeadMs)

        val second = anchor.update(sampleTime = 2.0, receiverTimestamp = 96_000L, timestampRawNs = 200L, senderTimestamp = 101_760L)
        assertEquals(2, second.samplesSeen)
        assertTrue(second.advancing)
        assertEquals(1.0, second.sampleTimeDelta, 0.0001)
        assertEquals(960L, anchor.anchorDriftSamples(second.phaseLeadSamples))
    }

    @Test
    fun feedbackAnchorIgnores64BitNtpTimestampAndNegativeSampleTime() {
        val anchor = AudioFeedbackAnchor(sampleRate = 48_000)
        val snap =
            anchor.update(
                sampleTime = -21_328.0,
                receiverTimestamp = 8_962_976_226_493_815_543L,
                timestampRawNs = 95_766_446_053_000L,
                senderTimestamp = 0L,
            )
        assertFalse(snap.advancing)
        assertNull(snap.phaseLeadSamples)
        assertNull(snap.phaseLeadMs)
    }

    @Test
    fun feedbackAnchorReanchorsLaggingB233TimestampAheadOfPlayout() {
        val anchor = AudioFeedbackAnchor(sampleRate = 48_000)
        // 复现 #11970 实车日志：sampleTime 从 -20992 跳到 92592，而发送端 txTs 只有 50176（落后 0.88s）
        anchor.update(
            sampleTime = -20_992.0,
            receiverTimestamp = 8_959_210_681_273_432_441L,
            timestampRawNs = 5_400_170_411_000L,
            senderTimestamp = 2_048L,
        )
        val lagging =
            anchor.update(
                sampleTime = 92_592.0,
                receiverTimestamp = 8_959_210_685_571_745_516L,
                timestampRawNs = 5_401_170_411_000L,
                senderTimestamp = 50_176L,
            )
        assertTrue(lagging.advancing)
        assertEquals(-42_416L, lagging.phaseLeadSamples)
        assertEquals(-883L, lagging.phaseLeadMs)

        val reanchor =
            anchor.recommendedReanchorTimestamp(
                sampleTime = lagging.sampleTime,
                senderTimestamp = 50_176L,
                samplesPerPacket = 1024,
                advancing = lagging.advancing,
            )
        // 92592 + 12000 = 104592 -> 向上对齐 1024 倍数 = 105472（超前约 268ms）
        assertEquals(105_472L, reanchor)

        // 重锚后处于健康缓冲窗（+268ms）内不应再次触发重锚
        assertNull(
            anchor.recommendedReanchorTimestamp(
                sampleTime = 92_592.0,
                senderTimestamp = 105_472L,
                samplesPerPacket = 1024,
                advancing = true,
            ),
        )
    }

    @Test
    fun wallClockPacerSleepsWhenAheadAndRebasesAfterStall() {
        val pacer = AudioWallClockPacer(sampleRate = 48_000, samplesPerPacket = 1024)
        val frameNs = pacer.frameDurationNanos // ~21.333ms
        assertEquals(0L, pacer.nextSleepNanos(1_000_000_000L))
        // Immediately next packet -> should sleep ~frameNs
        val sleep = pacer.nextSleepNanos(1_000_000_000L)
        assertEquals(frameNs, sleep)
        // After huge 1s stall -> should rebase instead of burst
        assertEquals(0L, pacer.nextSleepNanos(2_000_000_000L))
        assertEquals(1, pacer.rebaseCount)
        assertFalse(pacer.nextSleepNanos(2_000_000_000L) <= 0L)
    }

    @Test
    fun feedbackAnchorEliminatesBuickB233SawtoothAndTracksTrueDrift() {
        val sampleRate = 48_000
        val anchor = AudioFeedbackAnchor(sampleRate = sampleRate)
        // 复现别克 B233 实车参数：Cinemo 固定纪元偏移 + 48384 样本步进（~1.008s）+ 1.000s 轮询拍频
        val epochOffsetNtp = 0x7C55_8180L shl 32
        val baseWallNanos = 10_000_000_000L
        val rxRateHz = 48_002.1
        val txRateHz = 48_000.5
        val rxStepSamples = 48_384.0
        val rxStepSec = rxStepSamples / rxRateHz

        var minRawLeadMs = Long.MAX_VALUE
        var maxRawLeadMs = Long.MIN_VALUE
        var maxAbsTrueErrorMs = 0.0
        var lockElapsedSec: Double? = null

        for (sec in 1..200) {
            val pollWallSec = sec.toDouble()
            // 车机按 48384 离散台阶更新快照（导致 ~126s 周期、~1000ms 峰谷的假锯齿）
            val rxIndex = (pollWallSec / rxStepSec).toInt()
            val rxSampleTime = 91_824.0 + rxIndex * rxStepSamples
            val rxElapsedSec = rxIndex * rxStepSec
            val rxNtp = epochOffsetNtp + secondsToNtp64((baseWallNanos / 1e9) + rxElapsedSec)

            // 手机发包按 1024 采样量化，并加入 0..18ms 模拟轮询/帧边界抖动
            val txWallSec = pollWallSec + (sec % 7) * 0.0025
            val txPackets = ((txWallSec * txRateHz) / 1024.0).toLong()
            val txTs = 90_112L + txPackets * 1024L
            val txNanos = baseWallNanos + (txPackets * 1024.0 / txRateHz * 1e9).toLong()

            val snap =
                anchor.update(
                    sampleTime = rxSampleTime,
                    receiverTimestamp = rxNtp,
                    timestampRawNs = null,
                    senderTimestamp = txTs,
                    senderNanos = txNanos,
                )
            snap.phaseLeadMs?.let { leadMs ->
                if (leadMs < minRawLeadMs) minRawLeadMs = leadMs
                if (leadMs > maxRawLeadMs) maxRawLeadMs = leadMs
            }
            if (snap.freshValid && snap.trueDriftMs != null) {
                if (lockElapsedSec == null) {
                    lockElapsedSec = rxElapsedSec
                } else {
                    val expectedDriftMs = (txRateHz - rxRateHz) * (rxElapsedSec - lockElapsedSec) * 1_000.0 / sampleRate
                    val err = abs(snap.trueDriftMs - expectedDriftMs)
                    if (err > maxAbsTrueErrorMs) maxAbsTrueErrorMs = err
                }
            }
        }

        // 原始 lead 锯齿摆幅超过 800ms，而去锯齿后的 trueDriftMs 误差小于 0.5ms
        assertTrue("Expected raw sawtooth > 800ms, got ${maxRawLeadMs - minRawLeadMs}", maxRawLeadMs - minRawLeadMs > 800L)
        assertNotNull(lockElapsedSec)
        assertTrue("Expected trueDrift error < 0.5ms, got $maxAbsTrueErrorMs", maxAbsTrueErrorMs < 0.5)
    }

    @Test
    fun closedLoopDriftCompensationHoldsBufferLevelOver95Minutes() {
        val sampleRate = 48_000
        val anchor = AudioFeedbackAnchor(sampleRate = sampleRate)
        val controller = AudioDriftController()
        val pacer = AudioWallClockPacer(sampleRate = sampleRate, samplesPerPacket = 1024, minSleepNanos = 15_000_000L)

        val epochOffsetNtp = 0x7C55_8180L shl 32
        val baseWallNanos = 5_000_000_000L
        val rxRateHz = 48_002.1
        val txRawRateHz = 48_000.5 // 净漂移 -33.3 ppm（无补偿 95 分钟会抽干 ~190ms）
        val rxStepSamples = 48_384.0
        val rxStepSec = rxStepSamples / rxRateHz

        var emittedSamples = 0.0
        var sentPackets = 0L
        var lastPacketWallNanos = baseWallNanos
        var maxAbsBufferDriftMs = 0.0
        var lastPpm = 0.0
        var lastRxIndex = -1

        // 模拟 95 分钟（5700 秒）连续推流与每秒一次 /feedback
        for (sec in 1..5_700) {
            val effectiveTxRate = txRawRateHz * (1.0 + lastPpm * 1e-6)
            val prevEmitted = emittedSamples
            emittedSamples += effectiveTxRate
            val newPackets = (emittedSamples / 1024.0).toLong() - sentPackets
            for (p in 0 until newPackets) {
                sentPackets++
                // 精确记录本包发包时刻（对齐 AudioSender.sendPayload 的原子打卡）
                val fracSec = (sentPackets * 1024.0 - prevEmitted) / effectiveTxRate
                lastPacketWallNanos = baseWallNanos + ((sec - 1.0 + fracSec) * 1e9).toLong()
                assertEquals(0L, pacer.nextSleepNanos(lastPacketWallNanos, lastPpm))
            }

            val rxIndex = (sec.toDouble() / rxStepSec).toInt()
            val rxSampleTime = rxIndex * rxStepSamples
            val rxElapsedSec = rxIndex * rxStepSec
            val rxNtp = epochOffsetNtp + secondsToNtp64((baseWallNanos / 1e9) + rxElapsedSec)

            val txTs = sentPackets * 1024L
            val snap =
                anchor.update(
                    sampleTime = rxSampleTime,
                    receiverTimestamp = rxNtp,
                    timestampRawNs = null,
                    senderTimestamp = txTs,
                    senderNanos = lastPacketWallNanos,
                )
            if (snap.freshValid && snap.filteredDriftMs != null) {
                lastPpm = controller.update(snap.filteredDriftMs, snap.stepSec)
            }
            if (rxIndex != lastRxIndex && sec > 10) {
                lastRxIndex = rxIndex
                val actualBufferDriftMs = (emittedSamples - sec * rxRateHz) * 1_000.0 / sampleRate
                if (abs(actualBufferDriftMs) > maxAbsBufferDriftMs) {
                    maxAbsBufferDriftMs = abs(actualBufferDriftMs)
                }
            }
        }

        // 95 分钟全程真实缓冲漂移被压在 ±6ms 内（对比无补偿 -190ms），ppm 收敛到 +33.3±2，且节拍器零睡眠零 rebase
        assertTrue("Expected max |drift| < 6ms, got $maxAbsBufferDriftMs", maxAbsBufferDriftMs < 6.0)
        assertEquals(33.33, controller.currentPpm, 2.0)
        assertEquals(0, pacer.rebaseCount)
    }

    @Test
    fun feedbackAnchorRejectsStaleAndGlitchSamplesWithoutPerturbingController() {
        val anchor = AudioFeedbackAnchor(sampleRate = 48_000)
        val controller = AudioDriftController()
        val epoch = 0x7C55_8180L shl 32
        val baseNanos = 1_000_000_000L

        var lastSnap: AudioFeedbackSnapshot? = null
        // 5 轮正常反馈完成预热并锁定基线
        for (k in 0..4) {
            val tSec = k * 1.008
            lastSnap =
                anchor.update(
                    sampleTime = 48_384.0 * (k + 1),
                    receiverTimestamp = epoch + secondsToNtp64(tSec),
                    timestampRawNs = null,
                    senderTimestamp = 48_384L * (k + 1),
                    senderNanos = baseNanos + (tSec * 1e9).toLong(),
                )
        }
        assertNotNull(lastSnap)
        assertTrue(lastSnap!!.freshValid)
        val stableDrift = lastSnap.filteredDriftMs!!

        // 1. 重复陈旧快照（sampleTime +0.000，rxTs 不变）→ freshValid=false，不影响滤波值
        val stale =
            anchor.update(
                sampleTime = 48_384.0 * 5,
                receiverTimestamp = epoch + secondsToNtp64(4 * 1.008),
                timestampRawNs = null,
                senderTimestamp = 48_384L * 5 + 48_000L,
                senderNanos = baseNanos + (5.0 * 1e9).toLong(),
            )
        assertFalse(stale.freshValid)
        assertEquals(stableDrift, stale.filteredDriftMs!!, 1e-6)

        // 2. 单点 NTP 毛刺（rxTs 跳变 +50ms，导致瞬时采样率偏离 > 2000Hz）→ 被拦截
        val glitch =
            anchor.update(
                sampleTime = 48_384.0 * 6,
                receiverTimestamp = epoch + secondsToNtp64(5 * 1.008 + 0.050),
                timestampRawNs = null,
                senderTimestamp = 48_384L * 6,
                senderNanos = baseNanos + (5 * 1.008 * 1e9).toLong(),
            )
        assertFalse(glitch.freshValid)
        assertEquals(stableDrift, glitch.filteredDriftMs!!, 1e-6)
        assertEquals(0.0, controller.currentPpm, 1e-6)

        // 3. 下一拍恢复正常，立刻接续推进
        val recovered =
            anchor.update(
                sampleTime = 48_384.0 * 7,
                receiverTimestamp = epoch + secondsToNtp64(6 * 1.008),
                timestampRawNs = null,
                senderTimestamp = 48_384L * 7,
                senderNanos = baseNanos + (6 * 1.008 * 1e9).toLong(),
            )
        assertTrue(recovered.freshValid)
        assertEquals(0.0, recovered.trueDriftMs!!, 0.2)
    }

    @Test
    fun pcmMicroDriftResamplerAppliesHeadroomAndSmoothlyInsertsOrDropsFrames() {
        val frameSamples = 1024
        val frameBytes = frameSamples * 4
        val fullScaleFrame = ByteArray(frameBytes)
        for (i in 0 until frameSamples) {
            val v = if (i % 2 == 0) 32_767 else -32_768
            val off = i * 4
            fullScaleFrame[off] = (v and 0xFF).toByte()
            fullScaleFrame[off + 1] = ((v shr 8) and 0xFF).toByte()
            fullScaleFrame[off + 2] = (v and 0xFF).toByte()
            fullScaleFrame[off + 3] = ((v shr 8) and 0xFF).toByte()
        }

        // 0 ppm 仅做 -1.4 dB headroom 缩放，峰值为 ~27853（不再顶死 32768）
        val unity = PcmMicroDriftResampler(frameSamples = frameSamples)
        var emitted = 0
        var maxPeak = 0
        unity.process(fullScaleFrame, frameBytes, 0.0) { out, len ->
            emitted++
            val p = AudioSender.peakPcm16Le(out, len)
            if (p > maxPeak) maxPeak = p
        }
        assertEquals(1, emitted)
        assertEquals(0L, unity.insertedFrames)
        assertEquals(0L, unity.droppedFrames)
        assertTrue("Expected headroom peak in 27800..27900, got $maxPeak", maxPeak in 27_800..27_900)

        // +250 ppm 跑 5000 帧应平滑补出 1 个整帧
        val faster = PcmMicroDriftResampler(frameSamples = frameSamples)
        var fastEmitted = 0
        repeat(5_000) {
            faster.process(fullScaleFrame, frameBytes, +250.0) { _, _ -> fastEmitted++ }
        }
        assertEquals(5_001, fastEmitted)
        assertEquals(1L, faster.insertedFrames)
        assertEquals(0L, faster.droppedFrames)

        // -250 ppm 跑 5000 帧共输出 5000 * 0.99975 = 4998.75 帧 -> 整帧吐出 4998 帧（0.75 帧暂存缓冲，累计减 2 帧）
        val slower = PcmMicroDriftResampler(frameSamples = frameSamples)
        var slowEmitted = 0
        repeat(5_000) {
            slower.process(fullScaleFrame, frameBytes, -250.0) { _, _ -> slowEmitted++ }
        }
        assertEquals(4_998, slowEmitted)
        assertEquals(0L, slower.insertedFrames)
        assertEquals(2L, slower.droppedFrames)
    }

    @Test
    fun wallClockPacerAbsorbsLongTermCrystalOffsetWhileStillPacingBursts() {
        val pacer = AudioWallClockPacer(sampleRate = 48_000, samplesPerPacket = 1024, minSleepNanos = 15_000_000L)
        // 模拟手机 AudioRecord 晶振比系统单调钟快 +50 ppm 连续跑 95 分钟（267000 帧）
        val fastStepNs = (1024.0 / 48_002.4 * 1e9).toLong()
        var now = 1_000_000_000L
        repeat(267_000) {
            assertEquals(0L, pacer.nextSleepNanos(now, 0.0))
            now += fastStepNs
        }
        assertEquals(0, pacer.rebaseCount)
        // 紧接着突发连发（仅间隔 1ms）仍能被准确拦截
        val burstSleep = pacer.nextSleepNanos(now - fastStepNs + 1_000_000L, 0.0)
        assertTrue("Expected burst sleep >= 15ms, got $burstSleep", burstSleep >= 15_000_000L)
    }

    @Test
    fun silenceDriftCatchUpRespectsConsecutiveFramesAndCooldown() {
        val catchUp = SilenceDriftCatchUp(thresholdMs = 40.0, minConsecutiveSilentFrames = 5, cooldownNanos = 10_000_000_000L)
        // 前 4 帧静音不触发
        for (i in 1..4) {
            assertEquals(
                SilenceCatchUpAction.NONE,
                catchUp.evaluate(isSilentFrame = true, trueDriftMs = -55.0, filteredDriftMs = -50.0, nowNanos = i * 20_000_000L),
            )
        }
        // 第 5 帧触发补静音帧
        assertEquals(
            SilenceCatchUpAction.INSERT_SILENCE_FRAME,
            catchUp.evaluate(isSilentFrame = true, trueDriftMs = -55.0, filteredDriftMs = -50.0, nowNanos = 1_000_000_000L),
        )
        assertEquals(1L, catchUp.insertedFrames)
        // 冷却期内不再触发
        assertEquals(
            SilenceCatchUpAction.NONE,
            catchUp.evaluate(isSilentFrame = true, trueDriftMs = -55.0, filteredDriftMs = -50.0, nowNanos = 5_000_000_000L),
        )
        // 冷却过后且水位偏高 > +40ms 触发丢静音帧
        assertEquals(
            SilenceCatchUpAction.DROP_SILENCE_FRAME,
            catchUp.evaluate(isSilentFrame = true, trueDriftMs = +52.0, filteredDriftMs = +48.0, nowNanos = 12_000_000_000L),
        )
        assertEquals(1L, catchUp.droppedFrames)
        // 出现非零声音后连续计数清零
        assertEquals(
            SilenceCatchUpAction.NONE,
            catchUp.evaluate(isSilentFrame = false, trueDriftMs = +52.0, filteredDriftMs = +48.0, nowNanos = 25_000_000_000L),
        )
        assertEquals(
            SilenceCatchUpAction.NONE,
            catchUp.evaluate(isSilentFrame = true, trueDriftMs = +52.0, filteredDriftMs = +48.0, nowNanos = 25_020_000_000L),
        )
    }

    @Test
    fun silenceDriftCatchUpAcceleratesDuringSevereUnderrun() {
        val catchUp = SilenceDriftCatchUp()
        val base = 1_000_000_000L
        repeat(4) { i ->
            assertEquals(
                SilenceCatchUpAction.NONE,
                catchUp.evaluate(true, -350.0, -340.0, base + i * 21_000_000L),
            )
        }
        // 第 5 帧触发首补
        assertEquals(
            SilenceCatchUpAction.INSERT_SILENCE_FRAME,
            catchUp.evaluate(true, -350.0, -340.0, base + 100_000_000L),
        )
        // 严重欠载下冷却为 50ms，60ms 后即可连续再补，不再死等 10s
        assertEquals(
            SilenceCatchUpAction.INSERT_SILENCE_FRAME,
            catchUp.evaluate(true, -328.0, -318.0, base + 160_000_000L),
        )
        assertEquals(2L, catchUp.insertedFrames)
    }

    @Test
    fun driftControllerFreezesIntegratorDuringEmergencyAndExitsWhenTrueDriftRecovers() {
        val controller = AudioDriftController()
        // 先在稳态区建立轻微正向积分
        repeat(20) {
            controller.update(filteredDriftMs = -5.0, dtSec = 1.0, trueDriftMs = -5.0)
        }
        val steadyPpm = controller.currentPpm
        assertFalse(controller.emergencyActive)
        assertTrue(steadyPpm in 40.0..120.0)

        // 严重欠载 -350ms 触发应急快追（最高 +30000 ppm）
        val emergencyPpm = controller.update(filteredDriftMs = -350.0, dtSec = 1.0, trueDriftMs = -357.0)
        assertTrue(controller.emergencyActive)
        assertEquals(AudioDriftController.MAX_SUPPORTED_PPM, emergencyPpm, 0.1)

        // 连续应急 20 秒不应把积分器灌爆；当真实漂移已回升至 -35ms（低于阈值一半）立即退出应急防过冲
        repeat(20) {
            controller.update(filteredDriftMs = -200.0, dtSec = 1.0, trueDriftMs = -200.0)
        }
        val exitPpm = controller.update(filteredDriftMs = -85.0, dtSec = 1.0, trueDriftMs = -35.0)
        assertFalse(controller.emergencyActive)
        assertTrue("Expected normal PI range <= 300ppm after exit, got $exitPpm", exitPpm in -300.0..300.0)
    }

    @Test
    fun emergencyDriftRecoveryHeals363MsCliffWithinSecondsWithoutOvershoot() {
        val sampleRate = 48_000
        val anchor = AudioFeedbackAnchor(sampleRate = sampleRate)
        val controller = AudioDriftController()
        val pacer = AudioWallClockPacer(sampleRate = sampleRate, samplesPerPacket = 1024, minSleepNanos = 15_000_000L)

        val epochOffsetNtp = 0x7C55_8180L shl 32
        val baseWallNanos = 5_000_000_000L
        val rxRateHz = 48_002.1
        val txRawRateHz = 48_000.5
        val rxStepSamples = 48_384.0
        val rxStepSec = rxStepSamples / rxRateHz

        var emittedSamples = 0.0
        var sentPackets = 0L
        var lastPacketWallNanos = baseWallNanos
        var lastPpm = 0.0
        var sawEmergency = false
        var recoveredSec: Int? = null

        // 模拟 300 秒：前 60 秒稳态运行；第 61~63 秒复现 2026-12-16 11:05:34 实车 17 帧（-362.7ms）突发欠发
        for (sec in 1..300) {
            val effectiveTxRate = txRawRateHz * (1.0 + lastPpm * 1e-6)
            val prevEmitted = emittedSamples
            if (sec in 61..63) {
                // 3 秒内合计少了 17 帧（6+6+5=17 帧 = 17408 采样 ≈ 362.7ms，单次间隔 < 250ms，对齐实车 pacerRebase=0）
                val dropFrames = if (sec == 63) 5.0 else 6.0
                emittedSamples += effectiveTxRate - dropFrames * 1024.0
            } else {
                emittedSamples += effectiveTxRate
            }
            val newPackets = (emittedSamples / 1024.0).toLong() - sentPackets
            for (p in 0 until newPackets) {
                sentPackets++
                val fracSec = (sentPackets * 1024.0 - prevEmitted) / effectiveTxRate
                lastPacketWallNanos = baseWallNanos + ((sec - 1.0 + fracSec) * 1e9).toLong()
                assertEquals(0L, pacer.nextSleepNanos(lastPacketWallNanos, lastPpm))
            }

            val rxIndex = (sec.toDouble() / rxStepSec).toInt()
            val rxSampleTime = rxIndex * rxStepSamples
            val rxElapsedSec = rxIndex * rxStepSec
            val rxNtp = epochOffsetNtp + secondsToNtp64((baseWallNanos / 1e9) + rxElapsedSec)

            val snap =
                anchor.update(
                    sampleTime = rxSampleTime,
                    receiverTimestamp = rxNtp,
                    timestampRawNs = null,
                    senderTimestamp = sentPackets * 1024L,
                    senderNanos = lastPacketWallNanos,
                )
            if (snap.freshValid && snap.filteredDriftMs != null) {
                lastPpm = controller.update(snap.filteredDriftMs, snap.stepSec, snap.trueDriftMs)
                if (controller.emergencyActive) sawEmergency = true
            }
            val actualBufferDriftMs = (emittedSamples - sec * rxRateHz) * 1_000.0 / sampleRate
            if (sec > 63 && recoveredSec == null && actualBufferDriftMs >= -80.0) {
                recoveredSec = sec - 63
            }
        }

        val finalDriftMs = (emittedSamples - 300 * rxRateHz) * 1_000.0 / sampleRate
        assertTrue("Expected emergency catch-up to activate", sawEmergency)
        assertNotNull("Expected recovery back within -80ms", recoveredSec)
        assertTrue("Expected fast recovery <= 30s (was 20min), got ${recoveredSec}s", recoveredSec!! <= 30)
        assertTrue("Expected final drift within ±10ms without overshoot, got $finalDriftMs", abs(finalDriftMs) <= 10.0)
        assertFalse("Expected emergency mode exited after convergence", controller.emergencyActive)
        assertEquals(0, pacer.rebaseCount)
    }

    @Test
    fun resamplerSupportsEmergency30000PpmWithoutClipping() {
        val frameSamples = 1024
        val frameBytes = frameSamples * 4
        val frame = ByteArray(frameBytes)
        for (i in 0 until frameSamples) {
            val v = if (i % 2 == 0) 20_000 else -20_000
            val off = i * 4
            frame[off] = (v and 0xFF).toByte()
            frame[off + 1] = ((v shr 8) and 0xFF).toByte()
            frame[off + 2] = (v and 0xFF).toByte()
            frame[off + 3] = ((v shr 8) and 0xFF).toByte()
        }
        val resampler = PcmMicroDriftResampler(frameSamples = frameSamples)
        var emitted = 0
        var maxCallsPerInput = 0
        repeat(100) {
            var countThisCall = 0
            resampler.process(frame, frameBytes, +30_000.0) { _, _ ->
                emitted++
                countThisCall++
            }
            if (countThisCall > maxCallsPerInput) maxCallsPerInput = countThisCall
        }
        // 100 帧 * 1.03 = 103 帧，单次调用最多吐 2 帧
        assertEquals(103, emitted)
        assertEquals(3L, resampler.insertedFrames)
        assertEquals(2, maxCallsPerInput)
    }

    private fun secondsToNtp64(seconds: Double): Long {
        val secs = kotlin.math.floor(seconds).toLong()
        val frac = ((seconds - secs.toDouble()) * 4_294_967_296.0).toLong() and 0xFFFF_FFFFL
        return (secs shl 32) or frac
    }
}
