package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AsrEvent
import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.result.AppResult
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地 SenseVoice provider 的纯 JVM 单测（用 Fake bridge，不加载 native 库）。
 *
 * 覆盖点：
 * - 组件缺失 / 低内存 / 超 30 秒 的前置拒绝（不调用 load/transcribe）；
 * - 句子级时间语义映射（SENTENCE_LEVEL、UNKNOWN 不伪造时间）；
 * - `transcribe` 事件流顺序；
 * - 16 kHz 校验。
 */
class SenseVoiceProviderTest {

    private val tmpFiles = ArrayList<File>()

    @After
    fun cleanup() {
        for (file in tmpFiles) {
            file.delete()
        }
    }

    // ---------- 元数据与就绪 ----------

    @Test
    fun `provider id 与 displayName 和设置页一致`() {
        val provider = SenseVoiceProvider(bridge = FakeSenseVoiceBridge())
        assertEquals("sensevoice_local", provider.id)
        assertEquals("本地 SenseVoice", provider.displayName)
    }

    @Test
    fun `isReady 反映 bridge 就绪状态`() {
        val bridge = FakeSenseVoiceBridge(ready = false)
        val provider = SenseVoiceProvider(bridge = bridge)
        assertEquals(false, runBlocking { provider.isReady().first() })
        bridge.ready = true
        assertEquals(true, runBlocking { provider.isReady().first() })
    }

    @Test
    fun `bridge 为 null 时 isReady 为 false 且 prepare 返回未集成失败`() {
        val provider = SenseVoiceProvider(bridge = null)
        assertEquals(false, runBlocking { provider.isReady().first() })
        val error = failureOf(runBlocking { provider.prepare() })
        assertEquals(ErrorCode.ASR_MODEL_LOAD_FAILED, error.code)
        assertTrue(error.message.contains("未集成"))
        assertEquals(false, error.retryable)
        assertEquals("SenseVoiceBridge=null", error.detail)
    }

    @Test
    fun `低内存配置下直接调用本地 provider 明确失败且不加载模型`() {
        val bridge = FakeSenseVoiceBridge()
        val provider = SenseVoiceProvider(
            config = AsrConfig(isLowRamDevice = true, memoryClassMb = 512),
            bridge = bridge,
        )
        val error = failureOf(runBlocking { provider.prepare() })
        assertEquals(ErrorCode.ASR_OOM, error.code)
        assertEquals(false, error.retryable)
        assertTrue(error.message.contains("内存不足"))
        assertEquals(0, bridge.loadCalls)
    }

    // ---------- 前置拒绝 ----------

    @Test
    fun `超过 30 秒的分块在加载模型和推理之前被拒绝`() {
        val bridge = FakeSenseVoiceBridge()
        val provider = SenseVoiceProvider(bridge = bridge)
        val chunk = chunkFor(writeWav(16_000), startMs = 0L, endMs = 30_001L)
        val error = failureOf(runBlocking { provider.recognize(chunk) })
        assertEquals(false, error.retryable)
        assertTrue(error.message.contains("30 秒"))
        assertEquals(0, bridge.loadCalls)
        assertEquals(0, bridge.transcribeCalls)
    }

    @Test
    fun `恰好 30 秒的分块不会被时长守卫拒绝`() {
        assertNull(validateLocalChunkDuration(30_000L))
        val error = validateLocalChunkDuration(30_001L)
        assertNotNull(error)
        assertTrue(error?.message.orEmpty().contains("30 秒"))
    }

