package io.github.shaonialife.cardeck.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class AudioCaptureSourceTest {
    @Test
    fun readExactPcmFrameReassemblesChunkedPipeReads() {
        val expected = ByteArray(16) { (it + 1).toByte() }
        // 模拟管道每次只吐 3 字节的分片读
        val chunked =
            object : InputStream() {
                private var pos = 0

                override fun read(): Int = if (pos < expected.size) expected[pos++].toInt() and 0xFF else -1

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (pos >= expected.size) return -1
                    val n = minOf(3, len, expected.size - pos)
                    expected.copyInto(b, off, pos, pos + n)
                    pos += n
                    return n
                }
            }
        val out = ByteArray(16)
        assertEquals(16, readExactPcmFrame(chunked, out))
        assertArrayEquals(expected, out)
        assertEquals(-1, readExactPcmFrame(chunked, out))
    }

    @Test
    fun readExactPcmFrameReturnsNegativeOnTruncatedEof() {
        val truncated = ByteArrayInputStream(byteArrayOf(1, 2, 3, 4))
        assertEquals(-1, readExactPcmFrame(truncated, ByteArray(16)))
    }

    @Test
    fun readExactAudioRecordFrameReassemblesPartialReadsWithoutDroppingSamples() {
        val expected = ByteArray(16) { (it + 10).toByte() }
        var pos = 0
        var partialCallbacks = 0
        val out = ByteArray(16)
        val read =
            readExactAudioRecordFrame(
                buffer = out,
                onPartialRead = { partialCallbacks++ },
            ) { dst, off, len ->
                val chunk = minOf(5, len, expected.size - pos)
                expected.copyInto(dst, off, pos, pos + chunk)
                pos += chunk
                chunk
            }
        assertEquals(16, read)
        assertEquals(1, partialCallbacks)
        assertArrayEquals(expected, out)
    }

    @Test
    fun readExactAudioRecordFramePropagatesErrorAndZeroGuard() {
        assertEquals(
            -3,
            readExactAudioRecordFrame(ByteArray(16)) { _, _, _ -> -3 },
        )
        assertEquals(
            0,
            readExactAudioRecordFrame(ByteArray(16)) { _, _, _ -> 0 },
        )
        var calls = 0
        assertEquals(
            0,
            readExactAudioRecordFrame(ByteArray(16)) { dst, off, _ ->
                calls++
                if (calls == 1) {
                    dst[off] = 42
                    1
                } else {
                    0
                }
            },
        )
        assertEquals(9, calls)
    }

    @Test
    fun recommendedBufferBytesProvidesAtLeast16FramesAndAlignsToFrameBoundary() {
        // 4096B * 16 = 65536B（约 341ms），比 minBuf*2 更大时取 16 帧
        assertEquals(65_536, PlaybackCaptureSource.recommendedBufferBytes(frameBytes = 4096, minRecordBufferBytes = 15_360))
        // minBuf*2 更大时向上对齐到整帧
        assertEquals(81_920, PlaybackCaptureSource.recommendedBufferBytes(frameBytes = 4096, minRecordBufferBytes = 40_000))
    }
}
