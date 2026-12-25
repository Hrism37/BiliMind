package com.bilimind.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bilimind.app.pipeline.PrepareStatus
import com.bilimind.app.pipeline.PrepareTaskManager
import com.bilimind.core.ui.component.BiliTopBar
import com.bilimind.core.ui.component.GroupedSurface
import com.bilimind.core.ui.component.LinearProgress
import com.bilimind.core.ui.component.PrimaryButton
import com.bilimind.core.ui.component.SecondaryButton
import com.bilimind.core.ui.component.TextAction
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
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
    val adaptive = LocalAdaptiveSizes.current
    val running = state as? PrepareStatus.Running
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = adaptive.contentMaxWidth),
            ) {
                BiliTopBar(
                    title = when (state) {
                        is PrepareStatus.Failed -> "准备失败"
                        is PrepareStatus.Cancelled -> "已取消"
                        else -> "准备"
                    },
                    onBack = onBack,
                    actions = {
                        if (running != null) {
                            TextAction(
                                text = "取消",
                                onClick = { vm.cancel() },
                            )
                        }
                    },
                )
            }
        }
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = adaptive.contentMaxWidth)
                    .padding(horizontal = adaptive.screenGutter, vertical = Space.xl),
            ) {
                when (val s = state) {
                    PrepareStatus.Idle -> Unit
                    is PrepareStatus.Running -> {
                        val fraction = s.fraction.coerceIn(0f, 1f)
                        GroupedSurface(padding = PaddingValues(adaptive.cardPadding)) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(Space.md),
                            ) {
                                Text(
                                    text = "${(fraction * 100).toInt()}%",
                                    style = MaterialTheme.typography.displaySmall,
                                    color = extra.textPrimary,
                                )
                                Text(
                                    text = s.label,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = extra.textSecondary,
                                    textAlign = TextAlign.Center,
                                )
                                LinearProgress(
                                    progress = fraction,
                                    modifier = Modifier.padding(top = Space.xs),
                                )
                            }
                        }
                    }
                    is PrepareStatus.Failed -> {
                        GroupedSurface(
                            showBorder = true,
                            padding = PaddingValues(adaptive.cardPadding),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                                Icon(
                                    imageVector = Icons.Outlined.ErrorOutline,
                                    contentDescription = null,
                                    tint = extra.danger,
                                    modifier = Modifier.size(adaptive.icon),
                                )
                                Text(
                                    text = s.error.message,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = extra.textPrimary,
                                )
                                val detail = s.error.detail
                                if (!detail.isNullOrBlank()) {
                                    Text(
                                        text = detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = extra.textSecondary,
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                                ) {
                                    SecondaryButton(
                                        text = "返回",
                                        onClick = onBack,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (s.error.retryable) {
                                        PrimaryButton(
                                            text = "重试",
                                            onClick = { vm.start() },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    is PrepareStatus.Cancelled -> {
                        GroupedSurface(padding = PaddingValues(adaptive.cardPadding)) {
                            Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                                Text(
                                    text = "已取消本次准备",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = extra.textPrimary,
                                )
                                PrimaryButton(
                                    text = "重新开始",
                                    onClick = { vm.start() },
                                    fillWidth = false,
                                )
                            }
                        }
                    }
                    is PrepareStatus.Done -> {
                        Text(
                            text = if (s.viaSubtitle) "已保存字幕" else "已保存转写稿",
                            style = MaterialTheme.typography.titleMedium,
                            color = extra.textPrimary,
                        )
                    }
                }
            }
        }
    }
}
