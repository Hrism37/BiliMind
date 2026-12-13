package com.bilimind.feature.download

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 下载页的订阅入口：只做 StateFlow → UI 的接线。
 *
 * 与 [DownloadScreen] 分开的原因和解析页一致：screen 只吃纯数据 + 回调，
 * 后续写 UI 测试 / 预览时可以直接喂各种状态，不必构造 ViewModel 和协程环境。
 */
@Composable
fun DownloadRoute(
    viewModel: DownloadViewModel,
    onBack: () -> Unit,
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
    )
}

/**
 * 下载页。
 *
 * 布局取舍：手机竖屏优先，所以卡片里所有"数值"都排成两三行小字，
 * 不做横向表格。宽屏时也只是卡片变宽，行结构不变。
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
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        DownloadHeader(
            rows = state.rows,
            onBack = onBack,
        )

        // 错误横幅固定贴顶部，不随列表滚走：下载操作失败时用户正在看某张卡片，
        // 提示如果被滚出屏幕就等于没有提示。
        // 用局部变量接住 error 而不是直接 `state.error`：避免对 data class 属性做
        // 智能转换（那是易碎写法），也让下面的非空判断一目了然。
        val errorMessage = state.error
        if (errorMessage != null) {
            ErrorBanner(
                message = errorMessage,
                onDismiss = onDismissError,
            )
        }

        when {
            // 加载中且一条都没有：只在这种时候转圈。
            // 已有数据时绝不显示全屏 loading，否则刷新会把列表闪没。
            state.loading && state.rows.isEmpty() -> LoadingBox()

            state.showEmpty -> EmptyDownloads()

            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = Space.lg,
                    end = Space.lg,
                    top = Space.md,
                    bottom = Space.huge,
                ),
                verticalArrangement = Arrangement.spacedBy(Space.md),
            ) {
                // key 用 taskId：插入/删除某一行时 Compose 才能复用正确的 item，
                // 否则进度条会在错误的卡片上动画（视觉上像"进度跳了"）。
                items(items = state.rows, key = { it.taskId }) { row ->
                    DownloadCard(
                        row = row,
                        busy = row.taskId in state.busyIds,
                        onPause = onPause,
                        onResume = onResume,
                        onRetry = onRetry,
                        onCancel = onCancel,
                        onDelete = onDelete,
                    )
                }
            }
        }
    }
}

/** 标题栏：左边标题，右边一句量化的概览（进行中 / 已完成）。 */
@Composable
private fun DownloadHeader(
    rows: List<DownloadRowUi>,
    onBack: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val active = rows.count { it.state.isActive() }
    val done = rows.count { it.state == DownloadState.COMPLETED }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = Space.sm)) {
            Text(text = "返回", style = MaterialTheme.typography.labelLarge, color = extra.textSecondary)
        }
        Spacer(Modifier.width(Space.xs))
        Text(
            text = "下载",
            style = MaterialTheme.typography.titleLarge,
            color = extra.textPrimary,
        )
        Spacer(Modifier.weight(1f))
        if (rows.isNotEmpty()) {
            // 概览只统计"还在动"和"已完成"，失败数单独在卡片上体现，
            // 免得顶部一行数字太挤。
            Text(
                text = "进行中 " + active + " · 已完成 " + done,
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
            )
        }
    }
}

/**
 * 一张任务卡片。
 *
 * 状态徽标的颜色按 [DownloadState] 的**真实枚举**取值——这里没有 QUEUED / CANCELED，
 * 因为 `DownloadState` 实际只有 WAITING/DOWNLOADING/PAUSED/MERGING/COMPLETED/FAILED。
 */
