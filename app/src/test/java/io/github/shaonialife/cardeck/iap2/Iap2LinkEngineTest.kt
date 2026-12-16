package io.github.shaonialife.cardeck.iap2

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 两个链路引擎通过直接交换输出字节完成握手与数据往返（无线程、无 I/O）。 */
class Iap2LinkEngineTest {
    @Test
    fun handshakeReachesNormalOnBothSides() {
        val phone = Iap2LinkEngine()
        val accessory = Iap2LinkEngine()

        phone.start(0)
        accessory.start(0)

        exchange(phone, accessory)
        exchange(phone, accessory)
        exchange(phone, accessory)

        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertEquals(Iap2LinkEngine.State.NORMAL, accessory.state)
        assertEquals(4, accessory.peerSynchronization?.maxOutgoing)
        assertTrue(phone.peerSynchronization?.sessions?.any { it.id == Iap2LinkEngine.SESSION_CONTROL } == true)
    }

    @Test
    fun controlPayloadRoundTripBothDirections() {
        val phone = Iap2LinkEngine()
        val accessory = Iap2LinkEngine()
        phone.start(0)
        accessory.start(0)
        exchangeUntilNormal(phone, accessory)

        val phoneToAccessory = Iap2Csm.encode(0x1D00)
        assertTrue(phone.sendControl(phoneToAccessory, 1))
        exchange(phone, accessory)
        val receivedAtAccessory = pollControls(accessory)
        assertEquals(1, receivedAtAccessory.size)
        assertArrayEquals(phoneToAccessory, receivedAtAccessory[0])

        val accessoryToPhone = Iap2Csm.encode(0x1D01, Iap2Csm.string(0, "CarPlay HU"))
        assertTrue(accessory.sendControl(accessoryToPhone, 2))
        exchange(phone, accessory)
        val receivedAtPhone = pollControls(phone)
        assertEquals(1, receivedAtPhone.size)
        assertArrayEquals(accessoryToPhone, receivedAtPhone[0])
    }

    @Test
    fun duplicateFrameIsReAcknowledgedNotRedelivered() {
        val phone = Iap2LinkEngine()
        val accessory = Iap2LinkEngine()
        phone.start(0)
        accessory.start(0)
        exchangeUntilNormal(phone, accessory)

        val payload = Iap2Csm.encode(0x1D02)
        assertTrue(phone.sendControl(payload, 1))
        // 截获 phone 输出的数据帧，重复喂给 accessory 两次
        val dataFrame = phone.takeOutput()
        accessory.feed(dataFrame, 2)
        accessory.feed(dataFrame, 3)

        assertEquals(1, pollControls(accessory).size)
    }

    @Test
    fun windowBacklogFlushesAfterAcknowledgement() {
        val phone = Iap2LinkEngine(maxOutgoing = 2)
        val accessory = Iap2LinkEngine(maxOutgoing = 8)
        phone.start(0)
        accessory.start(0)
        exchangeUntilNormal(phone, accessory)

        val frames = (0 until 5).map { Iap2Csm.encode(0x5000 + it) }
        frames.forEach { assertTrue(phone.sendControl(it, 10)) }
        // 窗口 2：只有前 2 帧立即发出，其余积压；ACK 后由 handleAcknowledgement 冲刷
        var now = 11L
        while (pollControls(accessory).size < 5) {
            exchange(phone, accessory)
            now += 1
            phone.advanceTime(now)
            accessory.advanceTime(now)
            assertTrue(!phone.isDead && !accessory.isDead)
        }
    }

    @Test
    fun buickOneShotSynProbeNeverResendsWithoutPeerResponse() {
        val phone = Iap2LinkEngine()
        assertFalse(phone.offerSynchronizationOnce())
        phone.enterNegotiating()
        assertTrue(phone.takeOutput().isEmpty())

        assertTrue(phone.offerSynchronizationOnce())
        val syn = phone.takeOutput()
        assertTrue(syn.size > Iap2LinkEngine.HEADER_BYTES)
        assertEquals(0xFF, syn[0].toInt() and 0xFF)
        assertEquals(0x5A, syn[1].toInt() and 0xFF)
        assertEquals(0x80, syn[4].toInt() and 0xFF)
        assertFalse(phone.offerSynchronizationOnce())
        phone.advanceTime(10_000L)
        assertTrue(phone.takeOutput().isEmpty())
        assertEquals(Iap2LinkEngine.State.NEGOTIATING, phone.state)
    }

