package com.bilimind.core.database.mapper

import com.bilimind.core.common.model.SubtitleTrack
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.model.VideoPart
import com.bilimind.core.database.entity.SubtitleEntity
import com.bilimind.core.database.entity.VideoEntity
import com.bilimind.core.database.entity.VideoPartEntity

/**
 * Entity ↔ 领域模型的映射。
 *
 * 为什么单独放一层而不是让 Entity 自己带 `toDomain()`：
 * Entity 是数据库结构的镜像，领域模型是契约；两者演化速度不同。
 * 映射集中在一个文件里，字段增删时只需要改一处，也便于写纯函数单测
 * （不依赖 Android，可直接 JVM 跑）。
 *
 * 这里刻意**不使用** Room 的 `@Relation` POJO：本模块的 DAO 都是「一条语句一个方法」，
 * 关系组装放在仓库层做，多一个 POJO 就多一份与 schema 同步维护的负担。
 *
 * 所有映射函数都是**纯函数**：无 IO、无系统时间调用。这样单测里可以断言
 * 「同一份 Entity 永远映射出同一个领域对象」。
 */
object VideoMapper {

    /**
     * Entity → [VideoInfo]。
     *
     * 分 P 按 page 升序、字幕轨按「人工优先 + lan 升序」排列：
     * SQL 的 `@Relation` 不保证顺序，而 UI 与 Flow 去重都依赖稳定顺序。
     */
    fun toDomain(entity: VideoEntity, parts: List<VideoPartEntity>, subtitles: List<SubtitleEntity>): VideoInfo =
        VideoInfo(
            bvid = entity.videoId,
            aid = entity.aid,
            title = entity.title,
            ownerName = entity.ownerName,
            coverUrl = entity.coverUrl,
            desc = entity.description,
            durationMs = entity.durationMs,
            parts = parts.sortedBy { it.page }.map(::toPart),
            subtitleTracks = subtitles
                .sortedWith(compareBy({ it.isAiGenerated }, { it.lan }))
                .map(::toTrack),
            fetchedAt = entity.fetchedAt,
            sourceNote = entity.sourceNote,
        )

    fun toPart(entity: VideoPartEntity): VideoPart = VideoPart(
        cid = entity.cid,
        page = entity.page,
        title = entity.title,
        durationMs = entity.durationMs,
    )

    fun toTrack(entity: SubtitleEntity): SubtitleTrack = SubtitleTrack(
        lan = entity.lan,
        lanDoc = entity.lanDoc,
        url = entity.url,
        isAiGenerated = entity.isAiGenerated,
    )

    /**
     * [VideoInfo] → Entity。
     *
     * 为什么要保留旧的 `createdAt` / `lastAccessedAt` / `coverLocalPath`：
     * 领域模型没有这三个字段，但它们是本层私有状态。重新保存视频元数据时若直接用默认值
     * 覆盖，首页排序会全部塌到「刚刚」，封面缓存路径也会丢，用户会看到封面重新闪一次。
     * 因此调用方传入 [existing]（库里已有的行），本函数只更新领域模型能表达的那些列。
     */
    fun toEntity(info: VideoInfo, existing: VideoEntity?, now: Long): VideoEntity = VideoEntity(
        videoId = info.bvid,
        aid = info.aid,
        title = info.title,
        ownerName = info.ownerName,
        coverUrl = info.coverUrl,
        coverLocalPath = existing?.coverLocalPath,
        description = info.desc,
        durationMs = info.durationMs,
        fetchedAt = info.fetchedAt,
        sourceNote = info.sourceNote,
        lastModelLabel = existing?.lastModelLabel,
        lastAccessedAt = now,
        createdAt = existing?.createdAt ?: now,
    )

    /** [VideoInfo.parts] → Entity 列表。videoId 由调用方给出，因为 `VideoPart` 自身不带 bvid。 */
    fun toPartEntities(videoId: String, parts: List<VideoPart>): List<VideoPartEntity> =
        parts.map { p ->
            VideoPartEntity(
                cid = p.cid,
                videoId = videoId,
                page = p.page,
                title = p.title,
                durationMs = p.durationMs,
            )
        }

    /**
     * [VideoInfo.subtitleTracks] → Entity 列表。
     *
     * 领域模型的 `SubtitleTrack` 不带 cid，所以 cid 一律写 [SubtitleEntity.UNKNOWN_CID]，
     * 表示「这条轨属于整个视频、分 P 未知」。绝不猜测某条轨属于哪个 P。
     */
    fun toSubtitleEntities(videoId: String, tracks: List<SubtitleTrack>, now: Long): List<SubtitleEntity> =
        tracks.map { t ->
            SubtitleEntity(
                subtitleId = "$videoId:${t.lan}",
                videoId = videoId,
                cid = SubtitleEntity.UNKNOWN_CID,
                lan = t.lan,
                lanDoc = t.lanDoc,
                url = t.url,
                isAiGenerated = t.isAiGenerated,
                fetchedAt = now,
            )
        }
}
