package com.bilimind.feature.library

import com.bilimind.core.ui.theme.VariableCornerShape
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.ui.component.EmptyState
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.SearchField
import com.bilimind.core.ui.component.StatusPill
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.theme.IconSize
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 资料库页面入口：把 [LibraryViewModel] 的状态与回调接到 [LibraryScreen]。
 *
 * 为什么用 `LifecycleEventEffect(ON_RESUME)` 而不是只在进入时加载：用户从视频详情页返回时，
 * 总结/转写可能刚生成（那两张表的变化不会触发 `videos` 表的 Flow），需要在恢复时重查一次状态。
 * ViewModel 侧 [LibraryViewModel.refresh] 会判断订阅是否仍在进行，只重查状态而不重订列表。
 *
 * @param viewModel 资料库 ViewModel（仓库由装配层注入）
 * @param onOpenVideo 点击某一行时打开对应视频（videoId 即 `VideoInfo.bvid`）
 * @param modifier 外层修饰符
 */
@Composable
fun LibraryRoute(
    viewModel: LibraryViewModel,
    onOpenVideo: (videoId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // 仅当页面处于前台（RESUMED）时才触发；进入详情页期间不会重复刷新。
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refresh()
    }

    LibraryScreen(
        state = state,
        modifier = modifier,
        onQueryChange = viewModel::setQuery,
        onFilterChange = viewModel::setFilter,
        onSortChange = viewModel::setSort,
        onRefresh = viewModel::refresh,
        onDismissError = viewModel::dismissError,
        onOpenVideo = onOpenVideo,
        onDeleteVideo = viewModel::deleteVideo,
    )
}

/**
 * 资料库的纯展示层：大标题 + 搜索 + 分段筛选 + 分组卡片列表。
 *
 * 列表始终限制在 [ReadingColumn] 的自适应阅读宽度内（宽屏自动加宽留白）。
 * 状态分支优先级：
 * 1. 首次加载中（无任何记录且 loading）→ 居中进度圈；
 * 2. 没有任何记录 → `EmptyState("还没有解析记录", ...)`；
 * 3. 有记录但当前搜索/筛选无结果 → `EmptyState("没有找到匹配的记录", null)`，附「清除筛选」；
 * 4. 有结果 → 分组卡片列表。
 *
 * @param state 界面状态（已过滤排序后的 `videos`、原始 `totalCount`、每条记录的状态映射）
 * @param modifier 外层修饰符
 * @param onQueryChange 搜索关键词变化
 * @param onFilterChange 状态筛选变化
 * @param onSortChange 排序方式变化
 * @param onRefresh 刷新/重试
 * @param onDismissError 关闭错误提示
 * @param onOpenVideo 打开视频（参数为 bvid）
 * @param onDeleteVideo 删除视频（参数为 bvid 与「是否同时删除本地文件」）
 */
