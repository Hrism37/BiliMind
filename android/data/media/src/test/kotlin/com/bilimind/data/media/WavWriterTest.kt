package com.bilimind.data.media

import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.data.media.audio.WavWriter
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * WavWriter / WavHeader 的纯 JVM 单测。
 * 期望字节全部按 WAV（RIFF/WAVE，小端 16bit PCM）规范手算并写死。
 */
class WavWriterTest {

    private fun bytesOf(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun u16le(v: Int): ByteArray = bytesOf(v and 0xFF, (v ushr 8) and 0xFF)

    private fun u32le(v: Int): ByteArray = bytesOf(
        v and 0xFF,
        (v ushr 8) and 0xFF,
        (v ushr 16) and 0xFF,
        (v ushr 24) and 0xFF,
    )

    private fun le32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    // 16000 Hz / 单声道 / 16bit / 10 字节数据：
    // RIFF | 46 | WAVE | "fmt " | 16 | PCM=1 | ch=1 | 16000 | byteRate=32000 | align=2 | bits=16 | "data" | 10
    private val mono16kHeader = bytesOf(
        0x52, 0x49, 0x46, 0x46, 0x2E, 0x00, 0x00, 0x00,
        0x57, 0x41, 0x56, 0x45, 0x66, 0x6D, 0x74, 0x20,
        0x10, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00,
        0x80, 0x3E, 0x00, 0x00, 0x00, 0x7D, 0x00, 0x00,
        0x02, 0x00, 0x10, 0x00, 0x64, 0x61, 0x74, 0x61,
        0x0A, 0x00, 0x00, 0x00,
    )

    @Test
    fun mono16kHeaderAndDataAreWrittenByteForByte() {
        val samples = shortArrayOf(0, 1, -1, 32767, -32768)
        val data = bytesOf(
            0x00, 0x00, // 0
            0x01, 0x00, // 1
            0xFF, 0xFF, // -1
            0xFF, 0x7F, // 32767
            0x00, 0x80, // -32768
        )
        val tmp = File.createTempFile("bilimind-wav-mono-", ".wav")
        try {
            WavWriter.write(tmp, samples, 16000, 1)

            val all = tmp.readBytes()
            assertEquals(54, all.size)
            assertArrayEquals(mono16kHeader, all.copyOf(44))
            assertArrayEquals(data, all.copyOfRange(44, 54))

            val header = WavWriter.readHeader(tmp)
            assertEquals(16000, header.sampleRate)
            assertEquals(1, header.channelCount)
            assertEquals(16, header.bitsPerSample)
            assertEquals(44L, header.dataOffset)
            assertEquals(10L, header.dataBytes)
            assertEquals(2, header.blockAlign)
            assertEquals(5L, header.frameCount)
            assertEquals(0L, header.durationMs)

            val (readHeader, pcm) = WavWriter.readPcm(tmp)
            assertEquals(header, readHeader)
            assertArrayEquals(samples, pcm)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun stereo44k1HeaderAndDataAreWrittenByteForByte() {
        // 44100 Hz / 双声道 / 16bit / 2 帧（4 样本 = 8 字节）：
        // byteRate = 44100*4 = 176400 = 0x2B110 → 10 B1 02 00；riffSize = 36+8 = 44 → 2C。
        val expectedHeader = bytesOf(
            0x52, 0x49, 0x46, 0x46, 0x2C, 0x00, 0x00, 0x00,
            0x57, 0x41, 0x56, 0x45, 0x66, 0x6D, 0x74, 0x20,
            0x10, 0x00, 0x00, 0x00, 0x01, 0x00, 0x02, 0x00,
            0x44, 0xAC, 0x00, 0x00, 0x10, 0xB1, 0x02, 0x00,
            0x04, 0x00, 0x10, 0x00, 0x64, 0x61, 0x74, 0x61,
            0x08, 0x00, 0x00, 0x00,
        )
        // 样本 [1000, -1000, 2000, -2000] 的小端表示。
        val expectedData = bytesOf(0xE8, 0x03, 0x18, 0xFC, 0xD0, 0x07, 0x30, 0xF8)
        val samples = shortArrayOf(1000, -1000, 2000, -2000)
        val tmp = File.createTempFile("bilimind-wav-stereo-", ".wav")
        try {
            WavWriter.write(tmp, samples, 44100, 2)

            val all = tmp.readBytes()
            assertEquals(52, all.size)
            assertArrayEquals(expectedHeader, all.copyOf(44))
            assertArrayEquals(expectedData, all.copyOfRange(44, 52))

            val header = WavWriter.readHeader(tmp)
            assertEquals(44100, header.sampleRate)
            assertEquals(2, header.channelCount)
            assertEquals(4, header.blockAlign)
            assertEquals(2L, header.frameCount)
            assertEquals(8L, header.dataBytes)
            assertEquals(0L, header.durationMs)
            assertArrayEquals(samples, WavWriter.readPcm(tmp).second)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun streamingWriteBackfillsChunkSizesOnFinish() {
        val tmp = File.createTempFile("bilimind-wav-stream-", ".wav")
        try {
            val sink = WavWriter.open(tmp, 16000, 1)

            // open 后先落 44 字节占位头：chunkSize=36、dataSize=0。
            val placeholder = tmp.readBytes()
            assertEquals(44, placeholder.size)
            assertEquals(36L, le32(placeholder, 4))
            assertEquals(0L, le32(placeholder, 40))
            // bytesWritten 统计的是 PCM 数据字节，不含 44 字节头。
            assertEquals(0L, sink.bytesWritten)
            val before = WavWriter.readHeader(tmp)
            assertEquals(44L, before.dataOffset)
            assertEquals(0L, before.dataBytes)

            sink.append(shortArrayOf(1, 2, 3))
            assertEquals(6L, sink.bytesWritten)
            assertEquals(50L, tmp.length())
            assertEquals(0L, sink.durationMs)
            // 未 finish 前，盘上的头仍是占位值。
            assertEquals(0L, le32(tmp.readBytes(), 40))

            sink.append(shortArrayOf(-1, -32768))
            assertEquals(10L, sink.bytesWritten)
            assertEquals(54L, tmp.length())

            sink.finish()
            val after = tmp.readBytes()
            assertEquals(54, after.size)
            // 回填 riffSize = 36 + dataBytes = 46，dataBytes = 10。
            assertEquals(46L, le32(after, 4))
            assertEquals(10L, le32(after, 40))
            assertEquals(10L, sink.bytesWritten)
            assertEquals(0L, sink.durationMs)

            val header = WavWriter.readHeader(tmp)
            assertEquals(10L, header.dataBytes)
            assertEquals(5L, header.frameCount)

            sink.finish() // 幂等
            assertEquals(54L, tmp.length())
            assertEquals(10L, sink.bytesWritten)

            assertThrows(IllegalStateException::class.java) {
                sink.append(shortArrayOf(9))
            }

            sink.close() // finish 之后再 close 也应安全
            assertEquals(54L, tmp.length())
            assertArrayEquals(shortArrayOf(1, 2, 3, -1, -32768), WavWriter.readPcm(tmp).second)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun closeWithoutExplicitFinishBackfillsHeader() {
        val tmp = File.createTempFile("bilimind-wav-close-", ".wav")
        try {
            val sink = WavWriter.open(tmp, 44100, 2)
            try {
                sink.append(shortArrayOf(1000, -1000, 2000, -2000))
                assertEquals(8L, sink.bytesWritten)
            } finally {
                sink.close()
            }

            val bytes = tmp.readBytes()
            assertEquals(52, bytes.size)
            assertEquals(44L, le32(bytes, 4))
            assertEquals(8L, le32(bytes, 40))

            val header = WavWriter.readHeader(tmp)
            assertEquals(44100, header.sampleRate)
            assertEquals(2, header.channelCount)
            assertEquals(2L, header.frameCount)
            assertArrayEquals(shortArrayOf(1000, -1000, 2000, -2000), WavWriter.readPcm(tmp).second)
        } finally {
            tmp.delete()
        }
    }

    /**
     * 手工拼一个非 44 字节头的 WAV（62 字节）：
     * RIFF/WAVE + fmt(16B) + JUNK(5B + 1B pad) + data(4B)；
     * data 体从偏移 58 开始，两个单声道样本 1234、-1234。
     */
    private fun buildWavWithJunk(): ByteArray {
        val fmtBody = u16le(1) + u16le(1) + u32le(8000) + u32le(16000) + u16le(2) + u16le(16)
        val junkChunk = bytesOf(0x4A, 0x55, 0x4E, 0x4B) + u32le(5) + bytesOf(1, 2, 3, 4, 5, 0)
        val dataBody = u16le(1234) + u16le(-1234)
        val body = bytesOf(0x57, 0x41, 0x56, 0x45) + // "WAVE"
            bytesOf(0x66, 0x6D, 0x74, 0x20) + u32le(16) + fmtBody + // "fmt "
            junkChunk +
            bytesOf(0x64, 0x61, 0x74, 0x61) + u32le(4) + dataBody // "data"
        return bytesOf(0x52, 0x49, 0x46, 0x46) + u32le(body.size) + body
    }

    @Test
    fun readHeaderWalksRiffChunksBeyondStandard44ByteLayout() {
        val bytes = buildWavWithJunk()
        assertEquals(62, bytes.size)
        val tmp = File.createTempFile("bilimind-wav-junk-", ".wav")
        try {
            tmp.writeBytes(bytes)

            val header = WavWriter.readHeader(tmp)
            assertEquals(8000, header.sampleRate)
            assertEquals(1, header.channelCount)
            assertEquals(16, header.bitsPerSample)
            assertEquals(58L, header.dataOffset)
            assertEquals(4L, header.dataBytes)
            assertEquals(2L, header.frameCount)
            assertEquals(0L, header.durationMs)

            // 每块 1 帧 → 两个块。
            val blocks = ArrayList<Pair<ShortArray, Int>>()
            WavWriter.forEachPcmBlock(tmp, header, 1) { samples, frames ->
                blocks.add(samples.copyOf(frames * header.channelCount) to frames)
            }
            assertEquals(2, blocks.size)
            assertArrayEquals(shortArrayOf(1234), blocks[0].first)
            assertEquals(1, blocks[0].second)
            assertArrayEquals(shortArrayOf(-1234), blocks[1].first)

            // 一块 10 帧 → 一次性读完 2 帧。
            val whole = ArrayList<ShortArray>()
            WavWriter.forEachPcmBlock(tmp, header, 10) { samples, frames ->
                whole.add(samples.copyOf(frames * header.channelCount))
            }
            assertEquals(1, whole.size)
            assertArrayEquals(shortArrayOf(1234, -1234), whole[0])

            assertArrayEquals(shortArrayOf(1234), WavWriter.readRange(tmp, header, 0L, 1))
            assertArrayEquals(shortArrayOf(-1234), WavWriter.readRange(tmp, header, 1L, 1))
            assertArrayEquals(ShortArray(0), WavWriter.readRange(tmp, header, 5L, 1))

            val (h2, pcm) = WavWriter.readPcm(tmp)
            assertEquals(header, h2)
            assertArrayEquals(shortArrayOf(1234, -1234), pcm)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun readHeaderRejectsNonWavInput() {
        val tmp = File.createTempFile("bilimind-wav-bad-", ".wav")
        try {
            // 少于 12 字节。
            tmp.writeBytes(ByteArray(4))
            val e1 = assertThrows(AppException::class.java) { WavWriter.readHeader(tmp) }
            assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, e1.error.code)

            // 12 字节以上但不是 RIFF/WAVE。
            tmp.writeBytes(ByteArray(44))
            val e2 = assertThrows(AppException::class.java) { WavWriter.readHeader(tmp) }
            assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, e2.error.code)

            // 合法 RIFF/WAVE，但没有 fmt/data 块。
            tmp.writeBytes(bytesOf(0x52, 0x49, 0x46, 0x46) + u32le(4) + bytesOf(0x57, 0x41, 0x56, 0x45))
            val e3 = assertThrows(AppException::class.java) { WavWriter.readHeader(tmp) }
            assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, e3.error.code)
        } finally {
            tmp.delete()
        }
    }
}
