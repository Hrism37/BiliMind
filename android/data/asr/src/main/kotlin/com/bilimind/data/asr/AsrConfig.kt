package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode

/**
 * ASR 引擎选择。
 *
 * 与 `ProviderKind` 分开定义是有意的：ASR 与 LLM 是两条完全独立的链路，
 * 换总结模型不应该影响语音识别，反之亦然。
 */
enum class AsrEngine {
    /** 本地 sherpa-onnx + SenseVoice，离线可用，但吃内存。 */
    LOCAL_SENSE_VOICE,

    /** 云端 DeepSeek ASR，省内存，但依赖网络且按小时计费。 */
    CLOUD_DEEPSEEK,
}

/**
 * ASR 层的全部可调参数。
 *
 * 这里刻意**不引用任何 android.* 类型**（比如 `ActivityManager`）：
 * 设备能力由调用方（:app 层）读取后以布尔/整数传进来，
 * 这样 [shouldDisableLocalAsr] 这类判定逻辑才能在纯 JVM 单测里跑。
 *
 * @param engine 用户选择的引擎。实际生效的引擎见 [effectiveEngine]。
 * @param modelDir SenseVoice 模型目录（绝对路径）。约定放 `context.noBackupFilesDir/asr/sensevoice`，
 *   用 noBackup 是因为模型 240 MB 不该被系统云备份反复搬运。
 * @param cloudApiKey DeepSeek API Key。**只保存在内存/Keystore 中，不得写日志。**
 * @param language SenseVoice 语言：auto / zh / en / ja / ko / yue。
 * @param numThreads sherpa-onnx 推理线程数。手机上 2 线程是功耗与延迟的平衡点。
 * @param isLowRamDevice `ActivityManager.isLowRamDevice` 的结果。
 * @param memoryClassMb `ActivityManager.memoryClass` 的结果（MB）。
 */
