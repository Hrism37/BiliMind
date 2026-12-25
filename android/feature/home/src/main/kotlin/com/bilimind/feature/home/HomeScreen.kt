package com.bilimind.feature.home

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.ui.component.Badge
import com.bilimind.core.ui.component.BiliTextField
import com.bilimind.core.ui.component.GroupedDivider
import com.bilimind.core.ui.component.GroupedSurface
import com.bilimind.core.ui.component.IconActionButton
import com.bilimind.core.ui.component.LargeTitleHeader
import com.bilimind.core.ui.component.LoadingState
import com.bilimind.core.ui.component.PageContent
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.PrimaryButton
import com.bilimind.core.ui.component.SecondaryButton
import com.bilimind.core.ui.component.SectionHeader
import com.bilimind.core.ui.component.SegmentedControl
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space
import com.bilimind.core.ui.theme.VariableCornerShape

/**
 * 首页路由入口。
 *
 * 界面本身不碰剪贴板与导航：读剪贴板由 `:app` 通过 [onPaste] 注入（返回 null 或空白表示
 * 剪贴板没有可粘贴的文字），跳转由 [onOpenVideo] / [onOpenSearch] / [onOpenSettings]
 * 与 [onParse] 注入，这样 feature 模块不需要 Context，也方便单测直接驱动 [HomeScreen]。
 *
 * 本地音频由本页的 OpenDocument 选择器读取：只拿到一个临时 ContentResolver 流，复制与
 * 哈希在 [com.bilimind.core.common.media.LocalMediaImporter] 里完成；导入成功后默认选中
 * AI 解析，用户可在页内切到「仅转文字」再开始。
 *
 * @param onPaste 读取剪贴板文本；由上层实现（例如 Compose 的 LocalClipboardManager）。
 * @param onParse 通过校验后的 `(输入, 当前模式)`；`:app` 据此进入解析页并把模式带过去。
 * @param onOpenVideo 点击「最近处理」某一行；参数是 `bvid`，`:app` 据此决定去解析/总结/阅读页。
 * @param onOpenLocalVideo 本地音频确认开始后的 `(bvid, partId, 模式)` 跳转；默认沿用 [onOpenVideo]。
 */
