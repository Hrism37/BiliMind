package com.bilimind.feature.parse

import com.bilimind.core.ui.theme.VariableCornerShape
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.model.VideoPart
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.ui.component.EmptyState
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.SectionLabel
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.theme.IconSize
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 解析详情页的路由入口。
 *
 * 本页只负责「把链接解析出元数据、让用户选分 P、确认模式、点开始」；
 * 真正的转写 / 总结管线在 `:app`，所以开始动作通过 [onStart] 交回上层，
 * 由上层决定 TEXT_ONLY 去阅读页、AI 去总结页。
 *
 * @param rawInput 首页传进来的原始输入（链接、BV 号或分享文案）。非空且页面处于 Idle 时
 *   自动调用 [ParseViewModel.parse]；为空时停在 Idle 空态。首次组合时状态已非 Idle
 *   （调用方已预解析，或进程重建后恢复）不会重复请求；同一个 ViewModel 换新链接时本页会先 reset 再解析。
 * @param mode 当前解析模式；由路由层注入并负责持久化（与首页共用 `lastParseMode`）。
 * @param onModeChange 用户在解析页切换模式；上层应将新值写回 `UserPreferences.lastParseMode`。
 * @param onStart 点「开始」时回调；`cids` 按视频分 P 的自然顺序排列，只含已勾选项。
 * @param onBack 顶栏返回。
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

    // 记录本 route 已经处理过的输入，用来区分三种情况：
    // 同一链接的重组 / 旋转（不重复请求），以及同一个 ViewModel 被复用来解析新链接（先 reset 再解析）。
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
            // 首次组合时状态已经不是 Idle：多半是调用方预解析或进程重建后恢复的结果，
            // 不能重复发起请求，否则会把用户已经看到的分 P 选择冲掉。
            handledInput == null -> handledInput = trimmed
            handledInput == trimmed -> Unit
            else -> {
                // 路由复用同一个 ViewModel 解析另一条链接：先清掉上一条的结果再解析。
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
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(
            title = "解析视频",
            onBack = onBack,
            showDivider = false,
        )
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
                is ParseUiState.Failed -> ParseFailed(error = state.error, onRetry = onRetry)
            }
        }
    }
}

@Composable
private fun ParseIdle(onBack: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        EmptyState(
            title = "还没有要解析的链接",
            body = null,
            actionLabel = "返回首页",
            onAction = onBack,
        )
    }
}

private const val STEP_RESOLVING = 0
private const val STEP_META = 1
private const val STEP_SUBTITLE = 2

private val PROGRESS_STEPS = listOf("识别链接", "获取视频信息", "检查字幕", "完成")

/**
 * 进行中的状态：当前步骤标题、进度条与完整步骤列表放在同一张分组卡片里，
 * 用户始终知道卡在哪一步、还剩几步。
 */
