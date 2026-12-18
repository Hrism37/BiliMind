package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AsrEvent
import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.result.AppResult
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * 本地 SenseVoice 的 `AsrProvider` 实现。
 *
 * ## 为什么时间戳是 SENTENCE_LEVEL 而不是 CHUNK_LEVEL
 * SenseVoice 直出的是 token 级时间戳（60 ms 粒度）；[SenseVoiceBridge.transcribe]
 * 已经用 [senseVoiceTokensToTimedTokens] + [mergeTokensToSentences] 把它合成为带起止时间的
 * [SentenceSpan]。句子边界来自真实 token 时间，不是音频分块边界，所以按 `SENTENCE_LEVEL`
 * 暴露。`CHUNK_LEVEL` 是云端 DeepSeek 的处境（它只返回整段文本），两者不能混标。
 *
 * ## 为什么接受可空的 bridge
 * 本地推理依赖 GitHub Release 里的 sherpa-onnx AAR；没有集成 AAR 时
 * `SenseVoiceBridgeReflective` 仍然存在但会加载失败。工厂在 `bridge == null` 时
 * 仍返回本 provider，由 `prepare`/`recognize` 给出明确的「本地 ASR 组件未集成」Failure，
 * 而不是静默切云端——静默切换会让用户以为选中的本地引擎在工作，账单一出来才发现是云端。
 *
 * ## 音频输入
 * `AudioChunk.filePath` 指向 `:data:media` 切分出的 16 kHz mono 16 bit WAV；
 * 本类读取文件、解码为 [-1, 1] 的 float 样本后交给 bridge（不需要中间临时文件）。
 *
 * @param config ASR 配置（模型路径、内存判定、语言、线程数）。
 * @param bridge 推理桥接；默认 null（装配层应传 `SenseVoiceBridgeReflective()`）。
 * @param ioDispatcher 文件读取与推理所在调度器；单测可换成确定性调度器。
 */
