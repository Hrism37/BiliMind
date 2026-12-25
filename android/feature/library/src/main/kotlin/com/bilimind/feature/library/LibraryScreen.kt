package com.bilimind.feature.library

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.ui.component.Badge
import com.bilimind.core.ui.component.BiliTextField
import com.bilimind.core.ui.component.GroupedSurface
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.IconActionButton
import com.bilimind.core.ui.component.LargeTitleHeader
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.PrimaryButton
import com.bilimind.core.ui.component.SecondaryButton
import com.bilimind.core.ui.component.SegmentedControl
import com.bilimind.core.ui.component.TextAction
import com.bilimind.core.ui.theme.IconSize
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space
import com.bilimind.core.ui.theme.VariableCornerShape
import com.bilimind.feature.download.DownloadPane
import com.bilimind.feature.download.DownloadUiState
import com.bilimind.feature.download.DownloadViewModel

/**
 * 资料库页面入口：把 [LibraryViewModel]（以及可选的下载 ViewModel）接到 [LibraryScreen]。
 *
 * 「下载」不再是一个独立页签，而是资料库页内的一段；[downloadViewModel] 为空时只显示资料。
 */
@Composable
fun LibraryRoute(
    viewModel: LibraryViewModel,
    onOpenVideo: (videoId: String) -> Unit,
    modifier: Modifier = Modifier,
    downloadViewModel: DownloadViewModel? = null,
    onOpenTranscribe: (bvid: String, partId: Long) -> Unit = { _, _ -> },
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val downloadState = downloadViewModel?.uiState?.collectAsStateWithLifecycle()?.value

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
        downloadState = downloadState,
        downloadViewModel = downloadViewModel,
        onOpenTranscribe = onOpenTranscribe,
    )
}

