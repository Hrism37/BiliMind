package com.bilimind.app.di

import com.bilimind.core.common.model.SubtitleTrack
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.parser.BiliParser

/**
 * 把 [BiliParser] 的网络能力接到 [VideoRepository] 的本地存储实现上。
 *
 * 为什么需要这一层：`VideoRepositoryImpl`（`:core:database`）不做网络，
 * 它的 `resolve` / `fetchSubtitleTracks` / `fetchSubtitleContent` 只会返回
 * 「未装配」错误——那是故意的模块边界。仓库接口却把这些方法放在一起，
 * 由 `:app` 组合根用委托把网络部分转给 `:data:parser`，本地读写仍走 Room 实现。
 *
 * 只覆写需要网络的方法，其余（saveVideo/observeRecent/getVideo/deleteVideo…）
 * 全部委托给 [local]，不多写一行重复逻辑。
 */
class ParserVideoRepository(
    private val parser: BiliParser,
    private val local: VideoRepository,
) : VideoRepository by local {

    override suspend fun resolve(rawInput: String): AppResult<VideoInfo> =
        parser.resolve(rawInput)

    override suspend fun fetchSubtitleTracks(
        bvid: String,
        cid: Long,
    ): AppResult<List<SubtitleTrack>> = parser.fetchSubtitleTracks(bvid, cid)

    override suspend fun fetchSubtitleContent(
        bvid: String,
        cid: Long,
        track: SubtitleTrack,
    ): AppResult<Transcript> = parser.fetchSubtitleContent(bvid, cid, track)
}
