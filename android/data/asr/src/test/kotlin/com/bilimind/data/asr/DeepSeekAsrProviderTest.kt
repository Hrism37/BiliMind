package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AsrEvent
import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.result.AppResult
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端 DeepSeek provider 的纯 JVM 单测。
 *
 * **所有用例都只走会在发请求前失败的路径**（缺 Key、文件不存在、超限、不支持的采样率），
 * 所以不会产生网络请求；真正发成功请求的分支由 `DeepSeekAsrClient` 的集成环境验证。
 *
 * 重点验证：
 * - 时间戳语义只能是 `CHUNK_LEVEL`（空文本/边界非法 → `UNKNOWN`，不伪造时间）；
 * - 裸 PCM 会被套上 44 字节 WAV 头，WAV 则原样透传；
 * - 发送前限制（采样率白名单、120 秒、8 MiB）在 provider 层就拦住。
 */
class DeepSeekAsrProviderTest {

    private val tmpFiles = ArrayList<File>()

    @After
    fun cleanup() {
        for (file in tmpFiles) {
            file.delete()
        }
    }

    // ---------- 元数据 / 就绪 / prepare ----------

    @Test
    fun `provider id 与 displayName 和设置页一致`() {
        val provider = DeepSeekAsrProvider(config = AsrConfig())
        assertEquals("deepseek", provider.id)
        assertEquals("DeepSeek 云端", provider.displayName)
    }

