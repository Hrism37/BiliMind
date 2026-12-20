package com.bilimind.feature.home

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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.ui.component.EmptyState
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.SectionLabel
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.theme.IconSize
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 首页路由入口。
 *
 * 界面本身不碰剪贴板与导航：读剪贴板由 `:app` 通过 [onPaste] 注入（返回 null 或空白表示
 * 剪贴板没有可粘贴的文字），跳转由 [onOpenVideo] / [onOpenSearch] / [onOpenSettings]
 * 与 [onParse] 注入，这样 feature 模块不需要 Context，也方便单测直接驱动 [HomeScreen]。
 *
 * @param onPaste 读取剪贴板文本；由上层实现（例如 Compose 的 LocalClipboardManager）。
 * @param onParse 通过校验后的 `(输入, 当前模式)`；`:app` 据此进入解析页并把模式带过去。
 * @param onOpenVideo 点击「最近处理」某一行；参数是 `bvid`，`:app` 据此决定去解析/总结/阅读页。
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
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    HomeScreen(
        state = state,
        onOpenVideo = onOpenVideo,
        onOpenSearch = onOpenSearch,
        onOpenSettings = onOpenSettings,
        onPaste = onPaste,
        onParse = onParse,
        onSelectMode = viewModel::selectMode,
        onRequestDelete = viewModel::requestDelete,
        onCancelDelete = viewModel::cancelDelete,
        onConfirmDelete = viewModel::confirmDelete,
        onDismissError = viewModel::dismissError,
        prefillInput = prefillInput,
        prefillNonce = prefillNonce,
    )
}

/**
 * 首页：大标题 + 解析入口卡 + 最近处理分组卡片。
 *
 * 宽屏（EXPANDED/LARGE）左侧输入、右侧最近处理；窄屏按顺序排在一列里。
 */
