package com.bilimind.core.common.model

enum class ChatRole { USER, ASSISTANT, SYSTEM }

data class ChatMessage(
    val id: Long,
    val sessionId: Long,
    val role: ChatRole,
    val content: String,
    val createdAt: Long,
    val modelLabel: String?,
    /** 引用的转写片段 JSON：[{segmentId, startTime, endTime, quote}] */
    val citationsJson: String?,
)

/** 检索命中的转写片段，供对话引用。 */
data class RetrievedSegment(
    val segmentId: String,
    val startTime: Long?,
    val endTime: Long?,
    val text: String,
    val score: Double,
    val timestampType: TimestampType,
)
