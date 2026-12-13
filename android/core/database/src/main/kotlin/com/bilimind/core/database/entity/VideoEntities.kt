package com.bilimind.core.database.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 视频主表，对应领域模型 `VideoInfo`。
 *
 * 为什么主键直接用 bvid：领域层 `VideoRepository` / `Transcript.videoId` / `SummaryDoc.videoId`
 * / `ChatRepository.ensureSession(bvid)` 全部以 bvid 作为视频标识。另造一个自增主键只会在每一层
 * 多一次映射，还会把「按 bvid 查」变成两次查询。
 *
 * 时间统一存毫秒：领域模型 `VideoInfo.durationMs` / `fetchedAt` 都是毫秒，B 站字幕时间戳也是毫秒，
 * 这里不做秒级换算，避免来回取整丢精度。
 */
@Entity(tableName = "videos", indices = [Index(value = ["lastAccessedAt"])])
data class VideoEntity(
    @PrimaryKey val videoId: String,
    val aid: Long,
    val title: String,
    val ownerName: String,
    val coverUrl: String?,
    /** 封面缓存到本地后的路径。领域模型没有这个字段，属于本层私有的缓存信息。 */
    val coverLocalPath: String?,
    /** 对应 `VideoInfo.desc`。列名不叫 desc，避免与 SQL 的 `ORDER BY ... DESC` 混淆。 */
    val description: String,
    val durationMs: Long,
    val fetchedAt: Long,
    /** 数据来源说明，原样透传给 UI 展示（例如 "Bilibili Web API"）。 */
    val sourceNote: String,
    /** 最近一次使用过的模型标签，供首页「最近使用的模型」直接读取，不必再查总结/对话表。 */
    val lastModelLabel: String?,
    val lastAccessedAt: Long,
    val createdAt: Long,
)

/**
 * 分 P 表，对应领域模型 `VideoPart`。
 *
 * 为什么主键是 cid：领域层 `Transcript.partId`、`TranscriptSegment.partId`、`SummaryDoc.partIds`
 * 和 `VideoRepository.fetchSubtitleTracks(bvid, cid)` 用的都是 cid（Long）。cid 在 B 站全局唯一，
 * 直接当主键可以让「按 partId 找分 P」零成本，也让下游表不必再带 bvid 才能定位分 P。
 */
@Entity(
    tableName = "video_parts",
    foreignKeys = [
        ForeignKey(
            entity = VideoEntity::class,
            parentColumns = ["videoId"],
            childColumns = ["videoId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    // 唯一索引同时承担两个职责：保证同一视频内 page 不重复；作为外键列 videoId 的索引
    // （复合索引的最左列是 videoId，满足 Room 对外键索引的要求），因此不再单建 videoId 索引。
    indices = [Index(value = ["videoId", "page"], unique = true)],
)
data class VideoPartEntity(
    @PrimaryKey val cid: Long,
    val videoId: String,
    /** 1 起的分 P 序号。 */
    val page: Int,
    val title: String,
    val durationMs: Long,
)

/**
 * 字幕轨表，对应领域模型 `SubtitleTrack`。
 *
 * 注意 [cid] 的语义：`VideoInfo.subtitleTracks` 是**视频级**快照，领域模型没有说明某条轨属于哪个分 P，
 * 因此本层无法得知 cid 时统一写 0（[UNKNOWN_CID]），不做猜测。等契约补上 partId 后可直接迁移。
 */
@Entity(
    tableName = "subtitles",
    indices = [Index(value = ["videoId", "cid", "lan"], unique = true)],
)
data class SubtitleEntity(
    @PrimaryKey val subtitleId: String,
    val videoId: String,
    /** 所属分 P 的 cid；未知时为 [UNKNOWN_CID]。 */
    val cid: Long,
    /** 语言代码，例如 "zh-CN" / "ai-zh"。 */
    val lan: String,
    /** 语言的中文显示名。 */
    val lanDoc: String,
    val url: String,
    val isAiGenerated: Boolean,
    val fetchedAt: Long,
) {
    companion object {
        /** 领域模型没有携带 cid 时的占位值。用 0 而不是 -1，是因为 cid 正常取值域不含 0。 */
        const val UNKNOWN_CID: Long = 0L
    }
}
