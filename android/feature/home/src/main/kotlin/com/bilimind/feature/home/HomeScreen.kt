package com.bilimind.feature.home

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 首页订阅入口：把 [HomeViewModel] 的状态接到界面。
 *
 * route 与 screen 分开的理由：screen 只吃数据 + 回调，
 * 后续做 UI 测试时可以直接喂各种状态，不必构造 ViewModel 与调度器。
 */
@Composable
fun HomeRoute(
    viewModel: HomeViewModel,
    onOpenVideo: (videoId: String) -> Unit,
    onPasteLink: (rawInput: String) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    HomeScreen(
        state = state,
        onOpenVideo = onOpenVideo,
        onRequestDelete = viewModel::requestDelete,
        onCancelDelete = viewModel::cancelDelete,
        onConfirmDelete = viewModel::confirmDelete,
        onDismissError = viewModel::dismissError,
        onPasteLink = onPasteLink,
    )
}

/**
 * 首页。
 *
 * 视觉重心只有一个：「粘贴链接」入口——它是这个应用唯一的动作。
 * 最近列表是次要信息，所以放在下方，空态时整块让给引导。
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    onOpenVideo: (videoId: String) -> Unit,
    onRequestDelete: (VideoInfo) -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: (deleteLocalFiles: Boolean) -> Unit,
    onDismissError: () -> Unit,
    onPasteLink: (rawInput: String) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    var showLinkSheet by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // ---- 顶部：应用名 + 粘贴入口 ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl, vertical = Space.lg),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "BiliMind",
                style = MaterialTheme.typography.headlineSmall,
                color = extra.textPrimary,
            )
            Spacer(Modifier.weight(1f))
            // TODO 抽取到 strings.xml（资源尚未铺开，先硬编码中文）
            TextButton(onClick = { showLinkSheet = true }) {
                Text("粘贴链接")
            }
        }

        // ---- 错误条：只占一行，不遮住内容 ----
        val error = state.error
        if (error != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.xl)
                    .clip(RoundedCornerShape(Radius.md))
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = Space.md, vertical = Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismissError) { Text("知道了") }
            }
            Spacer(Modifier.height(Space.md))
        }

        when {
            // 首次加载还没有任何数据时才显示整屏加载；已有数据时刷新不该闪烁。
            state.loading && state.videos.isEmpty() -> LoadingState(Modifier.weight(1f))
            state.videos.isEmpty() -> EmptyState(
                onClick = { showLinkSheet = true },
                modifier = Modifier.weight(1f),
            )
            else -> RecentList(
                videos = state.videos,
                onOpenVideo = onOpenVideo,
                onRequestDelete = onRequestDelete,
                modifier = Modifier.weight(1f),
            )
        }
    }

    if (showLinkSheet) {
        LinkInputSheet(
            onDismiss = { showLinkSheet = false },
            onSubmit = { rawInput ->
                showLinkSheet = false
                onPasteLink(rawInput)
            },
        )
    }

    val pendingDelete = state.pendingDelete
    if (pendingDelete != null) {
        DeleteConfirmDialog(
            video = pendingDelete,
            onCancel = onCancelDelete,
            onConfirm = onConfirmDelete,
        )
    }
}

// ---------------------------------------------------------------------------
// 列表
// ---------------------------------------------------------------------------

@Composable
private fun RecentList(
    videos: List<VideoInfo>,
    onOpenVideo: (String) -> Unit,
    onRequestDelete: (VideoInfo) -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Space.xl,
            end = Space.xl,
            bottom = Space.xxl,
        ),
        verticalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        item {
            Text(
                text = "最近解析",
                style = MaterialTheme.typography.titleSmall,
                color = extra.textSecondary,
            )
        }
        items(items = videos, key = { it.bvid }) { video ->
            VideoCard(
                video = video,
                onClick = { onOpenVideo(video.bvid) },
                onLongClick = { onRequestDelete(video) },
            )
        }
    }
}

/**
 * 单个视频卡片。
 *
 * 长按删除而不是每行挂一个删除按钮：小屏上按钮会挤压标题的可用宽度，
 * 而删除是低频且不可逆的操作，藏在长按里能降低误触。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VideoCard(
    video: VideoInfo,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Radius.lg))
            .background(MaterialTheme.colorScheme.surface)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(Space.sm),
        horizontalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        // 固定 16:9 的封面占位：没有封面时也保留同样尺寸，列表不会跳动。
        Box(
            modifier = Modifier
                .width(112.dp)
                .height(63.dp)
                .clip(RoundedCornerShape(Radius.md))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            val cover = video.coverUrl
            if (!cover.isNullOrBlank()) {
                AsyncImage(
                    model = cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            // 时长压在封面右下角：和 B 站一致，用户不用再扫一遍右侧文字。
            Text(
                text = formatDuration(video.durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(3.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 3.dp, vertical = 1.dp),
            )
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            Text(
                text = video.title,
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = video.ownerName,
                style = MaterialTheme.typography.labelSmall,
                color = extra.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // 观看进度：`VideoInfo` 目前没有播放进度字段（见报告里的契约缺口），
            // 所以这里不做假进度条。等模型补上 progressPlayedMs 再来渲染。
            if (video.parts.size > 1) {
                Text(
                    text = "${video.parts.size} 个分 P",
                    style = MaterialTheme.typography.labelSmall,
                    color = extra.textTertiary,
                    maxLines = 1,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 空态 / 加载
// ---------------------------------------------------------------------------

@Composable
private fun EmptyState(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.md),
            modifier = Modifier.padding(horizontal = Space.xl),
        ) {
            Text(
                text = "还没有解析记录",
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
            )
            Text(
                text = "把 B站链接、BV 号，或者干脆整段分享文案粘进来就行。",
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(Space.xs))
            Button(
                onClick = onClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(Radius.lg),
            ) {
                Text("粘贴一个链接")
            }
        }
    }
}

@Composable
private fun LoadingState(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

// ---------------------------------------------------------------------------
// 删除确认
// ---------------------------------------------------------------------------

/**
 * 删除二次确认。
 *
 * 为什么还把「同时删掉本地文件」做成一个独立开关：
 * 记录删了可以重新解析，本地下载的音频/字幕删了就白下了。
 * 两件事的代价差一个数量级，不能合成一个按钮。
 */
@Composable
private fun DeleteConfirmDialog(
    video: VideoInfo,
    onCancel: () -> Unit,
    onConfirm: (deleteLocalFiles: Boolean) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    var deleteFiles by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("删除这条记录？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                Text(
                    text = video.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                // 整行可点而不是只让小方块可点：手机上拇指命中率比精确度高更重要。
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Radius.sm))
                        .clickable { deleteFiles = !deleteFiles },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (deleteFiles) "☑" else "☐",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.width(Space.xl),
                    )
                    Text(
                        text = "同时删除已下载的本地文件",
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(deleteFiles) }) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text("取消") }
        },
    )
}
