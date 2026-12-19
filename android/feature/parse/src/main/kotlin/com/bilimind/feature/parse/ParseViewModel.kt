package com.bilimind.feature.parse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 解析页的状态机。
 *
 * 为什么不用「loading: Boolean + video: VideoInfo?」两个字段表示：
 * 那样无法表达「现在具体在等哪一步」，UI 只能转圈，而需求明确禁止只转圈。
 * 用 sealed interface 把阶段做成运行期不可混淆的互斥分支，
 * 每个分支各自携带该阶段已经掌握的数据（[Resolving] 只有原始输入，
 * [FetchingMeta] 已经有视频信息），UI 因此总能把「正在做什么」写清楚。
 */
sealed interface ParseUiState {

    /** 还没开始解析。[ParseRoute] 初始状态。 */
    data object Idle : ParseUiState

    /** 正在展开短链 / 识别 BV 号 / 请求视频元数据之前的地址归一化。 */
    data class Resolving(val rawInput: String) : ParseUiState

    /** 元数据已拿到，正在写入本地库。带上 video 是为了让这一步能显示标题，而不是空转。 */
    data class FetchingMeta(val video: VideoInfo) : ParseUiState

    /** 正在探测选中分 P 的字幕轨。 */
    data class FetchingSubtitle(
        val video: VideoInfo,
        val selectedCids: Set<Long>,
    ) : ParseUiState

    /**
     * 解析完成，等待用户选分 P 后开始转写。
     *
     * [subtitleMissing] 表示「确认没有字幕轨」——它**不是**失败：
     * 没有字幕仍然可以走音频转写，所以留在 Done 而不用 Failed 拦住用户。
     * [saveFailed] 表示本地落库失败，同样不阻断（见 [ParseViewModel] 里的说明）。
     */
    data class Done(
        val video: VideoInfo,
        val selectedCids: Set<Long>,
        val subtitleMissing: Boolean,
        val saveFailed: Boolean,
    ) : ParseUiState

    /** 失败。保留 [rawInput] 是为了「重试」能直接复用上一次的输入。 */
    data class Failed(
        val error: AppError,
        val rawInput: String,
    ) : ParseUiState
}

/**
 * 解析页 ViewModel。
 *
 * 关于「解析服务」的契约现状（重要）：
 * `:core:common` 的 `Services.kt` 里只有 AiProvider / AsrProvider / VideoSummarizer /
 * VideoChatEngine / AudioExtractor，**没有独立的 B 站链接解析服务接口**。
 * 但 `VideoRepository.resolve(rawInput): AppResult<VideoInfo>`（Repositories.kt）已经
 * 覆盖了这件事，所以这里注入 [VideoRepository] 即可，不需要再造一个函数式回调——
 * 多一层回调只会让「谁真正在做解析」变模糊。
 *
 * 依赖只写接口类型，实现在 `:app` 的组合根里注入，feature 模块不 new 任何 Impl。
 */
