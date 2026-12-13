package com.bilimind.core.common.model

import com.bilimind.core.common.error.AppError

/** 一段待识别的音频。切分由 :data:media 负责，ASR 只消费。 */
data class AudioChunk(
    val chunkId: String,
    val filePath: String,
    val startMs: Long,
    val endMs: Long,
    val orderIndex: Int,
    val sampleRate: Int,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

sealed interface AsrEvent {
    data class Progress(val fraction: Float) : AsrEvent
    data class Text(val text: String, val timestampType: TimestampType) : AsrEvent
    data class Error(val error: AppError) : AsrEvent
}

/** 本地 ASR 模型状态，用于设置页展示。 */
data class AsrModelState(
    val modelId: String,
    val displayName: String,
    val installed: Boolean,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val version: String?,
    val errorText: String?,
) {
    val progress: Float
        get() = if (totalBytes <= 0L) 0f
        else (downloadedBytes.toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0).toFloat()
}