class SenseVoiceProvider(
    private val config: AsrConfig = AsrConfig(),
    private val bridge: SenseVoiceBridge? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DetailedAsrProvider {

    override val id: String get() = PROVIDER_ID

    override val displayName: String get() = DISPLAY_NAME

    /** 冷流：每次收集时读取一次 bridge 的当前就绪状态（模型加载是异步完成的）。 */
    override fun isReady(): Flow<Boolean> = flow {
        val currentBridge = bridge
        emit(currentBridge != null && currentBridge.isReady())
    }

    /**
     * 加载本地模型。
     *
     * 前置守卫：bridge 未集成 → 明确 Failure；设备被判定为内存不足 → `ASR_OOM`。
     * 两步都在调用 bridge 之前，避免在低内存机型上真的把 228 MB 模型拉进 native heap。
     */
    override suspend fun prepare(): AppResult<Unit> = withContext(ioDispatcher) {
        val currentBridge = bridge
        if (currentBridge == null) return@withContext AppResult.Failure(bridgeNotIntegratedError())
        if (config.localAsrDisabled) {
            return@withContext AppResult.Failure(localAsrDisabledByMemoryError(config))
        }
        val loaded: AppResult<Unit> = try {
            currentBridge.load(config)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppResult.Failure(
                AppError(
                    code = ErrorCode.ASR_MODEL_LOAD_FAILED,
                    message = "本地语音模型加载失败",
                    detail = e::class.java.simpleName,
                    retryable = true,
                    cause = e,
                )
            )
        }
        when (loaded) {
            is AppResult.Failure -> AppResult.Failure(loaded.error)
            is AppResult.Success -> {
                if (currentBridge.isReady()) {
                    AppResult.Success(Unit)
                } else {
                    AppResult.Failure(
                        AppError(
                            code = ErrorCode.ASR_MODEL_LOAD_FAILED,
                            message = "本地语音模型加载后仍未就绪",
                            detail = currentBridge.unavailableReason() ?: "bridge.isReady() == false",
                            retryable = true,
                        )
                    )
                }
            }
        }
    }

    /**
     * 标准事件流：`Progress(0) → [Progress(1)] → Text 或 Error`。
     *
     * 事件流本身不携带分段（这是 `AsrEvent.Text` 契约的限制），需要句级时间时
     * 请通过 [recognize] 取 [AsrTranscription]。
     */
    override fun transcribe(chunk: AudioChunk): Flow<AsrEvent> = flow {
        emit(AsrEvent.Progress(0f))
        when (val result = recognize(chunk)) {
            is AppResult.Failure -> emit(AsrEvent.Error(result.error))
            is AppResult.Success -> {
                emit(AsrEvent.Progress(1f))
                val transcription = result.data
                if (transcription.text.isNotBlank()) {
                    emit(AsrEvent.Text(transcription.text, transcription.timestampType))
                }
            }
        }
    }.flowOn(ioDispatcher)

    /**
     * 识别一个分块，返回带句子级时间的结果。
     *
     * 顺序很关键：
     * 1. 先查组件/内存/分块时长（>30 秒直接拒绝，不读文件、不调用模型）；
     * 2. 再加载模型（幂等）并确认 `isReady()`；
     * 3. 读 WAV → 解码 float → 校验 16 kHz（bridge 只认 16 kHz）；
     * 4. 用解码后的真实时长再校验一次 30 秒上限（防止 chunk 元数据失真）；
     * 5. 调 bridge 识别，把 [SentenceSpan] 映射为 [AsrTranscription]（SENTENCE_LEVEL）。
     *
     * 任何一步失败都返回 Failure，且不产生任何伪造时间。
     */
    override suspend fun recognize(chunk: AudioChunk): AppResult<AsrTranscription> = withContext(ioDispatcher) {
        val currentBridge = bridge
        if (currentBridge == null) return@withContext AppResult.Failure(bridgeNotIntegratedError())
        if (config.localAsrDisabled) {
            return@withContext AppResult.Failure(localAsrDisabledByMemoryError(config))
        }
        validateLocalChunkDuration(chunk.durationMs)?.let { return@withContext AppResult.Failure(it) }

        val loaded: AppResult<Unit> = try {
            currentBridge.load(config)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppResult.Failure(
                AppError(
                    code = ErrorCode.ASR_MODEL_LOAD_FAILED,
                    message = "本地语音模型加载失败",
                    detail = e::class.java.simpleName,
                    retryable = true,
                    cause = e,
                )
            )
        }
        when (loaded) {
            is AppResult.Failure -> return@withContext AppResult.Failure(loaded.error)
            is AppResult.Success -> Unit
        }
        if (!currentBridge.isReady()) {
            return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.ASR_MODEL_LOAD_FAILED,
                    message = "本地语音模型尚未就绪",
                    detail = currentBridge.unavailableReason() ?: "bridge.isReady() == false",
                    retryable = true,
                )
            )
        }

        val decoded = when (val readResult = readChunkAudio(chunk)) {
            is AppResult.Failure -> return@withContext AppResult.Failure(readResult.error)
            is AppResult.Success -> readResult.data
        }
        if (decoded.sampleRate != AsrConfig.SAMPLE_RATE) {
            return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    message = "本地语音识别需要 16 kHz 单声道音频，当前音频为 ${decoded.sampleRate} Hz，请重新提取音频",
                    detail = "sampleRate=${decoded.sampleRate}",
                    retryable = false,
                )
            )
        }
        // chunk 元数据可能失真（比如上层手工构造），用解码出的真实时长再守一次 30 秒上限。
        val effectiveDurationMs = maxOf(chunk.durationMs, decoded.durationMs)
        validateLocalChunkDuration(effectiveDurationMs)?.let { return@withContext AppResult.Failure(it) }

        // offsetMs 用 chunk 的真实起点（负值钳到 0）；bridge 返回的 SentenceSpan 时间已是全局时间。
        val spans = when (val transcribeResult = currentBridge.transcribe(decoded.samples, chunk.startMs.coerceAtLeast(0L))) {
            is AppResult.Failure -> return@withContext AppResult.Failure(transcribeResult.error)
            is AppResult.Success -> transcribeResult.data
        }
        val transcription = mapSenseVoiceSpans(spans)
        AppLogger.i(
            TAG,
            "本地 ASR 完成：chunk=${chunk.chunkId}，句子数=${transcription.segments.size}，时长=${effectiveDurationMs}ms",
        )
        AppResult.Success(transcription)
    }

    /** 读取分块 WAV 并解码为单声道 float 样本；所有 IO 异常都转成可读 Failure。 */
    private fun readChunkAudio(chunk: AudioChunk): AppResult<DecodedWavAudio> {
        val file = File(chunk.filePath)
        if (!file.isFile) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_EXTRACT_FAILED,
                    message = "音频分块文件不存在，无法进行本地识别",
                    detail = "chunkId=${chunk.chunkId}",
                    retryable = false,
                )
            )
        }
        val bytes = try {
            file.readBytes()
        } catch (e: IOException) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_EXTRACT_FAILED,
                    message = "音频分块读取失败，无法进行本地识别",
                    detail = e::class.java.simpleName,
                    retryable = true,
                    cause = e,
                )
            )
        }
        return decodeWavPcm16ToMonoFloat(bytes)
    }

    companion object {
        /** 与设置页 `SettingsScreen.kt:449-452` 的选项 id 以及 `PreferencesStore` 默认值保持一致。 */
        const val PROVIDER_ID = "sensevoice_local"

        const val DISPLAY_NAME = "本地 SenseVoice"

        private const val TAG = "SenseVoiceProvider"
    }
}

