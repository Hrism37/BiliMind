package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AsrEvent
import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.network.HttpClientFactory
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/** 准备上传的音频：WAV 字节 + 实际采样率 + 用于限制校验的保守时长。 */
class CloudAudioPayload(
    val wavBytes: ByteArray,
    val sampleRate: Int,
    val durationMs: Long,
)

/**
 * 云端 DeepSeek ASR 的 `AsrProvider` 实现。
 *
 * ## 时间戳语义
 * DeepSeek ASR 只返回 `{request_id, text, duration_ms}`，没有任何时间或偏移信息。
 * 因此结果只有两种合法形态：
 * - 有文本：单段，`startMs/endMs` = 该分块的真实边界（`chunk.startMs`/`chunk.endMs`），
 *   语义标 `CHUNK_LEVEL`；
 * - 空文本：空结果 + `UNKNOWN`，不给任何时间。
 * 永远不把 chunk 边界标成 `SENTENCE_LEVEL`（那会让 UI 以为能句级跳转）。
 *
 * ## 音频输入
 * `AudioChunk.filePath` 指向 `:data:media` 切分出的 WAV（16 kHz mono 16 bit）。
 * 这里按内容而不是扩展名区分：RIFF/WAVE 魔数存在 → 解析真实头字段后原样上传；
 * 裸 PCM16 → 按 `chunk.sampleRate` 当作 mono 16 bit 包上 44 字节 WAV 头再上传。
 *
 * @param config 云端配置（Key、endpoint、超时、上限）。
 * @param http 可注入的客户端工厂（单测/装配可传）；null 时用 [HttpClientFactory.generic]。
 *   `http` 不访问网络，直到真正 [recognize]；构造 provider 本身是零成本。
 * @param ioDispatcher 文件 IO 调度器；单测可替换。
 */