@Composable
fun HomeRoute(
    viewModel: HomeViewModel,
    onOpenVideo: (videoId: String) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onPaste: () -> String?,
    onParse: (rawInput: String, mode: ParseMode) -> Unit,
    prefillInput: String? = null,
    prefillNonce: Long = 0L,
    onOpenLocalVideo: (videoId: String, partId: Long, mode: ParseMode) -> Unit = { videoId, _, _ ->
        onOpenVideo(videoId)
    },
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val pickLocalAudio = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            val (displayName, mimeType) = readDocumentInfo(context, uri)
            viewModel.importLocalAudio(displayName, mimeType) {
                try {
                    context.contentResolver.openInputStream(uri)
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    HomeScreen(
        state = state,
        onOpenVideo = onOpenVideo,
        onOpenSearch = onOpenSearch,
        onOpenSettings = onOpenSettings,
        onPaste = {
            val pasted = onPaste()
            if (pasted.isNullOrBlank()) null else pasted
        },
        onParse = onParse,
        onPickLocalAudio = { pickLocalAudio.launch(arrayOf("audio/*")) },
        onDismissLocalImportError = viewModel::dismissLocalImportError,
        onDismissImportedLocal = viewModel::dismissImportedLocal,
        onStartImportedLocal = { video, mode ->
            val cid = video.parts.firstOrNull()?.cid ?: 0L
            viewModel.dismissImportedLocal()
            onOpenLocalVideo(video.bvid, cid, mode)
        },
        onSelectMode = viewModel::selectMode,
        onRequestDelete = viewModel::requestDelete,
        onCancelDelete = viewModel::cancelDelete,
        onConfirmDelete = viewModel::confirmDelete,
        onDismissError = viewModel::dismissError,
        prefillInput = prefillInput,
        prefillNonce = prefillNonce,
    )
}

private fun readDocumentInfo(context: Context, uri: Uri): Pair<String?, String?> {
    val mime = try {
        context.contentResolver.getType(uri)
    } catch (_: Exception) {
        null
    }
    val name = try {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    } catch (_: Exception) {
        null
    }
    return name to mime
}

@Composable
fun HomeScreen(
    state: HomeUiState,
    onOpenVideo: (videoId: String) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onPaste: () -> String?,
    onParse: (rawInput: String, mode: ParseMode) -> Unit,
    onSelectMode: (ParseMode) -> Unit,
    onRequestDelete: (VideoInfo) -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: (Boolean) -> Unit,
    onDismissError: () -> Unit,
    onPickLocalAudio: () -> Unit = {},
    onDismissLocalImportError: () -> Unit = {},
    onDismissImportedLocal: () -> Unit = {},
    onStartImportedLocal: (VideoInfo, ParseMode) -> Unit = { video, _ -> onOpenVideo(video.bvid) },
    prefillInput: String? = null,
    prefillNonce: Long = 0L,
) {
    val extra = LocalBiliMindExtra.current
    var input by rememberSaveable { mutableStateOf("") }
    var inputError by rememberSaveable { mutableStateOf("") }

    // 快捷设置磁贴里「可疑内容」的分支：把原文预填进输入框由用户修改。
    LaunchedEffect(prefillNonce) {
        if (prefillNonce != 0L && !prefillInput.isNullOrBlank()) {
            input = prefillInput
            inputError = ""
        }
    }

    val handlePaste: () -> Unit = {
        val pasted = onPaste()
        if (pasted.isNullOrBlank()) {
            inputError = "剪贴板里没有可粘贴的文字"
        } else {
            input = pasted.trim()
            inputError = ""
        }
    }

    val handleSubmit: () -> Unit = {
        val trimmed = input.trim()
        if (trimmed.isNotEmpty()) {
            val problem = validateLinkInput(trimmed)
            if (problem != null) {
                inputError = problem
            } else {
                inputError = ""
                onParse(trimmed, state.mode)
            }
        }
    }

    val isExpanded = rememberIsExpandedLayout()
    val adaptive = LocalAdaptiveSizes.current
    val shownError = state.localImportError ?: state.error
    val dismissShownError = if (state.localImportError != null) onDismissLocalImportError else onDismissError

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            PageContent(modifier = Modifier.padding(top = Space.md)) {
                LargeTitleHeader(
                    title = "BiliMind",
                    actions = {
                        IconActionButton(
                            icon = Icons.Outlined.Search,
                            contentDescription = "搜索",
                            onClick = onOpenSearch,
                        )
                        IconActionButton(
                            icon = Icons.Outlined.Settings,
                            contentDescription = "设置",
                            onClick = onOpenSettings,
                        )
                    },
                )
            }
            val editor: @Composable () -> Unit = {
                HomeEditor(
                    input = input,
                    inputError = inputError.ifEmpty { null },
                    mode = state.mode,
                    localImporting = state.localImporting,
                    importedVideo = state.importedVideo,
                    onInputChange = {
                        input = it
                        if (inputError.isNotEmpty()) inputError = ""
                    },
                    onPaste = handlePaste,
                    onPickLocalAudio = onPickLocalAudio,
                    onSelectMode = onSelectMode,
                    onSubmit = handleSubmit,
                    onDismissImportedLocal = onDismissImportedLocal,
                    onStartImportedLocal = onStartImportedLocal,
                )
            }
            val errorBlock: @Composable () -> Unit = {
                if (shownError != null) {
                    HomeErrorBlock(error = shownError, onDismiss = dismissShownError)
                }
            }
            if (isExpanded) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = adaptive.screenGutter),
                ) {
                    Column(
                        modifier = Modifier
                            .weight(0.9f)
                            .verticalScroll(rememberScrollState())
                            .padding(end = Space.xxl, bottom = Space.xxl),
                    ) {
                        editor()
                        errorBlock()
                    }
                    Column(modifier = Modifier.weight(1.1f).padding(start = Space.xxl)) {
                        SectionHeader(
                            title = "最近处理",
                            modifier = Modifier.padding(top = Space.sm, bottom = Space.sm),
                        )
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = Space.xxl),
                        ) {
                            recentListItems(state, onOpenVideo, onRequestDelete)
                        }
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = adaptive.contentMaxWidth)
                            .padding(horizontal = adaptive.screenGutter),
                        contentPadding = PaddingValues(bottom = Space.xxl),
                    ) {
                        item(key = "editor") { editor() }
                        if (shownError != null) {
                            item(key = "error") { errorBlock() }
                        }
                        item(key = "recent-label") {
                            SectionHeader(
                                title = "最近处理",
                                modifier = Modifier.padding(top = Space.xl, bottom = Space.sm),
                            )
                        }
                        recentListItems(state, onOpenVideo, onRequestDelete)
                    }
                }
            }
        }
    }

    state.pendingDelete?.let { video ->
        DeleteConfirmDialog(
            video = video,
            onDismiss = onCancelDelete,
            onConfirm = onConfirmDelete,
        )
    }
}