class ParseViewModel(
    private val videoRepository: VideoRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow<ParseUiState>(ParseUiState.Idle)
    val uiState: StateFlow<ParseUiState> = _uiState.asStateFlow()

    /** 最近一次提交的原始输入，供 [retry] 在状态已不是 Failed 时兜底。 */
    private var lastRawInput: String = ""

    /** 同一时刻只允许一个解析任务，重复点击时取消旧的，避免旧结果覆盖新结果。 */
    private var parseJob: Job? = null

    /** 用户提交输入。本地校验不过就不联网，直接进 Failed(INVALID_URL)。 */
    fun parse(rawInput: String) {
        lastRawInput = rawInput

        val validation = validateLinkInput(rawInput)
        if (validation != null) {
            _uiState.value = ParseUiState.Failed(
                error = AppError(
                    code = ErrorCode.INVALID_URL,
                    message = validation,
                    // 用户改一下输入就能过，不属于「稍后自动会好」的可重试错误。
                    retryable = false,
                ),
                rawInput = rawInput,
            )
            return
        }

        val trimmed = rawInput.trim()
        parseJob?.cancel()
        parseJob = viewModelScope.launch {
            _uiState.value = ParseUiState.Resolving(trimmed)

            val resolved = videoRepository.resolve(trimmed)
            val video = when (resolved) {
                is AppResult.Failure -> {
                    _uiState.value = ParseUiState.Failed(resolved.error, trimmed)
                    ParseTaskHooks.listener?.onParseFinished(
                        rawInput = trimmed,
                        title = "",
                        success = false,
                        message = resolved.error.message,
                    )
                    return@launch
                }
                is AppResult.Success -> resolved.data
            }

            // 默认只选第一个分 P：多 P 视频整段转写的耗时和费用是用户的真实成本，
            // 默认全选等于替用户做了一个昂贵的决定。
            val initialCids = video.parts.firstOrNull()?.let { setOf(it.cid) } ?: emptySet()

            _uiState.value = ParseUiState.FetchingMeta(video)

            // 落库失败不阻断流程：用户此刻要的是「看到视频、能开始转写」，
            // 写库失败是本地问题，把它降级成 Done 上的一个提示，
            // 比直接中断、让已经成功拿到的元数据白白丢掉更合理。
            val saveFailed = videoRepository.saveVideo(video) is AppResult.Failure

            _uiState.value = ParseUiState.FetchingSubtitle(video, initialCids)
            val subtitleMissing = probeSubtitleMissing(video, initialCids)

            _uiState.value = ParseUiState.Done(
                video = video,
                selectedCids = initialCids,
                subtitleMissing = subtitleMissing,
                saveFailed = saveFailed,
            )
            ParseTaskHooks.listener?.onParseFinished(
                rawInput = trimmed,
                title = video.title,
                success = true,
                message = null,
            )
        }
    }

    /** 重新执行上一次的解析。输入已不可用（例如刚进页面就点重试）时退回 Idle。 */
    fun retry() {
        val raw = when (val current = _uiState.value) {
            is ParseUiState.Failed -> current.rawInput
            else -> lastRawInput
        }
        if (raw.isBlank()) {
            _uiState.value = ParseUiState.Idle
            return
        }
        parse(raw)
    }

    /** 勾选 / 取消某个分 P。参数是 `parts` 下标，越界直接忽略而不是抛异常。 */
    fun togglePart(index: Int) {
        val current = _uiState.value
        if (current !is ParseUiState.Done) return
        val part = current.video.parts.getOrNull(index) ?: return
        val next = if (part.cid in current.selectedCids) {
            current.selectedCids - part.cid
        } else {
            current.selectedCids + part.cid
        }
        _uiState.value = current.copy(selectedCids = next)
    }

    /** 回到 Idle，用于「重新输入」。 */
    fun reset() {
        parseJob?.cancel()
        _uiState.value = ParseUiState.Idle
    }

    /** 交给下一步的实际分 P id，按视频里的自然顺序，不按用户点击顺序。 */
    fun selectedPartIds(): List<Long> {
        val current = _uiState.value as? ParseUiState.Done ?: return emptyList()
        return current.video.parts.map { it.cid }.filter { it in current.selectedCids }
    }

    /**
     * 探测「是否确认没有字幕」。
     *
     * 只在拿到明确空结果时返回 true：接口报错时返回 false，
     * 因为「请求失败」和「确实没字幕」是两件事，把前者显示成「该视频没有字幕」是在骗用户。
     */
    private suspend fun probeSubtitleMissing(video: VideoInfo, cids: Set<Long>): Boolean {
        val cid = cids.firstOrNull() ?: video.parts.firstOrNull()?.cid ?: return true
        return when (val tracks = videoRepository.fetchSubtitleTracks(video.bvid, cid)) {
            is AppResult.Success -> tracks.data.isEmpty()
            is AppResult.Failure -> tracks.error.code == ErrorCode.NO_SUBTITLE
        }
    }
}
