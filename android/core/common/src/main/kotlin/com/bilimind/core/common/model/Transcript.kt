package com.bilimind.core.common.model

/**
 * 时间戳精度类型。**禁止把 CHUNK_LEVEL 当成 SENTENCE_LEVEL**。
 */
enum class TimestampType {
    /** 服务真实返回了句级时间戳 */
    SENTENCE_LEVEL,

    /** 只有音频分块边界时间，非真实句级 */
    CHUNK_LEVEL,

    /** 无任何时间信息，startTime/endTime 必须为 null */
    UNKNOWN,
}

enum class TranscriptSource {
    BILIBILI_SUBTITLE,
    LOCAL_ASR,
    CLOUD_ASR,
}

data class TranscriptSegment(
    val segmentId: String,
    val videoId: String,
    val partId: Long,
    val orderIndex: Int,
    val startTime: Long?,
    val endTime: Long?,
    val text: String,
    val provider: String,
    val model: String,
    val timestampType: TimestampType,
)

data class Transcript(
    val videoId: String,
    val partId: Long,
    val source: TranscriptSource,
    val segments: List<TranscriptSegment>,
    val language: String?,
    val createdAt: Long,
) {
    /** 纯文本拼接，用于总结与检索。 */
    fun plainText(): String = segments.joinToString("\n") { it.text }

    val totalChars: Int get() = segments.sumOf { it.text.length }
}