/**
 * 「最近处理」列表项：分组卡片，行间用内缩发丝线分隔。
 */
private fun androidx.compose.foundation.lazy.LazyListScope.recentListItems(
    state: HomeUiState,
    onOpenVideo: (videoId: String) -> Unit,
    onRequestDelete: (video: VideoInfo) -> Unit,
) {
    when {
        state.loading && state.videos.isEmpty() -> {
            item(key = "loading") {
                LoadingState(modifier = Modifier.padding(vertical = Space.xl))
            }
        }
        state.videos.isEmpty() -> {
            item(key = "empty") {
                GroupedSurface(
                    padding = PaddingValues(LocalAdaptiveSizes.current.cardPadding),
                ) {
                    Text(
                        text = "还没有处理记录",
                        style = MaterialTheme.typography.bodyMedium,
                        color = LocalBiliMindExtra.current.textSecondary,
                    )
                }
            }
        }
        else -> {
            item(key = "recent-card") {
                GroupedSurface {
                    state.videos.forEachIndexed { index, video ->
                        RecentVideoRow(
                            video = video,
                            onClick = { onOpenVideo(video.bvid) },
                            onLongClick = { onRequestDelete(video) },
                        )
                        if (index < state.videos.lastIndex) {
                            GroupedDivider()
                        }
                    }
                }
            }
        }
    }
}

/**
 * 首页解析入口卡：输入 + 粘贴/本地音频 + 解析模式分段控件 + 解析主按钮。
 */
@Composable
private fun HomeEditor(
    input: String,
    inputError: String?,
    mode: ParseMode,
    localImporting: Boolean,
    importedVideo: VideoInfo?,
    onInputChange: (String) -> Unit,
    onPaste: () -> Unit,
    onPickLocalAudio: () -> Unit,
    onSelectMode: (ParseMode) -> Unit,
    onSubmit: () -> Unit,
    onDismissImportedLocal: () -> Unit,
    onStartImportedLocal: (VideoInfo, ParseMode) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val modes = listOf(ParseMode.TEXT_ONLY, ParseMode.AI)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        BiliTextField(
            value = input,
            onValueChange = onInputChange,
            placeholder = "粘贴 B站链接、BV 号、音视频直链",
            singleLine = true,
            leadingIcon = Icons.Outlined.Link,
        )
        if (inputError != null) {
            Text(
                text = inputError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            SecondaryButton(
                text = "粘贴",
                onClick = onPaste,
                modifier = Modifier.weight(1f),
            )
            SecondaryButton(
                text = if (localImporting) "正在导入…" else "本地音频",
                onClick = onPickLocalAudio,
                enabled = !localImporting,
                leadingIcon = Icons.Outlined.AudioFile,
                modifier = Modifier.weight(1f),
            )
        }
        SegmentedControl(
            options = modes.map(::parseModeLabel),
            selectedIndex = modes.indexOf(mode).coerceAtLeast(0),
            onSelect = { index -> onSelectMode(modes.getOrNull(index) ?: ParseMode.AI) },
        )
        if (importedVideo != null) {
            GroupedSurface(
                showBorder = true,
                padding = PaddingValues(adaptive.cardPadding),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.md),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AudioFile,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(adaptive.icon),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Space.sm),
                        ) {
                            Text(
                                text = "已导入本地音频",
                                style = MaterialTheme.typography.labelLarge,
                                color = extra.textSecondary,
                            )
                            Badge(text = "本地", tone = PillTone.ACCENT)
                        }
                        Text(
                            text = importedVideo.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = extra.textPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = Space.xs),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = Space.lg),
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    SecondaryButton(
                        text = "取消",
                        onClick = onDismissImportedLocal,
                        modifier = Modifier.weight(1f),
                    )
                    PrimaryButton(
                        text = "开始解析",
                        onClick = { onStartImportedLocal(importedVideo, mode) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            PrimaryButton(
                text = if (mode == ParseMode.AI) "解析" else "仅转文字",
                onClick = onSubmit,
                enabled = input.isNotBlank(),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecentVideoRow(
    video: VideoInfo,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = adaptive.listRowMinHeight)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = adaptive.cardPadding, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        RecentCover(video)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = video.title,
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val meta = recentMetaLine(video)
            if (meta.isNotBlank()) {
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = Space.xs),
                )
            }
        }
    }
}

