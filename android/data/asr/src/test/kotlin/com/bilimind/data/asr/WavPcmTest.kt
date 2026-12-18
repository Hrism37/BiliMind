package com.bilimind.data.asr

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.result.AppResult
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WAV 头解析 / 包装 / 解码的纯 JVM 单测。
 *
 * 重点覆盖两个真实坑：
 * 1. WAV 不一定是 44 字节头（`fmt ` 与 `data` 之间可能有 `JUNK` 等块），必须按块遍历；
 * 2. PCM16 的小端字节序转 float 的符号与缩放（-32768 → -1.0，32767 → 约 1.0）。
 */
class WavPcmTest {

    @Test
    fun `RIFF 魔数识别不看扩展名`() {
        val wav = wrapPcm16AsWav(ByteArray(1_000), 16_000)
        assertTrue(looksLikeRiffWave(wav))
        assertFalse(looksLikeRiffWave(ByteArray(16)))
        assertFalse(looksLikeRiffWave("RIFF1234AVI ".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun `包装后的 WAV 头字段可被解析回原值`() {
        val pcm = ByteArray(32_000) // 1 秒 16k mono PCM16
        val wav = wrapPcm16AsWav(pcm, 16_000)
        assertEquals(PCM16_WAV_HEADER_BYTES + pcm.size, wav.size)

        val parsed = parseWavInfo(wav)
        assertTrue(parsed is AppResult.Success)
        val info = when (parsed) {
            is AppResult.Success -> parsed.data
            is AppResult.Failure -> throw AssertionError("解析失败：${parsed.error.message}")
        }
        assertEquals(1, info.audioFormat)
        assertEquals(16_000, info.sampleRate)
        assertEquals(1, info.channelCount)
        assertEquals(16, info.bitsPerSample)
        assertEquals(PCM16_WAV_HEADER_BYTES, info.dataOffset)
        assertEquals(pcm.size, info.dataBytes)
    }

    @Test
    fun `缺失 fmt 或 data 块时返回明确的格式失败`() {
        // 只有 RIFF/WAVE 魔数、没有块内容。
        val bare = "RIFF\u0000\u0000\u0000\u0000WAVE".toByteArray(Charsets.ISO_8859_1)
        val error = (parseWavInfo(bare) as? AppResult.Failure)?.error
        assertNotNull(error)
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, error?.code)

        val nonWav = (parseWavInfo("hello world, not a wav".toByteArray()) as? AppResult.Failure)?.error
        assertNotNull(nonWav)
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, nonWav?.code)
    }

    @Test
    fun `fmt 与 data 之间夹着 JUNK 块时 dataOffset 不是 44`() {
        val pcm = ByteArray(32_000)
        val base = wrapPcm16AsWav(pcm, 16_000)
        // 标准 44 字节头：0..35 是 RIFF+fmt，36..43 是 data 头。
        // 在 fmt 与 data 之间插入一个 16 字节的 JUNK 块（8 字节头 + 8 字节负载）。
        val junkChunk = "JUNK".toByteArray(Charsets.US_ASCII) + ByteArray(4) + ByteArray(8)
        val withJunk = base.copyOfRange(0, 36) + junkChunk + base.copyOfRange(36, base.size)

        val info = when (val parsed = parseWavInfo(withJunk)) {
            is AppResult.Success -> parsed.data
            is AppResult.Failure -> throw AssertionError("解析失败：${parsed.error.message}")
        }
        // data 块头本身占 8 字节，所以 data 起点 = 36 + 16 + 8 = 60，而不是 44。
        assertEquals(36 + junkChunk.size + 8, info.dataOffset)
        assertEquals(pcm.size, info.dataBytes)

        // 解码仍应拿到完整 PCM：若写死 44 会把 JUNK 当样本读。
        val decoded = when (val result = decodeWavPcm16ToMonoFloat(withJunk)) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> throw AssertionError("解码失败：${result.error.message}")
        }
        assertEquals(pcm.size / 2, decoded.samples.size)
    }