data class AsrConfig(
    val engine: AsrEngine = AsrEngine.LOCAL_SENSE_VOICE,
    val modelDir: String = "",
    val cloudApiKey: String = "",
    val language: String = DEFAULT_LANGUAGE,
    val numThreads: Int = DEFAULT_NUM_THREADS,
    val cloudEndpoint: String = CLOUD_ENDPOINT,
    val cloudChunkTargetMs: Long = CLOUD_RECOMMENDED_CHUNK_MS,
    val cloudOverlapMs: Long = CLOUD_RECOMMENDED_OVERLAP_MS,
    val cloudTimeoutMs: Long = CLOUD_TIMEOUT_MS,
    val isLowRamDevice: Boolean = false,
    val memoryClassMb: Int = DEFAULT_MEMORY_CLASS_MB,
) {

    /**
     * 本机是否必须禁用本地 ASR。
     *
     * 依据是实测：SenseVoice int8 模型常驻约 228 MB，识别峰值 350~450 MB。
     * 低内存设备上强行加载会被 LMK 杀掉，表现为「识别到一半 App 没了」，
     * 比直接降级到云端体验更差。
     */
    val localAsrDisabled: Boolean
        get() = shouldDisableLocalAsr(isLowRamDevice, memoryClassMb)

    /**
     * 真正会被使用的引擎。
     *
     * 用户选了本地但设备扛不住时，自动落到云端——这是「降级」而不是「报错」，
     * 因为云端链路对设备没有内存要求。云端缺 Key 的情况由 Provider.prepare() 报错，
     * 不在这里静默吞掉。
     */
    val effectiveEngine: AsrEngine
        get() = if (engine == AsrEngine.LOCAL_SENSE_VOICE && localAsrDisabled) {
            AsrEngine.CLOUD_DEEPSEEK
        } else {
            engine
        }

    /** SenseVoice 主模型文件路径。 */
    fun modelFilePath(): String = joinPath(modelDir, MODEL_FILE_NAME)

    /** SenseVoice 词表文件路径。 */
    fun tokensFilePath(): String = joinPath(modelDir, TOKENS_FILE_NAME)

    /** Silero VAD 模型路径（长音频切分用，可选）。 */
    fun vadModelFilePath(): String = joinPath(modelDir, VAD_MODEL_FILE_NAME)

    /** 本地 ASR 必需的两个文件（VAD 是可选的，不在这里）。 */
    fun requiredLocalFiles(): List<String> = listOf(modelFilePath(), tokensFilePath())

    private fun joinPath(dir: String, name: String): String =
        if (dir.isBlank()) name else if (dir.endsWith("/")) dir + name else "$dir/$name"

    companion object {
        const val DEFAULT_LANGUAGE = "auto"
        const val DEFAULT_NUM_THREADS = 2
        const val DEFAULT_MEMORY_CLASS_MB = 512

        /** 低于这个 memoryClass 就不该尝试加载 240 MB 的模型。 */
        const val MIN_MEMORY_CLASS_MB = 256

        const val MODEL_FILE_NAME = "model.int8.onnx"
        const val TOKENS_FILE_NAME = "tokens.txt"
        const val VAD_MODEL_FILE_NAME = "silero_vad.onnx"

        /** SenseVoice 固定输入 16 kHz 单声道。 */
        const val SAMPLE_RATE = 16_000

        /**
         * 本地 SenseVoice 单段时长上限（30 秒）。
         *
         * 超过上限不截断也不硬塞给模型：截断会丢内容，长段推理的激活内存与延迟都会明显上升；
         * 由调用方按 VAD/固定窗口重新切分（见 docs/01-技术实施方案.md 5.2 的 20 秒上限）。
         */
        const val LOCAL_MAX_DURATION_MS = 30_000L

        /**
         * DeepSeek 云端 ASR 接受的 WAV 采样率白名单（官方文档）。
         *
         * 16 kHz 是推荐值：只有降到 16 kHz mono 后，120 秒时长限制才是瓶颈；
         * 原始 48 kHz stereo 在 43.7 秒就会先撞 8 MiB。白名单外的采样率必须在上传前拒绝，
         * 不能指望服务端按内容嗅探后给出可读的中文报错。
         */
        val CLOUD_SUPPORTED_SAMPLE_RATES: Set<Int> = setOf(8000, 16000, 22050, 24000, 32000, 44100, 48000)

        const val CLOUD_ENDPOINT = "https://api.deepseek.com/v1/tools/asr"

        /** DeepSeek 官方硬上限：单文件 ≤ 120 秒。 */
        const val CLOUD_MAX_DURATION_MS = 120_000L

        /** DeepSeek 官方硬上限：单文件 ≤ 8 MiB。 */
        const val CLOUD_MAX_BYTES = 8L * 1024L * 1024L

        /**
         * 云端建议段长 110 秒。
         *
         * 为什么不顶到 120 秒：切段是按采样点算的，实际时长会因取整、重叠边界
         * 出现几毫秒到几十毫秒的漂移；留 10 秒余量可以保证「永远不因为差 1 ms 被拒」。
         * 同时 110 秒 @16 kHz mono PCM16 = 3,520,044 字节，离 8 MiB 还差得远，
         * 所以 120 秒时长限制才是瓶颈，不是体积限制。
         */
        const val CLOUD_RECOMMENDED_CHUNK_MS = 110_000L

        /** 相邻段重叠 2 秒，用于在切点处「救回」被切断的词。 */
        const val CLOUD_RECOMMENDED_OVERLAP_MS = 2_000L

        /**
         * 云端单次请求超时 180 秒。
         *
         * 官方要求 10 分钟内传完，但那是上传时限；110 秒音频的识别耗时通常
         * 在 10~30 秒。给 180 秒是为了容忍弱网下的 3.6 MB 上传。
         */
        const val CLOUD_TIMEOUT_MS = 180_000L

        /** 16 kHz mono PCM16 每秒字节数。 */
        const val PCM16_BYTES_PER_SECOND = 32_000L

        /** 标准 WAV 头长度。 */
        const val WAV_HEADER_BYTES = 44L
    }
}

