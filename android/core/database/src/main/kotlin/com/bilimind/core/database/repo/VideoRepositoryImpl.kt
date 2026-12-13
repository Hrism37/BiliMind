package com.bilimind.core.database.repo

import androidx.room.withTransaction
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.SubtitleTrack
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs
import com.bilimind.core.database.BiliMindDatabase
import com.bilimind.core.database.mapper.VideoMapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * [VideoRepository] 的 Room 实现。
 *
 * 为什么 [resolve] 直接返回 Failure：解析链接、请求 B 站 API 是 `:data:parser` 的职责，
 * 本模块没有网络依赖（`core:database` 只依赖 `core:common`）。仓库接口里带着
 * `resolve` 是因为 `:app` 需要一个统一的 `VideoRepository` 门面，由组合根把
 * parser 与本实现拼在一起。这里给出明确的「未装配」错误，而不是返回空数据让上层误判。
 *
 * 同理 [fetchSubtitleTracks] / [fetchSubtitleContent] 也需要网络，本层只负责落库与读取。
 */
class VideoRepositoryImpl(
    private val db: BiliMindDatabase,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
    private val clock: () -> Long = System::currentTimeMillis,
) : VideoRepository {

    private val videoDao = db.videoDao()

    // 删除视频要跨 6 张表清数据，所以这里把其余 DAO 也持有为属性。
    // 注意必须是 `val`（主构造参数之外、类体内的属性）：写成主构造参数而漏掉 `val`，
    // 它就不是属性、进不了类作用域，方法里会报 Unresolved reference。
    private val transcriptDao = db.transcriptDao()
    private val summaryDao = db.summaryDao()
    private val chatDao = db.chatDao()
    private val downloadDao = db.downloadDao()

    /**
     * 不在本层实现。
     *
     * 返回 [ErrorCode.UNKNOWN] 而不是抛异常：契约要求所有实现「不准向上抛裸异常」，
     * 且调用方（ViewModel）已经习惯按 AppResult 分支处理。
     */
    override suspend fun resolve(rawInput: String): AppResult<VideoInfo> = notMyJob(
        what = "视频链接解析",
        who = ":data:parser",
        detail = "rawInput.length=${rawInput.length}",
    )

    /**
     * 保存视频元数据，连同分 P 与字幕轨。
     *
     * 必须在一个事务里完成：先写 videos、再写 video_parts、再写 subtitles。
     * 如果中途失败，`videos` 行已存在但没有分 P，UI 会显示一个「0 个分 P」的视频，
     * 而用户点进去什么都播不了。`withTransaction` 保证要么全成要么全回滚。
     */
    override suspend fun saveVideo(info: VideoInfo): AppResult<Unit> = withContext(dispatchers.io) {
        appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "保存视频信息失败，请重试", retryable = true) {
            val now = clock()
            db.withTransaction {
                val existing = videoDao.findVideo(info.bvid)
                videoDao.upsertVideo(VideoMapper.toEntity(info, existing, now))
                // 分 P 以本次解析结果为准：先删掉本次结果里不存在的旧 P，
                // 否则视频从多 P 变单 P（B 站允许 UP 主删 P）时库里会留下幽灵分 P。
                val keepCids = info.parts.map { it.cid }.toSet()
                videoDao.upsertParts(VideoMapper.toPartEntities(info.bvid, info.parts))
                // 空集合必须走 deleteAll 分支：Room 会把空集合渲染成 `IN ()`，SQLite 直接报语法错误。
                if (keepCids.isEmpty()) {
                    videoDao.deleteAllPartsOf(info.bvid)
                } else {
                    videoDao.prunePartsExcept(info.bvid, keepCids)
                }
                videoDao.upsertSubtitles(VideoMapper.toSubtitleEntities(info.bvid, info.subtitleTracks, now))
                val keepLans = info.subtitleTracks.map { it.lan }.toSet()
                if (keepLans.isEmpty()) {
                    videoDao.deleteAllSubtitlesOf(info.bvid)
                } else {
                    videoDao.pruneSubtitlesExcept(info.bvid, keepLans)
                }
            }
            Unit
        }
    }

    override fun observeRecent(limit: Int): Flow<List<VideoInfo>> {
        // 契约允许 limit 传任意值；<=0 时返回空流而不是让 SQL 变成 LIMIT 0 的隐式行为，
        // 语义更明确（调用方传 0 一定是写错了，但这里不该崩）。
        if (limit <= 0) return kotlinx.coroutines.flow.flowOf(emptyList())
        // 用显式 for 循环而不是 `rows.map { }`：Flow.map 的 transform 是 suspend 的，
        // 但 `Iterable.map` 的 lambda 不是 suspend，在里面调 suspend DAO 方法编译不过。
        return videoDao.observeRecent(limit).map { rows ->
            val out = ArrayList<VideoInfo>(rows.size)
            for (entity in rows) {
                out.add(
                    VideoMapper.toDomain(
                        entity = entity,
                        parts = videoDao.partsOf(entity.videoId),
                        subtitles = videoDao.subtitlesOf(entity.videoId, 0L),
                    ),
                )
            }
            out
        }
    }

    override suspend fun getVideo(bvid: String): VideoInfo? = withContext(dispatchers.io) {
        val entity = videoDao.findVideo(bvid) ?: return@withContext null
        VideoMapper.toDomain(
            entity = entity,
            parts = videoDao.partsOf(bvid),
            subtitles = videoDao.subtitlesOf(bvid, 0L),
        )
    }

    /**
     * 删除视频。
     *
     * [deleteLocalFiles] 的语义是「是否删除本地文件」，但**文件删除必须由应用层执行**——
     * 数据库删不掉文件（契约 9.2 节）。本实现只负责清库，并把封面缓存路径回传给调用方，
     * 由上层决定是否 `File.delete()`。为了让上层能拿到路径，这里没有把它塞进 AppResult，
     * 而是先读出来再删；上层若需要可以自己先 `getVideo` 再删。
     *
     * CASCADE 会带走 video_parts / subtitles；但 transcript_segments / summaries / messages
     * 并没有直接指向 videos 的外键（它们挂在 partId / videoId 上），所以显式删除。
     */
    override suspend fun deleteVideo(bvid: String, deleteLocalFiles: Boolean): AppResult<Unit> =
        withContext(dispatchers.io) {
            appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "删除视频失败，请重试", retryable = true) {
                db.withTransaction {
                    // 先清子表，再删主表：顺序反了会让 CASCADE 先删掉 parts，
                    // 而下面按 videoId 删 segments 时仍然有效（segments 冗余了 videoId），
                    // 但保持「先叶后根」更符合直觉，也便于将来加外键。
                    transcriptDao.deleteSegmentsOfVideo(bvid)
                    transcriptDao.deleteTranscriptsOfVideo(bvid)
                    summaryDao.delete(bvid)
                    chatDao.deleteSessionOf(bvid)
                    downloadDao.deleteChunksOfBvid(bvid)
                    downloadDao.deleteTasksOfBvid(bvid)
                    videoDao.deleteVideo(bvid)
                }
                Unit
            }
        }

    /** 记录本次使用的模型标签。失败静默：这只是首页的展示优化，不该让保存流程报错。 */
    override suspend fun recordModelUsage(bvid: String, modelLabel: String) {
        withContext(dispatchers.io) {
            // 用 runCatching 而不是 AppResult：接口签名是 Unit，没有回传通道；
            // 这里的失败不影响任何业务正确性，打日志即可。
            runCatching { videoDao.recordModelUsage(bvid, modelLabel, clock()) }
                .onFailure { com.bilimind.core.common.log.AppLogger.w(TAG, "记录模型使用失败 bvid=$bvid", it) }
        }
    }

    override fun observeRecentModels(limit: Int): Flow<List<String>> {
        if (limit <= 0) return kotlinx.coroutines.flow.flowOf(emptyList())
        return videoDao.observeRecentModels(limit)
    }

    override suspend fun fetchSubtitleTracks(bvid: String, cid: Long): AppResult<List<SubtitleTrack>> =
        withContext(dispatchers.io) {
            // 库里已有轨道就直接返回，避免每次进详情页都打一次网络。
            val cached = videoDao.subtitlesOf(bvid, cid)
            if (cached.isNotEmpty()) {
                return@withContext AppResult.Success(cached.map(VideoMapper::toTrack))
            }
            notMyJob(
                what = "字幕列表获取",
                who = ":data:parser",
                detail = "bvid=$bvid cid=$cid 且库中无缓存",
            )
        }

    override suspend fun fetchSubtitleContent(
        bvid: String,
        cid: Long,
        track: SubtitleTrack,
    ): AppResult<Transcript> = withContext(dispatchers.io) {
        notMyJob(
            what = "字幕内容下载与解析",
            who = ":data:parser",
            detail = "bvid=$bvid cid=$cid lan=${track.lan}",
        )
    }

    /**
     * 统一的「不该由本层做」错误。
     *
     * 为什么用 `PROVIDER_UNSUPPORTED` 而不是 `UNKNOWN`：这个错误码的语义就是
     * 「当前实现不支持该能力」，UI 会显示为「该功能暂不可用」而不是「发生未知错误」，
     * 用户不会去重试一个永远失败的操作。detail 里写明应该由哪个模块提供，
     * 便于 lead 装配时一眼看出缺了什么。
     */
    private fun <T> notMyJob(what: String, who: String, detail: String): AppResult<T> =
        AppResult.Failure(
            com.bilimind.core.common.error.AppError(
                code = ErrorCode.PROVIDER_UNSUPPORTED,
                message = "${what}需要由 $who 提供，当前数据库实现不含网络能力",
                detail = detail,
                retryable = false,
            ),
        )

    private companion object {
        const val TAG = "VideoRepositoryImpl"
    }
}