    @Test
    fun `PCM16 小端字节解码为正确的 float 样本`() {
        val shorts = shortArrayOf(0, 16_384, -32_768, 32_767)
        val pcm = pcm16Bytes(shorts)
        val wav = wrapPcm16AsWav(pcm, 16_000)

        val decoded = when (val result = decodeWavPcm16ToMonoFloat(wav)) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> throw AssertionError("解码失败：${result.error.message}")
        }
        assertEquals(4, decoded.samples.size)
        assertEquals(16_000, decoded.sampleRate)
        assertEquals(1, decoded.channelCount)
        assertEquals(0f, decoded.samples[0], 0.0001f)
        assertEquals(0.5f, decoded.samples[1], 0.0001f)
        assertEquals(-1.0f, decoded.samples[2], 0.0001f)
        // 32767/32768 接近 1.0 但不是 1.0。
        assertTrue(abs(decoded.samples[3] - 32_767f / 32_768f) < 0.0001f)
    }

    @Test
    fun `双声道 WAV 解码时左右声道取平均`() {
        // 帧 1：L=0, R=32767（约 1.0）→ 平均约 0.5；帧 2：L=-32768, R=0 → 平均 -0.5。
        val pcm = pcm16Bytes(shortArrayOf(0, 32_767, -32_768, 0))
        val wav = wrapPcm16AsWav(pcm, 16_000, channelCount = 2)

        val decoded = when (val result = decodeWavPcm16ToMonoFloat(wav)) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> throw AssertionError("解码失败：${result.error.message}")
        }
        assertEquals(2, decoded.samples.size)
        assertEquals(2, decoded.channelCount)
        assertEquals(0.5f, decoded.samples[0], 0.001f)
        assertEquals(-0.5f, decoded.samples[1], 0.001f)
    }

    @Test
    fun `1 秒 16k 单声道 WAV 解码时长为 1000 毫秒`() {
        val wav = wrapPcm16AsWav(ByteArray(32_000), 16_000)
        val decoded = when (val result = decodeWavPcm16ToMonoFloat(wav)) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> throw AssertionError("解码失败：${result.error.message}")
        }
        assertEquals(1_000L, decoded.durationMs)
        assertEquals(16_000, decoded.samples.size)
    }

    @Test
    fun `非 16 bit 的 WAV 解码被拒绝`() {
        // 手工构造 8 bit 的 fmt 字段：把 44 字节头里的 bitsPerSample 改成 8。
        val base = wrapPcm16AsWav(ByteArray(100), 16_000)
        val modified = base.copyOf()
        val bitsOffset = 12 + 8 + 14 // RIFF(12) + chunk 头(8) + fmt 块内 bits 偏移(14)
        writeLe16(modified, bitsOffset, 8)
        val error = (decodeWavPcm16ToMonoFloat(modified) as? AppResult.Failure)?.error
        assertNotNull(error)
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, error?.code)
    }

    @Test
    fun `PCM16 时长换算含零值与非法参数兜底`() {
        assertEquals(1_000L, pcm16DurationMs(32_000L, 16_000, 1))
        assertEquals(1_000L, pcm16DurationMs(64_000L, 16_000, 2))
        assertEquals(0L, pcm16DurationMs(0L, 16_000, 1))
        assertEquals(0L, pcm16DurationMs(32_000L, 0, 1))
        assertEquals(0L, pcm16DurationMs(32_000L, 16_000, 0))
    }

    @Test
    fun `空 PCM 包装成合法 WAV 且解码返回空样本`() {
        val wav = wrapPcm16AsWav(ByteArray(0), 16_000)
        assertEquals(PCM16_WAV_HEADER_BYTES, wav.size)
        val decoded = when (val result = decodeWavPcm16ToMonoFloat(wav)) {
            is AppResult.Success -> result.data
            is AppResult.Failure -> throw AssertionError("解码失败：${result.error.message}")
        }
        assertEquals(0, decoded.samples.size)
        assertEquals(0L, decoded.durationMs)
    }

    @Test
    fun `头部字节数组可被逐字节核对`() {
        val header = buildPcm16WavHeader(16_000, 1, 32_000L)
        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(header, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        // riffSize = 36 + dataBytes = 32,036。
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + 32_000, buffer.getInt(4))
        assertEquals(16_000, buffer.getInt(24)) // fmt 块内 sampleRate
        assertEquals(32_000, buffer.getInt(40)) // data 块大小
        val expected = byteArrayOf(
            'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
        )
        assertArrayEquals(expected, header.copyOfRange(0, 4))
    }

    // ---------- helpers ----------

    private fun pcm16Bytes(shorts: ShortArray): ByteArray {
        val out = ByteArray(shorts.size * 2)
        for (i in shorts.indices) {
            val v = shorts[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun writeLe16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }
}