class DeepSeekAsrProvider(
    private val config: AsrConfig = AsrConfig(),
    private val http: HttpClientFactory? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DetailedAsrProvider {

    override val id: String get() = PROVIDER_ID

    override val displayName: String get() = DISPLAY_NAME

    // 延迟到真正识别时才构造：装配/单测只检查 id、isReady、prepare 时不会触发 OkHttpClient 初始化。
    private val client: DeepSeekAsrClient by lazy {
        DeepSeekAsrClient(
            config = config,
            apiKey = config.cloudApiKey,
            httpClient = http?.generic ?: HttpClientFactory.generic,
        )
    }

    /** Key 非空即就绪。网络可用性不在这里判断：网络是瞬态条件，交给请求失败时给出可重试错误。 */
    override fun isReady(): Flow<Boolean> = flow {
        emit(config.cloudApiKey.isNotBlank())
    }

    /**
     * 校验云端配置。
     *
     * 缺 Key 时给出明确指引（设置 → 模型），而不是等到点「开始转写」才报 401。
     * API Key 只从 [AsrConfig.cloudApiKey] 读——本模块不接触 SecretStore，那是 `:app` 装配层的职责。
     */
    override suspend fun prepare(): AppResult<Unit> {
        if (config.cloudApiKey.isBlank()) {
            return AppResult.Failure(missingDeepSeekApiKeyError())
        }
        if (config.cloudEndpoint.isBlank()) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "云端语音识别服务地址未配置，请检查 ASR 设置",
                    detail = "cloudEndpoint is blank",
                    retryable = false,
                )
            )
        }
        return AppResult.Success(Unit)
    }

    /**
     * 标准事件流：`Progress(0) → [Progress(1)] → Text 或 Error`。
     *
     * 返回的 `Text.timestampType` 是 `CHUNK_LEVEL`（或空结果 `UNKNOWN`），
     * 需要起止时间请调用 [recognize]。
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
     * 读取分块 → 校验/包装 WAV → 上传识别 → 映射为 `CHUNK_LEVEL` 结果。
     *
     * 超限（时长 > 120 秒、体积 > 8 MiB、采样率不在白名单）在**读文件/发请求之前**拒绝；
     * 识别后的错误由 [DeepSeekAsrClient] 映射成中文 AppError。
     */
    override suspend fun recognize(chunk: AudioChunk): AppResult<AsrTranscription> = withContext(ioDispatcher) {
        if (config.cloudApiKey.isBlank()) {
            return@withContext AppResult.Failure(missingDeepSeekApiKeyError())
        }
        val payload = when (val prepared = readCloudAudio(chunk)) {
            is AppResult.Failure -> return@withContext AppResult.Failure(prepared.error)
            is AppResult.Success -> prepared.data
        }
        val result = client.transcribe(
            wavBytes = payload.wavBytes,
            durationMs = payload.durationMs,
            sampleRate = payload.sampleRate,
            fileName = DEEPSEEK_ASR_DEFAULT_FILE_NAME,
        )
        when (result) {
            is AppResult.Failure -> AppResult.Failure(result.error)
            is AppResult.Success -> {
                logDeepSeekAsrSuccess(result.data)
                AppResult.Success(mapDeepSeekResultToTranscription(result.data, chunk))
            }
        }
    }

    /**
     * 读取分块文件并做发送前校验。
     *
     * 先用元数据 + 文件大小做一次低成本预检，避免把明显超限的文件读进内存；
     * 读入后再由 [prepareCloudAudio] 按真实 WAV 头/字节数做一次严格校验。
     */
    private fun readCloudAudio(chunk: AudioChunk): AppResult<CloudAudioPayload> {
        val file = File(chunk.filePath)
        val declaredDurationMs = chunk.durationMs
        val declaredSampleRate = chunk.sampleRate
        // 预检：时长按 chunk 边界，体积取「按声明采样率估算的 WAV 大小」与「文件实际大小」的较大值。
        // 对 16 kHz mono 的 WAV 两者几乎相等；对裸 PCM 估算值 = 文件大小 + 44 字节头。
        val estimatedSize = maxOf(
            estimateWavBytes(declaredDurationMs, declaredSampleRate),
            if (file.isFile) file.length() else 0L,
        )
        checkCloudLimits(declaredDurationMs, estimatedSize)?.let { return AppResult.Failure(it) }

        if (!file.isFile) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_EXTRACT_FAILED,
                    message = "音频分块文件不存在，无法进行云端识别",
                    detail = "chunkId=${chunk.chunkId}",
                    retryable = false,
                )
            )
        }
        val rawBytes = try {
            file.readBytes()
        } catch (e: IOException) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_EXTRACT_FAILED,
                    message = "音频分块读取失败，无法进行云端识别",
                    detail = e::class.java.simpleName,
                    retryable = true,
                    cause = e,
                )
            )
        }
        return prepareCloudAudio(rawBytes, declaredSampleRate, declaredDurationMs)
    }

    companion object {
        /** 与设置页 `SettingsScreen.kt:449-452` 的选项 id 保持一致。 */
        const val PROVIDER_ID = "deepseek"

        const val DISPLAY_NAME = "DeepSeek 云端"
    }
}

/**
 * 把分块的原始字节整理成可上传的 WAV（纯函数）。
 *
 * 1. 有 RIFF/WAVE 魔数 → 解析真实头：只接受 PCM(1)、16 bit、1~2 声道，采样率必须在官方白名单；
 *    **原样上传**（不重写头，避免破坏额外 chunk）；
 * 2. 裸 PCM16 → 按声明采样率当作 mono 16 bit，包 44 字节标准头；
 * 3. 采样率白名单、时长 > 120 秒、体积 > 8 MiB 都在这里按**严格值**拒绝；
 * 4. 时长取「按音频字节算出的时长」与「chunk 声明的时长」的较大值——宁可多拒一次，
 *    也不因为 chunk 元数据偏小就把超限音频传上云。
 *
 * @param rawBytes 分块文件字节（WAV 或裸 PCM16）。
 * @param declaredSampleRate `AudioChunk.sampleRate`；裸 PCM 分支必填，WAV 分支以文件头为准。
 * @param declaredDurationMs `AudioChunk.durationMs`（真实分块边界）。
 */
