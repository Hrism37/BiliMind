package com.bilimind.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.media.LocalMediaImporter
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.common.repo.PreferencesStore
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.result.AppResult
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 首页状态。
 *
 * [videos] 与 [loading] 分开，[error] 单独一路：
 * 删除失败不能把已经加载好的列表清空，所以错误是「叠加」在内容上的，
 * 而不是把整个页面切成错误态。
 */
data class HomeUiState(
    val loading: Boolean = true,
    val videos: List<VideoInfo> = emptyList(),
    val error: AppError? = null,
    /** 待确认删除的视频。非空时界面弹二次确认，确认前不动数据。 */
    val pendingDelete: VideoInfo? = null,
    /** 当前选中的解析模式；来源是持久化的 `UserPreferences.lastParseMode`。 */
    val mode: ParseMode = ParseMode.AI,
    /** 正在导入本地音频（仅转文字/解析均可使用的本地文件入口）。 */
    val localImporting: Boolean = false,
    /** 已导入、等待用户确认以哪种模式开始处理的本地音频。 */
    val importedVideo: VideoInfo? = null,
    /** 本地导入失败时的错误；与列表读取错误分开展示，避免互相覆盖。 */
    val localImportError: AppError? = null,
)

/**
 * 首页 ViewModel。
 *
 * 只依赖 `:core:common` 的 [VideoRepository] 与 [PreferencesStore] 接口，
 * 实现在 `:app` 的组合根里注入；feature 模块里出现任何 Impl 都意味着依赖方向被破坏了。
 */
