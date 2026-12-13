package com.bilimind.core.database.mapper

import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.database.entity.TranscriptEntity
import com.bilimind.core.database.entity.TranscriptSegmentEntity

/**
 * 转写 Entity ↔ 领域模型。
 *
 * 关键不变量：[TranscriptSegment.timestampType] 原样往返，**绝不**在映射过程中
 * 把 CHUNK_LEVEL 提升成 SENTENCE_LEVEL。领域契约第 6 条要求「没有句级时间戳时禁止编造」，
 * 而最容易犯这个错的地方就是映射层「顺手补个时间」——这里不做任何时间推算。
 */
object TranscriptMapper {

    /**
     * 一个分 P 的转写标识。
     *
     * 为什么用 `videoId:partId` 拼：`(videoId, partId)` 在表上有唯一索引，
     * 用同一个字符串作为主键可以让「重复保存同一份转写」自然走 REPLACE 而不是插出两行。
     * 分隔符用 `:`，因为 bvid 只含字母数字、cid 只含数字，两者都不可能出现冒号，无歧义。
     */
    fun transcriptId(videoId: String, partId: Long): String = "$videoId:$partId"

    fun toDomain(entity: TranscriptEntity, segments: List<TranscriptSegmentEntity>): Transcript = Transcript(
        videoId = entity.videoId,
        partId = entity.partId,
        source = entity.source,
        segments = segments.sortedBy { it.orderIndex }.map(::toSegment),
        language = entity.language,
        createdAt = entity.createdAt,
    )

    fun toSegment(entity: TranscriptSegmentEntity): TranscriptSegment = TranscriptSegment(
        segmentId = entity.segmentId,
        videoId = entity.videoId,
        partId = entity.partId,
        orderIndex = entity.orderIndex,
        startTime = entity.startTime,
        endTime = entity.endTime,
        text = entity.text,
        provider = entity.provider,
        model = entity.model,
        timestampType = entity.timestampType,
    )

    fun toEntity(transcript: Transcript): TranscriptEntity = TranscriptEntity(
        transcriptId = transcriptId(transcript.videoId, transcript.partId),
        videoId = transcript.videoId,
        partId = transcript.partId,
        source = transcript.source,
        language = transcript.language,
        createdAt = transcript.createdAt,
    )

    /**
     * 片段 → Entity 列表。
     *
     * 每个片段都带上 `videoId` / `partId` 的**冗余副本**：这是有意为之的反范式。
     * 检索（`WHERE videoId = ? AND partId = ?`）与「删除某视频的全部分片」都要按这两列过滤，
     * 若只存在头表上，每次检索都得先 JOIN 一次 transcripts。写放大换查询直连，值得。
     */
    fun toSegmentEntities(transcriptId: String, transcript: Transcript): List<TranscriptSegmentEntity> =
        transcript.segments.map { s ->
            TranscriptSegmentEntity(
                segmentId = s.segmentId,
                transcriptId = transcriptId,
                videoId = s.videoId,
                partId = s.partId,
                orderIndex = s.orderIndex,
                startTime = s.startTime,
                endTime = s.endTime,
                text = s.text,
                provider = s.provider,
                model = s.model,
                timestampType = s.timestampType,
            )
        }
}
