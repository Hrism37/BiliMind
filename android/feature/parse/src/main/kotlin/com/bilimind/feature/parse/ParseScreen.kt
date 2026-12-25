package com.bilimind.feature.parse

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.model.VideoPart
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.ui.component.BiliTopBar
import com.bilimind.core.ui.component.GroupedDivider
import com.bilimind.core.ui.component.GroupedSurface
import com.bilimind.core.ui.component.LinearProgress
import com.bilimind.core.ui.component.PageContent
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
 * 解析详情页的路由入口。
 *
 * 本页只负责「把链接解析出元数据、让用户选分 P、确认模式、点开始」；
 * 真正的转写 / 总结管线在 `:app`，所以开始动作通过 [onStart] 交回上层，
 * 由上层决定 TEXT_ONLY 去阅读页、AI 去总结页。
 */
@Composable
fun ParseRoute(
    viewModel: ParseViewModel,
    rawInput: String?,
    mode: ParseMode,
    onModeChange: (mode: ParseMode) -> Unit,
    onStart: (bvid: String, cids: List<Long>, mode: ParseMode) -> Unit,
    onBack: () -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var handledInput by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(rawInput) {
        val trimmed = rawInput?.trim().orEmpty()
        if (trimmed.isEmpty()) return@LaunchedEffect
        val current = viewModel.uiState.value
        when {
            current is ParseUiState.Idle -> {
                handledInput = trimmed
                viewModel.parse(trimmed)
            }
            handledInput == null -> handledInput = trimmed
            handledInput == trimmed -> Unit
            else -> {
                handledInput = trimmed
                viewModel.reset()
                viewModel.parse(trimmed)
            }
        }
    }

    ParseScreen(
        state = state,
        mode = mode,
        onModeChange = onModeChange,
        onRetry = viewModel::retry,
        onTogglePart = viewModel::togglePart,
        onStart = {
            val current = viewModel.uiState.value
            val selected = viewModel.selectedPartIds()
            if (current is ParseUiState.Done && selected.isNotEmpty()) {
                onStart(current.video.bvid, selected, mode)
            }
        },
        onBack = onBack,
    )
}

/**
 * 解析详情页的纯界面。状态全部来自 [ParseUiState]，不在本层改状态机语义。
 */
@Composable
fun ParseScreen(
    state: ParseUiState,
    mode: ParseMode,
    onModeChange: (mode: ParseMode) -> Unit,
    onRetry: () -> Unit,
    onTogglePart: (index: Int) -> Unit,
    onStart: () -> Unit,
    onBack: () -> Unit,
) {
    val background = MaterialTheme.colorScheme.background
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(background),
    ) {
        PageContent {
            BiliTopBar(
                title = "解析",
                onBack = onBack,
                showDivider = false,
            )
        }
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when (state) {
                ParseUiState.Idle -> ParseIdle(onBack = onBack)
                is ParseUiState.Resolving -> ParseProgress(
                    detail = "正在识别链接…",
                    video = null,
                    currentStep = STEP_RESOLVING,
                )
                is ParseUiState.FetchingMeta -> ParseProgress(
                    detail = "正在获取视频信息…",
                    video = state.video,
                    currentStep = STEP_META,
                )
                is ParseUiState.FetchingSubtitle -> ParseProgress(
                    detail = "正在检查字幕…",
                    video = state.video,
                    currentStep = STEP_SUBTITLE,
                )
                is ParseUiState.Done -> ParseDone(
                    state = state,
                    mode = mode,
                    onModeChange = onModeChange,
                    onTogglePart = onTogglePart,
                    onStart = onStart,
                )
                is ParseUiState.Failed -> ParseFailed(
                    error = state.error,
                    onRetry = onRetry,
                    onBack = onBack,
                )
            }
        }
    }
}

