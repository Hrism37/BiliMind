package com.bilimind.feature.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.DownloadRepository
import com.bilimind.core.common.repo.SummaryRepository
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 资料库界面的完整状态。
 *
 * [videos] 是**已经过搜索与筛选、排好序**的结果（界面直接渲染），
 * [totalCount] 是未经筛选的总记录数，仅用于区分「一条记录都没有」与「筛选/搜索后为空」两种空态。
 * [statuses] 保存每条记录的总结/转写/下载失败标记，供筛选与状态胶囊共用——它来自
 * 另三张表，不在 [VideoInfo] 里，只能由 ViewModel 侧补齐。
 */
data class LibraryUiState(
    val videos: List<VideoInfo> = emptyList(),
    val query: String = "",
    val statusFilter: LibraryFilter = LibraryFilter.ALL,
    val sort: LibrarySort = LibrarySort.RECENT,
    val loading: Boolean = true,
    val error: AppError? = null,
    val totalCount: Int = 0,
    val statuses: Map<String, LibraryStatus> = emptyMap(),
)

/**
 * 资料库的 ViewModel。
 *
 * 数据来源（全部通过 core:common 的仓库接口，不直接碰数据库/网络实现）：
 * - 列表：[VideoRepository.observeRecent]（Flow，库里变化自动推送）；
 * - 状态胶囊与筛选：[SummaryRepository.getSummary]、[TranscriptRepository.getTranscript]、
 *   [DownloadRepository.observeTasks] 推导出 [LibraryStatus]；
 * - 删除：[VideoRepository.deleteVideo]。
 *
 * 为什么状态要单独查而不用 `observeSummary` 逐条订阅：视频最多 200 条，逐条订阅会产生
 * 200 条 Flow 与 200 个协程；一次性查一遍（有总结的跳过转写查询）更可控，刷新时机由
 * [refresh] 显式控制（页面 ON_RESUME 与顶栏刷新按钮都会调用）。
 *
 * @param videoRepository 视频元数据与删除
 * @param summaryRepository 判断「有总结」
 * @param transcriptRepository 判断「仅转写」
 * @param downloadRepository 判断「失败」（下载任务失败）
 */
