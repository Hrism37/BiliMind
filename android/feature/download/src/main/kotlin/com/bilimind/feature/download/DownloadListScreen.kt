package com.bilimind.feature.download

import com.bilimind.core.ui.theme.VariableCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.ui.component.EmptyState
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.StatusPill
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 下载页入口：把 [DownloadViewModel] 接到无状态的 [DownloadScreen]。
 *
 * 公开签名保持不变（:app 现有装配只需换成真实 ViewModel 即可）。
 */
@Composable
fun DownloadRoute(
    viewModel: DownloadViewModel,
    onBack: () -> Unit,
    onOpenTranscribe: (bvid: String, partId: Long) -> Unit = { _, _ -> },
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    DownloadScreen(
        state = state,
        onPause = viewModel::pause,
        onResume = viewModel::resume,
        onRetry = viewModel::retry,
        onCancel = viewModel::cancel,
        onDelete = viewModel::delete,
        onDismissError = viewModel::dismissError,
        onBack = onBack,
        onOpenTranscribe = onOpenTranscribe,
    )
}

/**
 * 下载页：大标题 + 状态统计 + 分组卡片任务列表。
 *
 * 布局取舍：
 * - 每个任务是一张分组卡片里的一行，行间用内缩发丝线分隔；
 * - 进度条常驻（排队 0%、失败保留断点进度），只有颜色随状态变化；
 * - 失败原因交给 [ErrorCallout]，重试按钮也由它承载；其余操作只接 ViewModel 真实存在的方法：
 *   暂停 / 继续 / 取消 / 删除；
 * - 顶栏副标题显示按真实状态统计的任务数（进行中 / 已暂停 / 已完成 / 失败）。
 */
@Composable
fun DownloadScreen(
    state: DownloadUiState,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onRetry: (String) -> Unit,
    onCancel: (String) -> Unit,
    onDelete: (String) -> Unit,
    onDismissError: () -> Unit,
    onBack: () -> Unit,
    onOpenTranscribe: (bvid: String, partId: Long) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(
            title = "",
            onBack = onBack,
            showDivider = false,
        )

        ReadingColumn(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(top = Space.xs, bottom = Space.md)) {
                Text(
                    text = "下载",
                    style = MaterialTheme.typography.headlineLarge,
                    color = LocalBiliMindExtra.current.textPrimary,
                )
            }
        }

        DownloadPane(
            state = state,
            onPause = onPause,
            onResume = onResume,
            onRetry = onRetry,
            onCancel = onCancel,
            onDelete = onDelete,
            onDismissError = onDismissError,
            onOpenTranscribe = onOpenTranscribe,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        )
    }
}

/**
 * 下载任务的纯展示核心：不包含顶栏和大标题，供下载页与资料库「下载」分段复用。
 */
