package com.bilimind.feature.download

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.bilimind.core.ui.component.StatusPill
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.theme.Layout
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
 * 下载页（Editorial Minimalism）。
 *
 * 布局取舍：
 * - 不把每个任务做成卡片：行与行之间只留 12dp 纵向留白和一条 [HairlineDivider]，
 *   一屏能扫到更多任务，标题、阶段、进度、操作都在固定的垂直节奏上；
 * - 进度条常驻（排队 0%、失败保留断点进度），只有颜色随状态变化，
 *   不靠「隐藏进度条」区分状态，避免行高跳动；
 * - 失败原因交给 [ErrorCallout]（只展示 error.message），重试按钮也由它承载，
 *   行底部不再重复放一个「重试」；其余操作只接 ViewModel 真实存在的方法：
 *   暂停 / 继续 / 取消 / 删除。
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
    val gutter = if (rememberIsExpandedLayout()) Layout.tabletGutter else Layout.phoneGutter

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(
            title = "下载",
            subtitle = downloadSummary(state.rows),
            onBack = onBack,
        )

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

                state.showEmpty -> EmptyState(
                    title = "还没有下载任务",
                    body = "在首页解析视频后，选择清晰度即可加入下载队列。\n下载在后台进行，完成后可在文件管理中找到。",
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .widthIn(max = Layout.maxContentWidth)
                        .fillMaxWidth(),
                )

                else -> LazyColumn(
                    // widthIn 必须写在 fillMaxSize 之前：先限制最大宽度，再填满约束，
                    // 否则 fillMaxSize 会先把宽度顶到屏宽，widthIn 就失效了。
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .widthIn(max = Layout.maxContentWidth)
                        .fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = gutter,
                        end = gutter,
                        top = Space.xs,
                        bottom = Space.xxl,
                    ),
                ) {
                    itemsIndexed(
                        items = state.rows,
                        key = { _, row -> row.taskId },
                    ) { index, row ->
                        Column(modifier = Modifier.fillMaxWidth()) {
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
                            // 只在行与行之间画线，列表末尾和空态都不留多余的横线。
                            if (index < state.rows.lastIndex) {
                                HairlineDivider()
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 动作失败横幅（暂停/取消等操作的失败原因）。
 *
 * 只展示文案、不显示「重试」：失败的是某个用户动作，具体目标已经不在当前上下文里，
 * 再绑一个不确定的重试动作只会误导；用户看完点「知道了」关闭即可。
 */
@Composable
private fun ActionErrorBanner(
    message: String,
    gutter: Dp,
    onDismiss: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = Layout.maxContentWidth)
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
 * 单条下载任务：行式排版，不用 Card。
 *
 * 信息顺序按「用户扫读时最想知道的」排列：
 * 标题 + 状态 → 进行到哪一步 → 进度/百分比 → 大小/速度/剩余 → 模式与分块 → 失败原因 → 操作。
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
    val failure = failureErrorOf(row.state, row.errorText)
    // 转写用的音频任务 taskId 固定为 `audio-{bvid}-{partId}`；下载完成后给出直接的
    // 「去转写」入口，避免用户以为下载完就自动开始转写/解析。
    val audioTarget = remember(row.taskId) { parseAudioTaskId(row.taskId) }
    // busy 时把 ErrorCallout 的重试也拿掉，和底部按钮一样进入「处理中」不可点状态。
    // 显式写成 val 再赋值，避免嵌套 lambda 在 if 分支里依赖类型推断。
    val retryAction: (() -> Unit)? = if (busy) {
        null
    } else {
        val retry: () -> Unit = { onRetry(row.taskId) }
        retry
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Space.md),
    ) {
        // 标题最多两行；状态胶囊固定在右上角，不随标题长短左右跳。
        Row(verticalAlignment = Alignment.Top) {
            Text(
                text = row.title,
                style = MaterialTheme.typography.bodyLarge,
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

        // 进度条 + 百分比：所有状态都画出进度（排队为 0%、失败保留断点进度），
        // 颜色随状态变化。这样「每项都有进度」可以稳定扫读，行高也不会因状态抖动。
        Row(verticalAlignment = Alignment.CenterVertically) {
            LinearProgressIndicator(
                progress = { row.progress },
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(RoundedCornerShape(Radius.pill)),
                color = progressColorFor(row.state),
                trackColor = extra.hairline,
            )
            Spacer(Modifier.width(Space.sm))
            Text(
                text = row.percentText,
                style = MaterialTheme.typography.labelMedium,
                color = extra.textPrimary,
            )
        }

        Spacer(Modifier.height(Space.xs))

        // 大小 / 速度 / 剩余时间：速度和 ETA 算不出时 ViewModel 给 null，这里就不拼，
        // 宁可不显示也不显示 0 B/s 或 0 秒。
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

        if (row.state == DownloadState.COMPLETED && audioTarget != null) {
            // 转写音频是中间产物，直接展示 /data/user/0/... 缓存路径对用户没有意义，
            // 写清楚它接下来要干什么、什么时候清理更有序。
            Spacer(Modifier.height(Space.xs))
            Text(
                text = "已缓存，用于转写；受「保留临时文件」设置控制",
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
            )
        } else if (row.state == DownloadState.COMPLETED && row.targetPath.isNotBlank()) {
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
        // 重试走 ViewModel.retry（→ repository.resume），是真实支持的路径。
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
                TextButton(
                    onClick = { onOpenTranscribe(audioTarget.first, audioTarget.second) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = Space.md),
                ) {
                    Text(
                        text = "去转写",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (busy) extra.textTertiary else MaterialTheme.colorScheme.primary,
                    )
                }
            }
            val actions = actionsFor(row.state)
            for (action in actions) {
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
                    contentPadding = PaddingValues(horizontal = Space.md),
                ) {
                    Text(
                        text = action.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = when {
                            busy -> extra.textTertiary
                            action.danger -> extra.danger
                            action.primary -> MaterialTheme.colorScheme.primary
                            else -> extra.textSecondary
                        },
                    )
                }
            }
        }
    }
}

/**
 * 四步阶段指示：圆点 + 文案 + 细线连接，一行排完。
 *
 * 连接线全部用 hairline 中性色：如果给「已走过」的线染强调色，整行会变成一条进度条，
 * 和下面的真实进度条抢注意力；阶段只负责表达「走到哪一步」，进度由进度条说。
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
    // 下载与合并都是「正在推进」，统一用唯一强调色 Magnet；暂停/完成/失败用语义色。
    // 不用 biliPink：它在新设计里只给来源标记，不给进度条。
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
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(Space.xl),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "正在读取下载任务…",
            style = MaterialTheme.typography.bodyMedium,
            color = extra.textTertiary,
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