@Composable
fun LibraryScreen(
    state: LibraryUiState,
    modifier: Modifier = Modifier,
    onQueryChange: (String) -> Unit = {},
    onFilterChange: (LibraryFilter) -> Unit = {},
    onSortChange: (LibrarySort) -> Unit = {},
    onRefresh: () -> Unit = {},
    onDismissError: () -> Unit = {},
    onOpenVideo: (videoId: String) -> Unit = {},
    onDeleteVideo: (videoId: String, deleteLocalFiles: Boolean) -> Unit = { _, _ -> },
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    // 待删除的目标；非空时显示二次确认弹窗。放在 Screen 层而不是每一行里，
    // 避免 LazyColumn 回收行时把弹窗状态一起销毁。
    var pendingDelete by remember { mutableStateOf<VideoInfo?>(null) }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopBar(
                title = "",
                showDivider = false,
                actions = {
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.size(adaptive.touchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "刷新",
                            tint = extra.textPrimary,
                            modifier = Modifier.size(adaptive.icon),
                        )
                    }
                },
            )

            ReadingColumn(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "资料库",
                    style = MaterialTheme.typography.headlineLarge,
                    color = extra.textPrimary,
                    modifier = Modifier.padding(top = Space.xs, bottom = Space.md),
                )
            }

            // 错误条：有记录时也显示（例如删除失败），保证用户知道操作没成功。
            if (state.error != null) {
                ErrorBlock(
                    error = state.error,
                    onRetry = onRefresh,
                    onDismiss = onDismissError,
                )
            }

            // 有记录才显示搜索/筛选区；空库时直接展示引导空态，减少无意义的控件。
            if (state.totalCount > 0) {
                LibraryHeader(
                    query = state.query,
                    filter = state.statusFilter,
                    sort = state.sort,
                    onQueryChange = onQueryChange,
                    onFilterChange = onFilterChange,
                    onSortChange = onSortChange,
                )
            }

            Box(modifier = Modifier.fillMaxSize()) {
                when {
                    state.loading && state.totalCount == 0 -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    state.totalCount == 0 && state.error == null -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            EmptyState(
                                title = "还没有解析记录",
                                body = "在首页粘贴 B站链接开始解析",
                            )
                        }
                    }
                    state.totalCount == 0 -> {
                        // 首次加载失败且没有任何记录：上方错误条已给出重试入口，这里不再叠加空态，
                        // 否则会同时出现「加载失败」与「还没有解析记录」两个互相矛盾的提示。
                    }
                    state.videos.isEmpty() -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            EmptyState(
                                title = "没有找到匹配的记录",
                                body = null,
                                actionLabel = "清除筛选",
                                onAction = {
                                    onQueryChange("")
                                    onFilterChange(LibraryFilter.ALL)
                                },
                            )
                        }
                    }
                    else -> {
                        VideoList(
                            state = state,
                            onOpenVideo = onOpenVideo,
                            onRequestDelete = { pendingDelete = it },
                        )
                    }
                }
            }
        }
    }

    // 二次确认弹窗放在 Surface 之外、Screen 顶层：AlertDialog 自己走独立窗口，不受布局约束。
    val target = pendingDelete
    if (target != null) {
        DeleteConfirmDialog(
            video = target,
            onDismiss = { pendingDelete = null },
            onConfirm = { deleteLocalFiles ->
                onDeleteVideo(target.bvid, deleteLocalFiles)
                pendingDelete = null
            },
        )
    }
}

// -----------------------------------------------------------------------------
// 头部：搜索 + 分段筛选 + 排序
// -----------------------------------------------------------------------------

/**
 * 搜索框 + 4 段 Apple 式筛选控件 + 排序下拉。
 */
@Composable
private fun LibraryHeader(
    query: String,
    filter: LibraryFilter,
    sort: LibrarySort,
    onQueryChange: (String) -> Unit,
    onFilterChange: (LibraryFilter) -> Unit,
    onSortChange: (LibrarySort) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    ReadingColumn(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Space.md),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            SearchField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = "搜索标题或 UP 主",
                onClear = { onQueryChange("") },
            )
            FilterSegmentedControl(
                selected = filter,
                onSelect = onFilterChange,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SortMenu(sort = sort, onSortChange = onSortChange)
            }
        }
    }
}

/** Apple 分段控件：全部 / 有总结 / 仅转写 / 失败。 */
@Composable
private fun FilterSegmentedControl(
    selected: LibraryFilter,
    onSelect: (LibraryFilter) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(VariableCornerShape(Radius.sm))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(2.dp)
            .selectableGroup(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            LibraryFilter.entries.forEach { option ->
                val isSelected = option == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 36.dp)
                        .clip(VariableCornerShape(Radius.xs))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent,
                        )
                        .selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = { if (!isSelected) onSelect(option) },
                        )
                        .padding(horizontal = Space.xs, vertical = Space.sm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (isSelected) extra.textPrimary else extra.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * 排序下拉菜单：按钮显示当前排序，点开列出 [LibrarySort] 全部选项。
 */
@Composable
private fun SortMenu(
    sort: LibrarySort,
    onSortChange: (LibrarySort) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { expanded = true },
            contentPadding = PaddingValues(horizontal = Space.sm, vertical = 0.dp),
        ) {
            Text(
                text = "排序：${sort.label}",
                style = MaterialTheme.typography.labelLarge,
                color = extra.textSecondary,
                maxLines = 1,
            )
            Icon(
                imageVector = Icons.Outlined.ArrowDropDown,
                contentDescription = "选择排序方式",
                tint = extra.textSecondary,
                modifier = Modifier.size(IconSize.sm),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = MaterialTheme.colorScheme.surface,
            shape = VariableCornerShape(Radius.md),
        ) {
            LibrarySort.entries.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = option.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (option == sort) extra.textPrimary else extra.textSecondary,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSortChange(option)
                    },
                    leadingIcon = {
                        // 选中项打勾、未选中占同样宽度，避免菜单项文字左右跳动。
                        if (option == sort) {
                            Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(IconSize.sm),
                            )
                        } else {
                            Spacer(modifier = Modifier.size(IconSize.sm))
                        }
                    },
                )
            }
        }
    }
}

