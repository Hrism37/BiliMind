package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode

/**
 * ASR 层的云端参数。
 *
 * 本地 SenseVoice 已移除，当前唯一可用的语音识别链路是 DeepSeek 云端 ASR。
 * 这里刻意**不引用任何 android.* 类型**，纯 JVM 单测可以直接构造。
 *
 * @param cloudApiKey DeepSeek API Key。**只保存在内存/Keystore 中，不得写日志。**
 * @param cloudEndpoint 云端识别接口地址。
 * @param cloudTimeoutMs 单次请求超时（毫秒）。
 */
data class AsrConfig(
    val cloudApiKey: String = "",
    val cloudEndpoint: String = CLOUD_ENDPOINT,
    val cloudTimeoutMs: Long = CLOUD_TIMEOUT_MS,
) {
    companion object {
        /** 云端 ASR 推荐采样率 16 kHz。 */
        const val SAMPLE_RATE = 16_000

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
