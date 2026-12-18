package com.bilimind.feature.transcript

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.repo.PreferencesStore
import com.bilimind.core.common.repo.ReaderPositionStore
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.repo.UserPreferences
import com.bilimind.core.common.repo.VideoRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

/**
 * 转写页状态。
 *
 * [timestampType] 是整份转写的**可信度标签**，UI 必须按它决定能不能显示时间；
 * 它由 [TranscriptUiState.reliableTimestamps] 换算成布尔，避免每个 Composable
 * 各自去比对枚举（那样一旦有人写错分支就会漏掉防幻觉检查）。
 *
 * [segments] 已经按 `orderIndex` 排好序：界面渲染顺序、搜索命中下标、阅读位置
 * 保存的都是这里的段下标；导出用的 [TranscriptExport] 也按 `orderIndex` 排序，
 * 三处口径必须一致，否则「搜到第 3 处」「恢复到第 3 段」「导出的第 3 条」会对不上。
 */
data class TranscriptUiState(
    val loading: Boolean = true,
    val bvid: String = "",
    val partId: Long = 0L,
    /** 视频标题。契约里 `Transcript` 不带标题，所以由调用方传入，用于页面顶部展示。 */
    val title: String = "",
    val segments: List<TranscriptSegment> = emptyList(),
    /**
     * 当前转写全文（已按 orderIndex 排好序）。
     *
     * 菜单里的复制/导出需要 `Transcript` 的 `videoId`、`source` 与 `segments`，
     * 这些信息不能从 [bvid]/[segments] 完整拼回来（`source` 会丢），所以直接保留原始对象。
     * 加载失败/无转写时为 null。
     */
    val transcript: Transcript? = null,
    val timestampType: TimestampType = TimestampType.UNKNOWN,
    /** 当前搜索词。空串表示未在搜索；保留用户原始输入（含首尾空格），匹配时再 trim。 */
    val keyword: String = "",
    /** 命中段落的 segmentId 集合，用于列表高亮。 */
    val matchIds: Set<String> = emptySet(),
    /**
     * 命中段落在 [segments] 里的下标列表，按阅读顺序升序。
     *
     * 为什么不用 `repository.searchSegments` 的跨库搜索结果：那个接口按 bvid 跨分 P 搜索、
     * 且上限 50 条，既不能定位「第 N / M 处」，也无法跳转到本页 LazyColumn 的条目；
     * 本页打开时已经把整份转写读进内存，直接在内存里做不区分大小写的匹配，
     * 「第 N / M 处」计数、上下跳转、高亮三件事才能共享同一份命中顺序。
     */
    val matchIndices: List<Int> = emptyList(),
    /** 当前定位到 [matchIndices] 的第几项（0 基）；-1 表示没有命中或未搜索。 */
    val matchIndex: Int = -1,
    /**
     * 「滚动到当前命中」的请求令牌；只有用户点上一处/下一处时才自增。
     *
     * 为什么不在输入关键词时自动滚动：搜索框位于 LazyColumn 的头部项里，输入时如果立刻
     * 滚到远处的命中段，头部项会被移出组合、输入框失焦、软键盘收起，用户没法继续打字。
     * 所以输入只更新计数与高亮，跳转留给明确的上一处/下一处动作。
     * 每次新关键词/新加载会把它归零，使「下一处」的第一次点击先定位到第 1 处匹配。
     */
    val matchScrollToken: Long = 0L,
    /** 搜索是否仍在进行。本地同步匹配恒为 false；保留字段兼容旧调用方。 */
    val searching: Boolean = false,
    /** 用户可见的错误文案（旧接口，保留兼容）。 */
    val error: String? = null,
    /**
     * 完整的错误对象，供 `ErrorCallout` 展示并决定是否显示「重试」。
     *
     * 为什么同时保留 [error]：旧调用方/旧测试只读 `error` 字符串；有了 [errorInfo]
     * 之后新界面优先用它，旧字段仍保持有值，避免破坏已有契约。
     */
    val errorInfo: AppError? = null,
    /** 库里没有这份转写（不是错误，是一种正常结果）。 */
    val missing: Boolean = false,
    /** UP 主昵称（来自 [VideoRepository.getVideo]）；拿不到就是 null，界面绝不编造。 */
    val ownerName: String? = null,
    /** 视频时长（毫秒，来自 VideoInfo / 当前分 P 的 durationMs）；拿不到或 ≤0 就是 null。 */
    val durationMs: Long? = null,
    /** 字号倍率（来自 `UserPreferences.readerFontScale`，0.85..1.35）。 */
    val fontScale: Float = 1f,
    /** 行距倍率（相对 ReaderTokens.bodyLineHeight = 28sp 的倍数，默认 1f 即 1.65 倍字号）。 */
    val lineHeightScale: Float = 1f,
    /** 段间距（dp，来自 `UserPreferences.readerParagraphGapDp`）。 */
    val paragraphGapDp: Int = 16,
    /**
     * 进入页面时要恢复到的段落下标（来自 [ReaderPositionStore.get]）；null 表示没有记录或空白。
     *
     * 加载完成后由界面消费一次，之后滚动保存时会被更新为最新位置——
     * 这样配置变化（旋转/重建）后重新进入组合时，恢复的也是用户最后停留的位置。
     */
    val restoreSegmentIndex: Int? = null,
    /** 每次加载完成自增：界面用它作为恢复滚动的 key，避免与上一次加载的恢复混淆。 */
    val restoreToken: Long = 0L,
) {
    /**
     * 是否允许在界面上显示时间。
     *
     * 这是防幻觉红线的**唯一入口**（docs：无可靠时间戳时禁止输出 startMs/endMs）。
     * 任何要显示时间的 Composable 都必须先过这一关，不允许自己另写判断。
     * 注意：逐段展示仍要求 `segment.timestampType == SENTENCE_LEVEL && segment.startTime != null`，
     * 因为混有时只有部分是真实句级时间。
     */
    val reliableTimestamps: Boolean
        get() = TimestampFormatter.hasReliableTimestamps(timestampType)

    val showEmpty: Boolean
        get() = !loading && segments.isEmpty() && !missing

    /** 是否有可展示的正文（加载完成且至少有一段）。 */
    val hasContent: Boolean
        get() = !loading && error == null && errorInfo == null && !missing && segments.isNotEmpty()

    /** 「导出 SRT / VTT」是否可用：整个 transcript 至少有一段真实句级时间。 */
    val canExportTimed: Boolean
        get() = transcript?.let { TranscriptExport.hasExportableSentences(it) } ?: false

    /** 命中数（0 表示没有匹配）。 */
    val matchCount: Int
        get() = matchIndices.size
}