// -----------------------------------------------------------------------------
// 列表
// -----------------------------------------------------------------------------

/**
 * 分组卡片列表：缩略图 + 标题 + 元信息/状态胶囊 + chevron/更多菜单，行间内缩发丝线。
 */
@Composable
private fun VideoList(
    state: LibraryUiState,
    onOpenVideo: (videoId: String) -> Unit,
    onRequestDelete: (VideoInfo) -> Unit,
) {
    val adaptive = LocalAdaptiveSizes.current
    ReadingColumn(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            // 底部留白，避免最后一行贴着导航栏/手势区。
            contentPadding = PaddingValues(bottom = Space.xxl),
        ) {
            itemsIndexed(
                items = state.videos,
                key = { _, video -> video.bvid },
            ) { index, video ->
                val lastIndex = state.videos.lastIndex
                val shape = when {
                    lastIndex == 0 -> VariableCornerShape(Radius.lg)
                    index == 0 -> VariableCornerShape(
                        radius = 0.dp,
                        topStart = Radius.lg,
                        topEnd = Radius.lg,
                    )
                    index == lastIndex -> VariableCornerShape(
                        radius = 0.dp,
                        bottomStart = Radius.lg,
                        bottomEnd = Radius.lg,
                    )
                    else -> VariableCornerShape(0.dp)
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(MaterialTheme.colorScheme.surface),
                ) {
                    LibraryRow(
                        video = video,
                        status = state.statuses[video.bvid] ?: LibraryStatus(),
                        onClick = { onOpenVideo(video.bvid) },
                        onRequestDelete = { onRequestDelete(video) },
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

/**
 * 单条视频行（分组卡片内一行）。
 *
 * 状态仅展示真实可推导的数据：总结（`summaryRepository.getSummary != null`）、
 * 下载失败（下载任务状态为 FAILED）、仅转写（有转写且无总结）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LibraryRow(
    video: VideoInfo,
    status: LibraryStatus,
    onClick: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    var menuExpanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = adaptive.listRowMinHeight)
            // 长按整行等同于点「更多 → 删除」：直接弹二次确认框，少一次点击。
            .combinedClickable(
                onClick = onClick,
                onLongClick = onRequestDelete,
                onClickLabel = "打开视频",
                onLongClickLabel = "删除记录",
            )
            .padding(
                start = adaptive.cardPadding,
                end = Space.xs,
                top = Space.sm,
                bottom = Space.sm,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverThumbnail(coverUrl = video.coverUrl)
        Spacer(modifier = Modifier.width(Space.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = video.title,
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val metaLine = buildMetaLine(video)
            if (metaLine.isNotEmpty() || status.hasAnyBadge) {
                Spacer(modifier = Modifier.height(Space.xs))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    // weight(fill = false)：元信息过长时优先缩略它，给右侧状态胶囊留位置。
                    if (metaLine.isNotEmpty()) {
                        Text(
                            text = metaLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = extra.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    // 顺序按信息重要度：总结 > 下载失败 > 仅转写。文案与筛选控件保持一致。
                    if (status.hasSummary) {
                        StatusPill(text = "有总结", tone = PillTone.ACCENT)
                    }
                    if (status.downloadFailed) {
                        StatusPill(text = "下载失败", tone = PillTone.DANGER)
                    }
                    if (status.hasTranscript) {
                        StatusPill(text = "仅转写", tone = PillTone.NEUTRAL)
                    }
                }
            }
        }

        Icon(
            imageVector = Icons.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = extra.textTertiary,
            modifier = Modifier.size(IconSize.md),
        )

        // 更多菜单：触屏上「删除」的显式入口，同时给读屏/键盘用户提供可达路径
        // （长按手势对辅助技术不友好）。
        Box {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier.size(adaptive.touchTarget),
            ) {
                Icon(
                    imageVector = Icons.Outlined.MoreVert,
                    contentDescription = "更多操作",
                    tint = extra.textSecondary,
                    modifier = Modifier.size(adaptive.icon),
                )
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                containerColor = MaterialTheme.colorScheme.surface,
                shape = VariableCornerShape(Radius.md),
            ) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "删除",
                            style = MaterialTheme.typography.bodyMedium,
                            color = extra.danger,
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onRequestDelete()
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = null,
                            tint = extra.danger,
                            modifier = Modifier.size(IconSize.sm),
                        )
                    },
                )
            }
        }
    }
}

/**
 * 16:9 小封面（自适应宽度）。`coverUrl` 为空时画中性底 + 播放三角占位。
 */
@Composable
private fun CoverThumbnail(coverUrl: String?) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val shape = VariableCornerShape(Radius.sm)
    Box(
        modifier = Modifier
            .size(width = adaptive.thumbnailWidth, height = adaptive.thumbnailHeight)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        if (coverUrl.isNullOrBlank()) {
            Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = extra.textTertiary,
                modifier = Modifier.size(adaptive.icon),
            )
        } else {
            AsyncImage(
                model = coverUrl,
                // 封面是装饰性信息：标题已在同一行被读屏朗读，重复描述只会增加噪音。
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

// -----------------------------------------------------------------------------
// 错误条与删除确认
// -----------------------------------------------------------------------------

/**
 * 顶部错误条：[ErrorCallout] 负责消息与重试按钮，右侧额外给一个「关闭」。
 */
@Composable
private fun ErrorBlock(
    error: AppError,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    ReadingColumn(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = Space.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ErrorCallout(
                error = error,
                modifier = Modifier.weight(1f),
                onRetry = onRetry,
            )
            TextButton(onClick = onDismiss) {
                Text(
                    text = "关闭",
                    style = MaterialTheme.typography.labelLarge,
                    color = extra.textSecondary,
                )
            }
        }
    }
}

/**
 * 删除二次确认弹窗。
 *
 * 必须二次确认：删除会级联清掉总结、转写与聊天记录，误触代价高。
 * 「同时删除本地文件」默认不勾选——不可撤销的操作默认取更保守的一项。
 */
@Composable
private fun DeleteConfirmDialog(
    video: VideoInfo,
    onDismiss: () -> Unit,
    onConfirm: (deleteLocalFiles: Boolean) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    // 以 bvid 为 key：换一条视频时重置勾选，避免上一条的勾选状态被带过来。
    var deleteLocalFiles by remember(video.bvid) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = VariableCornerShape(Radius.xl),
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = "删除这条记录？",
                style = MaterialTheme.typography.titleLarge,
                color = extra.textPrimary,
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "「${video.title}」的总结、转写与聊天记录将一并删除，无法恢复。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(Space.sm))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = deleteLocalFiles,
                            role = Role.Checkbox,
                            onValueChange = { deleteLocalFiles = it },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // onCheckedChange = null：点击由整行 toggleable 统一处理。
                    Checkbox(
                        checked = deleteLocalFiles,
                        onCheckedChange = null,
                    )
                    Spacer(modifier = Modifier.width(Space.xs))
                    Text(
                        text = "同时删除本地文件",
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textPrimary,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(deleteLocalFiles) }) {
                Text(
                    text = "删除",
                    style = MaterialTheme.typography.labelLarge,
                    color = extra.danger,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = "取消",
                    style = MaterialTheme.typography.labelLarge,
                    color = extra.textSecondary,
                )
            }
        },
    )
}
