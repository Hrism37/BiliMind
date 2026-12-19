package com.bilimind.feature.library

import com.bilimind.core.ui.theme.VariableCornerShape
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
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
 * 资料库的纯展示层（Editorial Minimalism 风格）。
 *
 * 布局：TopBar（标题 + 刷新）→ 错误提示（可重试/关闭）→ 搜索 + 筛选 chips + 排序下拉 → 行式列表。
 * 列表始终限制在 [ReadingColumn] 的阅读宽度内；平板下同样单栏居中（ReadingColumn 内部会按
 * 宽屏自动加宽留白），因为 [VideoInfo] 没有足以支撑右侧详情面板的字段（总结正文在 SummaryDoc，
 * 不在列表数据里），不为了双栏去额外查库或编造数据。
 *
 * 状态分支（优先级从高到低）：
 * 1. 首次加载中（无任何记录且 loading）→ 居中进度圈；
 * 2. 没有任何记录 → `EmptyState("还没有解析记录", "在首页粘贴 B站链接开始解析")`；
 * 3. 有记录但当前搜索/筛选无结果 → `EmptyState("没有找到匹配的记录", null)`，附「清除筛选」；
 * 4. 有结果 → 行式列表。
 * 错误与列表可同时存在（如删除失败时列表仍在），错误条固定显示在顶栏下方。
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
    // 待删除的目标；非空时显示二次确认弹窗。放在 Screen 层而不是每一行里，
    // 避免 LazyColumn 回收行时把弹窗状态一起销毁。
    var pendingDelete by remember { mutableStateOf<VideoInfo?>(null) }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // TODO 抽取「资料库」「刷新」到 strings.xml（资源尚未铺开，先硬编码中文）
            TopBar(
                title = "资料库",
                actions = {
                    val adaptive = LocalAdaptiveSizes.current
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
                            // TODO 抽取到 strings.xml（资源尚未铺开，先硬编码中文）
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
                            // TODO 抽取到 strings.xml（资源尚未铺开，先硬编码中文）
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
// 头部：搜索 + 筛选 chips + 排序
// -----------------------------------------------------------------------------

/**
 * 搜索框 + 状态筛选 chips + 排序下拉。
 *
 * 为什么筛选 chips 放可横向滚动 Row：窄屏上四个中文 chip + 排序按钮一行放不下时，
 * 让 chips 自己横向滚动，而不是把排序按钮挤走或换行挤压列表空间。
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
                .padding(top = Space.sm, bottom = Space.xs),
        ) {
            // TODO 抽取「搜索标题或 UP 主」到 strings.xml（资源尚未铺开，先硬编码中文）
            SearchField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = "搜索标题或 UP 主",
                onClear = { onQueryChange("") },
            )
            Spacer(modifier = Modifier.height(Space.sm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LibraryFilter.entries.forEach { option ->
                        FilterChip(
                            selected = option == filter,
                            onClick = { onFilterChange(option) },
                            label = {
                                Text(
                                    text = option.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1,
                                )
                            },
                            // 未选中 chip 用透明底 + 发丝描边，保持「纸面 + 细线」的编辑风格；
                            // 选中态用主题 primary。必须显式给全颜色：主题没有定义 secondaryContainer，
                            // 不覆盖的话 FilterChip 默认会取到 Material3 的淡紫色。
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = Color.Transparent,
                                labelColor = extra.textSecondary,
                                selectedContainerColor = MaterialTheme.colorScheme.primary,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (option == filter) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    extra.hairline
                                },
                            ),
                            modifier = Modifier.heightIn(min = LocalAdaptiveSizes.current.touchTarget),
                        )
                    }
                }
                SortMenu(sort = sort, onSortChange = onSortChange)
            }
        }
    }
}

/**
 * 排序下拉菜单：按钮显示当前排序，点开列出 [LibrarySort] 全部选项。
 *
 * 为什么不用 ExposedDropdownMenuBox：它需要 TextField 外观，视觉上会和搜索框抢注意力；
 * 这里用文本按钮 + 下拉，符合编辑风格的克制层级。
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
            // TODO 抽取「排序」到 strings.xml（资源尚未铺开，先硬编码中文）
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
 * 行式列表：16:9 小封面（96×54dp）+ 标题（最多两行）+ 元信息/状态胶囊 + 更多菜单，
 * 行间用 [HairlineDivider] 分隔。
 */
@Composable
private fun VideoList(
    state: LibraryUiState,
    onOpenVideo: (videoId: String) -> Unit,
    onRequestDelete: (VideoInfo) -> Unit,
) {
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
                LibraryRow(
                    video = video,
                    status = state.statuses[video.bvid] ?: LibraryStatus(),
                    onClick = { onOpenVideo(video.bvid) },
                    onRequestDelete = { onRequestDelete(video) },
                )
                if (index < state.videos.lastIndex) {
                    HairlineDivider()
                }
            }
        }
    }
}