@Composable
private fun ParseIdle(onBack: () -> Unit) {
    val extra = LocalBiliMindExtra.current
    PageContent {
        GroupedSurface(
            modifier = Modifier.padding(top = Space.xl),
            padding = PaddingValues(LocalAdaptiveSizes.current.cardPadding),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Space.md),
            ) {
                Text(
                    text = "还没开始解析",
                    style = MaterialTheme.typography.titleLarge,
                    color = extra.textPrimary,
                    textAlign = TextAlign.Center,
                )
                SecondaryButton(
                    text = "返回首页",
                    onClick = onBack,
                    fillWidth = false,
                )
            }
        }
    }
}

private const val STEP_RESOLVING = 0
private const val STEP_META = 1
private const val STEP_SUBTITLE = 2

private val PROGRESS_STEPS = listOf("识别链接", "获取视频信息", "检查字幕", "完成")

@Composable
private fun ParseProgress(
    detail: String,
    video: VideoInfo?,
    currentStep: Int,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    PageContent {
        GroupedSurface(
            modifier = Modifier.padding(top = Space.xl),
            padding = PaddingValues(adaptive.cardPadding),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(Space.lg)) {
                if (video != null) {
                    Text(
                        text = video.title,
                        style = MaterialTheme.typography.titleLarge,
                        color = extra.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textSecondary,
                    )
                    LinearProgress(
                        progress = (currentStep + 1) / PROGRESS_STEPS.size.toFloat(),
                    )
                }
                GroupedDivider()
                Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                    PROGRESS_STEPS.forEachIndexed { index, label ->
                        ProgressStepRow(
                            label = label,
                            done = index < currentStep,
                            current = index == currentStep,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProgressStepRow(
    label: String,
    done: Boolean,
    current: Boolean,
) {
    val extra = LocalBiliMindExtra.current
    val labelColor = when {
        current -> extra.textPrimary
        done -> extra.textSecondary
        else -> extra.textTertiary
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        Box(
            modifier = Modifier.size(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            when {
                done -> Icon(
                    imageVector = Icons.Outlined.Check,
                    contentDescription = "已完成",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )
                current -> Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
                else -> Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(extra.hairline),
                )
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = labelColor,
        )
    }
}

@Composable
private fun ParseFailed(
    error: AppError,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    PageContent {
        GroupedSurface(
            modifier = Modifier.padding(top = Space.xl),
            showBorder = true,
            padding = PaddingValues(adaptive.cardPadding),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
                Icon(
                    imageVector = Icons.Outlined.ErrorOutline,
                    contentDescription = null,
                    tint = extra.danger,
                    modifier = Modifier.size(adaptive.icon),
                )
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
                val detail = error.detail
                if (!detail.isNullOrBlank()) {
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    SecondaryButton(
                        text = "返回",
                        onClick = onBack,
                        modifier = Modifier.weight(1f),
                    )
                    if (error.retryable) {
                        PrimaryButton(
                            text = "重试",
                            onClick = onRetry,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 解析完成：视频信息卡 + 模式确认 + 分 P 选择；主按钮固定在底部。
 */
@Composable
private fun ParseDone(
    state: ParseUiState.Done,
    mode: ParseMode,
    onModeChange: (mode: ParseMode) -> Unit,
    onTogglePart: (index: Int) -> Unit,
    onStart: () -> Unit,
) {
    val adaptive = LocalAdaptiveSizes.current
    val isExpanded = rememberIsExpandedLayout()
    val parts = state.video.parts
    val selectedCount = parts.count { it.cid in state.selectedCids }
    val multipleParts = parts.size > 1

    Column(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = adaptive.contentMaxWidth)
                    .padding(horizontal = adaptive.screenGutter),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = Space.lg, bottom = Space.xl),
                    verticalArrangement = Arrangement.spacedBy(Space.lg),
                ) {
                    item(key = "header") { VideoHeader(video = state.video) }
                    if (state.subtitleMissing || state.saveFailed) {
                        item(key = "notices") {
                            ParseNotices(
                                subtitleMissing = state.subtitleMissing,
                                saveFailed = state.saveFailed,
                            )
                        }
                    }
                    item(key = "mode") {
                        Column {
                            SectionHeader(
                                title = "解析模式",
                                modifier = Modifier.padding(bottom = Space.sm),
                            )
                            SegmentedControl(
                                options = ParseMode.entries.map(::parseModeLabel),
                                selectedIndex = ParseMode.entries.indexOf(mode).coerceAtLeast(0),
                                onSelect = { index ->
                                    ParseMode.entries.getOrNull(index)?.let(onModeChange)
                                },
                            )
                        }
                    }
                    if (multipleParts) {
                        item(key = "parts") {
                            Column {
                                SectionHeader(
                                    title = "选择要转写的分 P",
                                    modifier = Modifier.padding(bottom = Space.sm),
                                )
                                GroupedSurface {
                                    parts.forEachIndexed { index, part ->
                                        PartRow(
                                            part = part,
                                            checked = part.cid in state.selectedCids,
                                            onToggle = { onTogglePart(index) },
                                        )
                                        if (index < parts.lastIndex) {
                                            GroupedDivider()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        ParseStartBar(
            selectedCount = selectedCount,
            totalParts = parts.size,
            mode = mode,
            showCount = multipleParts || isExpanded,
            onStart = onStart,
        )
    }
}

@Composable
private fun VideoHeader(video: VideoInfo) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val coverUrl = video.coverUrl
    val metaLine = listOfNotNull(
        video.ownerName.trim().ifEmpty { null },
        if (video.durationMs > 0L) formatDuration(video.durationMs) else null,
    ).joinToString(" · ")

    GroupedSurface(padding = PaddingValues(adaptive.cardPadding)) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.md)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .clip(VariableCornerShape(Radius.md))
                    .background(extra.surfacePressed),
                contentAlignment = Alignment.Center,
            ) {
                if (coverUrl.isNullOrBlank()) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        tint = extra.textTertiary,
                        modifier = Modifier.size(adaptive.icon * 2),
                    )
                } else {
                    AsyncImage(
                        model = coverUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                Text(
                    text = video.title,
                    style = MaterialTheme.typography.titleLarge,
                    color = extra.textPrimary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (metaLine.isNotEmpty()) {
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
}

@Composable
private fun ParseNotices(
    subtitleMissing: Boolean,
    saveFailed: Boolean,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    GroupedSurface(
        showBorder = true,
        padding = PaddingValues(adaptive.cardPadding),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            if (subtitleMissing) {
                Text(
                    text = "未检测到字幕，将使用音频识别转写",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.warning,
                )
            }
            if (saveFailed) {
                Text(
                    text = "解析成功，但保存到本地失败；不影响本次转写",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.warning,
                )
            }
        }
    }
}

@Composable
private fun PartRow(
    part: VideoPart,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = adaptive.listRowMinHeight)
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            )
            .padding(horizontal = adaptive.cardPadding, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Spacer(modifier = Modifier.width(Space.sm))
        Text(
            text = "P${part.page} ${part.title}",
            style = MaterialTheme.typography.bodyMedium,
            color = extra.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (part.durationMs > 0L) {
            Spacer(modifier = Modifier.width(Space.sm))
            Text(
                text = formatDuration(part.durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ParseStartBar(
    selectedCount: Int,
    totalParts: Int,
    mode: ParseMode,
    showCount: Boolean,
    onStart: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background),
    ) {
        GroupedDivider(startInset = 0.dp)
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = adaptive.contentMaxWidth)
                    .padding(horizontal = adaptive.screenGutter, vertical = Space.md),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                PrimaryButton(
                    text = startButtonLabel(mode),
                    onClick = onStart,
                    enabled = selectedCount > 0,
                )
                if (showCount && totalParts > 1) {
                    Text(
                        text = "已选 $selectedCount / $totalParts 个分 P",
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
            }
        }
    }
}