    @Test
    fun `8k 采样率音频被拒绝且不调用 bridge 推理`() {
        val bridge = FakeSenseVoiceBridge(spans = listOf(SentenceSpan(0, 500, "不该出现")))
        val provider = SenseVoiceProvider(bridge = bridge)
        // chunk 声称 16k，但 WAV 实际是 8k：必须以文件头为准拒绝。
        val chunk = chunkFor(writeWav(sampleRate = 8_000, frames = 16_000), startMs = 0L, endMs = 2_000L)
        val error = failureOf(runBlocking { provider.recognize(chunk) })
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, error.code)
        assertTrue(error.message.contains("16 kHz"))
        assertEquals(0, bridge.transcribeCalls)
    }

    @Test
    fun `分块文件不存在时返回音频提取失败`() {
        val bridge = FakeSenseVoiceBridge()
        val provider = SenseVoiceProvider(bridge = bridge)
        val chunk = AudioChunk(
            chunkId = "seg_000",
            filePath = File(System.getProperty("java.io.tmpdir"), "bilimind-does-not-exist-${System.nanoTime()}.wav").absolutePath,
            startMs = 0L,
            endMs = 1_000L,
            orderIndex = 0,
            sampleRate = 16_000,
        )
        val error = failureOf(runBlocking { provider.recognize(chunk) })
        assertEquals(ErrorCode.AUDIO_EXTRACT_FAILED, error.code)
        assertEquals(0, bridge.transcribeCalls)
    }

    // ---------- 成功路径与时间语义 ----------

    @Test
    fun `recognize 把句子映射为 SENTENCE_LEVEL 并传入偏移和真实样本`() {
        val bridge = FakeSenseVoiceBridge(
            spans = listOf(
                SentenceSpan(startMs = 5_000L, endMs = 5_600L, text = "第一句"),
                SentenceSpan(startMs = 5_600L, endMs = 6_100L, text = "第二句"),
            )
        )
        val provider = SenseVoiceProvider(bridge = bridge)
        val chunk = chunkFor(writeWav(16_000), startMs = 5_000L, endMs = 6_000L)
        val transcription = successOf(runBlocking { provider.recognize(chunk) })

        assertEquals("第一句\n第二句", transcription.text)
        assertEquals(TimestampType.SENTENCE_LEVEL, transcription.timestampType)
        assertEquals(2, transcription.segments.size)
        assertEquals(5_000L, transcription.segments[0].startMs)
        assertEquals(5_600L, transcription.segments[0].endMs)
        assertEquals(TimestampType.SENTENCE_LEVEL, transcription.segments[0].timestampType)
        assertEquals(5_600L, transcription.segments[1].startMs)
        assertEquals(6_100L, transcription.segments[1].endMs)
        assertEquals(TimestampType.SENTENCE_LEVEL, transcription.segments[1].timestampType)

        // bridge 收到全局偏移与解码后的 16000 个样本。
        assertEquals(1, bridge.loadCalls)
        assertEquals(1, bridge.transcribeCalls)
        assertEquals(5_000L, bridge.lastOffsetMs)
        assertEquals(16_000, bridge.lastSampleCount)
        assertFalse(bridge.lastSamplesEmpty)
    }

    @Test
    fun `空句子列表返回空文本 UNKNOWN 且不产生伪造时间`() {
        val bridge = FakeSenseVoiceBridge(spans = emptyList())
        val provider = SenseVoiceProvider(bridge = bridge)
        val chunk = chunkFor(writeWav(16_000), startMs = 2_000L, endMs = 3_000L)
        val transcription = successOf(runBlocking { provider.recognize(chunk) })

        assertEquals("", transcription.text)
        assertEquals(TimestampType.UNKNOWN, transcription.timestampType)
        assertTrue(transcription.segments.isEmpty())
    }

    @Test
    fun `bridge 加载失败时 prepare 与 recognize 都失败且不推理`() {
        val bridge = FakeSenseVoiceBridge(
            loadResult = AppResult.Failure(
                AppError(
                    code = ErrorCode.ASR_MODEL_MISSING,
                    message = "本地语音模型文件缺失",
                    detail = "missing model.int8.onnx",
                    retryable = false,
                )
            )
        )
        val provider = SenseVoiceProvider(bridge = bridge)
        val prepareError = failureOf(runBlocking { provider.prepare() })
        assertEquals(ErrorCode.ASR_MODEL_MISSING, prepareError.code)
        assertEquals("missing model.int8.onnx", prepareError.detail)

        val chunk = chunkFor(writeWav(16_000), startMs = 0L, endMs = 1_000L)
        val recognizeError = failureOf(runBlocking { provider.recognize(chunk) })
        assertEquals(ErrorCode.ASR_MODEL_MISSING, recognizeError.code)
        assertEquals(0, bridge.transcribeCalls)
    }

    @Test
    fun `bridge 推理失败原样透传为 Failure`() {
        val bridge = FakeSenseVoiceBridge(
            transcribeError = AppError(
                code = ErrorCode.ASR_TIMEOUT,
                message = "本地语音识别超时",
                detail = "native timeout",
                retryable = true,
            )
        )
        val provider = SenseVoiceProvider(bridge = bridge)
        val chunk = chunkFor(writeWav(16_000), startMs = 0L, endMs = 1_000L)
        val error = failureOf(runBlocking { provider.recognize(chunk) })
        assertEquals(ErrorCode.ASR_TIMEOUT, error.code)
        assertEquals("本地语音识别超时", error.message)
        assertEquals(true, error.retryable)
    }

    // ---------- transcribe 事件流 ----------

    @Test
    fun `transcribe 事件流顺序为 Progress0 Progress1 Text 且 Text 标 SENTENCE_LEVEL`() {
        val bridge = FakeSenseVoiceBridge(
            spans = listOf(
                SentenceSpan(startMs = 0L, endMs = 1_000L, text = "第一句"),
                SentenceSpan(startMs = 1_000L, endMs = 1_500L, text = "第二句"),
            )
        )
        val provider = SenseVoiceProvider(bridge = bridge)
        val chunk = chunkFor(writeWav(16_000), startMs = 0L, endMs = 1_000L)
        val events = runBlocking { provider.transcribe(chunk).toList() }

        assertEquals(3, events.size)
        val first = events[0]
        assertTrue(first is AsrEvent.Progress)
        assertEquals(0f, (first as AsrEvent.Progress).fraction, 0.0001f)
        val second = events[1]
        assertTrue(second is AsrEvent.Progress)
        assertEquals(1f, (second as AsrEvent.Progress).fraction, 0.0001f)
        val third = events[2]
        assertTrue(third is AsrEvent.Text)
        val textEvent = third as AsrEvent.Text
        assertEquals("第一句\n第二句", textEvent.text)
        assertEquals(TimestampType.SENTENCE_LEVEL, textEvent.timestampType)
    }

    @Test
    fun `transcribe 在组件缺失时发出 Progress 与 Error 事件`() {
        val provider = SenseVoiceProvider(bridge = null)
        val chunk = chunkFor(writeWav(16_000), startMs = 0L, endMs = 1_000L)
        val events = runBlocking { provider.transcribe(chunk).toList() }

        assertEquals(2, events.size)
        assertTrue(events[0] is AsrEvent.Progress)
        val errorEvent = events[1]
        assertTrue(errorEvent is AsrEvent.Error)
        assertEquals(ErrorCode.ASR_MODEL_LOAD_FAILED, (errorEvent as AsrEvent.Error).error.code)
    }

    // ---------- mapSenseVoiceSpans 纯函数 ----------

    @Test
    fun `有效时间句子标 SENTENCE_LEVEL 空白句被丢弃`() {
        val transcription = mapSenseVoiceSpans(
            listOf(
                SentenceSpan(startMs = 0L, endMs = 400L, text = "  "),
                SentenceSpan(startMs = 400L, endMs = 900L, text = " 你好 "),
                SentenceSpan(startMs = 900L, endMs = 900L, text = "嗯"),
            )
        )
        assertEquals("你好\n嗯", transcription.text)
        assertEquals(TimestampType.SENTENCE_LEVEL, transcription.timestampType)
        assertEquals(2, transcription.segments.size)
        assertEquals("你好", transcription.segments[0].text)
        assertEquals(400L, transcription.segments[0].startMs)
        assertEquals(900L, transcription.segments[0].endMs)
        assertEquals(900L, transcription.segments[1].startMs)
        assertEquals(900L, transcription.segments[1].endMs)
        // 零长度句子（start == end）是合法的真实时间，不视为无效。
        assertEquals(TimestampType.SENTENCE_LEVEL, transcription.segments[1].timestampType)
    }

    @Test
    fun `无效时间不产生伪造时间 整体降级 UNKNOWN`() {
        val transcription = mapSenseVoiceSpans(
            listOf(
                SentenceSpan(startMs = -1L, endMs = 100L, text = "甲"),
                SentenceSpan(startMs = 200L, endMs = 100L, text = "乙"),
            )
        )
        assertEquals("甲\n乙", transcription.text)
        assertEquals(TimestampType.UNKNOWN, transcription.timestampType)
        assertEquals(2, transcription.segments.size)
        for (segment in transcription.segments) {
            assertNull(segment.startMs)
            assertNull(segment.endMs)
            assertEquals(TimestampType.UNKNOWN, segment.timestampType)
        }
    }

    @Test
    fun `部分句子时间无效时有效段保留真实时间 整体标 UNKNOWN`() {
        val transcription = mapSenseVoiceSpans(
            listOf(
                SentenceSpan(startMs = 1_000L, endMs = 2_000L, text = "有时间的句子"),
                SentenceSpan(startMs = -5L, endMs = 3_000L, text = "无时间的句子"),
            )
        )
        assertEquals(TimestampType.UNKNOWN, transcription.timestampType)
        assertEquals(2, transcription.segments.size)
        val valid = transcription.segments[0]
        assertEquals(TimestampType.SENTENCE_LEVEL, valid.timestampType)
        assertEquals(1_000L, valid.startMs)
        assertEquals(2_000L, valid.endMs)
        val invalid = transcription.segments[1]
        assertEquals(TimestampType.UNKNOWN, invalid.timestampType)
        assertNull(invalid.startMs)
        assertNull(invalid.endMs)
    }

    @Test
    fun `空 span 列表返回空文本 UNKNOWN 且无段`() {
        val transcription = mapSenseVoiceSpans(emptyList())
        assertEquals("", transcription.text)
        assertEquals(TimestampType.UNKNOWN, transcription.timestampType)
        assertTrue(transcription.segments.isEmpty())
    }

    @Test
    fun `全部空白文本的 span 列表同样返回空结果`() {
        val transcription = mapSenseVoiceSpans(
            listOf(
                SentenceSpan(startMs = 0L, endMs = 100L, text = "   "),
                SentenceSpan(startMs = 100L, endMs = 200L, text = "\n\t"),
            )
        )
        assertEquals("", transcription.text)
        assertEquals(TimestampType.UNKNOWN, transcription.timestampType)
        assertTrue(transcription.segments.isEmpty())
    }

    // ---------- helpers ----------

    private fun writeWav(sampleRate: Int, frames: Int = 16_000): File {
        val file = File.createTempFile("asr_sensevoice_test_", ".wav")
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

    private fun successOf(result: AppResult<AsrTranscription>): AsrTranscription = when (result) {
        is AppResult.Success -> result.data
        is AppResult.Failure -> throw AssertionError("期望成功，实际失败：${result.error.code} ${result.error.message}")
    }

    private fun failureOf(result: AppResult<*>): AppError = when (result) {
        is AppResult.Failure -> result.error
        is AppResult.Success -> throw AssertionError("期望失败，实际成功")
    }

    /** 测试用 SenseVoiceBridge：记录调用、可配置返回，不触碰 native 库。 */
    private class FakeSenseVoiceBridge(
        var ready: Boolean = true,
        var loadResult: AppResult<Unit> = AppResult.Success(Unit),
        var spans: List<SentenceSpan> = emptyList(),
        var transcribeError: AppError? = null,
        var reason: String? = null,
    ) : SenseVoiceBridge {

        var loadCalls: Int = 0
        var transcribeCalls: Int = 0
        var lastOffsetMs: Long = Long.MIN_VALUE
        var lastSampleCount: Int = -1
        var lastSamplesEmpty: Boolean = true

        override fun load(config: AsrConfig): AppResult<Unit> {
            loadCalls++
            return when (val result = loadResult) {
                is AppResult.Success -> {
                    ready = true
                    result
                }
                is AppResult.Failure -> {
                    ready = false
                    result
                }
            }
        }

        override fun isReady(): Boolean = ready

        override fun transcribe(samples: FloatArray, offsetMs: Long): AppResult<List<SentenceSpan>> {
            transcribeCalls++
            lastOffsetMs = offsetMs
            lastSampleCount = samples.size
            lastSamplesEmpty = samples.isEmpty()
            val error = transcribeError
            if (error != null) return AppResult.Failure(error)
            return AppResult.Success(spans)
        }

        override fun release() {
            ready = false
        }

        override fun unavailableReason(): String? = reason
    }
}