/**
 * 转写页 ViewModel。
 *
 * 依赖只有 core:common 的**接口**：feature 模块不准 import `com.bilimind.data.*`
 * 或 `com.bilimind.core.database.*`，实现由 `:app` 的组合根注入。
 *
 * 新增的三个依赖都带默认值 null，是为了不破坏已有调用方（尤其 `:app` 的装配代码
 * 与旧的单测）；为 null 时对应能力优雅降级：阅读偏好停留在默认值、不恢复/保存位置、
 * 不显示 UP 主与时长（仍能正常阅读与导出）。
 *
 * 为什么不用 `observeTranscript` 作主数据源：本页是"打开某一份已有转写"，
 * 一次性读取更贴合语义；而且搜索基于已加载的段落做内存匹配，
 * 若同时订阅整表变化，容易出现"搜索高亮突然消失"的竞态。
 */
class TranscriptViewModel(
    private val repository: TranscriptRepository,
    private val preferencesStore: PreferencesStore? = null,
    private val readerPositionStore: ReaderPositionStore? = null,
    private val videoRepository: VideoRepository? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(TranscriptUiState())
    val uiState: StateFlow<TranscriptUiState> = _uiState.asStateFlow()

    /** 加载任务。切换视频时要取消上一次，否则旧结果可能覆盖新视频的段落。 */
    private var loadJob: Job? = null

    /** 最近一次加载的参数，供 [retry] 与 [saveReadPosition] 使用。 */
    private var lastBvid: String = ""
    private var lastPartId: Long = 0L
    private var lastTitle: String = ""

    init {
        observeReadPreferences()
    }

    /**
     * 订阅阅读偏好。
     *
     * `catch` 放在 `collect` 之前：DataStore 读盘异常时只记日志、保留默认排版，
     * 不能让异常冒泡结束协程——阅读页不该因为读不到字号偏好就显示不出来。
     */
    private fun observeReadPreferences() {
        val store = preferencesStore ?: return
        viewModelScope.launch {
            store.preferences
                .catch { throwable ->
                    AppLogger.w(TAG, "读取阅读偏好失败：" + throwable::class.java.simpleName)
                }
                .collect { prefs -> applyReadPreferences(prefs) }
        }
    }

    private fun applyReadPreferences(prefs: UserPreferences) {
        val state = _uiState.value
        val fontScale = ReaderDisplay.clampFontScale(prefs.readerFontScale)
        // 行距倍率做一次防呆：异常值（NaN/≤0）会让行高变成 0 或崩溃，退回默认 1f。
        val lineHeightScale = prefs.readerLineHeightScale
            .takeIf { it.isFinite() && it > 0f } ?: 1f
        val paragraphGapDp = prefs.readerParagraphGapDp
            .coerceIn(MIN_PARAGRAPH_GAP_DP, MAX_PARAGRAPH_GAP_DP)
        if (state.fontScale == fontScale &&
            state.lineHeightScale == lineHeightScale &&
            state.paragraphGapDp == paragraphGapDp
        ) {
            return
        }
        _uiState.value = state.copy(
            fontScale = fontScale,
            lineHeightScale = lineHeightScale,
            paragraphGapDp = paragraphGapDp,
        )
    }

    /**
     * 加载指定分 P 的转写。
     *
     * [title] 由调用方提供：`Transcript` 模型里没有标题字段，而页面顶部需要它，
     * 所以不从仓库里编造，直接由上层带过来（首页/解析页此时本来就握着 VideoInfo）。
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
                errorInfo = null,
                missing = false,
                bvid = bvid,
                partId = partId,
                title = title,
                transcript = null,
                segments = emptyList(),
                timestampType = TimestampType.UNKNOWN,
                keyword = "",
                matchIds = emptySet(),
                matchIndices = emptyList(),
                matchIndex = -1,
                matchScrollToken = 0L,
                searching = false,
                ownerName = null,
                durationMs = null,
                restoreSegmentIndex = null,
            )

            val transcript: Transcript? = try {
                repository.getTranscript(bvid, partId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AppException) {
                publish(e.error.message, e.error.logLine(), e.error)
                return@launch
            } catch (e: Throwable) {
                AppLogger.e(TAG, "读取转写失败：" + e::class.java.simpleName, e)
                publish("读取转写失败，请重试", "op=load throwable=" + e::class.java.simpleName)
                return@launch
            }

            if (transcript == null) {
                // 没有转写不是错误：这个分 P 可能还没转写过。用 missing 表达，
                // 让 UI 给出"还没有转写内容"的引导，而不是一个红色错误。
                _uiState.value = _uiState.value.copy(
                    loading = false,
                    segments = emptyList(),
                    transcript = null,
                    timestampType = TimestampType.UNKNOWN,
                    missing = true,
                )
                return@launch
            }

            // 排序：界面渲染、搜索命中下标、阅读位置下标、导出顺序四者统一以 orderIndex 为准。
            val sortedSegments = transcript.segments.sortedBy { it.orderIndex }
            val savedIndex = readRestoreIndex(bvid, partId, sortedSegments.size)
            val meta = fetchVideoMeta(bvid, partId)
            val current = _uiState.value
            // 期间若已切换到别的视频（loadJob 已取消时不会走到这里，但仓库返回后仍可能被新 load 覆盖状态），
            // 丢弃过期结果，避免把旧视频的段落写进新视频的页面。
            if (current.bvid != bvid || current.partId != partId) return@launch
            _uiState.value = current.copy(
                loading = false,
                segments = sortedSegments,
                transcript = transcript.copy(segments = sortedSegments),
                // 标题优先用调用方给的；为空时退回 videoId，至少让用户知道在看哪个视频。
                title = title.ifBlank { transcript.videoId },
                timestampType = resolveTimestampType(sortedSegments),
                missing = false,
                ownerName = meta.ownerName,
                durationMs = meta.durationMs,
                restoreSegmentIndex = savedIndex,
                restoreToken = current.restoreToken + 1L,
            )
        }
    }

    /**
     * 读取要恢复的段落下标。
     *
     * 任何异常（读位置失败、下标越界）都按「没有记录」处理：恢复位置是锦上添花，
     * 绝不能因为它让整份转写打不开；越界下标收紧到合法区间，避免 scrollToItem 抛异常。
     */
    private suspend fun readRestoreIndex(bvid: String, partId: Long, segmentCount: Int): Int? {
        val store = readerPositionStore ?: return null
        val raw = try {
            store.get(bvid, partId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "读取阅读位置失败：" + e::class.java.simpleName)
            null
        }
        if (raw == null || raw < 0 || segmentCount <= 0) return null
        return raw.coerceIn(0, segmentCount - 1)
    }

    /** 从仓库取 UP 主/时长；拿不到或为空一律返回 null，界面据此隐藏对应展示，绝不编造。 */
    private suspend fun fetchVideoMeta(bvid: String, partId: Long): VideoMeta {
        val repo = videoRepository ?: return VideoMeta(null, null)
        val info = try {
            repo.getVideo(bvid)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "读取视频元数据失败：" + e::class.java.simpleName)
            null
        } ?: return VideoMeta(null, null)
        val owner = info.ownerName.trim().takeIf { it.isNotEmpty() }
        // 优先当前分 P 的时长（多 P 视频各 P 时长可能不同）；分 P 没给时长再退回视频总时长。
        // 0 或负数视为「没有」，避免显示"00:00"这种假时长。
        val part = info.parts.firstOrNull { it.cid == partId }
        val rawDuration = part?.durationMs?.takeIf { it > 0L } ?: info.durationMs
        val duration = rawDuration.takeIf { it > 0L }
        return VideoMeta(owner, duration)
    }

    private data class VideoMeta(val ownerName: String?, val durationMs: Long?)

    /**
     * 搜索。空关键词等于清除搜索。
     *
     * 为什么改为本地同步匹配（不再调 `repository.searchSegments`）：
     * 1. 「第 N / M 处」必须按阅读顺序计数并跳转到对应段落，而仓库接口是按 bvid 跨分 P
     *    搜索、上限 50 条，既可能混入别的分 P 的段，也给不出精确顺序；
     * 2. 匹配不区分大小写且覆盖本页全部段落，本地匹配与高亮/跳转共享同一份结果；
     * 3. 本页已把整份转写读进内存（典型几千段），O(n) 的 contains 在主线程毫秒级完成，
     *    不需要防抖/异步，输入即出计数，体验比 250ms 防抖更直接。
     */
    fun search(keyword: String) {
        val trimmed = keyword.trim()
        val state = _uiState.value
        if (trimmed.isEmpty()) {
            if (state.keyword.isEmpty() && state.matchIndices.isEmpty() && state.matchIndex == -1) return
            _uiState.value = state.copy(
                keyword = "",
                matchIds = emptySet(),
                matchIndices = emptyList(),
                matchIndex = -1,
                matchScrollToken = 0L,
                searching = false,
            )
            return
        }
        val indices = ArrayList<Int>()
        val ids = HashSet<String>()
        state.segments.forEachIndexed { index, segment ->
            if (segment.text.contains(trimmed, ignoreCase = true)) {
                indices.add(index)
                ids.add(segment.segmentId)
            }
        }
        _uiState.value = state.copy(
            keyword = keyword,
            matchIds = ids,
            matchIndices = indices,
            matchIndex = if (indices.isEmpty()) -1 else 0,
            matchScrollToken = 0L,
            searching = false,
        )
    }

    /** 清空搜索。 */
    fun clearSearch() {
        val state = _uiState.value
        if (state.keyword.isEmpty() && state.matchIndices.isEmpty() && state.matchIndex == -1) return
        _uiState.value = state.copy(
            keyword = "",
            matchIds = emptySet(),
            matchIndices = emptyList(),
            matchIndex = -1,
            matchScrollToken = 0L,
            searching = false,
        )
    }

    /**
     * 跳到下一处匹配；到末尾回绕到第一处，方便连续浏览。
     *
     * 搜索后（matchScrollToken == 0）的第一次点击：若当前在第 1 处（matchIndex == 0），
     * 保持在 0 并滚动过去——而不是直接跳到第 2 处，否则第 1 处永远看不到。
     */
    fun nextMatch() {
        val state = _uiState.value
        val count = state.matchIndices.size
        if (count == 0) return
        val target = when {
            state.matchIndex < 0 -> 0
            state.matchIndex >= count - 1 -> 0
            state.matchScrollToken == 0L && state.matchIndex == 0 -> 0
            else -> state.matchIndex + 1
        }
        _uiState.value = state.copy(
            matchIndex = target,
            matchScrollToken = state.matchScrollToken + 1L,
        )
    }

    /** 跳到上一处匹配；到开头回绕到最后一处。 */
    fun prevMatch() {
        val state = _uiState.value
        val count = state.matchIndices.size
        if (count == 0) return
        val target = if (state.matchIndex <= 0) count - 1 else state.matchIndex - 1
        _uiState.value = state.copy(
            matchIndex = target,
            matchScrollToken = state.matchScrollToken + 1L,
        )
    }

    /**
     * 字号加减（A- / A+）。
     *
     * 先把新值同步写进 state（工具条立即响应，不等待 DataStore 落盘），再异步写回
     * `PreferencesStore.update`。失败时只记日志、不回滚界面：字号是一时偏好，
     * 写盘失败罕见且下次调整会重试；弹错误条打断阅读得不偿失。
     */
    fun adjustFontScale(delta: Float) {
        val state = _uiState.value
        val target = ReaderDisplay.clampFontScale(state.fontScale + delta)
        if (target == state.fontScale) return
        _uiState.value = state.copy(fontScale = target)
        val store = preferencesStore ?: return
        viewModelScope.launch {
            try {
                // 加一个极小量再落盘：DataStorePreferencesStore 用 (value*100).toInt() 截断存百分比，
                // 1.3f*100 在 Float 里是 129.999…，直接截断会存成 129 读回 1.29，出现 1% 的漂移。
                store.update { prefs -> prefs.copy(readerFontScale = target + READER_PCT_EPSILON) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "保存字号偏好失败：" + e::class.java.simpleName)
            }
        }
    }

    /**
     * 选择行距档位（1.5 / 1.65 / 1.8，相对字号的倍数）。
     *
     * 偏好里存的是相对 ReaderTokens.bodyLineHeight（28sp）的倍率，不是行距倍数本身：
     * 默认值 1f 才能对应 28sp（≈1.65 倍字号），换算见 [ReaderDisplay.scaleForPreset]。
     * 同样先写 state 再落盘，理由同 [adjustFontScale]。
     */
    fun setLineHeightPreset(preset: Float) {
        val target = ReaderDisplay.scaleForPreset(preset)
        val state = _uiState.value
        if (state.lineHeightScale == target) return
        _uiState.value = state.copy(lineHeightScale = target)
        val store = preferencesStore ?: return
        viewModelScope.launch {
            try {
                // 同上：避免百分位截断把 0.91 存成 90、1.09 存成 108。
                store.update { prefs -> prefs.copy(readerLineHeightScale = target + READER_PCT_EPSILON) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "保存行距偏好失败：" + e::class.java.simpleName)
            }
        }
    }

    /**
     * 保存阅读位置（滚动停稳后由界面调用）。
     *
     * 先更新 state 的 [TranscriptUiState.restoreSegmentIndex]，再异步落盘：
     * 这样界面重建（旋转/进程内重建）时恢复的是最后停留的位置，而不是进入页面时的旧值。
     * 下标做边界校验；保存失败只记日志——阅读位置丢失不影响阅读本身。
     */
    fun saveReadPosition(segmentIndex: Int) {
        val state = _uiState.value
        if (state.loading || state.bvid.isBlank()) return
        val safeIndex = segmentIndex.coerceIn(0, maxOf(0, state.segments.lastIndex))
        if (state.restoreSegmentIndex != safeIndex) {
            _uiState.value = state.copy(restoreSegmentIndex = safeIndex)
        }
        val store = readerPositionStore ?: return
        val bvid = state.bvid
        val partId = state.partId
        viewModelScope.launch {
            try {
                store.save(bvid, partId, safeIndex)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "保存阅读位置失败：" + e::class.java.simpleName)
            }
        }
    }

    /** 重试加载（沿用上次参数）。 */
    fun retry() {
        if (lastBvid.isBlank()) return
        load(lastBvid, lastPartId, lastTitle)
    }

    /** 关掉错误横幅。 */
    fun dismissError() {
        _uiState.value = _uiState.value.copy(error = null, errorInfo = null)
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

    private fun publish(userMessage: String, logLine: String, errorInfo: AppError? = null) {
        AppLogger.w(TAG, "转写页失败：" + logLine)
        val message = userMessage.ifBlank { "操作没有完成，请重试" }
        _uiState.value = _uiState.value.copy(
            loading = false,
            error = message,
            // 没有具体 AppError 时构造一个可重试的通用错误：读取转写失败通常重试即可。
            errorInfo = errorInfo ?: AppError(
                code = ErrorCode.UNKNOWN,
                message = message,
                retryable = true,
            ),
        )
    }

    private companion object {
        const val TAG = "TranscriptViewModel"

        /**
         * 写偏好时的容错量：存储层按百分位截断取整，Float 误差会让 1.3 变成 129。
         * 加 0.001 后截断结果稳定等于展示百分比（130），读回并四舍五入后与界面一致。
         */
        const val READER_PCT_EPSILON = 0.001f

        /** 段间距的合法区间（dp）：0 太挤、>64 一屏放不下两段，钳制避免异常偏好撑坏布局。 */
        const val MIN_PARAGRAPH_GAP_DP = 0
        const val MAX_PARAGRAPH_GAP_DP = 64
    }
}

/**
 * 手写 Factory，理由见 `DownloadViewModelFactory`（本工程手写依赖装配，不引 Hilt）。
 *
 * 新增参数都带默认值 null：旧的 `TranscriptViewModelFactory(repository)` 调用点
 * 无需改动即可编译；`:app` 要启用字号/行距持久化与阅读位置恢复时，
 * 把 `PreferencesStore`、`ReaderPositionStore`、`VideoRepository` 传进来即可。
 */
class TranscriptViewModelFactory(
    private val repository: TranscriptRepository,
    private val preferencesStore: PreferencesStore? = null,
    private val readerPositionStore: ReaderPositionStore? = null,
    private val videoRepository: VideoRepository? = null,
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass.isAssignableFrom(TranscriptViewModel::class.java)) {
            "TranscriptViewModelFactory 不能创建 " + modelClass.name
        }
        return TranscriptViewModel(
            repository = repository,
            preferencesStore = preferencesStore,
            readerPositionStore = readerPositionStore,
            videoRepository = videoRepository,
        ) as T
    }
}
