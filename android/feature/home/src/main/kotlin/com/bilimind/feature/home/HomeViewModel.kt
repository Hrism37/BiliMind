package com.bilimind.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.result.AppResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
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
)

/**
 * 首页 ViewModel。
 *
 * 只依赖 `:core:common` 的 [VideoRepository] 接口，实现在 `:app` 的组合根里注入；
 * feature 模块里出现任何 Impl 都意味着依赖方向被破坏了。
 */
class HomeViewModel(
    private val videoRepository: VideoRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    init {
        observeRecent()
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

    private companion object {
        /** 首页只需要「最近」：列表越长滚动越费劲，且解析记录本身在详情页能全查。 */
        const val HOME_RECENT_LIMIT = 20
    }
}