class HomeViewModel(
    private val videoRepository: VideoRepository,
    private val preferencesStore: PreferencesStore,
    private val localMediaImporter: LocalMediaImporter? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    /**
     * 用户最后一次点选的模式，写完偏好、等 [PreferencesStore.preferences] 流追上后清空（回到 null）。
     *
     * 只拿 state.mode 做「是否重复点击」的判断会有竞态：连点「仅转文字 → AI」时，
     * 第一次写盘还没回写 state，第二次会误以为「已经是 AI」而跳过，最后存成仅转文字。
     * 以「最新请求」为准才能保证最后一次点击获胜。
     */
    private var requestedMode: ParseMode? = null

    init {
        observeRecent()
        observeLastParseMode()
    }

    /**
     * 订阅最近列表。
     *
     * 数据库是唯一的真源：删除、解析完成后都靠这个 Flow 自己刷新，
     * ViewModel 不维护一份本地副本，避免「删了但列表没动」这类不同步。
     */
    private fun observeRecent() {
        viewModelScope.launch {
            videoRepository.observeRecent(HOME_RECENT_LIMIT)
                // catch 放在 collect 之前：上游查询出错时把它变成可见的错误，
                // 而不是让协程静默死掉、界面永远停在「加载中」。
                .catch { throwable ->
                    _uiState.value = _uiState.value.copy(
                        loading = false,
                        error = AppError(
                            // 这是**读取**失败，而 ErrorCode 里只有 DB_WRITE_FAILED，
                            // 硬套它会让排查的人以为出了写入问题，所以用 UNKNOWN，
                            // 由 message 说清楚「读不出来」。
                            code = ErrorCode.UNKNOWN,
                            message = "读取最近记录失败",
                            detail = throwable::class.java.simpleName,
                            retryable = true,
                        ),
                    )
                }
                .collect { videos ->
                    _uiState.value = _uiState.value.copy(
                        loading = false,
                        videos = videos,
                        // 成功拿到数据就清掉上一次的读取错误，否则错误条会一直挂着。
                        error = null,
                    )
                }
        }
    }

    /**
     * 订阅上次解析模式，让首页在进程重建后仍停在用户上次的选择上。
     *
     * 这里也是「唯一真源」：界面不乐观更新，[selectMode] 写成功后由这条流回写 state。
     * 偏好读取失败时保持默认值（AI），不弹错——模式偏好读不出来不该挡住首页主流程。
     */
    private fun observeLastParseMode() {
        viewModelScope.launch {
            preferencesStore.preferences
                .map { it.lastParseMode }
                .distinctUntilChanged()
                .catch {
                    // 读不到偏好就用默认 AI 模式，首页其余功能不受影响。
                }
                .collect { mode ->
                    // 流已经回写到用户最后一次点选的模式，重置竞态标记。
                    if (requestedMode == mode) requestedMode = null
                    _uiState.value = _uiState.value.copy(mode = mode)
                }
        }
    }

    /**
     * 切换解析模式并记住它。
     *
     * 为什么不在写盘前先改 state：写失败时若界面已经切过去，就会出现
     * 「看起来记住了、下次打开又变回去」的假象；让持久化流回写 state 虽然慢几毫秒，
     * 但界面显示的一定是真正存下来的值。
     */
    fun selectMode(mode: ParseMode) {
        // 与「最后一次请求」比较而不是与 state.mode 比较：见 requestedMode 的说明。
        if ((requestedMode ?: _uiState.value.mode) == mode) return
        requestedMode = mode
        viewModelScope.launch {
            try {
                preferencesStore.update { it.copy(lastParseMode = mode) }
            } catch (e: CancellationException) {
                // 协程被取消（如 ViewModel 清除）时不能吞掉，但也不留悬空的请求标记。
                requestedMode = null
                throw e
            } catch (e: Exception) {
                // 写失败：清掉请求标记，否则之后重点同一个模式会被误判为「已请求」而跳过。
                requestedMode = null
                _uiState.value = _uiState.value.copy(
                    error = AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "没能保存解析模式，请再试一次",
                        detail = e::class.java.simpleName,
                        retryable = false,
                    ),
                )
            }
        }
    }

    /** 用户点了删除入口，先记下来等确认。 */
    fun requestDelete(video: VideoInfo) {
        _uiState.value = _uiState.value.copy(pendingDelete = video)
    }

    /** 用户取消确认。 */
    fun cancelDelete() {
        _uiState.value = _uiState.value.copy(pendingDelete = null)
    }

    /**
     * 确认删除。
     *
     * [deleteLocalFiles] 由界面明确传入而不是默认 true：
     * 删掉已下载的音频/字幕文件不可恢复，这个决定必须来自用户看得懂的那个开关。
     */
    fun confirmDelete(deleteLocalFiles: Boolean) {
        val target = _uiState.value.pendingDelete ?: return
        // 先关掉确认框：请求还没回来时用户看到的是列表在收窄，而不是一个卡住的对话框。
        _uiState.value = _uiState.value.copy(pendingDelete = null)

        viewModelScope.launch {
            when (val result = videoRepository.deleteVideo(target.bvid, deleteLocalFiles)) {
                is AppResult.Success -> Unit
                is AppResult.Failure -> {
                    _uiState.value = _uiState.value.copy(error = result.error)
                }
            }
        }
    }

    /** 用户主动关掉错误条。 */
    fun dismissError() {
        _uiState.value = _uiState.value.copy(error = null)
    }

    /**
     * 导入本地音频文件。
     *
     * [openInput] 由界面在需要时打开 ContentResolver 流；实际复制与哈希在 [LocalMediaImporter]
     * 内部切到 IO 线程完成。导入成功后保存 VideoInfo（bvid 为 local_ 开头），并把模式
     * 默认切回 AI 解析——用户仍可在首页切换到「仅转文字」后再开始。
     */
    fun importLocalAudio(
        displayName: String?,
        mimeType: String?,
        openInput: () -> InputStream?,
    ) {
        if (_uiState.value.localImporting) return
        val importer = localMediaImporter
        if (importer == null) {
            _uiState.value = _uiState.value.copy(
                localImportError = AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "本地音频导入服务不可用",
                    detail = "local_media_importer_missing",
                    retryable = false,
                ),
            )
            return
        }
        _uiState.value = _uiState.value.copy(
            localImporting = true,
            importedVideo = null,
            localImportError = null,
        )
        viewModelScope.launch {
            try {
                val stream = openInput()
                if (stream == null) {
                    _uiState.value = _uiState.value.copy(
                        localImporting = false,
                        localImportError = AppError(
                            code = ErrorCode.UNKNOWN,
                            message = "无法读取所选音频文件",
                            detail = "local_media_open_stream_failed",
                            retryable = true,
                        ),
                    )
                    return@launch
                }
                when (val result = importer.import(displayName, mimeType, stream)) {
                    is AppResult.Failure -> {
                        _uiState.value = _uiState.value.copy(
                            localImporting = false,
                            localImportError = result.error,
                        )
                    }
                    is AppResult.Success -> {
                        val info = result.data
                        when (val saved = videoRepository.saveVideo(info)) {
                            is AppResult.Failure -> {
                                _uiState.value = _uiState.value.copy(
                                    localImporting = false,
                                    localImportError = saved.error,
                                )
                            }
                            is AppResult.Success -> {
                                selectMode(ParseMode.AI)
                                _uiState.value = _uiState.value.copy(
                                    localImporting = false,
                                    importedVideo = info,
                                    mode = ParseMode.AI,
                                    localImportError = null,
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                _uiState.value = _uiState.value.copy(localImporting = false)
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    localImporting = false,
                    localImportError = AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "导入本地音频失败，请重试",
                        detail = e::class.java.simpleName,
                        retryable = true,
                    ),
                )
            }
        }
    }

    /** 放弃已导入但尚未开始的本地音频（数据库记录保留，可稍后在最近记录中打开）。 */
    fun dismissImportedLocal() {
        _uiState.value = _uiState.value.copy(importedVideo = null)
    }

    fun dismissLocalImportError() {
        _uiState.value = _uiState.value.copy(localImportError = null)
    }

    private companion object {
        /** 首页只需要「最近」：列表越长滚动越费劲，且解析记录本身在详情页能全查。 */
        const val HOME_RECENT_LIMIT = 20
    }
}