@Composable
fun HomeScreen(
    state: HomeUiState,
    onOpenVideo: (videoId: String) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onPaste: () -> String?,
    onParse: (rawInput: String, mode: ParseMode) -> Unit,
    onSelectMode: (mode: ParseMode) -> Unit,
    onRequestDelete: (video: VideoInfo) -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: (deleteLocalFiles: Boolean) -> Unit,
    onDismissError: () -> Unit,
    prefillInput: String? = null,
    prefillNonce: Long = 0L,
) {
    val extra = LocalBiliMindExtra.current
    // 输入与校验错误随重组保存：切到后台再回来不该把用户刚粘贴的链接清掉。
    // 错误用空串表示「没有错误」而不是 String?，避免 rememberSaveable 对 null 的取值歧义。
    var input by rememberSaveable { mutableStateOf("") }
    var inputError by rememberSaveable { mutableStateOf("") }

    // 快捷设置磁贴里「可疑内容」的分支：把原文预填进输入框由用户修改。
    // 用 nonce 而不是 prefillInput 做 key：同一条可疑文本重复点磁贴也要能再次预填。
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
            // 从分享文案里复制来的链接常带首尾空白与换行，粘贴时就地归一化。
            input = pasted.trim()
            inputError = ""
        }
    }

    val handleSubmit: () -> Unit = {
        val trimmed = input.trim()
        // 空白输入按钮本身是禁用的，这里再挡一次：软键盘的「前往」也能触发提交。
        if (trimmed.isNotEmpty()) {
            val problem = validateLinkInput(trimmed)
            if (problem != null) {
                // 明显不是链接的输入在本地拦下，省掉一次必然失败的联网；
                // 格式正确但解析失败的，交给解析页展示真实的后端错误。
                inputError = problem
            } else {
                inputError = ""
                onParse(trimmed, state.mode)
            }
        }
    }

    val isExpanded = rememberIsExpandedLayout()
    val adaptive = LocalAdaptiveSizes.current

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            TopBar(
                title = "",
                showDivider = false,
                actions = {
                    IconButton(
                        onClick = onOpenSearch,
                        modifier = Modifier.size(adaptive.touchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = "搜索",
                            tint = extra.textPrimary,
                            modifier = Modifier.size(adaptive.icon),
                        )
                    }
                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.size(adaptive.touchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "设置",
                            tint = extra.textPrimary,
                            modifier = Modifier.size(adaptive.icon),
                        )
                    }
                },
            )
            if (isExpanded) {
                // 宽屏（平板/折叠屏展开）：左侧输入、右侧历史，双栏并行利用横向空间。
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
                            .padding(end = Space.xxl),
                    ) {
                        Text(
                            text = "BiliMind",
                            style = MaterialTheme.typography.displaySmall,
                            color = extra.textPrimary,
                            modifier = Modifier.padding(top = Space.sm, bottom = Space.md),
                        )
                        HomeEditor(
                            input = input,
                            inputError = inputError.ifEmpty { null },
                            mode = state.mode,
                            onInputChange = {
                                input = it
                                if (inputError.isNotEmpty()) inputError = ""
                            },
                            onPaste = handlePaste,
                            onSelectMode = onSelectMode,
                            onSubmit = handleSubmit,
                        )
                        val error = state.error
                        if (error != null) {
                            HomeErrorBlock(error = error, onDismiss = onDismissError)
                        }
                    }
                    Column(modifier = Modifier.weight(1.1f).padding(start = Space.xxl)) {
                        SectionLabel(
                            text = "最近处理",
                            modifier = Modifier.padding(top = Space.lg, bottom = Space.sm),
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
                ReadingColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = Space.xxl),
                    ) {
                        item(key = "title") {
                            Text(
                                text = "BiliMind",
                                style = MaterialTheme.typography.displaySmall,
                                color = extra.textPrimary,
                                modifier = Modifier.padding(top = Space.xs, bottom = Space.md),
                            )
                        }
                        item(key = "editor") {
                            HomeEditor(
                                input = input,
                                inputError = inputError.ifEmpty { null },
                                mode = state.mode,
                                onInputChange = {
                                    input = it
                                    // 用户开始改输入就撤掉上一次的错误提示，避免旧错误挂在新内容旁边。
                                    if (inputError.isNotEmpty()) inputError = ""
                                },
                                onPaste = handlePaste,
                                onSelectMode = onSelectMode,
                                onSubmit = handleSubmit,
                            )
                        }
                        val error = state.error
                        if (error != null) {
                            item(key = "error") {
                                HomeErrorBlock(error = error, onDismiss = onDismissError)
                            }
                        }
                        item(key = "recent-label") {
                            SectionLabel(
                                text = "最近处理",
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

/** 「最近处理」列表项：分组卡片，行间用内缩发丝线分隔。 */
private fun LazyListScope.recentListItems(
    state: HomeUiState,
    onOpenVideo: (videoId: String) -> Unit,
    onRequestDelete: (video: VideoInfo) -> Unit,
) {
    when {
        state.loading && state.videos.isEmpty() -> {
            item(key = "loading") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Space.xxl),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        color = MaterialTheme.colorScheme.primary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
        state.videos.isEmpty() -> {
            item(key = "empty") {
                EmptyState(title = "还没有处理记录", body = null)
            }
        }
        else -> {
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
                    RecentVideoRow(
                        video = video,
                        onClick = { onOpenVideo(video.bvid) },
                        onLongClick = { onRequestDelete(video) },
                    )
                    if (index < lastIndex) {
                        val cardPadding = LocalAdaptiveSizes.current.cardPadding
                        HairlineDivider(
                            modifier = Modifier.padding(horizontal = cardPadding),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 首页解析入口卡：粘贴链接输入 + 解析模式分段控件 + 解析主按钮。
 */
@Composable
private fun HomeEditor(
    input: String,
    inputError: String?,
    mode: ParseMode,
    onInputChange: (String) -> Unit,
    onPaste: () -> Unit,
    onSelectMode: (ParseMode) -> Unit,
    onSubmit: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.xs),
    ) {
        SectionLabel(
            text = "粘贴链接",
            modifier = Modifier.padding(start = Space.xs, bottom = Space.sm),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(VariableCornerShape(Radius.lg))
                .background(MaterialTheme.colorScheme.surface)
                .padding(adaptive.cardPadding),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = onInputChange,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 52.dp),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge,
                    placeholder = {
                        Text(
                            text = "B站链接、音频/视频直链或 BV 号",
                            style = MaterialTheme.typography.bodyMedium,
                            color = extra.textTertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    isError = inputError != null,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { onSubmit() }),
                    shape = VariableCornerShape(Radius.md),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = extra.textPrimary,
                        unfocusedTextColor = extra.textPrimary,
                        errorTextColor = extra.textPrimary,
                        focusedContainerColor = MaterialTheme.colorScheme.background,
                        unfocusedContainerColor = MaterialTheme.colorScheme.background,
                        errorContainerColor = MaterialTheme.colorScheme.background,
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = extra.hairline,
                        errorBorderColor = MaterialTheme.colorScheme.error,
                        cursorColor = MaterialTheme.colorScheme.primary,
                    ),
                )
                Spacer(modifier = Modifier.width(Space.sm))
                Button(
                    onClick = onPaste,
                    shape = VariableCornerShape(Radius.md),
                    modifier = Modifier.heightIn(min = 52.dp),
                    contentPadding = PaddingValues(horizontal = Space.lg, vertical = Space.sm),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                        contentColor = MaterialTheme.colorScheme.primary,
                    ),
                ) {
                    Text(
                        text = "粘贴",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
            if (inputError != null) {
                Text(
                    text = inputError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = Space.xs, start = Space.xs),
                )
            }
        }

        SectionLabel(
            text = "解析模式",
            modifier = Modifier.padding(start = Space.xs, top = Space.xl, bottom = Space.sm),
        )
        ModeSegmentedControl(
            selected = mode,
            onSelect = onSelectMode,
        )

        Spacer(modifier = Modifier.height(Space.lg))

        Button(
            onClick = onSubmit,
            enabled = input.isNotBlank(),
            modifier = Modifier
                .fillMaxWidth()
                .height(adaptive.buttonMinHeight),
            shape = VariableCornerShape(Radius.lg),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                disabledContainerColor = extra.hairline,
                disabledContentColor = extra.textTertiary,
            ),
        ) {
            Text(
                text = "解析",
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

/** Apple 分段控件：仅转文字 / AI 智能解析。 */
@Composable
private fun ModeSegmentedControl(
    selected: ParseMode,
    onSelect: (ParseMode) -> Unit,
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
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            ParseMode.entries.forEach { mode ->
                val isSelected = mode == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 40.dp)
                        .clip(VariableCornerShape(Radius.xs))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent,
                        )
                        .selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = { onSelect(mode) },
                        )
                        .padding(horizontal = Space.sm, vertical = Space.sm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = parseModeLabel(mode),
                        style = MaterialTheme.typography.labelLarge.copy(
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
 * 最近处理的一行：缩略图 + 标题（最多两行）+ 元信息。
 *
 * 点击进解析/总结页由 [onClick] 交给路由层决定；长按等同于删除入口，弹二次确认。
 */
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
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onClickLabel = "打开视频",
                onLongClickLabel = "删除记录",
            )
            .padding(horizontal = adaptive.cardPadding, vertical = Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RecentCover(coverUrl = video.coverUrl, durationMs = video.durationMs)
        Spacer(modifier = Modifier.width(Space.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = video.title,
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val metaLine = recentMetaLine(video)
            if (metaLine.isNotEmpty()) {
                Spacer(modifier = Modifier.height(Space.xs))
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 封面缩略图；时长只有在 > 0 时才叠在右下角（0 表示上游没取到，不是「0 秒」）。 */
@Composable
private fun RecentCover(coverUrl: String?, durationMs: Long) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Box(
        modifier = Modifier
            .size(width = adaptive.thumbnailWidth, height = adaptive.thumbnailHeight)
            .clip(VariableCornerShape(Radius.sm))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        if (coverUrl.isNullOrBlank()) {
            Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = extra.textTertiary,
                modifier = Modifier.size(IconSize.lg),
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
        if (durationMs > 0L) {
            Text(
                text = formatDuration(durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(Space.xs)
                    .background(
                        color = Color.Black.copy(alpha = 0.62f),
                        shape = VariableCornerShape(Radius.sm),
                    )
                    .padding(horizontal = Space.xs, vertical = 1.dp),
            )
        }
    }
}

/**
 * 错误条：消息交给 [ErrorCallout]，旁边留一个「关闭」。
 *
 * 为什么关闭不塞进 ErrorCallout：共用组件没有 dismiss 回调；首页的读取错误 / 保存模式失败
 * 都不会自动消失，用户需要能把它收起来。读取失败不提供重试按钮：首页的列表由仓库 Flow
 * 驱动，错误意味着订阅已结束，真正可靠的恢复是回到页面时重新订阅，而不是重放一次已死的流。
 */
@Composable
private fun HomeErrorBlock(
    error: AppError,
    onDismiss: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ErrorCallout(
            error = error,
            modifier = Modifier.weight(1f),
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

/**
 * 删除记录二次确认。
 *
 * 「同时删除本地文件」默认不勾选：删本地音频 / 字幕不可恢复，默认取更保守的一项。
 * 文案与交互与资料库的删除框保持一致，避免同一个「删除记录」在两个入口有两种说法。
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
                    // onCheckedChange = null：点击由整行 toggleable 统一处理，
                    // 避免点文字没反应、或点复选框时与整行各触发一次。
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
