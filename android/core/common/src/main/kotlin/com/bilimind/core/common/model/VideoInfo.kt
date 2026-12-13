package com.bilimind.core.common.model

/** B站视频元数据。任何字段获取失败时为 null，禁止编造。 */
data class VideoInfo(
    val bvid: String,
    val aid: Long,
    val title: String,
    val ownerName: String,
    val coverUrl: String?,
    val desc: String,
    val durationMs: Long,
    val parts: List<VideoPart>,
    val subtitleTracks: List<SubtitleTrack>,
    val fetchedAt: Long,
    /** 数据来源说明，例如 "Bilibili Web API" 或 "用户手动录入"，用于透明展示。 */
    val sourceNote: String = "",
)

data class VideoPart(
    val cid: Long,
    val page: Int,
    val title: String,
    val durationMs: Long,
)

data class SubtitleTrack(
    val lan: String,
    val lanDoc: String,
    val url: String,
    val isAiGenerated: Boolean,
)