/**
 * 单条视频行。
 *
 * 状态仅展示真实可推导的数据：总结（`summaryRepository.getSummary != null`）、
 * 下载失败（下载任务状态为 FAILED）、仅转写（有转写且无总结）。
 * 字段缺失时整行元信息自然省略，不用占位符编造内容。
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
            // 为什么不弹菜单：行右侧的更多按钮已提供菜单入口，长按再弹菜单会多一步。
            .combinedClickable(
                onClick = onClick,
                onLongClick = onRequestDelete,
                onClickLabel = "打开视频",
                onLongClickLabel = "删除记录",
            )
            .padding(vertical = Space.md),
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
                    // 顺序按信息重要度：总结 > 下载失败 > 仅转写。文案与筛选 chip 保持一致。
                    // TODO 抽取「有总结」「下载失败」「仅转写」到 strings.xml（资源尚未铺开，先硬编码中文）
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
            ) {
                DropdownMenuItem(
                    text = {
                        // TODO 抽取「删除」到 strings.xml（资源尚未铺开，先硬编码中文）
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
 * 16:9 小封面（96×54dp）。
 *
 * `coverUrl` 为空时画一个中性底 + 播放三角占位，而不是留白或加载失败图标：
 * 老记录可能没有封面字段，占位能让行高保持稳定、视觉上不塌陷。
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
 *
 * 为什么关闭按钮不塞进 ErrorCallout：共用组件的 [ErrorCallout] 签名没有 dismiss 回调，
 * 且它在别的页面只读错误不一定要能关闭；关闭属于「页面级」行为，留在本页组合即可。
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
            .padding(top = Space.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ErrorCallout(
                error = error,
                modifier = Modifier.weight(1f),
                onRetry = onRetry,
            )
            // TODO 抽取「关闭」到 strings.xml（资源尚未铺开，先硬编码中文）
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
 *
 * 说明：当前 `VideoRepositoryImpl.deleteVideo` 只清数据库、不真正删本地文件，
 * `deleteLocalFiles` 参数由仓库实现决定是否生效；这里原样透传，不绕过仓库层直接操作文件。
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
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            // TODO 抽取「删除这条记录？」到 strings.xml（资源尚未铺开，先硬编码中文）
            Text(
                text = "删除这条记录？",
                style = MaterialTheme.typography.titleLarge,
                color = extra.textPrimary,
            )
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                // TODO 抽取「将一并删除…无法恢复」到 strings.xml（资源尚未铺开，先硬编码中文）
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
                    // onCheckedChange = null：点击由整行 toggleable 统一处理，
                    // 避免点文字没反应、点复选框与整行重复触发两次。
                    Checkbox(
                        checked = deleteLocalFiles,
                        onCheckedChange = null,
                    )
                    Spacer(modifier = Modifier.width(Space.xs))
                    // TODO 抽取「同时删除本地文件」到 strings.xml（资源尚未铺开，先硬编码中文）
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
                // TODO 抽取「删除」到 strings.xml（资源尚未铺开，先硬编码中文）
                Text(
                    text = "删除",
                    style = MaterialTheme.typography.labelLarge,
                    color = extra.danger,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                // TODO 抽取「取消」到 strings.xml（资源尚未铺开，先硬编码中文）
                Text(
                    text = "取消",
                    style = MaterialTheme.typography.labelLarge,
                    color = extra.textSecondary,
                )
            }
        },
    )
}
