package com.bilimind.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bilimind.app.pipeline.PrepareStatus
import com.bilimind.app.pipeline.PrepareTaskManager
import com.bilimind.core.ui.component.EmptyState
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Space

/**
 * 准备页 ViewModel：只观察应用级 [PrepareTaskManager] 的状态，不拥有任务生命周期。
 *
 * 为什么不再在 `onCleared()` 里取消：页面只是进度的观察者，离开页面（切去下载页、
 * 打开别的视频、退到后台）不代表用户想中止转写。取消只由用户显式点击「取消」触发。
 */
class PrepareViewModel(
    private val manager: PrepareTaskManager,
    private val bvid: String,
    private val partId: Long,
) : ViewModel() {

    val state = manager.observe(bvid, partId)

    init {
        // 只有 Idle 才启动：重新进入页面时不偷偷重跑已完成/已失败的任务。
        manager.ensureStarted(bvid, partId)
    }

    /** 显式重试/重新开始。 */
    fun start() = manager.restart(bvid, partId)

    /** 用户显式取消本次准备。 */
    fun cancel() = manager.cancel(bvid, partId)
}

private class PrepareViewModelFactory(
    private val manager: PrepareTaskManager,
    private val bvid: String,
    private val partId: Long,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T =
        PrepareViewModel(manager, bvid, partId) as T
}

/**
 * 准备页路由：字幕检查 → 音频下载 → 转写（无可用字幕时）的单一进度页。
 *
 * 任务由 [PrepareTaskManager] 在应用作用域执行：离开本页不会取消，进度与终态保留，
 * 再次进入页面会接着显示。
 *
 * @param onDone 流程成功落库后调用；由根导航决定去阅读页 / 再压总结页。
 * @param onBack 返回上一页（详情页）。
 */
@Composable
fun PrepareRoute(
    manager: PrepareTaskManager,
    bvid: String,
    partId: Long,
    onDone: () -> Unit,
    onBack: () -> Unit,
) {
    val vm: PrepareViewModel = viewModel(
        key = "prepare:$bvid:$partId",
        factory = PrepareViewModelFactory(manager, bvid, partId),
    )
    val state by vm.state.collectAsStateWithLifecycle()

    LaunchedEffect(state) {
        if (state is PrepareStatus.Done) onDone()
    }

    val extra = LocalBiliMindExtra.current
    val running = state as? PrepareStatus.Running
    Column(modifier = Modifier.fillMaxSize()) {
        TopBar(
            title = "准备中",
            subtitle = "字幕优先，没有可用字幕再转写音频",
            onBack = onBack,
            actions = {
                if (running != null) {
                    TextButton(onClick = { vm.cancel() }) {
                        Text(
                            text = "取消",
                            style = MaterialTheme.typography.labelLarge,
                            color = extra.textSecondary,
                        )
                    }
                }
            },
        )
        ReadingColumn(modifier = Modifier.fillMaxSize()) {
            Spacer(Modifier.height(Space.xl))
            when (val s = state) {
                PrepareStatus.Idle -> Unit
                is PrepareStatus.Running -> {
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
                        text = "可以先去干别的，回来时进度还在；只有点右上角「取消」才会停止。",
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
                is PrepareStatus.Failed -> {
                    ErrorCallout(
                        error = s.error,
                        onRetry = { vm.start() },
                    )
                    Spacer(Modifier.height(Space.md))
                    Text(
                        text = "已下载的音频会保留，重试时不必重新下载；也可以返回后换一种识别方式。",
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
                is PrepareStatus.Cancelled -> {
                    EmptyState(
                        title = "已取消本次准备",
                        body = "已下载的音频仍保留在缓存中，重新开始后可以直接复用。",
                        actionLabel = "重新开始",
                        onAction = { vm.start() },
                    )
                }
                is PrepareStatus.Done -> {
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