@Composable
private fun DownloadCard(
    row: DownloadRowUi,
    busy: Boolean,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onRetry: (String) -> Unit,
    onCancel: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val accent = stateAccent(row.state)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.lg))
            .background(MaterialTheme.colorScheme.surface)
            .padding(Space.lg),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Text(
                text = row.title,
                style = MaterialTheme.typography.bodyLarge,
                color = extra.textPrimary,
                maxLines = 2,
                // 标题普遍很长（B 站标题动辄 40 字），两行足够识别；
                // 超出用省略号而不是无限换行把卡片撑高。
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.sm))
            StateBadge(label = row.stateLabel, accent = accent)
        }

        Spacer(Modifier.height(Space.md))

        // 只有"有进度可看"的状态才画进度条：WAITING 和 FAILED 时进度条要么是 0，
        // 要么停在某个奇怪的位置，画出来只会让用户误解。
        if (row.state.showsProgress()) {
            LinearProgressIndicator(
                progress = { row.progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(Radius.pill)),
                color = accent,
                trackColor = extra.hairline,
            )
            Spacer(Modifier.height(Space.sm))
        }

        // 第一行数值：百分比 + 已下载/总量。
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = row.percentText,
                style = MaterialTheme.typography.labelMedium,
                color = if (row.state.showsProgress()) extra.textPrimary else extra.textTertiary,
            )
            Spacer(Modifier.width(Space.sm))
            Text(
                text = row.bytesText,
                style = MaterialTheme.typography.labelSmall,
                color = extra.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 第二行数值：速度 + 剩余时间。
        // 两者都可能为空——算不出就不显示，绝不显示 "0 B/s" 或 "0 秒" 这种假数据。
        val speed = row.speedText
        val eta = row.etaText
        if (speed != null || eta != null) {
            Spacer(Modifier.height(Space.xs))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (speed != null) {
                    Text(
                        text = speed,
                        style = MaterialTheme.typography.labelSmall,
                        color = extra.textSecondary,
                    )
                }
                if (speed != null && eta != null) {
                    Spacer(Modifier.width(Space.sm))
                }
                if (eta != null) {
                    Text(
                        text = "剩余 " + eta.removePrefix("约 "),
                        style = MaterialTheme.typography.labelSmall,
                        color = extra.textTertiary,
                    )
                }
            }
        }

        if (row.detailText.isNotBlank()) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = row.detailText,
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
            )
        }

        // 完成态把落盘路径显示出来：用户真正关心的是"文件在哪"，
        // 而 targetPath 是唯一能回答这个问题的字段。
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

        // 失败原因来自仓库的 errorText；它比一句笼统的"下载失败"有用得多，
        // 所以原样展示而不是替换成通用文案。
        if (row.errorText != null) {
            Spacer(Modifier.height(Space.sm))
            Text(
                text = row.errorText,
                style = MaterialTheme.typography.bodySmall,
                color = extra.danger,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(Space.sm))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            val actions = remember(row.state) { actionsFor(row.state) }
            for (action in actions) {
                TextButton(
                    onClick = {
                        // 点到哪一项就调哪个回调；这里不做二次确认，
                        // 因为"取消/删除"在本工程语义上都是立刻生效的本地操作，
                        // 真正需要确认的是页面级删除，由调用方决定是否再拦一层。
                        when (action.kind) {
                            ActionKind.PAUSE -> onPause(row.taskId)
                            ActionKind.RESUME -> onResume(row.taskId)
                            ActionKind.RETRY -> onRetry(row.taskId)
                            ActionKind.CANCEL -> onCancel(row.taskId)
                            ActionKind.DELETE -> onDelete(row.taskId)
                        }
                    },
                    // busy 期间禁用：动作是异步落库的，连点会重复提交；
                    // 用 enabled 而不是隐藏，避免按钮位置在点击瞬间跳动。
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = Space.md),
                ) {
                    Text(
                        text = action.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (action.danger) extra.danger else extra.textSecondary,
                    )
                }
            }
        }
    }
}

/** 状态徽标。圆角药丸 + 淡色底，颜色由状态决定。 */
@Composable
private fun StateBadge(label: String, accent: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Radius.pill))
            .background(accent.copy(alpha = 0.14f))
            .padding(horizontal = Space.sm, vertical = 3.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = accent,
        )
    }
}

/** 错误横幅。带一个"知道了"，避免它一直占着屏幕。 */
@Composable
private fun ErrorBanner(
    message: String,
    onDismiss: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.lg, vertical = Space.sm)
            .clip(RoundedCornerShape(Radius.md))
            .background(extra.danger.copy(alpha = 0.10f))
            .padding(start = Space.md, end = Space.xs, top = Space.xs, bottom = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = extra.danger,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = Space.sm)) {
            Text(text = "知道了", style = MaterialTheme.typography.labelMedium, color = extra.danger)
        }
    }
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
 * 空态。
 *
 * 不做成纯插画 + 一句"暂无数据"：第一次进下载页的用户不知道任务从哪来，
 * 所以这里写清入口（首页磁铁 → 解析 → 选清晰度）。
 */