@Composable
private fun ParseProgress(
    detail: String,
    video: VideoInfo?,
    currentStep: Int,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    ReadingColumn(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Space.xl)
                .clip(VariableCornerShape(Radius.lg))
                .background(MaterialTheme.colorScheme.surface)
                .padding(adaptive.cardPadding),
            verticalArrangement = Arrangement.spacedBy(Space.lg),
        ) {
            if (video != null) {
                Text(
                    text = video.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                )
                LinearProgressIndicator(
                    progress = { (currentStep + 1) / PROGRESS_STEPS.size.toFloat() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(VariableCornerShape(Radius.pill)),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                )
            }
            HairlineDivider()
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
            modifier = Modifier.size(IconSize.sm),
            contentAlignment = Alignment.Center,
        ) {
            when {
                done -> Icon(
                    imageVector = Icons.Outlined.Check,
                    contentDescription = "已完成",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(IconSize.sm),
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
                        .background(MaterialTheme.colorScheme.surfaceVariant),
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
) {
    val adaptive = LocalAdaptiveSizes.current
    ReadingColumn(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Space.xl)
                .clip(VariableCornerShape(Radius.lg))
                .background(MaterialTheme.colorScheme.surface)
                .padding(adaptive.cardPadding),
        ) {
            // ErrorCallout 内部只在 error.retryable 且 onRetry 非空时显示重试，
            // 所以这里无条件传入；不可重试的错误不会出现无效的重试按钮。
            ErrorCallout(error = error, onRetry = onRetry)
        }
    }
}

/**
 * 解析完成：视频信息卡 + 模式确认 + 分 P 选择。
 *
 * 主按钮固定在底部：分 P 多时列表可以滚动，但「开始」始终可见、无需滚到底。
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
    val parts = state.video.parts
    // 按视频实际存在的分 P 计数：selectedCids 里可能残留已不存在的 cid，
    // 直接用集合大小会出现「已选 3 / 2」这种自相矛盾的数字。
    val selectedCount = parts.count { it.cid in state.selectedCids }
    val multipleParts = parts.size > 1

    Column(modifier = Modifier.fillMaxSize()) {
        ReadingColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = Space.xl),
            ) {
                item(key = "header") {
                    VideoHeader(video = state.video)
                }
                if (state.subtitleMissing || state.saveFailed) {
                    item(key = "notices") {
                        ParseNotices(
                            subtitleMissing = state.subtitleMissing,
                            saveFailed = state.saveFailed,
                        )
                    }
                }
                item(key = "mode") {
                    ParseModeSection(mode = mode, onModeChange = onModeChange)
                }
                if (multipleParts) {
                    item(key = "parts-label") {
                        SectionLabel(
                            text = "选择要转写的分 P",
                            modifier = Modifier.padding(
                                start = Space.xs,
                                top = Space.xl,
                                bottom = Space.sm,
                            ),
                        )
                    }
                    itemsIndexed(
                        items = parts,
                        key = { _, part -> part.cid },
                    ) { index, part ->
                        val lastIndex = parts.lastIndex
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
                            PartRow(
                                part = part,
                                checked = part.cid in state.selectedCids,
                                onToggle = { onTogglePart(index) },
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
        ParseStartBar(
            selectedCount = selectedCount,
            totalParts = parts.size,
            mode = mode,
            onStart = onStart,
        )
    }
}

@Composable
private fun VideoHeader(video: VideoInfo) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    // 取局部变量再判空：coverUrl 来自其他模块的公开属性，局部 val 才能安全智能转换。
    val coverUrl = video.coverUrl
    val metaLine = listOfNotNull(
        video.ownerName.trim().ifEmpty { null },
        if (video.durationMs > 0L) formatDuration(video.durationMs) else null,
    ).joinToString(" · ")

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.lg)
            .clip(VariableCornerShape(Radius.lg))
            .background(MaterialTheme.colorScheme.surface)
            .padding(adaptive.cardPadding),
        verticalArrangement = Arrangement.spacedBy(Space.md),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(VariableCornerShape(Radius.md))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            if (coverUrl.isNullOrBlank()) {
                // 无封面时给一个静态占位图标，不伪造封面图。
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = null,
                    tint = extra.textTertiary,
                    modifier = Modifier.size(IconSize.xl),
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
            if (video.sourceNote.isNotBlank()) {
                // 数据来源用于透明展示，用户能分辨是接口抓的元数据还是手动录入的。
                Text(
                    text = video.sourceNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = extra.textTertiary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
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
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.md)
            .clip(VariableCornerShape(Radius.lg))
            .background(MaterialTheme.colorScheme.surface)
            .padding(adaptive.cardPadding),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        if (subtitleMissing) {
            Text(
                text = "未探测到字幕，将改用音频识别来转写。",
                style = MaterialTheme.typography.bodyMedium,
                color = extra.warning,
            )
        }
        if (saveFailed) {
            // 落库失败不阻断流程（见 ParseViewModel），但必须如实告知，不能假装已保存。
            Text(
                text = "解析成功，但保存到本地失败；不影响本次转写。",
                style = MaterialTheme.typography.bodyMedium,
                color = extra.warning,
            )
        }
    }
}

@Composable
private fun ParseModeSection(
    mode: ParseMode,
    onModeChange: (mode: ParseMode) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = Space.xl)) {
        SectionLabel(
            text = "解析模式",
            modifier = Modifier.padding(start = Space.xs, bottom = Space.sm),
        )
        SegmentedModeControl(
            options = ParseMode.entries,
            selected = mode,
            onSelect = onModeChange,
        )
    }
}

/** Apple 分段控件：在解析前再确认一次模式。 */
@Composable
private fun SegmentedModeControl(
    options: List<ParseMode>,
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
            options.forEach { option ->
                val isSelected = option == selected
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
                            // 点已选中的项不重复回调，避免上层无意义地写一次偏好存储。
                            onClick = { if (!isSelected) onSelect(option) },
                        )
                        .padding(horizontal = Space.sm, vertical = Space.sm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = parseModeLabel(option),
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
            // 整行可点：分 P 标题较长时，只让复选框可点很容易点空。
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            )
            .padding(horizontal = adaptive.cardPadding, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // onCheckedChange = null 避免复选框自己再切换一次，与整行产生双重回调。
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
    onStart: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background),
    ) {
        HairlineDivider(color = extra.hairline)
        ReadingColumn(modifier = Modifier.fillMaxWidth().padding(vertical = Space.md)) {
            Button(
                onClick = onStart,
                enabled = selectedCount > 0,
                modifier = Modifier.fillMaxWidth().height(adaptive.buttonMinHeight),
                shape = VariableCornerShape(Radius.lg),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    disabledContainerColor = extra.hairline,
                    disabledContentColor = extra.textTertiary,
                ),
            ) {
                Text(
                    text = startButtonLabel(mode),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Spacer(modifier = Modifier.height(Space.xs))
            Text(
                text = partSelectionHint(selectedCount = selectedCount, totalParts = totalParts),
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
            )
        }
    }
}