/**
 * 是否禁用本地 ASR（纯函数，便于单测）。
 *
 * 两个条件任一成立即禁用：
 * - 系统自报低内存设备（Go 版 / 2~3 GB 机型）；
 * - `memoryClass < 256 MB`，即单进程堆上限装不下模型 + 解码缓冲。
 */
fun shouldDisableLocalAsr(isLowRam: Boolean, memoryClassMb: Int): Boolean =
    isLowRam || memoryClassMb < AsrConfig.MIN_MEMORY_CLASS_MB

/**
 * 估算给定时长对应的 WAV 文件字节数（含 44 字节头）。
 *
 * 用于在**上传前**判断会不会撞 8 MiB 上限，而不是等服务器回 413。
 */
fun estimateWavBytes(
    durationMs: Long,
    sampleRate: Int = AsrConfig.SAMPLE_RATE,
    channels: Int = 1,
    bitsPerSample: Int = 16,
): Long {
    val bytesPerSecond = bytesPerSecond(sampleRate, channels, bitsPerSample)
    if (bytesPerSecond <= 0L || durationMs <= 0L) return AsrConfig.WAV_HEADER_BYTES
    return AsrConfig.WAV_HEADER_BYTES + durationMs * bytesPerSecond / 1000L
}

/**
 * 在给定体积上限下，最多能放多长的音频。
 *
 * 实测意义：8 MiB ÷ 32,000 B/s ≈ 262.1 秒 > 120 秒，
 * 所以对 16 kHz mono PCM16 来说**时长限制（120 s）才是瓶颈**，体积限制不是。
 * 反过来说，如果偷懒直接传原始 48 kHz 立体声（192,000 B/s），
 * 43.7 秒就会撞 8 MiB——那才是真正会踩的坑。
 */
fun maxDurationMsForBytes(
    maxBytes: Long,
    sampleRate: Int = AsrConfig.SAMPLE_RATE,
    channels: Int = 1,
    bitsPerSample: Int = 16,
): Long {
    val bps = bytesPerSecond(sampleRate, channels, bitsPerSample)
    if (bps <= 0L) return 0L
    val payload = (maxBytes - AsrConfig.WAV_HEADER_BYTES).coerceAtLeast(0L)
    return payload * 1000L / bps
}

/**
 * 云端单次请求的双限制校验，返回 null 表示可以发。
 *
 * 必须**提前**校验：把 121 秒的音频传上去再被服务器 400/413 拒掉，
 * 既浪费流量也浪费用户 10 秒等待时间，而且错误信息还是英文的。
 */
fun checkCloudLimits(durationMs: Long, sizeBytes: Long): AppError? {
    if (durationMs > AsrConfig.CLOUD_MAX_DURATION_MS) {
        return AppError(
            code = ErrorCode.CONTEXT_OVERFLOW,
            message = "音频片段 ${durationMs / 1000} 秒，超过云端语音识别的 120 秒上限",
            detail = "durationMs=$durationMs limit=${AsrConfig.CLOUD_MAX_DURATION_MS}",
            retryable = false,
        )
    }
    if (sizeBytes > AsrConfig.CLOUD_MAX_BYTES) {
        return AppError(
            code = ErrorCode.CONTEXT_OVERFLOW,
            message = "音频文件 ${sizeBytes / 1024L / 1024L} MiB，超过云端语音识别的 8 MiB 上限",
            detail = "sizeBytes=$sizeBytes limit=${AsrConfig.CLOUD_MAX_BYTES}",
            retryable = false,
        )
    }
    return null
}

private fun bytesPerSecond(sampleRate: Int, channels: Int, bitsPerSample: Int): Long {
    if (sampleRate <= 0 || channels <= 0 || bitsPerSample <= 0) return 0L
    val bytesPerSample = (bitsPerSample / 8).toLong().coerceAtLeast(1L)
    return sampleRate.toLong() * channels.toLong() * bytesPerSample
}
