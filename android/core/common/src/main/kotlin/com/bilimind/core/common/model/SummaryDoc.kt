package com.bilimind.core.common.model

/** AI 总结结果。[sectionsJson] 保存结构化章节，[content] 保存可读全文。 */
data class SummaryDoc(
    val videoId: String,
    val partIds: List<Long>,
    val modelLabel: String,
    val content: String,
    val sectionsJson: String,
    val createdAt: Long,
    val promptVersion: String,
    /** 本次总结使用的转写来源，便于用户区分字幕/AI识别 */
    val transcriptSource: TranscriptSource = TranscriptSource.LOCAL_ASR,
)
