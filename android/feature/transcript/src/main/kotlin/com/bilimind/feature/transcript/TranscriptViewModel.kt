package com.bilimind.feature.transcript

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.repo.TranscriptRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 转写页状态。
 *
 * [timestampType] 是整份转写的**可信度标签**，UI 必须按它决定能不能显示时间；
 * 它由 [TranscriptUiState.reliableTimestamps] 换算成布尔，避免每个 Composable
 * 各自去比对枚举（那样一旦有人写错分支就会漏掉防幻觉检查）。
 */
data class TranscriptUiState(
    val loading: Boolean = true,
    val bvid: String = "",
    val partId: Long = 0L,
    /** 视频标题。契约里 `Transcript` 不带标题，所以由调用方传入，用于页面顶部展示。 */
    val title: String = "",
    val segments: List<TranscriptSegment> = emptyList(),
    val timestampType: TimestampType = TimestampType.UNKNOWN,
    /** 当前搜索词。空串表示未在搜索。 */
    val keyword: String = "",
    /** 命中段落的 segmentId 集合，用于列表高亮。 */
    val matchIds: Set<String> = emptySet(),
    val searching: Boolean = false,
    /** 用户可见的错误文案。 */
    val error: String? = null,
    /** 库里没有这份转写（不是错误，是一种正常结果）。 */
    val missing: Boolean = false,
) {
    /**
     * 是否允许在界面上显示时间。
     *
     * 这是防幻觉红线的**唯一入口**（docs：无可靠时间戳时禁止输出 startMs/endMs）。
     * 任何要显示时间的 Composable 都必须先过这一关，不允许自己另写判断。
     */
    val reliableTimestamps: Boolean
        get() = TimestampFormatter.hasReliableTimestamps(timestampType)

    val showEmpty: Boolean
        get() = !loading && segments.isEmpty() && !missing
}

/**
 * 转写页 ViewModel。
 *
 * 依赖只有 [TranscriptRepository] **接口**：feature 模块不准 import `com.bilimind.data.*`
 * 或 `com.bilimind.core.database.*`，实现由 `:app` 的组合根注入。
 *
 * 为什么不用 `observeTranscript` 作主数据源：本页是"打开某一份已有转写"，
 * 一次性读取更贴合语义；而且搜索要基于已加载的段落做增量标记，
 * 若同时订阅整表变化，容易出现"搜索高亮突然消失"的竞态。
 */