    @Test
    fun `isReady 只看 Key 是否非空`() {
        val noKey = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = ""))
        assertEquals(false, runBlocking { noKey.isReady().first() })

        val withKey = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = "sk-test"))
        assertEquals(true, runBlocking { withKey.isReady().first() })
    }

    @Test
    fun `prepare 缺 Key 时返回认证失败并提示去设置填 Key`() {
        val provider = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = "  "))
        val error = failureOf(runBlocking { provider.prepare() })
        assertEquals(ErrorCode.API_KEY_INVALID, error.code)
        assertEquals(false, error.retryable)
        assertTrue(error.message.contains("设置 → 模型"))
    }

    @Test
    fun `prepare 在有 Key 且端点有效时成功`() {
        val provider = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = "sk-test"))
        val result = runBlocking { provider.prepare() }
        assertTrue(result is AppResult.Success)
    }

    @Test
    fun `prepare 在端点为空时返回配置失败`() {
        val provider = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = "sk-test", cloudEndpoint = ""))
        val error = failureOf(runBlocking { provider.prepare() })
        assertEquals(ErrorCode.UNKNOWN, error.code)
        assertEquals(false, error.retryable)
        assertTrue(error.message.contains("服务地址未配置"))
    }

    // ---------- provider 层发请求前拒绝 ----------

    @Test
    fun `recognize 缺 Key 时在读取文件之前就失败`() {
        val provider = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = ""))
        val chunk = AudioChunk(
            chunkId = "seg_000",
            filePath = File(System.getProperty("java.io.tmpdir"), "bilimind-missing-${System.nanoTime()}.wav").absolutePath,
            startMs = 0L,
            endMs = 1_000L,
            orderIndex = 0,
            sampleRate = 16_000,
        )
        val error = failureOf(runBlocking { provider.recognize(chunk) })
        // 若先读了文件会得到 AUDIO_EXTRACT_FAILED；拿到 API_KEY_INVALID 说明 Key 检查在最前面。
        assertEquals(ErrorCode.API_KEY_INVALID, error.code)
        assertTrue(error.message.contains("设置 → 模型"))
    }

    @Test
    fun `recognize 分块文件不存在时返回音频提取失败`() {
        val provider = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = "sk-test"))
        val chunk = AudioChunk(
            chunkId = "seg_000",
            filePath = File(System.getProperty("java.io.tmpdir"), "bilimind-missing-${System.nanoTime()}.wav").absolutePath,
            startMs = 0L,
            endMs = 1_000L,
            orderIndex = 0,
            sampleRate = 16_000,
        )
        val error = failureOf(runBlocking { provider.recognize(chunk) })
        assertEquals(ErrorCode.AUDIO_EXTRACT_FAILED, error.code)
        assertEquals(false, error.retryable)
    }

    @Test
    fun `recognize 时长超过 120 秒时在读取文件之前拒绝`() {
        val provider = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = "sk-test"))
        val wav = writeTempWav(sampleRate = 16_000, frames = 16_000)
        // 文件只有 1 秒，但 chunk 声明的边界是 120.001 秒：以较严的那个为准拒绝。
        val chunk = chunkFor(wav, startMs = 0L, endMs = 120_001L)
        val error = failureOf(runBlocking { provider.recognize(chunk) })
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, error.code)
        assertTrue(error.message.contains("120"))
    }

    @Test
    fun `recognize 不支持的采样率 WAV 在发请求前拒绝`() {
        val provider = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = "sk-test"))
        val wav = writeTempWav(sampleRate = 11_025, frames = 11_025)
        val chunk = chunkFor(wav, startMs = 0L, endMs = 1_000L, sampleRate = 16_000)
        val error = failureOf(runBlocking { provider.recognize(chunk) })
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, error.code)
        assertTrue(error.message.contains("11025"))
        // 没有落到 401/网络错误，说明请求根本没发出。
        assertEquals(false, error.retryable)
    }

    @Test
    fun `transcribe 缺 Key 时发出 Progress 与 Error 事件`() {
        val provider = DeepSeekAsrProvider(config = AsrConfig(cloudApiKey = ""))
        val wav = writeTempWav(sampleRate = 16_000, frames = 16_000)
        val chunk = chunkFor(wav, startMs = 0L, endMs = 1_000L)
        val events = runBlocking { provider.transcribe(chunk).toList() }

        assertEquals(2, events.size)
        assertTrue(events[0] is AsrEvent.Progress)
        val errorEvent = events[1]
        assertTrue(errorEvent is AsrEvent.Error)
        assertEquals(ErrorCode.API_KEY_INVALID, (errorEvent as AsrEvent.Error).error.code)
    }

    // ---------- prepareCloudAudio：裸 PCM / WAV / 限制 ----------

    @Test
    fun `裸 PCM16 被套上标准 WAV 头并保留原数据`() {
        val pcm = ByteArray(32_000) // 1 秒 16k mono
        val payload = successOf(prepareCloudAudio(pcm, declaredSampleRate = 16_000, declaredDurationMs = 1_000L))
        assertEquals(16_000, payload.sampleRate)
        assertEquals(1_000L, payload.durationMs)
        assertEquals(PCM16_WAV_HEADER_BYTES + pcm.size, payload.wavBytes.size)
        assertTrue(looksLikeRiffWave(payload.wavBytes))
        // 负载部分逐字节相同（偏移 44 起）。
        assertArrayEquals(pcm, payload.wavBytes.copyOfRange(PCM16_WAV_HEADER_BYTES, payload.wavBytes.size))
        val info = when (val parsed = parseWavInfo(payload.wavBytes)) {
            is AppResult.Success -> parsed.data
            is AppResult.Failure -> throw AssertionError("包装后的 WAV 应可解析：${parsed.error.message}")
        }
        assertEquals(16_000, info.sampleRate)
        assertEquals(16, info.bitsPerSample)
        assertEquals(pcm.size, info.dataBytes)
    }

    @Test
    fun `已有 WAV 原样透传不重写头部`() {
        val wav = wrapPcm16AsWav(ByteArray(32_000), 16_000)
        val payload = successOf(prepareCloudAudio(wav, declaredSampleRate = 8_000, declaredDurationMs = 1_000L))
        // WAV 分支以文件头为准（16k），忽略 declaredSampleRate（8k 是错的元数据）。
        assertEquals(16_000, payload.sampleRate)
        assertEquals(1_000L, payload.durationMs)
        assertArrayEquals(wav, payload.wavBytes)
    }

    @Test
    fun `prepareCloudAudio 空字节返回音频提取失败`() {
        val error = failureOf(prepareCloudAudio(ByteArray(0), declaredSampleRate = 16_000, declaredDurationMs = 0L))
        assertEquals(ErrorCode.AUDIO_EXTRACT_FAILED, error.code)
    }

    @Test
    fun `prepareCloudAudio 采样率不在白名单时拒绝`() {
        val rawError = failureOf(prepareCloudAudio(ByteArray(32_000), declaredSampleRate = 11_025, declaredDurationMs = 1_000L))
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, rawError.code)

        val wav = wrapPcm16AsWav(ByteArray(22_050), 11_025)
        val wavError = failureOf(prepareCloudAudio(wav, declaredSampleRate = 16_000, declaredDurationMs = 1_000L))
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, wavError.code)
        assertTrue(wavError.message.contains("11025"))
    }

    @Test
    fun `prepareCloudAudio 真实时长超 120 秒时拒绝`() {
        // 48k 单声道 121 秒 = 11,616,000 字节；但先撞体积上限，所以用 16k 121 秒 = 3,872,000 字节（<8MiB）。
        val wav = wrapPcm16AsWav(ByteArray(16_000 * 2 * 121), 16_000)
        val error = failureOf(prepareCloudAudio(wav, declaredSampleRate = 16_000, declaredDurationMs = 0L))
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, error.code)
        assertTrue(error.message.contains("120"))
    }

    @Test
    fun `prepareCloudAudio 体积超过 8 MiB 时拒绝 即使时长不到 120 秒`() {
        // 48k 立体声：192,000 B/s，44 秒即 8,448,000 字节 > 8 MiB，但时长只有 44 秒。
        val dataBytes = 8_448_000
        val wav = wrapPcm16AsWav(ByteArray(dataBytes), 48_000, channelCount = 2)
        val error = failureOf(prepareCloudAudio(wav, declaredSampleRate = 48_000, declaredDurationMs = 44_000L))
        assertEquals(ErrorCode.CONTEXT_OVERFLOW, error.code)
        assertTrue(error.message.contains("8"))
    }

    @Test
    fun `prepareCloudAudio 对非 PCM 或非 16 bit 的 WAV 拒绝`() {
        val pcmWav = wrapPcm16AsWav(ByteArray(32_000), 16_000)
        // fmt 块里 audioFormat 在偏移 12+8+0 = 20。
        val nonPcm = pcmWav.copyOf()
        writeLe16(nonPcm, 20, 3)
        val formatError = failureOf(prepareCloudAudio(nonPcm, declaredSampleRate = 16_000, declaredDurationMs = 1_000L))
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, formatError.code)
        assertTrue(formatError.message.contains("PCM"))

        // bitsPerSample 在偏移 12+8+14 = 34。
        val non16Bit = pcmWav.copyOf()
        writeLe16(non16Bit, 34, 8)
        val bitsError = failureOf(prepareCloudAudio(non16Bit, declaredSampleRate = 16_000, declaredDurationMs = 1_000L))
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, bitsError.code)
        assertTrue(bitsError.message.contains("16 位"))
    }

    @Test
    fun `prepareCloudAudio 取计算时长与声明时长的较大值`() {
        // 文件只有 0.5 秒（16,000 字节 PCM），chunk 声明 10 秒 → 以 10 秒为准。
        val wav = wrapPcm16AsWav(ByteArray(16_000), 16_000)
        val payload = successOf(prepareCloudAudio(wav, declaredSampleRate = 16_000, declaredDurationMs = 10_000L))
        assertEquals(10_000L, payload.durationMs)

        // 反过来：文件 2 秒，chunk 声明 0 → 以计算出的 2 秒为准（不会小看真实音频）。
        val wav2 = wrapPcm16AsWav(ByteArray(64_000), 16_000)
        val payload2 = successOf(prepareCloudAudio(wav2, declaredSampleRate = 16_000, declaredDurationMs = 0L))
        assertEquals(2_000L, payload2.durationMs)
    }

    // ---------- mapDeepSeekResultToTranscription：CHUNK_LEVEL 语义 ----------

    @Test
    fun `有文本且 chunk 边界有效时结果为 CHUNK_LEVEL 并使用真实 chunk 边界`() {
        val result = DeepSeekAsrResult(requestId = "req-1", text = " 你好，世界 ", durationMs = 4_321L)
        val chunk = chunkFor(writeTempWav(16_000), startMs = 1_000L, endMs = 2_000L)
        val transcription = mapDeepSeekResultToTranscription(result, chunk)

        assertEquals("你好，世界", transcription.text)
        assertEquals(TimestampType.CHUNK_LEVEL, transcription.timestampType)
        assertEquals(1, transcription.segments.size)
        val segment = transcription.segments[0]
        assertEquals("你好，世界", segment.text)
        assertEquals(1_000L, segment.startMs)
        assertEquals(2_000L, segment.endMs)
        assertEquals(TimestampType.CHUNK_LEVEL, segment.timestampType)
        assertEquals("req-1", transcription.requestId)
        assertEquals(4_321L, transcription.durationMs)
    }

    @Test
    fun `空文本结果标 UNKNOWN 且没有任何段`() {
        val result = DeepSeekAsrResult(requestId = "req-2", text = "   \n ", durationMs = 1_000L)
        val chunk = chunkFor(writeTempWav(16_000), startMs = 1_000L, endMs = 2_000L)
        val transcription = mapDeepSeekResultToTranscription(result, chunk)

        assertEquals("", transcription.text)
        assertEquals(TimestampType.UNKNOWN, transcription.timestampType)
        assertTrue(transcription.segments.isEmpty())
        assertEquals("req-2", transcription.requestId)
        assertEquals(1_000L, transcription.durationMs)
    }

    @Test
    fun `chunk 边界非法时不伪造时间 段标 UNKNOWN 且时间为 null`() {
        val result = DeepSeekAsrResult(requestId = "req-3", text = "文本", durationMs = 1_000L)
        val chunk = chunkFor(writeTempWav(16_000), startMs = 5_000L, endMs = 4_000L)
        val transcription = mapDeepSeekResultToTranscription(result, chunk)

        assertEquals("文本", transcription.text)
        assertEquals(TimestampType.UNKNOWN, transcription.timestampType)
        assertEquals(1, transcription.segments.size)
        val segment = transcription.segments[0]
        assertNull(segment.startMs)
        assertNull(segment.endMs)
        assertEquals(TimestampType.UNKNOWN, segment.timestampType)
    }

    @Test
    fun `零长度 chunk 边界仍视为合法 标 CHUNK_LEVEL`() {
        val result = DeepSeekAsrResult(requestId = null, text = "嗯", durationMs = null)
        val chunk = chunkFor(writeTempWav(16_000), startMs = 1_000L, endMs = 1_000L)
        val transcription = mapDeepSeekResultToTranscription(result, chunk)

        assertEquals(TimestampType.CHUNK_LEVEL, transcription.timestampType)
        val segment = transcription.segments[0]
        assertEquals(1_000L, segment.startMs)
        assertEquals(1_000L, segment.endMs)
        assertEquals(TimestampType.CHUNK_LEVEL, segment.timestampType)
        assertNull(transcription.requestId)
        assertNull(transcription.durationMs)
    }

    // ---------- helpers ----------

    private fun writeTempWav(sampleRate: Int, frames: Int = 16_000): File {
        val file = File.createTempFile("asr_deepseek_test_", ".wav")
        file.writeBytes(wrapPcm16AsWav(ByteArray(frames * 2), sampleRate))
        tmpFiles.add(file)
        return file
    }

    private fun chunkFor(
        file: File,
        startMs: Long,
        endMs: Long,
        sampleRate: Int = 16_000,
    ): AudioChunk = AudioChunk(
        chunkId = "seg_000",
        filePath = file.absolutePath,
        startMs = startMs,
        endMs = endMs,
        orderIndex = 0,
        sampleRate = sampleRate,
    )

    private fun writeLe16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun successOf(result: AppResult<CloudAudioPayload>): CloudAudioPayload = when (result) {
        is AppResult.Success -> result.data
        is AppResult.Failure -> throw AssertionError("期望成功，实际失败：${result.error.code} ${result.error.message}")
    }

    private fun failureOf(result: AppResult<*>): AppError = when (result) {
        is AppResult.Failure -> result.error
        is AppResult.Success -> throw AssertionError("期望失败，实际成功")
    }
}
