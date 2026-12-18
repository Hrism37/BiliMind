package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.result.AppResult

/**
 * WAV 头里本模块真正需要的字段。
 *
 * 为什么不用「固定 44 字节头」：`fmt ` 与 `data` 之间可能夹着 `LIST`/`fact`/`JUNK` 等块，
 * PCM 起点可能是 44、60、78……任意值。写死 44 会把头部字节当样本读，表现为整段噪声。
 * 所以 [dataOffset] 必须是遍历 RIFF 块解析出来的真实偏移。
 */
data class WavInfo(
    val audioFormat: Int,
    val sampleRate: Int,
    val channelCount: Int,
    val bitsPerSample: Int,
    val dataOffset: Int,
    val dataBytes: Int,
)

/** WAV 解码成单声道 float 样本后的结果（SenseVoice bridge 的输入形态）。 */
data class DecodedWavAudio(
    val sampleRate: Int,
    val channelCount: Int,
    val durationMs: Long,
    val samples: FloatArray,
)

/** 标准 PCM WAV 头长度：RIFF(12) + fmt(24) + data(8)。 */
const val PCM16_WAV_HEADER_BYTES = 44

/** 16 bit PCM 每个样本 2 字节。 */
private const val PCM16_BYTES_PER_SAMPLE = 2

/** 只看前 12 字节的 RIFF/WAVE 魔数，不信任扩展名。 */
fun looksLikeRiffWave(bytes: ByteArray): Boolean {
    if (bytes.size < 12) return false
    return bytes[0] == 'R'.code.toByte() &&
        bytes[1] == 'I'.code.toByte() &&
        bytes[2] == 'F'.code.toByte() &&
        bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() &&
        bytes[9] == 'A'.code.toByte() &&
        bytes[10] == 'V'.code.toByte() &&
        bytes[11] == 'E'.code.toByte()
}

/**
 * 按 RIFF 块遍历解析 WAV 头（纯函数）。
 *
 * 容错策略：
 * - `data` 块声明的长度大于文件实际剩余字节时，取两者较小值（截断文件仍可读到能读的部分）；
 * - 缺 `fmt ` 或 `data` 块、字段非法时返回 `AUDIO_UNSUPPORTED_FORMAT`，交给上层给出可读提示。
 */
fun parseWavInfo(bytes: ByteArray): AppResult<WavInfo> {
    if (!looksLikeRiffWave(bytes)) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                message = "音频文件不是有效的 WAV 格式",
                detail = "missing RIFF/WAVE magic",
                retryable = false,
            )
        )
    }

    var audioFormat = -1
    var channelCount = -1
    var sampleRate = -1
    var bitsPerSample = -1
    var foundFmt = false
    var dataOffset = -1
    var dataBytes = 0

    var cursor = 12L
    while (cursor + 8L <= bytes.size.toLong()) {
        val headerOffset = cursor.toInt()
        val chunkId = String(bytes, headerOffset, 4, Charsets.US_ASCII)
        val chunkSize = readU32Le(bytes, headerOffset + 4)
        val bodyStart = cursor + 8L

        if (chunkId == "fmt ") {
            // PCM fmt 块至少 16 字节；不足说明要么文件被截断，要么不是标准 WAV。
            if (chunkSize < 16L || bodyStart + 16L > bytes.size.toLong()) {
                return AppResult.Failure(
                    AppError(
                        code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                        message = "WAV 文件的 fmt 块不完整",
                        detail = "fmt chunk truncated",
                        retryable = false,
                    )
                )
            }
            val base = bodyStart.toInt()
            audioFormat = readU16Le(bytes, base)
            channelCount = readU16Le(bytes, base + 2)
            sampleRate = readU32Le(bytes, base + 4).toInt()
            bitsPerSample = readU16Le(bytes, base + 14)
            foundFmt = true
        } else if (chunkId == "data") {
            dataOffset = bodyStart.toInt()
            val remaining = (bytes.size.toLong() - bodyStart).coerceAtLeast(0L)
            dataBytes = minOf(chunkSize, remaining).toInt()
        }

        // RIFF 块按偶数字节对齐：奇数长度的块后面有 1 字节 padding。
        val paddedSize = chunkSize + (chunkSize and 1L)
        val next = bodyStart + paddedSize
        if (next <= cursor) break
        cursor = next
    }

    if (!foundFmt) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                message = "WAV 文件缺少 fmt 块",
                detail = "missing fmt chunk",
                retryable = false,
            )
        )
    }
    if (dataOffset < 0) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                message = "WAV 文件缺少 data 块",
                detail = "missing data chunk",
                retryable = false,
            )
        )
    }
    if (sampleRate <= 0 || channelCount <= 0 || bitsPerSample <= 0) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                message = "WAV 文件头字段非法",
                detail = "sampleRate=$sampleRate channelCount=$channelCount bitsPerSample=$bitsPerSample",
                retryable = false,
            )
        )
    }

    return AppResult.Success(
        WavInfo(
            audioFormat = audioFormat,
            sampleRate = sampleRate,
            channelCount = channelCount,
            bitsPerSample = bitsPerSample,
            dataOffset = dataOffset,
            dataBytes = dataBytes,
        )
    )
}

/**
 * 构造 16 bit PCM 的 44 字节标准 WAV 头（纯函数）。
 *
 * 与 `:data:media` 的 `WavWriter` 写出格式保持一致，但这里不能依赖那个模块：
 * `data:asr` 的依赖面要保持最小，而且云端上传只需要「头 + 字节」这一件事。
 */
