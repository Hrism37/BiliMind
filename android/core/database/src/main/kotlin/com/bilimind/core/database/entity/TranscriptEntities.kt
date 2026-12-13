package com.bilimind.core.database.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.model.TimestampType

/**
 * 转写主表，一个 (视频, 分 P) 至多一条，对应领域模型 `Transcript` 的头信息。
 *
 * 为什么不把片段塞进同一张表：转写动辄数千段，UI 只需要头信息（来源、语言、时间）时
 * 不该把整段文本读进内存；分段单独一张表后 `observeTranscript` 可以只依赖头表触发刷新。
 */
@Entity(
    tableName = "transcripts",
    // (videoId, partId) 唯一：对应仓库接口「一个分 P 只有一份当前转写」的语义，
    // 同时这个复合索引的最左列 videoId 也能服务「按视频删转写」的查询。
    indices = [Index(value = ["videoId", "partId"], unique = true)],
)
data class TranscriptEntity(
    @PrimaryKey val transcriptId: String,
    val videoId: String,
    /** 分 P 的 cid。 */
    val partId: Long,
    val source: TranscriptSource,
    val language: String?,
    val createdAt: Long,
)

/**
 * 转写片段表，对应领域模型 `TranscriptSegment`。
 *
 * 索引说明：
 * - `(videoId, partId, startTime)` 是任务要求的检索/定位主路径，RAG 与「跳到该时间点」都走它；
 * - `(transcriptId, orderIndex)` 唯一，保证同一份转写内序号不重复，也是外键列的索引；
 * - `transcriptId` 外键指向 [TranscriptEntity]，删转写头信息时片段由 CASCADE 自动清掉，
 *   避免应用层漏删造成孤儿行。
 */
@Entity(
    tableName = "transcript_segments",
    foreignKeys = [
        ForeignKey(
            entity = TranscriptEntity::class,
            parentColumns = ["transcriptId"],
            childColumns = ["transcriptId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["transcriptId"]),
        Index(value = ["transcriptId", "orderIndex"], unique = true),
        Index(value = ["videoId", "partId", "startTime"]),
    ],
)
data class TranscriptSegmentEntity(
    @PrimaryKey val segmentId: String,
    val transcriptId: String,
    val videoId: String,
    val partId: Long,
    val orderIndex: Int,
    /** 句级/分块级起始毫秒；无时间信息时为 null（禁止编造）。 */
    val startTime: Long?,
    val endTime: Long?,
    val text: String,
    /** 产出该片段的引擎标识，例如 "bilibili" / "sherpa-onnx"。 */
    val provider: String,
    val model: String,
    /** 时间戳精度。CHUNK_LEVEL 绝不能被当成 SENTENCE_LEVEL 使用。 */
    val timestampType: TimestampType,
)
