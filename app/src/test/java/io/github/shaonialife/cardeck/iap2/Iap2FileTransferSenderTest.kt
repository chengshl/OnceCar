package io.github.shaonialife.cardeck.iap2

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class Iap2FileTransferSenderTest {
    @Test
    fun setupPacketEncodesV2ArtworkTypeAndV1CompactFormat() {
        val v2 = Iap2FileTransferSender.encodeSetup(ftId = 0x80, fileSize = 14_336L, fileTransferVersion = 2)
        assertEquals(12, v2.size)
        assertEquals(0x80, v2[0].toInt() and 0xFF)
        assertEquals(0x04, v2[1].toInt() and 0xFF)
        assertEquals(0x38, v2[8].toInt() and 0xFF)
        assertEquals(0x00, v2[9].toInt() and 0xFF)
        assertEquals(0x00, v2[10].toInt() and 0xFF)
        assertEquals(0x02, v2[11].toInt() and 0xFF) // NowPlayingArtworkData

        val v1 = Iap2FileTransferSender.encodeSetup(ftId = 0x81, fileSize = 512L, fileTransferVersion = 1)
        assertEquals(10, v1.size)
        assertEquals(0x81, v1[0].toInt() and 0xFF)
        assertEquals(0x04, v1[1].toInt() and 0xFF)
        assertEquals(0x02, v1[8].toInt() and 0xFF)
        assertEquals(0x00, v1[9].toInt() and 0xFF)
    }

    @Test
    fun singleChunkAndMultiChunkFramingMatchSpecAndCancelPrevious() {
        val sender = Iap2FileTransferSender(chunkBytes = 100)

        // 单片传输：0xC0 FirstAndOnlyData
        val small = ByteArray(64) { (it + 1).toByte() }
        val prep1 = sender.prepareTransfer(small, fileTransferVersion = 2, nowMillis = 1_000L)
        assertEquals(0x80, prep1.ftId)
        assertNull(prep1.cancelPreviousPacket)
        val start1 = sender.onPeerPacket(byteArrayOf(0x80.toByte(), 0x01), nowMillis = 1_010L)!!
        assertTrue(start1.readyToSend)
        val (chunk1, done1) = sender.pollNextChunk(maxPayloadBytes = 1024, nowMillis = 1_020L)!!
        assertNotNull(done1)
        assertEquals(0x80, chunk1[0].toInt() and 0xFF)
        assertEquals(0xC0, chunk1[1].toInt() and 0xFF)
        assertArrayEquals(small, chunk1.copyOfRange(2, chunk1.size))

        // 未等 Success 切新歌：自动生成旧 ftId Cancel(0x02) + 新 ftId(0x81) Setup
        val large = ByteArray(250) { (it * 3).toByte() }
        val prep2 = sender.prepareTransfer(large, fileTransferVersion = 2, nowMillis = 2_000L)
        assertEquals(0x81, prep2.ftId)
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0x02), prep2.cancelPreviousPacket)

        sender.onPeerPacket(byteArrayOf(0x81.toByte(), 0x01), nowMillis = 2_010L)
        val (c1, d1) = sender.pollNextChunk(maxPayloadBytes = 1024, nowMillis = 2_020L)!!
        val (c2, d2) = sender.pollNextChunk(maxPayloadBytes = 1024, nowMillis = 2_030L)!!
        val (c3, d3) = sender.pollNextChunk(maxPayloadBytes = 1024, nowMillis = 2_040L)!!
        assertNull(d1)
        assertNull(d2)
        assertNotNull(d3)
        assertEquals(0x80, c1[1].toInt() and 0xFF) // FirstData
        assertEquals(0x00, c2[1].toInt() and 0xFF) // Data
        assertEquals(0x40, c3[1].toInt() and 0xFF) // LastData

        val reassembled = ByteArrayOutputStream()
        reassembled.write(c1, 2, c1.size - 2)
        reassembled.write(c2, 2, c2.size - 2)
        reassembled.write(c3, 2, c3.size - 2)
        assertArrayEquals(large, reassembled.toByteArray())

        val ok = sender.onPeerPacket(byteArrayOf(0x81.toByte(), 0x05), nowMillis = 2_050L)!!
        assertTrue(ok.completed)
        assertEquals(1, sender.completedCount)
        assertNull(sender.activeFtId)
    }

    @Test
    fun linkEngineRoundTripsArtworkOverPeerFileTransferSessionWithoutFatalTimeout() {
        val phone = Iap2LinkEngine(maxOutgoing = 4)
        val car = Iap2LinkEngine(maxOutgoing = 5)
        phone.start(0L)
        car.start(0L)
        repeat(4) {
            val p2c = phone.takeOutput()
            if (p2c.isNotEmpty()) car.feed(p2c, it.toLong() + 1L)
            val c2p = car.takeOutput()
            if (c2p.isNotEmpty()) phone.feed(c2p, it.toLong() + 1L)
        }
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        assertEquals(Iap2LinkEngine.State.NORMAL, car.state)
        assertTrue(phone.hasPeerFileTransfer)
        assertEquals(2, phone.fileTransferVersion)

        val sender = Iap2FileTransferSender(chunkBytes = 512)
        val jpeg = ByteArray(1_600) { (it * 7 + 13).toByte() }
        val prepared = sender.prepareTransfer(jpeg, phone.fileTransferVersion, nowMillis = 100L)
        assertTrue(phone.sendFileTransfer(prepared.setupPacket, 100L))

        // 车机收到 Setup -> 回 Start(0x01)
        car.feed(phone.takeOutput(), 105L)
        val setupAtCar = car.pollFileTransfer()!!
        assertEquals(12, setupAtCar.size)
        assertEquals(prepared.ftId, setupAtCar[0].toInt() and 0xFF)
        assertEquals(0x04, setupAtCar[1].toInt() and 0xFF)
        assertTrue(car.sendFileTransfer(byteArrayOf(prepared.ftId.toByte(), 0x01), 110L))

        val received = ByteArrayOutputStream()
        var timeMs = 115L
        var sawLast = false
        while (!sawLast && timeMs < 500L) {
            val c2p = car.takeOutput()
            if (c2p.isNotEmpty()) phone.feed(c2p, timeMs)
            while (true) {
                val ft = phone.pollFileTransfer() ?: break
                sender.onPeerPacket(ft, timeMs)
            }
            while (sender.isSending && phone.availableSendWindow() > 0) {
                val (chunk, _) = sender.pollNextChunk(1024, timeMs) ?: break
                assertTrue(phone.sendFileTransfer(chunk, timeMs))
            }
            val p2c = phone.takeOutput()
            if (p2c.isNotEmpty()) car.feed(p2c, timeMs)
            while (true) {
                val ft = car.pollFileTransfer() ?: break
                val type = ft[1].toInt() and 0xFF
                received.write(ft, 2, ft.size - 2)
                if ((type and 0x40) != 0) sawLast = true
            }
            timeMs += 5L
        }
        assertTrue(sawLast)
        assertArrayEquals(jpeg, received.toByteArray())

        // 先将车机对上述 4 个分片的确认 ACK 冲刷回手机，清空前置在途窗口
        val finalAcks = car.takeOutput()
        if (finalAcks.isNotEmpty()) phone.feed(finalAcks, 200L)

        // 模拟车机对后续 File Transfer 包完全不回 ACK：重传耗尽后只触发 onFileTransferTimeout，不杀链
        var timedOutSeq: Int? = null
        phone.onFileTransferTimeout = { timedOutSeq = it }
        val unacked = Iap2FileTransferSender.encodeSetup(0x89, 100L, 2)
        assertTrue(phone.sendFileTransfer(unacked, 1_000L))
        phone.takeOutput() // 丢弃不喂给车机
        var t = 1_000L
        repeat(6) {
            t += 4_100L
            phone.advanceTime(t)
        }
        assertNotNull(timedOutSeq)
        assertFalse(phone.isDead)
        assertEquals(Iap2LinkEngine.State.NORMAL, phone.state)
        // 控制消息仍可正常发送
        assertTrue(phone.sendControl(Iap2Csm.encode(0x5001), t + 10L, awaitAck = false))
    }
}