fun buildPcm16WavHeader(sampleRate: Int, channelCount: Int, dataBytes: Long): ByteArray {
    require(sampleRate > 0) { "sampleRate 必须为正，实为 $sampleRate" }
    require(channelCount > 0) { "channelCount 必须为正，实为 $channelCount" }

    val blockAlign = channelCount * PCM16_BYTES_PER_SAMPLE
    val byteRate = sampleRate.toLong() * blockAlign.toLong()
    // RIFF 的长度字段是 u32：超过 4 GiB 会溢出成负数，显式截断到边界。
    val safeDataBytes = dataBytes.coerceIn(0L, 0xFFFFFFFFL)
    val riffSize = (PCM16_WAV_HEADER_BYTES - 8L + safeDataBytes).coerceIn(0L, 0xFFFFFFFFL)

    val out = ByteArray(PCM16_WAV_HEADER_BYTES)
    var p = 0

    fun ascii(text: String) {
        for (c in text) out[p++] = c.code.toByte()
    }

    fun u32(value: Long) {
        out[p++] = (value and 0xFF).toByte()
        out[p++] = ((value ushr 8) and 0xFF).toByte()
        out[p++] = ((value ushr 16) and 0xFF).toByte()
        out[p++] = ((value ushr 24) and 0xFF).toByte()
    }

    fun u16(value: Int) {
        out[p++] = (value and 0xFF).toByte()
        out[p++] = ((value ushr 8) and 0xFF).toByte()
    }

    ascii("RIFF")
    u32(riffSize)
    ascii("WAVE")
    ascii("fmt ")
    u32(16L) // PCM fmt 块固定 16 字节
    u16(1) // 1 = 无压缩 PCM
    u16(channelCount)
    u32(sampleRate.toLong())
    u32(byteRate)
    u16(blockAlign)
    u16(16)
    ascii("data")
    u32(safeDataBytes)
    return out
}

/** 给裸 PCM16 数据套上标准 WAV 头（纯函数）。 */
fun wrapPcm16AsWav(pcm: ByteArray, sampleRate: Int, channelCount: Int = 1): ByteArray {
    val header = buildPcm16WavHeader(sampleRate, channelCount, pcm.size.toLong())
    val out = ByteArray(header.size + pcm.size)
    System.arraycopy(header, 0, out, 0, header.size)
    System.arraycopy(pcm, 0, out, header.size, pcm.size)
    return out
}

/** 由 PCM16 字节数推算时长（毫秒，向下取整，与 `WavHeader.durationMs` 口径一致）。 */
fun pcm16DurationMs(pcmBytes: Long, sampleRate: Int, channelCount: Int): Long {
    if (pcmBytes <= 0L || sampleRate <= 0 || channelCount <= 0) return 0L
    val bytesPerFrame = channelCount.toLong() * PCM16_BYTES_PER_SAMPLE.toLong()
    val frames = pcmBytes / bytesPerFrame
    return frames * 1000L / sampleRate.toLong()
}

/**
 * 把 WAV 解码成单声道 float 样本（范围 [-1.0, 1.0]，纯函数）。
 *
 * - 只接受 PCM(1)、16 bit、单声道或双声道（双声道取平均，作为本地识别输入）；
 * - 采样率原样透传，是否需要 16 kHz 由调用方（本地 provider）判定；
 * - 空音频返回空 FloatArray 而不是错误：静音分块应当正常走「无结果」路径。
 */
fun decodeWavPcm16ToMonoFloat(bytes: ByteArray): AppResult<DecodedWavAudio> {
    val info = when (val parsed = parseWavInfo(bytes)) {
        is AppResult.Failure -> return AppResult.Failure(parsed.error)
        is AppResult.Success -> parsed.data
    }
    if (info.audioFormat != 1) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                message = "仅支持 PCM 格式的 WAV 音频",
                detail = "audioFormat=${info.audioFormat}",
                retryable = false,
            )
        )
    }
    if (info.bitsPerSample != 16) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                message = "仅支持 16 位 PCM WAV 音频",
                detail = "bitsPerSample=${info.bitsPerSample}",
                retryable = false,
            )
        )
    }
    if (info.channelCount !in 1..2) {
        return AppResult.Failure(
            AppError(
                code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                message = "仅支持单声道或双声道的 WAV 音频",
                detail = "channelCount=${info.channelCount}",
                retryable = false,
            )
        )
    }

    val bytesPerFrame = info.channelCount * PCM16_BYTES_PER_SAMPLE
    val frameCount = info.dataBytes / bytesPerFrame
    val samples = FloatArray(frameCount)
    for (frame in 0 until frameCount) {
        val frameOffset = info.dataOffset + frame * bytesPerFrame
        var sum = 0f
        for (ch in 0 until info.channelCount) {
            val sampleOffset = frameOffset + ch * PCM16_BYTES_PER_SAMPLE
            sum += readPcm16Sample(bytes, sampleOffset) / 32768f
        }
        samples[frame] = sum / info.channelCount
    }
    val durationMs = frameCount.toLong() * 1000L / info.sampleRate.toLong()
    return AppResult.Success(
        DecodedWavAudio(
            sampleRate = info.sampleRate,
            channelCount = info.channelCount,
            durationMs = durationMs,
            samples = samples,
        )
    )
}

/** 读一个 16 bit little-endian 有符号样本，返回 -32768..32767。 */
private fun readPcm16Sample(bytes: ByteArray, offset: Int): Int {
    val combined = ((bytes[offset + 1].toInt() shl 8) or (bytes[offset].toInt() and 0xFF)).toShort().toInt()
    return combined
}

private fun readU16Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readU32Le(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xFFL) or
        ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
        ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
        ((bytes[offset + 3].toLong() and 0xFFL) shl 24)