@Composable
private fun RecentCover(video: VideoInfo) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Box(
        modifier = Modifier
            .width(adaptive.thumbnailWidth)
            .heightIn(min = adaptive.thumbnailHeight)
            .clip(VariableCornerShape(Radius.sm))
            .background(extra.surfacePressed),
        contentAlignment = Alignment.Center,
    ) {
        val cover = video.coverUrl
        if (!cover.isNullOrBlank()) {
            AsyncImage(
                model = cover,
                contentDescription = video.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                imageVector = Icons.Outlined.VideoLibrary,
                contentDescription = null,
                tint = extra.textSecondary,
                modifier = Modifier.size(adaptive.icon),
            )
        }
        if (video.durationMs > 0L) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(Space.xs)
                    .clip(VariableCornerShape(Radius.xs))
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = Space.xs, vertical = 2.dp),
            ) {
                Text(
                    text = formatDuration(video.durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun HomeErrorBlock(error: AppError, onDismiss: () -> Unit) {
    val extra = LocalBiliMindExtra.current
    GroupedSurface(
        modifier = Modifier.padding(top = Space.md),
        showBorder = true,
        padding = PaddingValues(start = Space.lg, end = Space.xs, top = Space.sm, bottom = Space.sm),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            Icon(
                imageVector = Icons.Outlined.ErrorOutline,
                contentDescription = null,
                tint = extra.danger,
                modifier = Modifier.size(LocalAdaptiveSizes.current.icon),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textPrimary,
                )
                val detail = error.detail
                if (!detail.isNullOrBlank()) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconActionButton(
                icon = Icons.Outlined.Close,
                contentDescription = "关闭错误提示",
                onClick = onDismiss,
            )
        }
    }
}

@Composable
private fun DeleteConfirmDialog(
    video: VideoInfo,
    onDismiss: () -> Unit,
    onConfirm: (Boolean) -> Unit,
) {
    var deleteLocalFiles by rememberSaveable(video.bvid) { mutableStateOf(false) }
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl)
                .widthIn(max = 360.dp),
            shape = VariableCornerShape(Radius.xxl),
            color = extra.surfaceElevated,
            border = BorderStroke(1.dp, extra.hairline),
        ) {
            Column(
                modifier = Modifier.padding(Space.xl),
                verticalArrangement = Arrangement.spacedBy(Space.md),
            ) {
                Text(
                    text = "删除这条记录？",
                    style = MaterialTheme.typography.titleLarge,
                    color = extra.textPrimary,
                )
                Text(
                    text = "「${video.title}」的总结、转写与聊天记录将一并删除，无法恢复。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(VariableCornerShape(Radius.md))
                        .toggleable(
                            value = deleteLocalFiles,
                            role = Role.Checkbox,
                            onValueChange = { deleteLocalFiles = it },
                        )
                        .padding(vertical = Space.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    Checkbox(checked = deleteLocalFiles, onCheckedChange = null)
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
                    Button(
                        onClick = { onConfirm(deleteLocalFiles) },
                        modifier = Modifier.weight(1f).heightIn(min = adaptive.buttonMinHeight),
                        shape = VariableCornerShape(Radius.md),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = extra.danger,
                            contentColor = Color.White,
                        ),
                    ) {
                        Text(text = "删除", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}