/**
 * 校验本地分块时长是否超过 30 秒硬约束（纯函数）。
 *
 * 超过上限时不截断、不伪造时间戳，直接返回 Failure：截断会丢掉后半段文本，
 * 而「截断后假装识别完整」比报错更难排查。错误码用 `UNKNOWN`——现有 ASR 错误码里
 * 没有「分块过长」这一语义，硬套 `ASR_TIMEOUT` 或 `AUDIO_UNSUPPORTED_FORMAT` 都会误导。
 */
fun validateLocalChunkDuration(durationMs: Long): AppError? {
    if (durationMs <= AsrConfig.LOCAL_MAX_DURATION_MS) return null
    return AppError(
        code = ErrorCode.UNKNOWN,
        message = "音频片段 ${durationMs / 1000} 秒，超过本地语音识别的 ${AsrConfig.LOCAL_MAX_DURATION_MS / 1000} 秒上限，请重新切分后再识别",
        detail = "durationMs=$durationMs limit=${AsrConfig.LOCAL_MAX_DURATION_MS}",
        retryable = false,
    )
}

/**
 * 把 SenseVoice 的句子跨度映射为带时间语义的转写结果（纯函数）。
 *
 * 规则：
 * - 文本为空白的 span 直接丢弃；
 * - 时间有效（`startMs >= 0 && endMs >= startMs`）→ 保留真实时间，标 `SENTENCE_LEVEL`；
 * - 时间无效 → 该段 `startMs/endMs = null`、标 `UNKNOWN`，**绝不填 0 或 chunk 边界**；
 * - 整段结果：所有保留段都有有效时间才标 `SENTENCE_LEVEL`，否则整体降为 `UNKNOWN`；
 * - 全部为空 → 空文本 + `UNKNOWN`，不产生任何时间。
 *
 * `text` 是各句用 `\n` 拼接（与 `Transcript.plainText()` 的分段拼接方式一致）。
 */
fun mapSenseVoiceSpans(spans: List<SentenceSpan>): AsrTranscription {
    if (spans.isEmpty()) {
        return AsrTranscription(text = "", timestampType = TimestampType.UNKNOWN, segments = emptyList())
    }
    val segments = ArrayList<AsrTimedSegment>(spans.size)
    var timedCount = 0
    for (span in spans) {
        val text = span.text.trim()
        if (text.isEmpty()) continue
        val hasValidTime = span.startMs >= 0L && span.endMs >= span.startMs
        if (hasValidTime) {
            timedCount++
            segments.add(
                AsrTimedSegment(
                    text = text,
                    startMs = span.startMs,
                    endMs = span.endMs,
                    timestampType = TimestampType.SENTENCE_LEVEL,
                )
            )
        } else {
            segments.add(
                AsrTimedSegment(
                    text = text,
                    startMs = null,
                    endMs = null,
                    timestampType = TimestampType.UNKNOWN,
                )
            )
        }
    }
    if (segments.isEmpty()) {
        return AsrTranscription(text = "", timestampType = TimestampType.UNKNOWN, segments = emptyList())
    }
    val overallType = if (timedCount == segments.size) TimestampType.SENTENCE_LEVEL else TimestampType.UNKNOWN
    return AsrTranscription(
        text = segments.joinToString("\n") { it.text },
        timestampType = overallType,
        segments = segments,
    )
}

/** bridge 未集成（`SenseVoiceBridge == null`）时的明确错误。 */
private fun bridgeNotIntegratedError(): AppError = AppError(
    code = ErrorCode.ASR_MODEL_LOAD_FAILED,
    message = "本地语音识别组件未集成，请安装本地 ASR 组件或在设置中改用 DeepSeek 云端语音识别",
    detail = "SenseVoiceBridge=null",
    retryable = false,
)

/** 低内存设备禁用本地 ASR 时的错误（工厂已通过 effectiveEngine 降级，这里是直接调用 provider 的兜底）。 */
private fun localAsrDisabledByMemoryError(config: AsrConfig): AppError = AppError(
    code = ErrorCode.ASR_OOM,
    message = "当前设备内存不足，本地语音识别已禁用，请改用 DeepSeek 云端语音识别",
    detail = "isLowRamDevice=${config.isLowRamDevice} memoryClassMb=${config.memoryClassMb}",
    retryable = false,
)
