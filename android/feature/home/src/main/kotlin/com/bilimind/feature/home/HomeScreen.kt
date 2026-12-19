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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Check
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
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.SectionLabel
import com.bilimind.core.ui.component.StatusPill
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.theme.IconSize
import com.bilimind.core.ui.theme.Layout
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
 * 首页：输入链接 → 选解析模式 → 解析；下方是最近处理列表。
 *
 * 列表用「行 + 细线」而不是卡片：封面 96×54、标题两行、元信息一行，
 * 磁石青只出现在主按钮、当前选中的模式与选中标记上。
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
                title = "BiliMind",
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
                            modifier = Modifier.padding(top = Space.lg, bottom = Space.xs),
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
                                modifier = Modifier.padding(top = Space.xl, bottom = Space.xs),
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

/** 「最近处理」列表项：窄屏接在输入区下方，宽屏放在右侧栏，共用同一份渲染逻辑。 */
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
                RecentVideoRow(
                    video = video,
                    onClick = { onOpenVideo(video.bvid) },
                    onLongClick = { onRequestDelete(video) },
                )
                if (index < state.videos.lastIndex) {
                    HairlineDivider()
                }
            }
        }
    }
}

/**
 * 首页上半部分：标题、链接输入 + 行内粘贴、模式二选一、解析主按钮。
 *
 * 模式两项是并排的两个可选项（胶囊 + 副说明），不是两张卡片：
 * 选项之间只靠磁石青胶囊、选中勾与说明文字的颜色区分，不加边框和底色。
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
            .padding(top = Space.lg),
    ) {
        Text(
            text = "粘贴链接",
            style = MaterialTheme.typography.headlineSmall,
            color = extra.textPrimary,
        )
        Spacer(modifier = Modifier.height(Space.md))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = onInputChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium,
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
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    errorContainerColor = MaterialTheme.colorScheme.surface,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = extra.hairline,
                    errorBorderColor = MaterialTheme.colorScheme.error,
                    cursorColor = MaterialTheme.colorScheme.primary,
                ),
            )
            Spacer(modifier = Modifier.width(Space.xs))
            TextButton(onClick = onPaste) {
                Text(
                    text = "粘贴",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        if (inputError != null) {
            Text(
                text = inputError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = Space.xs),
            )
        }

        Spacer(modifier = Modifier.height(Space.xl))

        SectionLabel(text = "解析模式")
        Spacer(modifier = Modifier.height(Space.sm))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            ModeOption(
                modifier = Modifier.weight(1f),
                label = parseModeLabel(ParseMode.TEXT_ONLY),
                selected = mode == ParseMode.TEXT_ONLY,
                // 仅转文字始终是中性胶囊：它不是「更智能」的那个选项，磁石青留给 AI 模式与选中勾。
                tone = PillTone.NEUTRAL,
                onClick = { onSelectMode(ParseMode.TEXT_ONLY) },
            )
            ModeOption(
                modifier = Modifier.weight(1f),
                label = parseModeLabel(ParseMode.AI),
                selected = mode == ParseMode.AI,
                tone = if (mode == ParseMode.AI) PillTone.ACCENT else PillTone.NEUTRAL,
                onClick = { onSelectMode(ParseMode.AI) },
            )
        }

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

/**
 * 单个解析模式选项。
 *
 * [selected] 用「勾 + 说明文字颜色」表达，[tone] 单独传入是为了让「仅转文字」保持中性胶囊：
 * 选中态的无障碍信息由 `selectable(role = RadioButton)` 提供，勾本身对读屏隐藏，避免重复播报。
 */
@Composable
private fun ModeOption(
    label: String,
    selected: Boolean,
    tone: PillTone,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = modifier
            .clip(VariableCornerShape(Radius.md))
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .heightIn(min = adaptive.touchTarget)
            .padding(vertical = Space.xs),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            StatusPill(text = label, tone = tone)
            if (selected) {
                Icon(
                    imageVector = Icons.Outlined.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(IconSize.sm),
                )
            }
        }
    }
}

/**
 * 最近处理的一行：96×54 封面 + 标题（最多两行）+ 元信息。
 *
 * 点击进解析/总结页由 [onClick] 交给路由层决定；长按等同于删除入口，弹二次确认。
 * 没有「更多」菜单，避免首页多一层交互；删除入口对读屏不友好，所以同时把长按语义
 * 写进 [onLongClickLabel]，并保留点击为默认操作。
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
            .padding(vertical = Space.md),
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
