package com.bilimind.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bilimind.app.pipeline.PrepareEvent
import com.bilimind.app.pipeline.PrepareStage
import com.bilimind.app.pipeline.TranscribeCoordinator
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Space
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 准备页（`prepare/{bvid}/{partId}?mode=`）的 UI 状态。
 *
 * 编排逻辑在 [TranscribeCoordinator]（`:app` 的组合根层）；这里只翻译事件，
 * 不重新解释阶段——进度条只认 [Running.fraction]，文案只认 [Running.label]。
 */
sealed interface PrepareUiState {
    data object Idle : PrepareUiState

    data class Running(
        val stage: PrepareStage,
        val fraction: Float,
        val label: String,
    ) : PrepareUiState

    data class Done(val transcript: Transcript, val viaSubtitle: Boolean) : PrepareUiState

    data class Failed(val error: AppError) : PrepareUiState
}

/**
 * 准备页 ViewModel：执行一次 [TranscribeCoordinator.prepare]，支持取消与重试。
 *
 * 取消（用户点返回 / 系统回收）走 `job.cancel()`，下游 `CancellationException` 不翻成
 * Failed——否则取消会被显示成一次「解析失败」。
 */
class PrepareViewModel(
    private val coordinator: TranscribeCoordinator,
    private val bvid: String,
    private val partId: Long,
) : ViewModel() {

    private val _state = MutableStateFlow<PrepareUiState>(PrepareUiState.Idle)
    val state: StateFlow<PrepareUiState> = _state.asStateFlow()

    private var job: Job? = null

    init {
        start()
    }

    /** 开始（或重试）一次准备流程；已有任务在跑时不重复启动。 */
    fun start() {
        if (job?.isActive == true) return
        _state.value = PrepareUiState.Running(PrepareStage.SUBTITLE, 0f, "准备中…")
        job = viewModelScope.launch {
            try {
                coordinator.prepare(bvid, partId).collect { event ->
                    when (event) {
                        is PrepareEvent.Stage -> {
                            _state.value = PrepareUiState.Running(
                                stage = event.stage,
                                fraction = event.fraction.coerceIn(0f, 1f),
                                label = event.label,
                            )
                        }
                        is PrepareEvent.Done -> {
                            _state.value = PrepareUiState.Done(event.transcript, event.viaSubtitle)
                        }
                        is PrepareEvent.Failed -> {
                            _state.value = PrepareUiState.Failed(event.error)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.value = PrepareUiState.Failed(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "准备过程出错，请重试",
                        retryable = true,
                        detail = e::class.java.simpleName,
                    ),
                )
            }
        }
    }

    /** 用户取消或离开页面：停掉当前流程，不把取消当成失败。 */
    fun cancel() {
        job?.cancel()
        job = null
    }

    override fun onCleared() {
        cancel()
    }
}

private class PrepareViewModelFactory(
    private val coordinator: TranscribeCoordinator,
    private val bvid: String,
    private val partId: Long,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        PrepareViewModel(coordinator, bvid, partId) as T
}

/**
 * 准备页路由：字幕检查 → 音频下载 → 转写（无可用字幕时）的单一进度页。
 *
 * @param onDone 流程成功落库后调用；由根导航决定去阅读页 / 再压总结页。
 * @param onBack 返回上一页（详情页）。
 */
@Composable
fun PrepareRoute(
    coordinator: TranscribeCoordinator,
    bvid: String,
    partId: Long,
    onDone: () -> Unit,
    onBack: () -> Unit,
) {
    val vm: PrepareViewModel = viewModel(
        key = "prepare:$bvid:$partId",
        factory = PrepareViewModelFactory(coordinator, bvid, partId),
    )
    val state by vm.state.collectAsStateWithLifecycle()

    LaunchedEffect(state) {
        if (state is PrepareUiState.Done) onDone()
    }

    val extra = LocalBiliMindExtra.current
    Column(modifier = Modifier.fillMaxSize()) {
        TopBar(
            title = "准备中",
            subtitle = "字幕优先，没有可用字幕再转写音频",
            onBack = {
                vm.cancel()
                onBack()
            },
        )
        ReadingColumn(modifier = Modifier.fillMaxSize()) {
            Spacer(Modifier.height(Space.xl))
            when (val s = state) {
                PrepareUiState.Idle -> Unit
                is PrepareUiState.Running -> {
                    Text(
                        text = s.label,
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.titleMedium,
                        color = extra.textPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(Space.md))
                    LinearProgressIndicator(
                        progress = { s.fraction.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(Space.sm))
                    Text(
                        text = "${(s.fraction * 100).toInt()}%",
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(Space.md))
                    Text(
                        text = "可以先去干别的，回来时进度还在；离开本页会取消本次准备。",
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
                is PrepareUiState.Failed -> {
                    ErrorCallout(
                        error = s.error,
                        onRetry = { vm.start() },
                    )
                    Spacer(Modifier.height(Space.md))
                    Text(
                        text = "也可以返回详情页换一种方式再试。",
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
                is PrepareUiState.Done -> {
                    Text(
                        text = if (s.viaSubtitle) "已保存字幕" else "已保存转写稿",
                        style = MaterialTheme.typography.titleMedium,
                        color = extra.textPrimary,
                    )
                }
            }
            Spacer(Modifier.height(Space.xl))
        }
    }
}