class LibraryViewModel(
    private val videoRepository: VideoRepository,
    private val summaryRepository: SummaryRepository,
    private val transcriptRepository: TranscriptRepository,
    private val downloadRepository: DownloadRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LibraryUiState())

    /** 界面订阅的唯一状态源。 */
    val uiState: StateFlow<LibraryUiState> = _uiState.asStateFlow()

    /** 未经搜索/筛选的原始列表；顺序即仓库的最近使用顺序。 */
    private var allVideos: List<VideoInfo> = emptyList()

    /** 与 [allVideos] 对应的状态映射；bvid 为键。 */
    private var statuses: Map<String, LibraryStatus> = emptyMap()

    /** 当前存在 FAILED 下载任务的 bvid 集合；单独保存，避免每次写状态都重查下载表。 */
    private var failedBvids: Set<String> = emptySet()

    /** observeRecent 的订阅任务；Flow 取消后会重新订阅（refresh）。 */
    private var observeJob: Job? = null

    /** 状态查询任务；视频列表连续变化时取消旧查询，避免旧结果覆盖新结果。 */
    private var statusJob: Job? = null

    init {
        observeVideos()
        observeFailedDownloads()
    }

    /** 更新搜索关键词并立即重算当前列表（不重新查库）。 */
    fun setQuery(query: String) {
        _uiState.update { it.copy(query = query) }
        rebuildList()
    }

    /** 切换状态筛选并立即重算当前列表。 */
    fun setFilter(filter: LibraryFilter) {
        _uiState.update { it.copy(statusFilter = filter) }
        rebuildList()
    }

    /** 切换排序方式并立即重算当前列表。 */
    fun setSort(sort: LibrarySort) {
        _uiState.update { it.copy(sort = sort) }
        rebuildList()
    }

    /**
     * 刷新资料库。
     *
     * 两种情形：
     * - 订阅仍在进行：数据由仓库 Flow 推送，无需重订；但总结/转写可能在详情页刚生成
     *   （它们不会触发 videos 表的 Flow），所以重查一次状态，保证「有总结/仅转写」是最新的。
     * - 订阅已结束（上次加载失败）：清掉错误并重新订阅。
     */
    fun refresh() {
        _uiState.update { it.copy(error = null) }
        val job = observeJob
        if (job != null && job.isActive) {
            // 上一次状态查询还在进行时不重复发起：init/进入页面时 observeVideos 已经触发过一次，
            // ON_RESUME 紧接着再调 refresh 时直接跳过，避免同一批视频连查两遍。
            if (statusJob?.isActive != true) {
                refreshStatuses(allVideos)
            }
            return
        }
        observeVideos()
    }

    /** 关闭错误提示；不触发重试。 */
    fun dismissError() {
        _uiState.update { it.copy(error = null) }
    }

    /**
     * 删除一条视频记录。
     *
     * [deleteLocalFiles] 原样透传给 [VideoRepository.deleteVideo]：是否真正删除本地文件由
     * 仓库实现决定（当前 Room 实现只清库，文件清理由应用层的仓库包装负责）。
     * 删除成功后不手动改列表：仓库的 observeRecent 会因 videos 表变化自动推送新列表，
     * 由 Flow 驱动 UI 是唯一数据来源，避免本地状态与库不一致。
     */
    fun deleteVideo(videoId: String, deleteLocalFiles: Boolean) {
        viewModelScope.launch {
            when (val result = videoRepository.deleteVideo(videoId, deleteLocalFiles)) {
                is AppResult.Success -> {
                    _uiState.update { it.copy(error = null) }
                }
                is AppResult.Failure -> {
                    _uiState.update { it.copy(error = result.error) }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 内部订阅与派生
    // -------------------------------------------------------------------------

    private fun observeVideos() {
        observeJob?.cancel()
        _uiState.update { it.copy(loading = true, error = null) }
        observeJob = viewModelScope.launch {
            videoRepository.observeRecent(RECENT_LIMIT)
                .catch { throwable ->
                    // 只处理数据流本身的异常：把错误转成可重试的错误态，
                    // 不让异常冒泡到 viewModelScope 把整个进程带崩。
                    AppLogger.e(TAG, "订阅资料库视频列表失败", throwable)
                    _uiState.update { it.copy(loading = false, error = loadError(throwable)) }
                }
                .collect { videos ->
                    allVideos = videos
                    _uiState.update {
                        it.copy(
                            loading = false,
                            error = null,
                            totalCount = videos.size,
                        )
                    }
                    rebuildList()
                    refreshStatuses(videos)
                }
        }
    }

    /**
     * 订阅下载任务，只关心「哪些 bvid 存在失败任务」。
     *
     * 为什么失败订阅本身静默处理：下载状态只是资料库的状态胶囊/筛选之一，
     * 下载表读不到不该让整个资料库变成错误页；记日志即可，胶囊不显示失败。
     */
    private fun observeFailedDownloads() {
        viewModelScope.launch {
            downloadRepository.observeTasks()
                .catch { throwable ->
                    AppLogger.w(TAG, "订阅下载任务失败，资料库暂不显示下载失败状态", throwable)
                }
                .collect { tasks ->
                    val fresh = tasks
                        .asSequence()
                        .filter { it.state == DownloadState.FAILED && it.bvid.isNotEmpty() }
                        .map { it.bvid }
                        .toSet()
                    if (fresh == failedBvids) return@collect
                    failedBvids = fresh
                    if (statuses.isEmpty()) {
                        // 状态还没算出来（视频列表尚未发射）：等 refreshStatuses 算完会合并 failedBvids。
                        return@collect
                    }
                    // 只更新失败标记，不重查总结/转写：下载状态变化与它们无关。
                    val merged = statuses.mapValues { (bvid, status) ->
                        status.copy(downloadFailed = bvid in fresh)
                    }
                    statuses = merged
                    _uiState.update { it.copy(statuses = merged) }
                    rebuildList()
                }
        }
    }

    /** 用当前 query / filter / sort 重新计算界面可见列表；状态不变，仅替换 videos。 */
    private fun rebuildList() {
        _uiState.update { state ->
            state.copy(
                videos = filterAndSortVideos(
                    videos = allVideos,
                    statuses = statuses,
                    query = state.query,
                    filter = state.statusFilter,
                    sort = state.sort,
                ),
            )
        }
    }

    /**
     * 重算所有视频的状态。
     *
     * 先取消上一次查询再启动新的：视频列表变化（如删除/新解析）时，旧查询的结果可能晚到，
     * 若让它覆盖新结果，会把已删除的视频状态留在胶囊/筛选里。
     */
    private fun refreshStatuses(videos: List<VideoInfo>) {
        statusJob?.cancel()
        if (videos.isEmpty()) {
            statuses = emptyMap()
            _uiState.update { it.copy(statuses = emptyMap()) }
            rebuildList()
            return
        }
        statusJob = viewModelScope.launch {
            val fresh = HashMap<String, LibraryStatus>(videos.size)
            for (video in videos) {
                fresh[video.bvid] = resolveStatus(video)
            }
            // 查询期间下载任务可能又变了：以查询结束时的 failedBvids 为准再合并一次，
            // 避免把「刚变成失败」的任务标成未失败。
            val reconciled = fresh.mapValues { (bvid, status) ->
                status.copy(downloadFailed = bvid in failedBvids)
            }
            statuses = reconciled
            _uiState.update { it.copy(statuses = reconciled) }
            rebuildList()
        }
    }

    /**
     * 查询单条视频的总结/转写状态。
     *
     * 单条状态查询失败不应让整个资料库报错：记日志后按「没有」处理，
     * 用户仍能看到列表、打开视频；刷新页面即可重新获取。
     */
    private suspend fun resolveStatus(video: VideoInfo): LibraryStatus {
        val hasSummary = try {
            summaryRepository.getSummary(video.bvid) != null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "读取总结状态失败 bvid=${video.bvid}", e)
            false
        }
        // 已有总结时不必再查转写：「仅转写」的含义就是「无总结」，查了也不会被用上，
        // 省掉每个分 P 一次数据库查询。
        val hasTranscript = if (hasSummary) false else checkHasTranscript(video)
        return LibraryStatus(hasSummary = hasSummary, hasTranscript = hasTranscript)
    }

    /**
     * 该视频任一分 P 存在转写记录即视为「有转写」。
     *
     * 为什么逐分 P 查：TranscriptRepository 只提供 `getTranscript(bvid, cid)`，
     * 没有「按视频列转写」的接口；视频通常 1 个分 P，循环最多命中第一个就返回。
     */
    private suspend fun checkHasTranscript(video: VideoInfo): Boolean {
        return try {
            for (part in video.parts) {
                if (transcriptRepository.getTranscript(video.bvid, part.cid) != null) {
                    return true
                }
            }
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "读取转写状态失败 bvid=${video.bvid}", e)
            false
        }
    }

    /**
     * 把数据流异常转成用户可读的错误。
     *
     * 错误码用 [ErrorCode.UNKNOWN]：core:common 目前没有「数据库读取失败」的专用码，
     * 用 DB_WRITE_FAILED 会误导用户以为写入失败。
     */
    private fun loadError(throwable: Throwable): AppError = AppError(
        code = ErrorCode.UNKNOWN,
        // TODO 抽取到 strings.xml（资源尚未铺开，先硬编码中文）
        message = "资料库加载失败，请重试",
        detail = throwable::class.java.simpleName + ": " + (throwable.message ?: ""),
        retryable = true,
        cause = throwable,
    )

    private companion object {
        const val TAG = "LibraryViewModel"

        /** 资料库一次最多加载的记录数；与界面规划一致，避免无限增长拖慢状态查询。 */
        const val RECENT_LIMIT = 200
    }
}
