package com.bilimind.core.database.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.TranscriptSource

/**
 * 总结表，对应领域模型 `SummaryDoc`。
 *
 * 为什么主键是 videoId 而不是 (videoId, partId, version)：
 * 契约里的 `SummaryRepository` 只有 `observeSummary(bvid)` / `saveSummary(doc)` 两个写读入口，
 * 语义是「一个视频当前的那份总结」。`SummaryDoc.partIds` 本身就能表达「这次总结覆盖了哪几个 P」，
 * 再拆成按 P 存多份只会让 `observeSummary` 变成一次聚合，UI 却只需要一份。
 * 历史版本留给将来的 `version` 列扩展，当前不做多版本表。
 */
@Entity(tableName = "summaries", indices = [Index(value = ["createdAt"])])
data class SummaryEntity(
    @PrimaryKey val videoId: String,
    /** 覆盖的分 P cid 列表。存成文本，见 [com.bilimind.core.database.converter.Converters]。 */
    val partIds: List<Long>,
    /** 产出该总结的模型标签，仅用于展示与审计。 */
    val modelLabel: String,
    /** 可读全文。 */
    val content: String,
    /** 结构化章节 JSON，原样透传给 UI 渲染。 */
    val sectionsJson: String,
    /** 提示词版本号，用于判断旧总结是否需要重跑。 */
    val promptVersion: String,
    /** 本次总结所依据的转写来源，用户可据此判断是字幕还是本地识别。 */
    val transcriptSource: TranscriptSource,
    val createdAt: Long,
)

/**
 * 对话会话表。一个视频一个会话，对应 `ChatRepository.ensureSession(bvid)`。
 *
 * 为什么自增 Long 主键：`ChatMessage.sessionId` 是 Long，`ensureSession` 返回 Long，
 * 契约就是这么定的；用自增列可以避免「bvid 派生 id」的哈希碰撞。
 * 唯一索引建在 bvid 上，保证同一视频不会被并发创建出两个会话。
 */
@Entity(
    tableName = "conversations",
    indices = [Index(value = ["bvid"], unique = true)],
)
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val sessionId: Long = 0L,
    val bvid: String,
    /** 会话标题，默认取视频标题，允许用户重命名。 */
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * 对话消息表，对应领域模型 `ChatMessage`。
 *
 * `citationsJson` 原样保存引用片段 JSON：引用内容是某次回答的**快照**，
 * 转写后续被重新识别时也不该让历史引用悄悄改变。
 */
@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["sessionId"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["sessionId", "createdAt"]),
    ],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val sessionId: Long,
    val role: ChatRole,
    val content: String,
    val createdAt: Long,
    /** 产出该条回答的模型标签；用户消息为 null。 */
    val modelLabel: String?,
    /** 引用片段 JSON，见领域模型 `ChatMessage.citationsJson`。 */
    val citationsJson: String?,
)