    @Test
    fun buickIdleAcknowledgementIsNormalOnlyAndDoesNotConsumeDataSequence() {
        val phone = Iap2LinkEngine()
        val car = Iap2LinkEngine()
        assertFalse(phone.offerIdleAcknowledgement())
        phone.start(0)
        car.start(0)
        exchangeUntilNormal(phone, car)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertEquals(Iap2LinkEngine.State.NORMAL, car.state)
        // A handshake may have one final ACK buffered after NORMAL.
        // Clear only handshake residue before testing the 9-byte idle packet.
        phone.takeOutput()
        car.takeOutput()

        assertTrue(phone.offerIdleAcknowledgement())
        val first = phone.takeOutput()
        assertEquals(Iap2LinkEngine.HEADER_BYTES, first.size)
        assertEquals(0x40, first[4].toInt() and 0xFF)
        assertEquals(0, first[7].toInt() and 0xFF)

        assertTrue(phone.offerIdleAcknowledgement())
        val second = phone.takeOutput()
        assertEquals(Iap2LinkEngine.HEADER_BYTES, second.size)
        // An idle ACK cannot advance the outgoing CSM data sequence.
        assertEquals(first[5], second[5])
        car.feed(first, tick())
        car.feed(second, tick())
        assertEquals(Iap2LinkEngine.State.NORMAL, car.state)
        assertTrue(pollControls(car).isEmpty())

        val data = Iap2Csm.encode(0x1D00)
        assertTrue(phone.sendControl(data, tick()))
        car.feed(phone.takeOutput(), tick())
        assertEquals(1, pollControls(car).size)
        assertEquals(Iap2LinkEngine.State.NORMAL, car.state)
    }

    @Test
    fun normalStateTwoDetectsWithinWindowAbortLinkAndStopRetransmissions() {
        val phone = Iap2LinkEngine()
        val car = Iap2LinkEngine()
        val seenCounts = mutableListOf<Int>()
        phone.onPeerDetectInNormal = { count, _ -> seenCounts += count }

        phone.start(0)
        car.start(0)
        exchangeUntilNormal(phone, car)
        phone.takeOutput()
        car.takeOutput()

        // 模拟发出 0x4300 后未收到 ACK，车机改为每秒回发 6 字节 DETECT（含拆包 3B+3B）
        assertTrue(phone.sendControl(Iap2Csm.encode(0x4300), 1_000L))
        phone.takeOutput()

        val marker = Iap2LinkEngine.MARKER
        phone.feed(marker.copyOfRange(0, 3), 2_000L)
        assertFalse(phone.isDead)
        assertTrue(seenCounts.isEmpty())

        phone.feed(marker.copyOfRange(3, 6), 2_050L)
        assertFalse("单次 DETECT 仅记录不立刻杀链", phone.isDead)
        assertEquals(listOf(1), seenCounts)

        // 1s 后收到第二次 DETECT（在 3.5s 窗口内）→ 立即判 DEAD
        phone.feed(marker, 3_050L)
        assertTrue("3.5s 内第 2 次 DETECT 必须立即中止链路", phone.isDead)
        assertEquals(listOf(1, 2), seenCounts)
        val dead = phone.pollEvent() as? Iap2LinkEngine.Event.Dead
        assertEquals(Iap2PeerDetectResetException.REASON, dead?.reason)

        // 后续推进时间不再产生无效重传
        phone.advanceTime(20_000L)
        assertTrue(phone.takeOutput().isEmpty())
    }

    @Test
    fun normalStateDetectsOutsideWindowOrEchoFirstDoNotKillLink() {
        val phone = Iap2LinkEngine()
        val car = Iap2LinkEngine()
        phone.start(0)
        car.start(0)
        exchangeUntilNormal(phone, car)

        // 间隔超过 3.5s 的两次孤立 DETECT 不应误杀
        phone.feed(Iap2LinkEngine.MARKER, 1_000L)
        assertFalse(phone.isDead)
        phone.feed(Iap2LinkEngine.MARKER, 5_000L)
        assertFalse(phone.isDead)

        // echoFirst（DiPlay 隧道模式）忽略 NORMAL 态 DETECT 重发
        phone.echoFirst = true
        phone.feed(Iap2LinkEngine.MARKER, 5_500L)
        phone.feed(Iap2LinkEngine.MARKER, 6_000L)
        assertFalse(phone.isDead)
    }

