package io.github.shaonialife.cardeck.airplay

import android.view.KeyEvent
import io.github.shaonialife.cardeck.iap2.Iap2Csm
import io.github.shaonialife.cardeck.input.ConsumerKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayResourceStateTest {
    @Test
    fun b233InitialModesAndTakeBorrowUnborrowTransitions() {
        val state = AirPlayResourceState()
        val initial =
            state.initFromInfo(
                mapOf(
                    "resources" to
                        listOf(
                            mapOf("resourceID" to 1L, "initialPermanentEntity" to 2L),
                            mapOf("resourceID" to 2L, "initialPermanentEntity" to 1L),
                        ),
                ),
            )
        assertEquals("screen=2/2 audio=1/1", initial)

        state.claimAudio()
        assertTrue(state.requestPhoneScreen())
        assertEquals("screen=1/1 audio=1/1", state.summary())

        // 车机借用主音频（如车机语音播报）：entity=2 但 permanent 保持 1
        val borrow =
            state.applyCarChangeModes(
                mapOf(
                    "resources" to listOf(mapOf("resourceID" to 2L, "transferType" to 3L)),
                ),
            )
        assertTrue(borrow.contains("mainAudio:BORROW"))
        assertEquals("screen=1/1 audio=2/1", state.summary())

        // 车机归还借用：恢复为 permanent=1
        state.applyCarChangeModes(
            mapOf(
                "resources" to listOf(mapOf("resourceID" to 2L, "transferType" to 4L)),
            ),
        )
        assertEquals("screen=1/1 audio=1/1", state.summary())

        // 车机临时借用屏幕时，普通自动声明不应强夺；但收到明确 requestUI（forceFromBorrow=true）时应恢复为 1/1
        state.applyCarChangeModes(
            mapOf(
                "resources" to listOf(mapOf("resourceID" to 1L, "transferType" to 3L)),
            ),
        )
        assertFalse(state.isScreenOwnedByController())
        assertFalse(state.requestPhoneScreen())
        assertEquals("screen=2/1 audio=1/1", state.summary())
        assertTrue(state.requestPhoneScreen(forceFromBorrow = true))
        assertTrue(state.isScreenOwnedByController())
        assertEquals("screen=1/1 audio=1/1", state.summary())

        // 车机 TAKE 屏幕后，requestUI 可恢复手机主屏
        state.applyCarChangeModes(
            mapOf(
                "resources" to listOf(mapOf("resourceID" to 1L, "transferType" to 1L)),
            ),
        )
        assertEquals("screen=2/2 audio=1/1", state.summary())
        assertTrue(state.requestPhoneScreen())
        assertEquals("screen=1/1 audio=1/1", state.summary())

        // 车机临时借用主音频（2/1）时不应强行抢回；车机永久接管主音频（2/2）时恢复播放应能抢回
        state.applyCarChangeModes(
            mapOf("resources" to listOf(mapOf("resourceID" to 2L, "transferType" to 3L))),
        )
        assertFalse(state.isAudioTakenByCar())
        assertFalse(state.reclaimAudioIfTaken())
        assertEquals("screen=1/1 audio=2/1", state.summary())

        state.applyCarChangeModes(
            mapOf("resources" to listOf(mapOf("resourceID" to 2L, "transferType" to 1L))),
        )
        assertTrue(state.isAudioTakenByCar())
        assertTrue(state.reclaimAudioIfTaken())
        assertEquals("screen=1/1 audio=1/1", state.summary())
    }

    @Test
    fun modesReplyParsesBusinessStatusAndResources() {
        val accepted =
            AirPlayResourceState.parseModesReply(
                BinaryPlist.encode(
                    mapOf(
                        "status" to 0L,
                        "params" to
                            mapOf(
                                "resources" to
                                    listOf(
                                        mapOf("resourceID" to 1L, "entity" to 1L, "permanentEntity" to 1L),
                                        mapOf("resourceID" to 2L, "entity" to 1L, "permanentEntity" to 1L),
                                    ),
                            ),
                    ),
                ),
            )
        assertTrue(accepted.accepted)
        assertEquals(0L, accepted.status)
        assertEquals("r1=1/1,r2=1/1", accepted.resourcesSummary)

        val rejected =
            AirPlayResourceState.parseModesReply(
                BinaryPlist.encode(mapOf("status" to -6705L)),
            )
        assertFalse(rejected.accepted)
        assertEquals(-6705L, rejected.status)
    }

    @Test
    fun b233VirtualIap2HidStartAndReportDecodeMediaKeys() {
        // #11999 实车抓取的 B233 0x6800 Consumer 描述符（Variable 5bit: Play/Pause/Next/Prev/Repeat）
        val descriptor =
            byteArrayOf(
                0x05, 0x0c, 0x09, 0x01, 0xa1.toByte(), 0x01,
                0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95.toByte(), 0x05,
                0x09, 0xb0.toByte(), 0x09, 0xb1.toByte(), 0x09, 0xb5.toByte(),
                0x09, 0xb6.toByte(), 0x09, 0xbc.toByte(),
                0x81.toByte(), 0x02, 0x75, 0x01, 0x95.toByte(), 0x03, 0x81.toByte(), 0x01, 0xc0.toByte(),
            )
        val keyMap = ConsumerKeys.parseDescriptor(descriptor)
        assertNotNull(keyMap)
        assertFalse(keyMap!!.isArray)

        // #11999 实车抓取的 0x6802 报文：param0=0x0001(HID组件ID), param1=0x02(Pause) / 0x04(Next) / 0x08(Prev)
        val pauseBody =
            Iap2Csm.param(0, byteArrayOf(0x00, 0x01)) + Iap2Csm.param(1, byteArrayOf(0x02))
        val nextBody =
            Iap2Csm.param(0, byteArrayOf(0x00, 0x01)) + Iap2Csm.param(1, byteArrayOf(0x04))
        val prevBody =
            Iap2Csm.param(0, byteArrayOf(0x00, 0x01)) + Iap2Csm.param(1, byteArrayOf(0x08))
        val releaseBody =
            Iap2Csm.param(0, byteArrayOf(0x00, 0x01)) + Iap2Csm.param(1, byteArrayOf(0x00))

        val pauseUsages = keyMap.usagesFor(AirPlayClient.extractIapHidReport(Iap2Csm.parseParams(pauseBody))!!)
        val nextUsages = keyMap.usagesFor(AirPlayClient.extractIapHidReport(Iap2Csm.parseParams(nextBody))!!)
        val prevUsages = keyMap.usagesFor(AirPlayClient.extractIapHidReport(Iap2Csm.parseParams(prevBody))!!)
        val releaseUsages = keyMap.usagesFor(AirPlayClient.extractIapHidReport(Iap2Csm.parseParams(releaseBody))!!)

        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PAUSE), pauseUsages.map(ConsumerKeys::keyCodeFor))
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_NEXT), nextUsages.map(ConsumerKeys::keyCodeFor))
        assertEquals(listOf(KeyEvent.KEYCODE_MEDIA_PREVIOUS), prevUsages.map(ConsumerKeys::keyCodeFor))
        assertTrue(releaseUsages.isEmpty())
    }

    @Test
    fun screenRecoveryAlwaysResendsVideoConfigOnReturnAndRequestUi() {
        // BORROW/TAKE 后归还屏幕（false -> true）必须重发 VideoConfig + IDR
        val returned =
            AirPlayResourceState.screenRecoveryAfterChangeModes(
                wasScreenOwnedByController = false,
                nowScreenOwnedByController = true,
            )
        assertNotNull(returned)
        assertTrue(returned!!.resendConfig)
        assertEquals("changeModes屏幕归还", returned.reason)

        // 车机借走/拿走或维持原状不触发恢复
        assertNull(
            AirPlayResourceState.screenRecoveryAfterChangeModes(
                wasScreenOwnedByController = true,
                nowScreenOwnedByController = false,
            ),
        )
        assertNull(
            AirPlayResourceState.screenRecoveryAfterChangeModes(
                wasScreenOwnedByController = true,
                nowScreenOwnedByController = true,
            ),
        )
        assertNull(
            AirPlayResourceState.screenRecoveryAfterChangeModes(
                wasScreenOwnedByController = false,
                nowScreenOwnedByController = false,
            ),
        )

        // 收到车机 requestUI 时无论原归属是 2/2、2/1 还是 1/1，一律重发 VideoConfig
        val switchBack = AirPlayResourceState.screenRecoveryAfterRequestUi(alreadyScreenOwnedByController = false)
        assertTrue(switchBack.resendConfig)
        assertEquals("requestUI切回", switchBack.reason)

        val redraw = AirPlayResourceState.screenRecoveryAfterRequestUi(alreadyScreenOwnedByController = true)
        assertTrue(redraw.resendConfig)
        assertEquals("requestUI重绘", redraw.reason)
    }

    @Test
    fun changeModesGrantReplyMatchesNativeStructureAndEventResponseFraming() {
        val state = AirPlayResourceState()
        state.claimAudio()
        state.requestPhoneScreen()

        // 车机 TAKE 主屏（原车双层界面）：事件应答体须携带 status=0 与更新后的 screen=2/2、audio=1/1
        state.applyCarChangeModes(
            mapOf(
                "reasonStr" to "User initiated",
                "resources" to
                    listOf(
                        mapOf(
                            "resourceID" to 1L,
                            "transferType" to 1L,
                            "transferPriority" to 500L,
                            "takeConstraint" to 500L,
                        ),
                    ),
            ),
        )
        val takeReplyBytes = BinaryPlist.encode(state.toChangeModesGrantReply(includeAudioResource = true))
        val parsedTake = AirPlayResourceState.parseModesReply(takeReplyBytes)
        assertTrue(parsedTake.accepted)
        assertEquals(0L, parsedTake.status)
        assertEquals("r1=2/2,r2=1/1", parsedTake.resourcesSummary)

        // 验证 Events 200 响应帧头包含 Content-Type、真实 Content-Length 与 CSeq，并紧跟完整 bplist 正文
        val framed =
            AirPlayClient.buildEventResponseBytes(
                cseq = "17",
                body = takeReplyBytes,
                contentType = "application/x-apple-binary-plist",
            )
        val rawText = String(framed, Charsets.ISO_8859_1)
        val sep = rawText.indexOf("\r\n\r\n")
        assertTrue(sep > 0)
        val head = rawText.substring(0, sep)
        assertTrue(head.startsWith("RTSP/1.0 200 OK\r\n"))
        assertTrue(head.contains("Content-Type: application/x-apple-binary-plist\r\n"))
        assertTrue(head.contains("Content-Length: ${takeReplyBytes.size}\r\n"))
        assertTrue(head.contains("CSeq: 17"))
        val bodySlice = framed.copyOfRange(sep + 4, framed.size)
        assertEquals(takeReplyBytes.size, bodySlice.size)
        assertEquals("r1=2/2,r2=1/1", AirPlayResourceState.parseModesReply(bodySlice).resourcesSummary)

        // 空体事件应答（hidSendReport / requestUI）不写 Content-Type 且 Content-Length 为 0
        val emptyHead = String(AirPlayClient.buildEventResponseBytes(cseq = "18"), Charsets.US_ASCII)
        assertEquals("RTSP/1.0 200 OK\r\nContent-Length: 0\r\nCSeq: 18\r\n\r\n", emptyHead)

        // 原始参数日志摘要覆盖 reasonStr / borrowID / 约束值
        val rawSummary =
            AirPlayResourceState.formatChangeModesRawParams(
                mapOf(
                    "reasonStr" to "Camera360",
                    "resources" to
                        listOf(
                            mapOf(
                                "resourceID" to 1L,
                                "transferType" to 3L,
                                "borrowID" to "RVC",
                                "unborrowConstraint" to 1000L,
                            ),
                        ),
                ),
            )
        assertTrue(rawSummary.contains("reason=Camera360"))
        assertTrue(rawSummary.contains("bid=RVC"))
        assertTrue(rawSummary.contains("unborrow=1000"))
    }
}