class TranscriptViewModel(
    private val repository: TranscriptRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(TranscriptUiState())
    val uiState: StateFlow<TranscriptUiState> = _uiState.asStateFlow()

    /** 加载任务。切换视频时要取消上一次，否则旧结果可能覆盖新视频的段落。 */
    private var loadJob: Job? = null

    /** 搜索任务。用于实现防抖：连续输入时只让最后一次真正查库。 */
    private var searchJob: Job? = null

    /** 最近一次加载的参数，供 [retry] 使用。 */
    private var lastBvid: String = ""
    private var lastPartId: Long = 0L
    private var lastTitle: String = ""

    /**
     * 加载指定分 P 的转写。
     *
     * [title] 由调用方提供：`Transcript` 模型里没有标题字段，而页面顶部需要它，
     * 所以不从仓库里编造，直接由上层带过来（首页/解析页此时本来就握着 [VideoInfo]）。
     */
    fun load(bvid: String, partId: Long, title: String = "") {
        lastBvid = bvid
        lastPartId = partId
        lastTitle = title

        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                loading = true,
                error = null,
                missing = false,
                bvid = bvid,
                partId = partId,
                title = title,
                keyword = "",
                matchIds = emptySet(),
                searching = false,
            )

            val transcript: Transcript? = try {
                repository.getTranscript(bvid, partId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AppException) {
                publish(e.error.message, e.error.logLine())
                return@launch
            } catch (e: Throwable) {
                AppLogger.e(TAG, "读取转写失败：" + e::class.java.simpleName, e)
                publish("读取转写失败，请重试", "op=load throwable=" + e::class.java.simpleName)
                return@launch
            }

            if (transcript == null) {
                // 没有转写不是错误：这个分 P 可能还没转写过。用 missing 表达，
                // 让 UI 给出"去转写"的引导，而不是一个红色错误。
                _uiState.value = _uiState.value.copy(
                    loading = false,
                    segments = emptyList(),
                    timestampType = TimestampType.UNKNOWN,
                    missing = true,
                )
                return@launch
            }

            _uiState.value = _uiState.value.copy(
                loading = false,
                segments = transcript.segments,
                // 标题优先用调用方给的；为空时退回 videoId，至少让用户知道在看哪个视频。
                title = title.ifBlank { transcript.videoId },
                timestampType = resolveTimestampType(transcript.segments),
                missing = false,
            )
        }
    }

    /**
     * 搜索。空关键词等于清除搜索。
     *
     * 防抖 250ms：输入框每敲一个字都会触发，直接查库会把主线程之外也压满，
     * 而且结果闪烁。250ms 是"人打字停顿"的经验值。
     */
    fun search(keyword: String) {
        val trimmed = keyword.trim()
        searchJob?.cancel()

        if (trimmed.isEmpty()) {
            _uiState.value = _uiState.value.copy(keyword = "", matchIds = emptySet(), searching = false)
            return
        }

        // 立刻把输入回显到 state（受控输入框需要），命中集合等查询结果回来再填。
        _uiState.value = _uiState.value.copy(keyword = keyword, searching = true)

        val bvid = lastBvid
        searchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            if (bvid.isBlank()) {
                _uiState.value = _uiState.value.copy(searching = false)
                return@launch
            }
            val hits: List<TranscriptSegment> = try {
                repository.searchSegments(bvid, trimmed, SEARCH_LIMIT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 搜索失败不该清空已加载的转写，也不该弹错误横幅打断阅读：
                // 只把 searching 收掉，搜索框旁边由 UI 显示"没有匹配"即可。
                AppLogger.w(TAG, "搜索失败：" + e::class.java.simpleName)
                _uiState.value = _uiState.value.copy(searching = false, matchIds = emptySet())
                return@launch
            }

            // 查询期间用户可能已经改了词或换了视频；此时丢弃这次结果，避免高亮错位。
            if (_uiState.value.keyword.trim() != trimmed) return@launch

            _uiState.value = _uiState.value.copy(
                searching = false,
                // 只取 segmentId：UI 要用它去和列表里已加载的段落比对，
                // 搜索结果可能来自别的分 P（仓库按 bvid 搜），所以不能靠下标。
                matchIds = hits.map { it.segmentId }.toSet(),
            )
        }
    }

    /** 清空搜索。 */
    fun clearSearch() {
        searchJob?.cancel()
        _uiState.value = _uiState.value.copy(keyword = "", matchIds = emptySet(), searching = false)
    }

    /** 重试加载（沿用上次参数）。 */
    fun retry() {
        if (lastBvid.isBlank()) return
        load(lastBvid, lastPartId, lastTitle)
    }

    /** 关掉错误横幅。 */
    fun dismissError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    /**
     * 从段落推导整份转写的时间戳可信度。
     *
     * 取值规则是"取**最低**保证"，而不是"有句级就算句级"：
     * 顶部徽标是对整份转写的承诺，只要有一段不是真实句级时间，
     * 就不能对外宣称"精确到句"。逐段的显示还另有 `startTime != null` 兜底。
     *
     * 这里用 when 穷尽 [TimestampType]，将来加新成员会编译报错，
     * 逼人明确"新类型算不算可靠"，而不是被默认分支静默放过。
     */
    private fun resolveTimestampType(segments: List<TranscriptSegment>): TimestampType {
        if (segments.isEmpty()) return TimestampType.UNKNOWN
        var allSentence = true
        var anyChunk = false
        for (segment in segments) {
            when (segment.timestampType) {
                TimestampType.SENTENCE_LEVEL -> Unit
                TimestampType.CHUNK_LEVEL -> {
                    allSentence = false
                    anyChunk = true
                }
                TimestampType.UNKNOWN -> allSentence = false
            }
        }
        return when {
            allSentence -> TimestampType.SENTENCE_LEVEL
            anyChunk -> TimestampType.CHUNK_LEVEL
            else -> TimestampType.UNKNOWN
        }
    }

    private fun publish(userMessage: String, logLine: String) {
        AppLogger.w(TAG, "转写页失败：" + logLine)
        _uiState.value = _uiState.value.copy(
            loading = false,
            error = userMessage.ifBlank { "操作没有完成，请重试" },
        )
    }

    private companion object {
        const val TAG = "TranscriptViewModel"

        /** 搜索防抖窗口（毫秒）。 */
        const val SEARCH_DEBOUNCE_MS = 250L

        /** 单次搜索最多取多少条命中。取 50：足够覆盖一个分 P 内的常见命中量。 */
        const val SEARCH_LIMIT = 50
    }
}

/** 手写 Factory，理由见 `DownloadViewModelFactory`（本工程手写依赖装配，不引 Hilt）。 */
class TranscriptViewModelFactory(
    private val repository: TranscriptRepository,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(TranscriptViewModel::class.java)) {
            "TranscriptViewModelFactory 不能创建 " + modelClass.name
        }
        return TranscriptViewModel(repository) as T
    }
}
