package com.bilimind.core.database.mapper

import com.bilimind.core.common.model.ChatMessage
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.SummaryDoc
import com.bilimind.core.database.entity.MessageEntity
import com.bilimind.core.database.entity.SummaryEntity

/** 总结与对话的 Entity ↔ 领域模型映射。 */
object SummaryChatMapper {

    fun toDomain(entity: SummaryEntity): SummaryDoc = SummaryDoc(
        videoId = entity.videoId,
        partIds = entity.partIds,
        modelLabel = entity.modelLabel,
        content = entity.content,
        sectionsJson = entity.sectionsJson,
        createdAt = entity.createdAt,
        promptVersion = entity.promptVersion,
        transcriptSource = entity.transcriptSource,
    )

    fun toEntity(doc: SummaryDoc): SummaryEntity = SummaryEntity(
        videoId = doc.videoId,
        partIds = doc.partIds,
        modelLabel = doc.modelLabel,
        content = doc.content,
        sectionsJson = doc.sectionsJson,
        promptVersion = doc.promptVersion,
        transcriptSource = doc.transcriptSource,
        createdAt = doc.createdAt,
    )

    fun toDomain(entity: MessageEntity): ChatMessage = ChatMessage(
        id = entity.id,
        sessionId = entity.sessionId,
        role = entity.role,
        content = entity.content,
        createdAt = entity.createdAt,
        modelLabel = entity.modelLabel,
        citationsJson = entity.citationsJson,
    )

    /**
     * 消息 → Entity。
     *
     * `id` 直接透传：调用方传 0 表示新消息（Room 会分配自增 id），
     * 传非 0 表示覆盖已有消息（例如「重新生成」替换上一条回答）。
     * 这个语义与 `@PrimaryKey(autoGenerate = true)` 的默认行为一致，不需要额外参数。
     */
    fun toEntity(message: ChatMessage): MessageEntity = MessageEntity(
        id = message.id,
        sessionId = message.sessionId,
        role = message.role,
        content = message.content,
        createdAt = message.createdAt,
        modelLabel = message.modelLabel,
        citationsJson = message.citationsJson,
    )

    /** 只为「构造一条新消息」提供的便捷方法，避免调用方到处写 `id = 0`。 */
    fun newUserMessage(
        sessionId: Long,
        content: String,
        now: Long,
        citationsJson: String? = null,
    ): ChatMessage = ChatMessage(
        id = 0L,
        sessionId = sessionId,
        role = ChatRole.USER,
        content = content,
        createdAt = now,
        modelLabel = null,
        citationsJson = citationsJson,
    )

    fun newAssistantMessage(
        sessionId: Long,
        content: String,
        now: Long,
        modelLabel: String?,
        citationsJson: String? = null,
    ): ChatMessage = ChatMessage(
        id = 0L,
        sessionId = sessionId,
        role = ChatRole.ASSISTANT,
        content = content,
        createdAt = now,
        modelLabel = modelLabel,
        citationsJson = citationsJson,
    )
}