    @Test
    fun deferredDetectResetAllowsBuickMarkerCountingAndNormalStateSynResync() {
        val phone = Iap2LinkEngine()
        val car = Iap2LinkEngine()
        var markers = 0
        var resyncConfirmed = 0
        phone.onMarkerReceived = { markers++ }
        phone.onNormalResyncConfirmed = { resyncConfirmed++ }

        phone.start(0)
        car.start(0)
        exchangeUntilNormal(phone, car)
        phone.takeOutput()
        car.takeOutput()

        phone.deferDetectReset = true
        assertTrue(phone.sendControl(Iap2Csm.encode(0x4300), 1_000L))
        phone.takeOutput()

        // 连续收到 4 次 DETECT：不杀链，持续计数以触发 T31 单次 DETECT 回显
        val beforeMarkers = markers
        repeat(4) { i ->
            phone.feed(Iap2LinkEngine.MARKER, 2_000L + i * 900L)
            assertFalse("deferDetectReset 期间不应立刻杀链", phone.isDead)
        }
        assertEquals(4, markers - beforeMarkers)
        assertEquals(0, resyncConfirmed)

        // 模拟车机在回显 DETECT 后重开链路（新实例发 SYN），phone 回 ACK+SYN|ACK，
        // 收到车机最终确认 ACK 后精确触发一次 onNormalResyncConfirmed，随后可补发 0x1D00 并收到二次 0x1D01
        val restartedCar = Iap2LinkEngine()
        restartedCar.start(6_000L)
        phone.feed(restartedCar.takeOutput(), 6_010L)
        assertFalse(phone.isDead)
        assertEquals("仅收到纯 SYN、尚未收到对端确认 ACK 时不应提前触发", 0, resyncConfirmed)
        val phoneResyncReply = phone.takeOutput()
        assertTrue("NORMAL 态收到纯 SYN 应回发 ACK + SYN|ACK", phoneResyncReply.isNotEmpty())
        restartedCar.feed(phoneResyncReply, 6_020L)
        assertEquals(Iap2LinkEngine.State.NORMAL, restartedCar.state)
        phone.feed(restartedCar.takeOutput(), 6_025L)
        assertEquals("收到对端确认 ACK 后必须精确触发一次重同步完成回调", 1, resyncConfirmed)

        val startIdent = Iap2Csm.encode(Iap2MessageIds.START_IDENTIFICATION)
        assertTrue(phone.sendControl(startIdent, 6_030L))
        restartedCar.feed(phone.takeOutput(), 6_035L)
        assertEquals(1, pollControls(restartedCar).size)
        phone.feed(restartedCar.takeOutput(), 6_038L)
        assertEquals("后续业务 ACK 不得重复触发重同步完成回调", 1, resyncConfirmed)

        val secondIdent = Iap2Csm.encode(Iap2MessageIds.IDENTIFICATION_INFORMATION, Iap2Csm.string(0, "Buick-E5"))
        assertTrue(restartedCar.sendControl(secondIdent, 6_040L))
        phone.feed(restartedCar.takeOutput(), 6_045L)
        val delivered = pollControls(phone)
        assertEquals(1, delivered.size)
        assertArrayEquals(secondIdent, delivered[0])
    }

    // ---- 工具 ----

    private fun exchange(
        a: Iap2LinkEngine,
        b: Iap2LinkEngine,
    ) {
        b.feed(a.takeOutput(), tick())
        a.feed(b.takeOutput(), tick())
    }

    private fun exchangeUntilNormal(
        a: Iap2LinkEngine,
        b: Iap2LinkEngine,
    ) {
        var guard = 0
        while ((a.state != Iap2LinkEngine.State.NORMAL || b.state != Iap2LinkEngine.State.NORMAL) &&
            guard++ < 10
        ) {
            exchange(a, b)
        }
    }

    private fun pollControls(engine: Iap2LinkEngine): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        while (true) {
            when (val event = engine.pollEvent() ?: return out) {
                is Iap2LinkEngine.Event.Control -> out += event.bytes
                is Iap2LinkEngine.Event.Dead -> error("engine died: ${event.reason}")
            }
        }
    }

    private var clock = 0L

    private fun tick(): Long = ++clock
}