@Composable
fun DownloadPane(
    state: DownloadUiState,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onRetry: (String) -> Unit,
    onCancel: (String) -> Unit,
    onDelete: (String) -> Unit,
    onDismissError: () -> Unit,
    onOpenTranscribe: (bvid: String, partId: Long) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val gutter = adaptive.screenGutter

    Column(modifier = modifier.fillMaxSize()) {
        val actionError = state.error
        if (actionError != null) {
            ActionErrorBanner(
                message = actionError,
                gutter = gutter,
                onDismiss = onDismissError,
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            when {
                state.loading && state.rows.isEmpty() -> LoadingBox()

                state.showEmpty -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(Space.sm),
                    ) {
                        Text(
                            text = "还没有下载任务",
                            style = MaterialTheme.typography.titleMedium,
                            color = extra.textPrimary,
                        )
                        Text(
                            text = "在首页解析视频后加入下载队列",
                            style = MaterialTheme.typography.bodyMedium,
                            color = extra.textSecondary,
                        )
                    }
                }

                else -> ReadingColumn(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = Space.xxl),
                    ) {
                        itemsIndexed(
                            items = state.rows,
                            key = { _, row -> row.taskId },
                        ) { index, row ->
                            val lastIndex = state.rows.lastIndex
                            val shape = when {
                                lastIndex == 0 -> VariableCornerShape(Radius.xl)
                                index == 0 -> VariableCornerShape(
                                    radius = 0.dp,
                                    topStart = Radius.xl,
                                    topEnd = Radius.xl,
                                )
                                index == lastIndex -> VariableCornerShape(
                                    radius = 0.dp,
                                    bottomStart = Radius.xl,
                                    bottomEnd = Radius.xl,
                                )
                                else -> VariableCornerShape(0.dp)
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(shape)
                                    .background(MaterialTheme.colorScheme.surface),
                            ) {
                                DownloadRow(
                                    row = row,
                                    busy = row.taskId in state.busyIds,
                                    onPause = onPause,
                                    onResume = onResume,
                                    onRetry = onRetry,
                                    onCancel = onCancel,
                                    onDelete = onDelete,
                                    onOpenTranscribe = onOpenTranscribe,
                                )
                                if (index < lastIndex) {
                                    HairlineDivider(
                                        modifier = Modifier.padding(horizontal = adaptive.cardPadding),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 动作失败横幅（暂停/取消等操作的失败原因）：只展示文案、不显示「重试」。
 */
@Composable
private fun ActionErrorBanner(
    message: String,
    gutter: Dp,
    onDismiss: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = adaptive.contentMaxWidth)
                .fillMaxWidth()
                .padding(start = gutter, end = gutter, top = Space.sm, bottom = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ErrorCallout(
                error = AppError(
                    code = ErrorCode.UNKNOWN,
                    message = message,
                    retryable = false,
                ),
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = Space.sm),
            ) {
                Text(
                    text = "知道了",
                    style = MaterialTheme.typography.labelLarge,
                    color = extra.textSecondary,
                )
            }
        }
    }
}

/**
 * 单条下载任务（分组卡片内一行）。
 *
 * 信息顺序：标题 + 状态 → 阶段 → 进度/百分比 → 大小/速度/剩余 → 模式 → 失败原因 → 操作。
 */
@Composable
private fun DownloadRow(
    row: DownloadRowUi,
    busy: Boolean,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onRetry: (String) -> Unit,
    onCancel: (String) -> Unit,
    onDelete: (String) -> Unit,
    onOpenTranscribe: (bvid: String, partId: Long) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val failure = failureErrorOf(row.state, row.errorText)
    // 转写用的音频任务 taskId 固定为 `audio-{bvid}-{partId}`；下载完成后给出直接的
    // 「去转写」入口，避免用户以为下载完就自动开始转写/解析。
    val audioTarget = remember(row.taskId) { parseAudioTaskId(row.taskId) }
    // busy 时把 ErrorCallout 的重试也拿掉，和底部按钮一样进入「处理中」不可点状态。
    val retryAction: (() -> Unit)? = if (busy) {
        null
    } else {
        val retry: () -> Unit = { onRetry(row.taskId) }
        retry
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = adaptive.cardPadding, vertical = Space.md),
    ) {
        // 标题最多两行；状态胶囊固定在右上角，不随标题长短左右跳。
        Row(verticalAlignment = Alignment.Top) {
            Text(
                text = row.title,
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.sm))
            StatusPill(
                text = row.stateLabel,
                tone = pillToneFor(row.state),
            )
        }

        Spacer(Modifier.height(Space.sm))

        // 阶段指示：排队 → 下载 → 合并 → 完成；暂停/失败标在停住的那一步上。
        StageSteps(steps = row.stageSteps)

        Spacer(Modifier.height(Space.sm))

        // 进度条 + 百分比：所有状态都画出进度（排队为 0%、失败保留断点进度）。
        Row(verticalAlignment = Alignment.CenterVertically) {
            LinearProgressIndicator(
                progress = { row.progress },
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(VariableCornerShape(Radius.pill)),
                color = progressColorFor(row.state),
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Spacer(Modifier.width(Space.sm))
            Text(
                text = row.percentText,
                style = MaterialTheme.typography.labelMedium,
                color = extra.textPrimary,
            )
        }

        Spacer(Modifier.height(Space.xs))

        // 大小 / 速度 / 剩余时间：速度和 ETA 算不出时 ViewModel 给 null，这里就不拼。
        val metaText = buildString {
            append(row.bytesText)
            row.speedText?.let {
                append(" · ")
                append(it)
            }
            row.etaText?.let {
                append(" · 剩余 ")
                append(it.removePrefix("约 "))
            }
        }
        Text(
            text = metaText,
            style = MaterialTheme.typography.labelSmall,
            color = extra.textSecondary,
        )

        Spacer(Modifier.height(Space.xs))

        // 下载模式 + 分块进度 + 断点续传说明，全部取真实字段。
        Text(
            text = row.modeText,
            style = MaterialTheme.typography.labelSmall,
            color = extra.textTertiary,
        )

        if (row.state == DownloadState.COMPLETED && row.targetPath.isNotBlank()) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = row.targetPath,
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 失败原因：ErrorCallout 只显示 error.message；retryable 时自带「重试」。
        if (failure != null) {
            Spacer(Modifier.height(Space.sm))
            ErrorCallout(
                error = failure,
                modifier = Modifier.fillMaxWidth(),
                onRetry = retryAction,
            )
        }

        Spacer(Modifier.height(Space.xs))

        // 操作行：右对齐；busy 时禁用并显示「处理中…」，避免连点重复提交。
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            if (busy) {
                Text(
                    text = "处理中…",
                    style = MaterialTheme.typography.labelSmall,
                    color = extra.textTertiary,
                )
            }
            Spacer(Modifier.weight(1f))
            if (row.state == DownloadState.COMPLETED && audioTarget != null) {
                Button(
                    onClick = { onOpenTranscribe(audioTarget.first, audioTarget.second) },
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 40.dp),
                    shape = VariableCornerShape(Radius.sm),
                    contentPadding = PaddingValues(horizontal = Space.md, vertical = Space.xs),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                        contentColor = MaterialTheme.colorScheme.primary,
                        disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        disabledContentColor = extra.textTertiary,
                    ),
                ) {
                    Text(
                        text = "去转写",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
            val actions = actionsFor(row.state)
            for (action in actions) {
                if (action.primary) {
                    Button(
                        onClick = {
                            when (action.kind) {
                                ActionKind.PAUSE -> onPause(row.taskId)
                                ActionKind.RESUME -> onResume(row.taskId)
                                ActionKind.CANCEL -> onCancel(row.taskId)
                                ActionKind.DELETE -> onDelete(row.taskId)
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 40.dp),
                        shape = VariableCornerShape(Radius.sm),
                        contentPadding = PaddingValues(horizontal = Space.md, vertical = Space.xs),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            disabledContentColor = extra.textTertiary,
                        ),
                    ) {
                        Text(
                            text = action.label,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                } else {
                    TextButton(
                        onClick = {
                            when (action.kind) {
                                ActionKind.PAUSE -> onPause(row.taskId)
                                ActionKind.RESUME -> onResume(row.taskId)
                                ActionKind.CANCEL -> onCancel(row.taskId)
                                ActionKind.DELETE -> onDelete(row.taskId)
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 40.dp),
                        contentPadding = PaddingValues(horizontal = Space.sm, vertical = Space.xs),
                    ) {
                        Text(
                            text = action.label,
                            style = MaterialTheme.typography.labelLarge,
                            color = when {
                                busy -> extra.textTertiary
                                action.danger -> extra.danger
                                action.primary -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.primary
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * 四步阶段指示：圆点 + 文案 + 细线连接，一行排完。
 */
@Composable
private fun StageSteps(
    steps: List<StageProgress>,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        steps.forEachIndexed { index, step ->
            val color = stepColorFor(step.status)
            StepDot(status = step.status, color = color)
            Spacer(Modifier.width(Space.xs))
            Text(
                text = step.stage.label,
                style = MaterialTheme.typography.labelSmall.copy(
                    // 当前阶段加粗，弥补没有图标时对「当前步」的辨识度。
                    fontWeight = if (step.status == StageStepStatus.CURRENT) {
                        FontWeight.SemiBold
                    } else {
                        FontWeight.Normal
                    },
                ),
                color = color,
                maxLines = 1,
            )
            if (index < steps.lastIndex) {
                HairlineDivider(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = Space.xs),
                    color = extra.hairline,
                )
            }
        }
    }
}

/** 阶段圆点：待到达画空心圈，其余画实心点（颜色由阶段状态决定）。 */
@Composable
private fun StepDot(
    status: StageStepStatus,
    color: Color,
) {
    val base = Modifier
        .size(8.dp)
        .clip(CircleShape)
    Box(
        modifier = if (status == StageStepStatus.TODO) {
            base.border(width = 1.dp, color = color, shape = CircleShape)
        } else {
            base.background(color)
        },
    )
}

@Composable
private fun stepColorFor(status: StageStepStatus): Color {
    val extra = LocalBiliMindExtra.current
    return when (status) {
        StageStepStatus.DONE -> extra.textSecondary
        StageStepStatus.CURRENT -> MaterialTheme.colorScheme.primary
        StageStepStatus.TODO -> extra.textTertiary
        StageStepStatus.PAUSED -> extra.warning
        StageStepStatus.FAILED -> extra.danger
    }
}

@Composable
private fun progressColorFor(state: DownloadState): Color {
    val extra = LocalBiliMindExtra.current
    return when (state) {
        DownloadState.WAITING -> extra.textTertiary
        DownloadState.DOWNLOADING -> MaterialTheme.colorScheme.primary
        DownloadState.PAUSED -> extra.warning
        DownloadState.MERGING -> MaterialTheme.colorScheme.primary
        DownloadState.COMPLETED -> extra.success
        DownloadState.FAILED -> extra.danger
    }
}

/** 每行操作按钮的声明，顺序即展示顺序。 */
private data class ActionSpec(
    val label: String,
    val kind: ActionKind,
    val danger: Boolean,
    val primary: Boolean,
)

private enum class ActionKind { PAUSE, RESUME, CANCEL, DELETE }

/**
 * 按真实状态给出可用操作，全部对应 [DownloadViewModel] 已有方法：
 * - WAITING / DOWNLOADING：暂停（pause）、取消（cancel）；
 * - PAUSED：继续（resume）、取消（cancel）；
 * - MERGING：只给取消——合并中暂停语义不清，ViewModel/仓库也没有该动作；
 * - FAILED：删除（delete）；「重试」由失败原因下方的 [ErrorCallout] 提供（retry → resume）；
 * - COMPLETED：删除（delete，仓库 cancel 会移除任务记录与分块行）。
 */
private fun actionsFor(state: DownloadState): List<ActionSpec> = when (state) {
    DownloadState.WAITING -> listOf(
        ActionSpec("暂停", ActionKind.PAUSE, danger = false, primary = false),
        ActionSpec("取消", ActionKind.CANCEL, danger = true, primary = false),
    )

    DownloadState.DOWNLOADING -> listOf(
        ActionSpec("暂停", ActionKind.PAUSE, danger = false, primary = false),
        ActionSpec("取消", ActionKind.CANCEL, danger = true, primary = false),
    )

    DownloadState.PAUSED -> listOf(
        ActionSpec("继续", ActionKind.RESUME, danger = false, primary = true),
        ActionSpec("取消", ActionKind.CANCEL, danger = true, primary = false),
    )

    DownloadState.MERGING -> listOf(
        ActionSpec("取消", ActionKind.CANCEL, danger = true, primary = false),
    )

    DownloadState.FAILED -> listOf(
        ActionSpec("删除", ActionKind.DELETE, danger = true, primary = false),
    )

    DownloadState.COMPLETED -> listOf(
        ActionSpec("删除", ActionKind.DELETE, danger = true, primary = false),
    )
}

@Composable
private fun LoadingBox() {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(Space.xl),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator(
            color = MaterialTheme.colorScheme.primary,
            strokeWidth = 2.dp,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.height(Space.md))
        Text(
            text = "正在读取下载任务…",
            style = MaterialTheme.typography.bodyMedium,
            color = extra.textSecondary,
        )
    }
}

/**
 * 解析转写音频任务 id（`audio-{bvid}-{partId}`）为 `(bvid, partId)`。
 * 其它下载任务或格式不符的 id 返回 null，UI 不显示「去转写」。
 */
internal fun parseAudioTaskId(taskId: String): Pair<String, Long>? {
    if (!taskId.startsWith("audio-")) return null
    val rest = taskId.removePrefix("audio-")
    val sep = rest.lastIndexOf('-')
    if (sep <= 0 || sep == rest.lastIndex) return null
    val bvid = rest.substring(0, sep)
    val partId = rest.substring(sep + 1).toLongOrNull() ?: return null
    if (bvid.isBlank() || partId <= 0L) return null
    return bvid to partId
}