/**
 * 资料库的纯展示层：大标题 + 「资料 / 下载」分段 + 搜索筛选 + 分组卡片列表。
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
    downloadState: DownloadUiState? = null,
    downloadViewModel: DownloadViewModel? = null,
    onOpenTranscribe: (bvid: String, partId: Long) -> Unit = { _, _ -> },
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    var pendingDelete by remember { mutableStateOf<VideoInfo?>(null) }
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    val hasDownloads = downloadState != null
    val tabs = if (hasDownloads) listOf("资料", "下载") else listOf("资料")
    val safeTab = if (tabIndex in tabs.indices) tabIndex else 0

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Column(
                    modifier = Modifier
                        .widthIn(max = adaptive.contentMaxWidth)
                        .fillMaxWidth()
                        .padding(
                            start = adaptive.screenGutter,
                            end = adaptive.screenGutter,
                            top = Space.sm,
                            bottom = Space.md,
                        ),
                    verticalArrangement = Arrangement.spacedBy(Space.md),
                ) {
                    LargeTitleHeader(
                        title = "资料库",
                        actions = {
                            IconActionButton(
                                icon = Icons.Outlined.Refresh,
                                contentDescription = "刷新",
                                onClick = onRefresh,
                            )
                        },
                    )
                    if (hasDownloads) {
                        SegmentedControl(
                            options = tabs,
                            selectedIndex = safeTab,
                            onSelect = { tabIndex = it },
                        )
                    }
                }
            }

            if (safeTab == 0 || !hasDownloads) {
                LibraryDocuments(
                    state = state,
                    onQueryChange = onQueryChange,
                    onFilterChange = onFilterChange,
                    onSortChange = onSortChange,
                    onRefresh = onRefresh,
                    onDismissError = onDismissError,
                    onOpenVideo = onOpenVideo,
                    onRequestDelete = { pendingDelete = it },
                )
            } else if (downloadState != null && downloadViewModel != null) {
                DownloadPane(
                    state = downloadState,
                    onPause = downloadViewModel::pause,
                    onResume = downloadViewModel::resume,
                    onRetry = downloadViewModel::retry,
                    onCancel = downloadViewModel::cancel,
                    onDelete = downloadViewModel::delete,
                    onDismissError = downloadViewModel::dismissError,
                    onOpenTranscribe = onOpenTranscribe,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
            }
        }
    }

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

@Composable
private fun LibraryDocuments(
    state: LibraryUiState,
    onQueryChange: (String) -> Unit,
    onFilterChange: (LibraryFilter) -> Unit,
    onSortChange: (LibrarySort) -> Unit,
    onRefresh: () -> Unit,
    onDismissError: () -> Unit,
    onOpenVideo: (String) -> Unit,
    onRequestDelete: (VideoInfo) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(modifier = Modifier.fillMaxSize()) {
        if (state.error != null) {
            ErrorBlock(
                error = state.error,
                onRetry = onRefresh,
                onDismiss = onDismissError,
            )
        }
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
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            when {
                state.loading && state.totalCount == 0 -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(Space.xl),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        com.bilimind.core.ui.component.LoadingIndicator()
                    }
                }
                state.totalCount == 0 && state.error == null -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(Space.xl),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "还没有解析记录",
                            style = MaterialTheme.typography.titleMedium,
                            color = extra.textPrimary,
                        )
                        Text(
                            text = "在首页粘贴 B站链接开始解析",
                            style = MaterialTheme.typography.bodyMedium,
                            color = extra.textSecondary,
                            modifier = Modifier.padding(top = Space.sm),
                        )
                    }
                }
                state.totalCount == 0 -> Unit
                state.videos.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(Space.xl),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = "没有找到匹配的记录",
                            style = MaterialTheme.typography.titleMedium,
                            color = extra.textPrimary,
                        )
                        SecondaryButton(
                            text = "清除筛选",
                            onClick = {
                                onQueryChange("")
                                onFilterChange(LibraryFilter.ALL)
                            },
                            modifier = Modifier.padding(top = Space.md),
                            fillWidth = false,
                        )
                    }
                }
                else -> VideoList(
                    state = state,
                    onOpenVideo = onOpenVideo,
                    onRequestDelete = onRequestDelete,
                )
            }
        }
    }
}

@Composable
private fun LibraryHeader(
    query: String,
    filter: LibraryFilter,
    sort: LibrarySort,
    onQueryChange: (String) -> Unit,
    onFilterChange: (LibraryFilter) -> Unit,
    onSortChange: (LibrarySort) -> Unit,
) {
    val adaptive = LocalAdaptiveSizes.current
    val currentExtra = LocalBiliMindExtra.current
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = adaptive.contentMaxWidth)
                .fillMaxWidth()
                .padding(horizontal = adaptive.screenGutter, vertical = Space.sm),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            BiliTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = "搜索标题或 UP 主",
                singleLine = true,
                leadingIcon = Icons.Outlined.Search,
                trailing = if (query.isNotEmpty()) {
                    {
                        TextAction(text = "清除", onClick = { onQueryChange("") })
                    }
                } else {
                    null
                },
            )
            SegmentedControl(
                options = LibraryFilter.entries.map { it.label },
                selectedIndex = LibraryFilter.entries.indexOf(filter).coerceAtLeast(0),
                onSelect = { onFilterChange(LibraryFilter.entries[it]) },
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

@Composable
private fun SortMenu(
    sort: LibrarySort,
    onSortChange: (LibrarySort) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextAction(
            text = "排序：${sort.label} ▾",
            onClick = { expanded = true },
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 0.dp,
            shadowElevation = 0.dp,
            shape = VariableCornerShape(Radius.lg),
        ) {
            LibrarySort.entries.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = option.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = LocalBiliMindExtra.current.textPrimary,
                        )
                    },
                    onClick = {
                        expanded = false
                        onSortChange(option)
                    },
                    leadingIcon = {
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

@Composable
private fun VideoList(
    state: LibraryUiState,
    onOpenVideo: (videoId: String) -> Unit,
    onRequestDelete: (VideoInfo) -> Unit,
) {
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = Modifier
            .widthIn(max = adaptive.contentMaxWidth)
            .fillMaxSize()
            .padding(horizontal = adaptive.screenGutter),
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = Space.xxl),
        ) {
            itemsIndexed(
                items = state.videos,
                key = { _, video -> video.bvid },
            ) { index, video ->
                val lastIndex = state.videos.lastIndex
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
                    if (status.hasSummary) {
                        Badge(text = "有总结", tone = PillTone.ACCENT)
                    }
                    if (status.downloadFailed) {
                        Badge(text = "下载失败", tone = PillTone.DANGER)
                    }
                    if (status.hasTranscript) {
                        Badge(text = "仅转写", tone = PillTone.NEUTRAL)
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
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
                shape = VariableCornerShape(Radius.lg),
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

@Composable
private fun CoverThumbnail(coverUrl: String?) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val shape = VariableCornerShape(Radius.md)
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
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

@Composable
private fun ErrorBlock(
    error: AppError,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = adaptive.contentMaxWidth)
                .fillMaxWidth()
                .padding(horizontal = adaptive.screenGutter, vertical = Space.sm),
        ) {
            GroupedSurface(
                showBorder = true,
                padding = PaddingValues(Space.lg),
            ) {
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.danger,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextAction(text = "重试", onClick = onRetry)
                    TextAction(text = "关闭", onClick = onDismiss)
                }
            }
        }
    }
}

@Composable
private fun DeleteConfirmDialog(
    video: VideoInfo,
    onDismiss: () -> Unit,
    onConfirm: (deleteLocalFiles: Boolean) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    var deleteLocalFiles by remember(video.bvid) { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .clip(VariableCornerShape(Radius.xxl))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(Space.xl),
                verticalArrangement = Arrangement.spacedBy(Space.md),
            ) {
                Text(
                    text = "删除这条记录？",
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
                Text(
                    text = "「${video.title}」的总结、转写与聊天记录将一并删除，无法恢复。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    SecondaryButton(
                        text = "取消",
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = adaptive.buttonMinHeight)
                            .clip(VariableCornerShape(Radius.md))
                            .background(extra.danger)
                            .clickable { onConfirm(deleteLocalFiles) }
                            .padding(horizontal = Space.md, vertical = Space.sm),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "删除",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = extra.onAccent,
                        )
                    }
                }
            }
        }
    }
}