fun prepareCloudAudio(
    rawBytes: ByteArray,
    declaredSampleRate: Int,
    declaredDurationMs: Long,
): AppResult<CloudAudioPayload> {
    if (rawBytes.isEmpty()) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.AUDIO_EXTRACT_FAILED,
                message = "音频分块为空，无法进行云端识别",
                detail = "bytes=0",
                retryable = false,
            )
        )
    }
    val safeDeclaredDurationMs = declaredDurationMs.coerceAtLeast(0L)

    if (looksLikeRiffWave(rawBytes)) {
        val info = when (val parsed = parseWavInfo(rawBytes)) {
            is AppResult.Failure -> return AppResult.Failure(parsed.error)
            is AppResult.Success -> parsed.data
        }
        if (info.audioFormat != 1) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    message = "云端语音识别仅支持 PCM 编码的 WAV",
                    detail = "audioFormat=${info.audioFormat}",
                    retryable = false,
                )
            )
        }
        if (info.bitsPerSample != 16) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    message = "云端语音识别仅支持 16 位 PCM WAV",
                    detail = "bitsPerSample=${info.bitsPerSample}",
                    retryable = false,
                )
            )
        }
        if (info.channelCount !in 1..2) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    message = "云端语音识别仅支持单声道或双声道 WAV",
                    detail = "channelCount=${info.channelCount}",
                    retryable = false,
                )
            )
        }
        checkCloudSampleRate(info.sampleRate)?.let { return AppResult.Failure(it) }
        val computedDurationMs = pcm16DurationMs(info.dataBytes.toLong(), info.sampleRate, info.channelCount)
        val effectiveDurationMs = maxOf(computedDurationMs, safeDeclaredDurationMs)
        checkCloudLimits(effectiveDurationMs, rawBytes.size.toLong())?.let { return AppResult.Failure(it) }
        return AppResult.Success(
            CloudAudioPayload(
                wavBytes = rawBytes,
                sampleRate = info.sampleRate,
                durationMs = effectiveDurationMs,
            )
        )
    }

    // 裸 PCM16 分支：:data:media 当前总是写 WAV，这里作为兼容路径保留。
    checkCloudSampleRate(declaredSampleRate)?.let { return AppResult.Failure(it) }
    val wavBytes = wrapPcm16AsWav(rawBytes, declaredSampleRate, channelCount = 1)
    val computedDurationMs = pcm16DurationMs(rawBytes.size.toLong(), declaredSampleRate, channelCount = 1)
    val effectiveDurationMs = maxOf(computedDurationMs, safeDeclaredDurationMs)
    checkCloudLimits(effectiveDurationMs, wavBytes.size.toLong())?.let { return AppResult.Failure(it) }
    return AppResult.Success(
        CloudAudioPayload(
            wavBytes = wavBytes,
            sampleRate = declaredSampleRate,
            durationMs = effectiveDurationMs,
        )
    )
}

/**
 * 把云端识别结果映射为 `AsrTranscription`（纯函数）。
 *
 * 时间语义：
 * - 有文本且 chunk 边界有效（`startMs >= 0 && endMs >= startMs`）→ 单段，时间为 chunk 的真实
 *   起止，标 `CHUNK_LEVEL`；
 * - 文本为空 → 空文本 + `UNKNOWN`，无段；
 * - chunk 边界无效 → 段的时间为 null、标 `UNKNOWN`（绝不编造时间）。
 */
fun mapDeepSeekResultToTranscription(result: DeepSeekAsrResult, chunk: AudioChunk): AsrTranscription {
    val text = result.text.trim()
    if (text.isEmpty()) {
        return AsrTranscription(
            text = "",
            timestampType = TimestampType.UNKNOWN,
            segments = emptyList(),
            requestId = result.requestId,
            durationMs = result.durationMs,
        )
    }
    val chunkBoundsValid = chunk.startMs >= 0L && chunk.endMs >= chunk.startMs
    val segment = if (chunkBoundsValid) {
        AsrTimedSegment(
            text = text,
            startMs = chunk.startMs,
            endMs = chunk.endMs,
            timestampType = TimestampType.CHUNK_LEVEL,
        )
    } else {
        AsrTimedSegment(
            text = text,
            startMs = null,
            endMs = null,
            timestampType = TimestampType.UNKNOWN,
        )
    }
    return AsrTranscription(
        text = text,
        timestampType = segment.timestampType,
        segments = listOf(segment),
        requestId = result.requestId,
        durationMs = result.durationMs,
    )
}