@Composable
private fun EmptyDownloads() {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Space.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(Space.huge))
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(extra.hairline),
        )
        Spacer(Modifier.height(Space.lg))
        Text(
            text = "还没有下载任务",
            style = MaterialTheme.typography.titleMedium,
            color = extra.textPrimary,
        )
        Spacer(Modifier.height(Space.sm))
        Text(
            text = "在首页解析视频后，选择清晰度即可加入下载队列。",
            style = MaterialTheme.typography.bodyMedium,
            color = extra.textSecondary,
        )
        Spacer(Modifier.height(Space.md))
        Text(
            text = "下载在后台进行，完成后可直接在文件管理中打开。",
            style = MaterialTheme.typography.bodySmall,
            color = extra.textTertiary,
        )
    }
}

// --- 状态映射 ---------------------------------------------------------------

private enum class ActionKind { PAUSE, RESUME, RETRY, CANCEL, DELETE }

private data class ActionSpec(
    val label: String,
    val kind: ActionKind,
    /** 破坏性操作用 danger 色，让用户一眼看出哪个按钮会丢数据。 */
    val danger: Boolean,
)

/**
 * 按状态给出可用操作。
 *
 * 依据的是 `DownloadRepositoryImpl` 里真实的状态机约束，不是猜的：
 * - pause 只允许 WAITING / DOWNLOADING；
 * - resume 允许 PAUSED / FAILED / WAITING；
 * - MERGING 是终局前的过渡态，暂停/继续都会被拒，只留取消。
 */
private fun actionsFor(state: DownloadState): List<ActionSpec> = when (state) {
    DownloadState.WAITING -> listOf(
        ActionSpec("暂停", ActionKind.PAUSE, danger = false),
        ActionSpec("取消", ActionKind.CANCEL, danger = true),
    )

    DownloadState.DOWNLOADING -> listOf(
        ActionSpec("暂停", ActionKind.PAUSE, danger = false),
        ActionSpec("取消", ActionKind.CANCEL, danger = true),
    )

    DownloadState.PAUSED -> listOf(
        ActionSpec("继续", ActionKind.RESUME, danger = false),
        ActionSpec("取消", ActionKind.CANCEL, danger = true),
    )

    DownloadState.MERGING -> listOf(
        ActionSpec("取消", ActionKind.CANCEL, danger = true),
    )

    DownloadState.FAILED -> listOf(
        ActionSpec("重试", ActionKind.RETRY, danger = false),
        ActionSpec("删除", ActionKind.DELETE, danger = true),
    )

    DownloadState.COMPLETED -> listOf(
        ActionSpec("删除", ActionKind.DELETE, danger = true),
    )
}

/** "还在动"的判定：用于顶部概览计数。 */
private fun DownloadState.isActive(): Boolean =
    this == DownloadState.WAITING ||
        this == DownloadState.DOWNLOADING ||
        this == DownloadState.MERGING

/** 哪些状态值得画进度条。 */
private fun DownloadState.showsProgress(): Boolean =
    this == DownloadState.DOWNLOADING ||
        this == DownloadState.PAUSED ||
        this == DownloadState.MERGING ||
        this == DownloadState.COMPLETED

/**
 * 状态 → 强调色。
 *
 * 每一档都要有独立分支，不写 `else ->`：以后 `DownloadState` 加成员时，
 * 编译器会在这里报"when 未穷尽"，逼人重新想配色，而不是默默沿用某个兜底色。
 */
@Composable
private fun stateAccent(state: DownloadState): Color {
    val extra = LocalBiliMindExtra.current
    return when (state) {
        DownloadState.WAITING -> extra.textTertiary
        DownloadState.DOWNLOADING -> extra.biliPink
        DownloadState.PAUSED -> extra.warning
        DownloadState.MERGING -> extra.warning
        DownloadState.COMPLETED -> extra.success
        DownloadState.FAILED -> extra.danger
    }
}
