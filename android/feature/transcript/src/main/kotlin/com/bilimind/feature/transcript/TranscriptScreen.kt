package com.bilimind.feature.transcript

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.export.TranscriptDocumentExporter
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.ui.component.Badge
import com.bilimind.core.ui.component.BiliTextField
import com.bilimind.core.ui.component.BiliTopBar
import com.bilimind.core.ui.component.GroupedSurface
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.IconActionButton
import com.bilimind.core.ui.component.LoadingState
import com.bilimind.core.ui.component.PageContent
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.PrimaryButton
import com.bilimind.core.ui.component.ReaderParagraph
import com.bilimind.core.ui.component.TextAction
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.ReaderTokens
import com.bilimind.core.ui.theme.Space
import com.bilimind.core.ui.theme.VariableCornerShape
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 转写阅读页的 Route：只负责「订阅 ViewModel + 接线」，展示全部交给 [TranscriptScreen]。
 *
 * 为什么拆 Route / Screen：Screen 只吃不可变 state 与回调，方便预览与单测；
 * Route 负责 `collectAsStateWithLifecycle` 与加载入口，符合本工程其它页面的约定。
 *
 * @param viewModel 转写页 ViewModel
 * @param onBack 返回上一页
 * @param onSeekToMs 点段落跳转到视频的某个毫秒位置；为 null 时段落不可点（不伪造跳转能力）
 * @param bvid 可选：若传入且当前 ViewModel 还没有加载这个分 P，Route 会调用 `load`。
 *   调用方若已提前 `viewModel.load(...)`，这里检测到 state 已对应同一 `(bvid, partId)` 会跳过，不重复加载
 * @param partId 可选：分 P 的 cid（`Transcript.partId` 即 cid）
 * @param title 可选：视频标题（`Transcript` 模型不带标题，只能由调用方传入）
 */
@Composable
fun TranscriptRoute(
    viewModel: TranscriptViewModel,
    onBack: () -> Unit,
    onSeekToMs: ((Long) -> Unit)? = null,
    bvid: String? = null,
    partId: Long? = null,
    title: String = "",
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    // 可选加载入口：只有传了 bvid + partId 才由 Route 负责加载。
    // 若调用方已提前 load（state 已对应同一分 P 且没有错误），跳过以免取消重载导致白屏抖动。
    LaunchedEffect(bvid, partId, title) {
        if (bvid == null || partId == null) return@LaunchedEffect
        val current = viewModel.uiState.value
        val alreadyActive = current.bvid == bvid &&
            current.partId == partId &&
            current.error == null &&
            current.errorInfo == null
        if (!alreadyActive) {
            viewModel.load(bvid, partId, title)
        }
    }

    TranscriptScreen(
        state = state,
        onBack = onBack,
        onSeekToMs = onSeekToMs,
        onKeywordChange = viewModel::search,
        onClearSearch = viewModel::clearSearch,
        onPrevMatch = viewModel::prevMatch,
        onNextMatch = viewModel::nextMatch,
        onRetry = viewModel::retry,
        onFontScaleDelta = viewModel::adjustFontScale,
        onLineHeightPreset = viewModel::setLineHeightPreset,
        onSavePosition = viewModel::saveReadPosition,
    )
}

/** 头部块在紧凑屏 LazyColumn 里的条目下标（item 0）；正文段落从 item 1 开始，所以段落下标要 +1。 */
private const val HEADER_ITEM_INDEX = 0
private const val SEGMENT_ITEM_OFFSET = 1

/** 滚动停稳判定窗口（毫秒）：连续滚动时每个窗口都会被新的滚动取消，只有停满才保存。 */
private const val SCROLL_SAVE_DEBOUNCE_MS = 500L

/** 段间距偏好（dp）允许的区间，与 ViewModel 侧钳制一致。 */
private const val MIN_PARAGRAPH_GAP_DP = 0
private const val MAX_PARAGRAPH_GAP_DP = 64

/**
 * 仅转文字的转写阅读页（plan §2.6 / 0.3 设计系统）。
 *
 * 三态由 state 派生：Loading / Failed（error 或 errorInfo 非空）/ 空（missing 或 segments 为空）
 * 与 Loaded（有正文）。页面本身不持有业务状态，所有动作都回调给 ViewModel 或本页的
 * 纯展示动作（复制/分享用系统剪贴板与分享面板，不写文件、不依赖 FileProvider）。
 *
 * 布局：顶栏只留「返回 + 标题 + 导出菜单」；宽屏（expanded）两栏——左侧转写信息与阅读设置、
 * 右侧转写稿；紧凑屏单列，信息块随正文滚动，底部是阅读工具条。导出入口在所有有转写稿的
 * 状态下（含加载失败/加载中但仍保留了旧稿）都可用，不依赖 AI 总结或当前是否加载完成。
 */
@Composable
fun TranscriptScreen(
    state: TranscriptUiState,
    onBack: () -> Unit,
    onSeekToMs: ((Long) -> Unit)? = null,
    onKeywordChange: (String) -> Unit = {},
    onClearSearch: () -> Unit = {},
    onPrevMatch: () -> Unit = {},
    onNextMatch: () -> Unit = {},
    onRetry: () -> Unit = {},
    onFontScaleDelta: (Float) -> Unit = {},
    onLineHeightPreset: (Float) -> Unit = {},
    onSavePosition: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var menuExpanded by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var pendingExport by remember { mutableStateOf<PendingTranscriptExport?>(null) }

    fun handleExportResult(uri: Uri?) {
        val pending = pendingExport ?: return
        pendingExport = null
        if (uri == null) return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                writeTranscriptDocument(context, uri, pending)
            }
            val label = when (pending.format) {
                TranscriptExportFormat.TXT -> "TXT 文件"
                TranscriptExportFormat.DOCX -> "DOCX 文档"
            }
            toast(context, if (ok) "已导出 $label" else "导出失败，请重试")
        }
    }

    val txtExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(TranscriptDocumentExporter.TXT_MIME),
    ) { uri -> handleExportResult(uri) }
    val docxExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(TranscriptDocumentExporter.DOCX_MIME),
    ) { uri -> handleExportResult(uri) }

    fun requestExport(format: TranscriptExportFormat) {
        val pending = state.toPendingExport(format) ?: return
        pendingExport = pending
        when (format) {
            TranscriptExportFormat.TXT -> txtExportLauncher.launch(pending.fileName)
            TranscriptExportFormat.DOCX -> docxExportLauncher.launch(pending.fileName)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        BiliTopBar(
            title = state.title.ifBlank { "转写" },
            onBack = onBack,
            actions = {
                // 只要拿到转写稿就保留导出入口（即使仍在加载或本轮加载失败）。
                if (state.transcript != null) {
                    Box {
                        TextAction(
                            text = "导出",
                            onClick = { menuExpanded = true },
                        )
                        TranscriptMoreMenu(
                            expanded = menuExpanded,
                            state = state,
                            context = context,
                            onDismiss = { menuExpanded = false },
                            onExportTxt = { requestExport(TranscriptExportFormat.TXT) },
                            onExportDocx = { requestExport(TranscriptExportFormat.DOCX) },
                        )
                    }
                }
            },
        )

        when {
            state.loading -> LoadingContent(modifier = Modifier.weight(1f))

            state.errorInfo != null || state.error != null -> ErrorContent(
                error = state.errorInfo ?: AppError(
                    code = ErrorCode.UNKNOWN,
                    message = state.error ?: "加载转写失败",
                    retryable = true,
                ),
                onRetry = onRetry,
                modifier = Modifier.weight(1f),
            )

            // 无转写（missing）与「有记录但 0 段」都按空态处理：文案统一为「还没有转写内容」+ 返回。
            state.missing || state.segments.isEmpty() -> EmptyContent(
                onBack = onBack,
                modifier = Modifier.weight(1f),
            )

            else -> LoadedContent(
                state = state,
                listState = listState,
                onSeekToMs = onSeekToMs,
                onKeywordChange = onKeywordChange,
                onClearSearch = onClearSearch,
                onPrevMatch = onPrevMatch,
                onNextMatch = onNextMatch,
                onFontScaleDelta = onFontScaleDelta,
                onLineHeightPreset = onLineHeightPreset,
                onSavePosition = onSavePosition,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** 可保存为文件的转写稿格式。 */
private enum class TranscriptExportFormat(val extension: String) {
    TXT("txt"),
    DOCX("docx"),
}

/** 待写入 SAF 目标文件的导出内容。 */
private data class PendingTranscriptExport(
    val format: TranscriptExportFormat,
    val title: String,
    val body: String,
    val fileName: String,
)

/** 只要有转写稿就可导出，不依赖 AI 总结或句级时间戳。 */
private fun TranscriptUiState.toPendingExport(format: TranscriptExportFormat): PendingTranscriptExport? {
    val transcript = transcript ?: return null
    return PendingTranscriptExport(
        format = format,
        title = title,
        body = TranscriptExport.toPlainText(transcript.segments),
        fileName = TranscriptDocumentExporter.fileName(title, transcript.videoId, format.extension),
    )
}

/** 把导出内容写入用户通过 SAF 选定的 Uri；失败返回 false，不抛给界面。 */
private fun writeTranscriptDocument(
    context: Context,
    uri: Uri,
    pending: PendingTranscriptExport,
): Boolean {
    return try {
        val bytes = when (pending.format) {
            TranscriptExportFormat.TXT ->
                TranscriptDocumentExporter.toTxt(pending.title, pending.body).toByteArray(Charsets.UTF_8)
            TranscriptExportFormat.DOCX ->
                TranscriptDocumentExporter.toDocx(pending.title, pending.body)
        }
        val stream = context.contentResolver.openOutputStream(uri, "wt") ?: return false
        stream.use { it.write(bytes) }
        true
    } catch (e: IOException) {
        false
    } catch (e: SecurityException) {
        false
    } catch (e: IllegalArgumentException) {
        false
    }
}

/**
 * 顶栏「导出」菜单：复制全文 / 导出 TXT 文件 / 导出 DOCX 文档 / 导出 SRT / 导出 VTT。
 *
 * TXT/DOCX 通过 SAF `ACTION_CREATE_DOCUMENT` 保存到用户选择的位置，只要 `transcript != null` 即可用；
 * SRT/VTT 仍通过系统分享发送纯文本，可用性严格对齐 `state.canExportTimed`（至少一段真实句级时间）。
 * 无阴影、大圆角、每项最小 48dp，跟随主题色。
 */
@Composable
private fun TranscriptMoreMenu(
    expanded: Boolean,
    state: TranscriptUiState,
    context: Context,
    onDismiss: () -> Unit,
    onExportTxt: () -> Unit,
    onExportDocx: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val transcript = state.transcript
    val hasContent = state.hasContent && transcript != null
    val canSaveDocument = transcript != null
    val exportable = state.canExportTimed && transcript != null

    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        shape = VariableCornerShape(Radius.lg),
    ) {
        TranscriptMenuItem(
            text = "复制全文",
            enabled = hasContent,
        ) {
            onDismiss()
            val plain = transcript?.let { TranscriptExport.toPlainText(it.segments) } ?: ""
            val ok = copyToClipboard(context, "转写全文", plain)
            toast(context, if (ok) "已复制全文" else "复制失败，请重试")
        }
        TranscriptMenuItem(
            text = "导出 TXT 文件",
            enabled = canSaveDocument,
        ) {
            onDismiss()
            onExportTxt()
        }
        TranscriptMenuItem(
            text = "导出 DOCX 文档",
            enabled = canSaveDocument,
        ) {
            onDismiss()
            onExportDocx()
        }
        TranscriptMenuItem(
            text = "导出 SRT",
            enabled = exportable,
        ) {
            onDismiss()
            transcript?.let { value ->
                TranscriptExport.toSrt(value)?.let { srt ->
                    sharePlainText(context, "视频转写 SRT", srt)
                }
            }
        }
        TranscriptMenuItem(
            text = "导出 VTT",
            enabled = exportable,
        ) {
            onDismiss()
            transcript?.let { value ->
                TranscriptExport.toVtt(value)?.let { vtt ->
                    sharePlainText(context, "视频转写 VTT", vtt)
                }
            }
        }
    }
}

/** 菜单项：整项高度 ≥48dp，禁用时用弱三级文字色，不额外塞解释长句。 */
@Composable
private fun TranscriptMenuItem(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    DropdownMenuItem(
        text = {
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) extra.textPrimary else extra.textTertiary,
            )
        },
        enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp),
        onClick = onClick,
    )
}

/** 加载态：居中进度环 + 短提示。 */
@Composable
private fun LoadingContent(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        LoadingState(label = "正在加载转写…")
    }
}

/** 失败态：分组卡片内展示错误与主按钮「重试」。 */
@Composable
private fun ErrorContent(
    error: AppError,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        PageContent(maxWidth = 460.dp) {
            GroupedSurface(
                modifier = Modifier.fillMaxWidth(),
                padding = PaddingValues(adaptive.cardPadding),
            ) {
                Text(
                    text = "加载失败",
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
                Spacer(Modifier.height(Space.sm))
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                )
                if (error.retryable) {
                    Spacer(Modifier.height(Space.lg))
                    PrimaryButton(text = "重试", onClick = onRetry)
                }
            }
        }
    }
}

/** 空态：没有转写时给主按钮返回，不堆解释性灰字。 */
@Composable
private fun EmptyContent(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        PageContent(maxWidth = 460.dp) {
            GroupedSurface(
                modifier = Modifier.fillMaxWidth(),
                padding = PaddingValues(adaptive.cardPadding),
            ) {
                Text(
                    text = "还没有转写内容",
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
                Spacer(Modifier.height(Space.sm))
                Text(
                    text = "重新解析视频并选择「仅转文字」即可生成。",
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textSecondary,
                )
                Spacer(Modifier.height(Space.lg))
                PrimaryButton(text = "返回", onClick = onBack)
            }
        }
    }
}

/** 当前所在段（搜索命中/用户最近点击）用 accentSoft 背景标出。 */

/**
 * 正文区：紧凑屏单列（信息头部随列表滚动 + 底部工具条），宽屏两栏
 * （左侧信息与阅读设置固定，右侧转写稿列表独立滚动）。
 *
 * 布局选择 `LazyColumn` 而不是 `Column + verticalScroll`：转写稿动辄上千段，
 * 惰性渲染才不会在打开时一次性测量全部段落（长视频会明显卡顿）。
 * 宽屏两栏时头部不在列表里，所以滚动下标要按布局切换偏移量（segmentOffset）。
 */
@Composable
private fun LoadedContent(
    state: TranscriptUiState,
    listState: LazyListState,
    onSeekToMs: ((Long) -> Unit)?,
    onKeywordChange: (String) -> Unit,
    onClearSearch: () -> Unit,
    onPrevMatch: () -> Unit,
    onNextMatch: () -> Unit,
    onFontScaleDelta: (Float) -> Unit,
    onLineHeightPreset: (Float) -> Unit,
    onSavePosition: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val adaptive = LocalAdaptiveSizes.current
    val expanded = adaptive.isExpandedLayout
    val scope = rememberCoroutineScope()
    val keyword = state.keyword
    val highlight = keyword.trim().ifBlank { null }
    var selectedIndex by remember(state.bvid, state.partId) { mutableStateOf<Int?>(null) }
    val activeMatchIndex = if (highlight != null) {
        state.matchIndices.getOrNull(state.matchIndex)
    } else {
        null
    }

    // 字号 = ReaderTokens.bodySize × 字号倍率；行高 = ReaderTokens.bodyLineHeight × 行距倍率。
    val fontScale = state.fontScale.coerceIn(ReaderDisplay.MIN_FONT_SCALE, ReaderDisplay.MAX_FONT_SCALE)
    val lineHeightScale = state.lineHeightScale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val paragraphFontSize = ReaderTokens.bodySize * fontScale
    val paragraphLineHeight = ReaderTokens.bodyLineHeight * lineHeightScale
    val paragraphGap = state.paragraphGapDp.coerceIn(MIN_PARAGRAPH_GAP_DP, MAX_PARAGRAPH_GAP_DP).dp

    // 紧凑屏的 LazyColumn 第 0 项是信息头部；宽屏头部在左栏，所以列表下标从 0 开始。
    val segmentOffset = if (expanded) 0 else SEGMENT_ITEM_OFFSET

    // 恢复阅读位置：只在每次加载完成（restoreToken 变化）或屏幕重建时执行一次。
    LaunchedEffect(state.restoreToken) {
        if (state.segments.isEmpty()) return@LaunchedEffect
        val target = state.restoreSegmentIndex ?: return@LaunchedEffect
        if (target <= 0) return@LaunchedEffect
        val lastItemIndex = state.segments.lastIndex + segmentOffset
        val itemIndex = (target + segmentOffset).coerceAtMost(lastItemIndex)
        listState.scrollToItem(itemIndex)
    }

    // 滚动停稳后保存位置：snapshotFlow 取 firstVisibleItemIndex，distinctUntilChanged 去重，
    // collectLatest + delay 实现防抖——只有停下满 SCROLL_SAVE_DEBOUNCE_MS 才保存。
    LaunchedEffect(state.bvid, state.partId, state.segments.size, expanded) {
        if (state.segments.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .collectLatest { firstVisibleItem ->
                delay(SCROLL_SAVE_DEBOUNCE_MS)
                val segmentIndex = (firstVisibleItem - segmentOffset)
                    .coerceAtLeast(0)
                    .coerceAtMost(state.segments.lastIndex)
                onSavePosition(segmentIndex)
            }
    }

    // 命中跳转：只由 matchScrollToken 触发（用户点上一处/下一处时自增）。
    // 不在输入关键词时自动滚动：紧凑屏搜索框在列表头部，滚动会让输入框失焦、键盘收起。
    LaunchedEffect(state.matchScrollToken) {
        if (state.matchScrollToken == 0L) return@LaunchedEffect
        val segmentIndex = state.matchIndices.getOrNull(state.matchIndex) ?: return@LaunchedEffect
        val lastItemIndex = state.segments.lastIndex + segmentOffset
        val itemIndex = (segmentIndex + segmentOffset).coerceIn(0, lastItemIndex)
        listState.animateScrollToItem(itemIndex)
    }

    val header: @Composable () -> Unit = {
        HeaderBlock(
            state = state,
            onKeywordChange = onKeywordChange,
            onClearSearch = onClearSearch,
            onPrevMatch = onPrevMatch,
            onNextMatch = onNextMatch,
        )
    }

    Column(modifier = modifier.fillMaxWidth()) {
        if (expanded) {
            val sideWidth = if (adaptive.sidebarWidth > 0.dp) adaptive.sidebarWidth else 280.dp
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = adaptive.screenGutter, vertical = Space.md),
                horizontalArrangement = Arrangement.spacedBy(Space.xl),
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(min = sideWidth, max = sideWidth)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Space.md),
                ) {
                    GroupedSurface(
                        modifier = Modifier.fillMaxWidth(),
                        padding = PaddingValues(adaptive.cardPadding),
                    ) {
                        header()
                    }
                    ReaderToolbar(
                        fontScale = fontScale,
                        lineHeightScale = lineHeightScale,
                        onFontScaleDelta = onFontScaleDelta,
                        onLineHeightPreset = onLineHeightPreset,
                        onSearchClick = null,
                    )
                }
                GroupedSurface(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    TranscriptLazyList(
                        state = state,
                        listState = listState,
                        showHeader = false,
                        highlight = highlight,
                        activeMatchIndex = activeMatchIndex,
                        selectedIndex = selectedIndex,
                        onSelectSegment = { selectedIndex = it },
                        paragraphFontSize = paragraphFontSize,
                        paragraphLineHeight = paragraphLineHeight,
                        paragraphGap = paragraphGap,
                        onSeekToMs = onSeekToMs,
                        header = header,
                        horizontalPadding = Space.xs,
                    )
                }
            }
        } else {
            Column(modifier = Modifier.weight(1f).fillMaxWidth()) {
                GroupedSurface(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = adaptive.screenGutter, vertical = Space.sm),
                ) {
                    TranscriptLazyList(
                        state = state,
                        listState = listState,
                        showHeader = true,
                        highlight = highlight,
                        activeMatchIndex = activeMatchIndex,
                        selectedIndex = selectedIndex,
                        onSelectSegment = { selectedIndex = it },
                        paragraphFontSize = paragraphFontSize,
                        paragraphLineHeight = paragraphLineHeight,
                        paragraphGap = paragraphGap,
                        onSeekToMs = onSeekToMs,
                        header = header,
                        horizontalPadding = Space.sm,
                    )
                }
                ReaderToolbar(
                    fontScale = fontScale,
                    lineHeightScale = lineHeightScale,
                    onFontScaleDelta = onFontScaleDelta,
                    onLineHeightPreset = onLineHeightPreset,
                    onSearchClick = {
                        // 搜索框在头部块（item 0）：从底部工具条点搜索时先滚回顶部，
                        // 否则输入框已在屏幕外，用户不知道该往哪儿输入。
                        scope.launch { listState.animateScrollToItem(HEADER_ITEM_INDEX) }
                    },
                    modifier = Modifier.padding(horizontal = adaptive.screenGutter, vertical = Space.xs),
                )
            }
        }
    }
}

/** 转写稿列表：紧凑屏把信息头部作为第 0 项，宽屏只渲染段落。 */
@Composable
private fun TranscriptLazyList(
    state: TranscriptUiState,
    listState: LazyListState,
    showHeader: Boolean,
    highlight: String?,
    activeMatchIndex: Int?,
    selectedIndex: Int?,
    onSelectSegment: (Int) -> Unit,
    paragraphFontSize: TextUnit,
    paragraphLineHeight: TextUnit,
    paragraphGap: Dp,
    onSeekToMs: ((Long) -> Unit)?,
    header: @Composable () -> Unit,
    horizontalPadding: Dp,
    modifier: Modifier = Modifier,
) {
    val adaptive = LocalAdaptiveSizes.current
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = Space.sm),
    ) {
        if (showHeader) {
            item(key = "transcript-header") {
                Box(
                    modifier = Modifier.padding(
                        horizontal = adaptive.cardPadding,
                        vertical = Space.lg,
                    ),
                ) {
                    header()
                }
                HairlineDivider(modifier = Modifier.padding(horizontal = adaptive.cardPadding))
            }
        }
        itemsIndexed(
            items = state.segments,
            key = { index, segment -> "segment-" + index + "-" + segment.segmentId },
        ) { index, segment ->
            SegmentBlock(
                index = index,
                segment = segment,
                highlight = highlight,
                fontSize = paragraphFontSize,
                lineHeight = paragraphLineHeight,
                isActive = activeMatchIndex == index || selectedIndex == index,
                onActivate = { onSelectSegment(index) },
                onSeekToMs = onSeekToMs,
                modifier = Modifier.padding(horizontal = horizontalPadding),
            )
            // 段间距读偏好 readerParagraphGapDp；最后一段后面不加，避免底部多一截空白。
            if (index != state.segments.lastIndex) {
                Spacer(Modifier.height(paragraphGap))
            }
        }
    }
}

/**
 * 头部块：标题、`UP 主 · 时长 · 段数 · 字数` 元信息、来源/完成徽章、搜索条。
 *
 * 元信息全部来自真实数据（VideoRepository + 转写本身），拿不到就不显示对应片段，绝不编造。
 */
@Composable
private fun HeaderBlock(
    state: TranscriptUiState,
    onKeywordChange: (String) -> Unit,
    onClearSearch: () -> Unit,
    onPrevMatch: () -> Unit,
    onNextMatch: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val title = state.title.ifBlank { "转写" }
    val meta = buildMetaLine(state)
    val source = state.transcript?.source
    val clearTrailing: (@Composable () -> Unit)? = if (state.keyword.isNotBlank()) {
        {
            IconActionButton(
                icon = Icons.Outlined.Close,
                contentDescription = "清空搜索",
                onClick = onClearSearch,
                tint = extra.textSecondary,
            )
        }
    } else {
        null
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleLarge,
            color = extra.textPrimary,
            maxLines = 3,
        )
        if (meta.isNotEmpty()) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = meta,
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
            )
        }
        Spacer(Modifier.height(Space.sm))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (source != null) {
                Badge(text = sourceLabel(source), tone = sourceTone(source))
            }
            // 能渲染正文就说明这份转写已经生成完成；失败/缺失走的是另外的状态分支。
            Badge(text = "转写完成", tone = PillTone.SUCCESS)
        }
        Spacer(Modifier.height(Space.md))
        BiliTextField(
            value = state.keyword,
            onValueChange = onKeywordChange,
            placeholder = "搜索转写内容",
            singleLine = true,
            leadingIcon = Icons.Outlined.Search,
            trailing = clearTrailing,
        )
        if (state.keyword.isNotBlank()) {
            Spacer(Modifier.height(Space.xs))
            MatchNavigationRow(
                state = state,
                onPrevMatch = onPrevMatch,
                onNextMatch = onNextMatch,
            )
        }
    }
}

/** 搜索命中计数「第 N / M 处」+ 上/下跳转（图标按钮 ≥48dp）。 */
@Composable
private fun MatchNavigationRow(
    state: TranscriptUiState,
    onPrevMatch: () -> Unit,
    onNextMatch: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val count = state.matchIndices.size
    val label = when {
        count == 0 -> "没有匹配"
        state.matchIndex in 0 until count -> "第 " + (state.matchIndex + 1) + " / " + count + " 处"
        else -> "第 1 / " + count + " 处"
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            color = extra.textSecondary,
        )
        IconActionButton(
            icon = Icons.Outlined.KeyboardArrowUp,
            contentDescription = "上一处匹配",
            onClick = onPrevMatch,
            enabled = count > 0,
            tint = extra.textPrimary,
        )
        IconActionButton(
            icon = Icons.Outlined.KeyboardArrowDown,
            contentDescription = "下一处匹配",
            onClick = onNextMatch,
            enabled = count > 0,
            tint = extra.textPrimary,
        )
    }
}

/**
 * 单个段落块：段首标签 + 正文（可选中复制）。
 *
 * 段首标签规则：
 * - `SENTENCE_LEVEL` 且 `startTime != null` → `[mm:ss]`（textTertiary 小字号），可按 `onSeekToMs` 跳转；
 * - 其它（`CHUNK_LEVEL` / `UNKNOWN` / 缺 `startTime`）→ 只显示「第 N 段」，**绝不显示任何时间**。
 *   分块时间不是句级时间，写出来就是伪造精度。
 * 当前段（搜索命中或最近一次点击）用 accentSoft（primaryContainer）背景标出。
 */
@Composable
private fun SegmentBlock(
    index: Int,
    segment: TranscriptSegment,
    highlight: String?,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    isActive: Boolean,
    onActivate: () -> Unit,
    onSeekToMs: ((Long) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current

    // 防幻觉红线：只有真实句级时间才取 startTime，其余类型一律当作「没有时间」。
    val startMs: Long? = if (segment.timestampType == TimestampType.SENTENCE_LEVEL) {
        segment.startTime
    } else {
        null
    }
    val seekCallback = onSeekToMs
    val clickModifier: Modifier = if (startMs != null && seekCallback != null) {
        Modifier.clickable(onClickLabel = "跳转到视频此处") {
            onActivate()
            seekCallback(startMs!!)
        }
    } else {
        Modifier
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(VariableCornerShape(Radius.md))
            .background(
                if (isActive) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
            )
            .then(clickModifier)
            .padding(horizontal = Space.sm, vertical = Space.xs),
    ) {
        Text(
            text = if (startMs != null) {
                "[" + TimestampFormatter.formatTimestamp(startMs) + "]"
            } else {
                "第 " + (index + 1) + " 段"
            },
            style = MaterialTheme.typography.labelMedium,
            color = extra.textTertiary,
        )
        Spacer(Modifier.height(2.dp))
        // 每段独立一个 SelectionContainer：长文本可长按选中复制，又不会让整份转写成为一个
        // 巨型可选文本（那样长按定位/选择会非常慢）。
        SelectionContainer {
            ReaderParagraph(
                text = segment.text,
                highlight = highlight,
                fontSize = fontSize,
                lineHeight = lineHeight,
            )
        }
    }
}

/**
 * 阅读工具条：字号 A- / 百分比 / A+、行距菜单、搜索入口（紧凑屏）。
 *
 * 所有可点区域按 touchTarget 尺寸；行距三档收进下拉菜单，避免小屏横向挤爆。
 */
@Composable
private fun ReaderToolbar(
    fontScale: Float,
    lineHeightScale: Float,
    onFontScaleDelta: (Float) -> Unit,
    onLineHeightPreset: (Float) -> Unit,
    onSearchClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val currentPreset = ReaderDisplay.nearestPreset(lineHeightScale)
    val canShrink = fontScale > ReaderDisplay.MIN_FONT_SCALE + 0.001f
    val canGrow = fontScale < ReaderDisplay.MAX_FONT_SCALE - 0.001f
    var lineMenuExpanded by remember { mutableStateOf(false) }

    GroupedSurface(
        modifier = modifier.fillMaxWidth(),
        padding = PaddingValues(horizontal = Space.sm, vertical = Space.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolbarStepButton(
                text = "A−",
                enabled = canShrink,
                onClick = { onFontScaleDelta(-ReaderDisplay.FONT_SCALE_STEP) },
            )
            Text(
                text = Math.round(fontScale * 100f).toString() + "%",
                style = MaterialTheme.typography.labelMedium,
                color = extra.textSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(min = 44.dp),
            )
            ToolbarStepButton(
                text = "A+",
                enabled = canGrow,
                onClick = { onFontScaleDelta(ReaderDisplay.FONT_SCALE_STEP) },
            )
            Spacer(Modifier.weight(1f))
            Box {
                TextAction(
                    text = "行距 " + ReaderDisplay.labelForPreset(currentPreset),
                    onClick = { lineMenuExpanded = true },
                )
                DropdownMenu(
                    expanded = lineMenuExpanded,
                    onDismissRequest = { lineMenuExpanded = false },
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    shape = VariableCornerShape(Radius.lg),
                ) {
                    ReaderDisplay.LINE_HEIGHT_PRESETS.forEach { preset ->
                        val selected = preset == currentPreset
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = ReaderDisplay.labelForPreset(preset),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        extra.textPrimary
                                    },
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                            onClick = {
                                lineMenuExpanded = false
                                onLineHeightPreset(preset)
                            },
                        )
                    }
                }
            }
            if (onSearchClick != null) {
                IconActionButton(
                    icon = Icons.Outlined.Search,
                    contentDescription = "搜索转写内容",
                    onClick = onSearchClick,
                    tint = extra.textSecondary,
                )
            }
        }
    }
}

/** 工具条字号按钮：触达尺寸 = touchTarget（≥48dp），禁用时用 textTertiary。 */
@Composable
private fun ToolbarStepButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Box(
        modifier = Modifier
            .size(adaptive.touchTarget)
            .clip(VariableCornerShape(Radius.md))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) extra.textPrimary else extra.textTertiary,
        )
    }
}

/** 元信息行：UP 主 · 时长 · 段数 · 字数；全部来自真实数据，缺失项直接省略。 */
private fun buildMetaLine(state: TranscriptUiState): String {
    val parts = ArrayList<String>()
    state.ownerName?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
    state.durationMs?.takeIf { it > 0L }?.let { parts.add(TimestampFormatter.formatDurationHuman(it)) }
    if (state.segments.isNotEmpty()) {
        parts.add("共 " + state.segments.size + " 段")
        // 「约」是因为这里统计的是字符数（含标点），与实际字数略有出入。
        parts.add("约 " + state.segments.sumOf { it.text.length } + " 字")
    }
    return parts.joinToString(" · ")
}

/** 转写来源 → 徽章文案（硬编码中文，TODO: 抽取到字符串资源）。 */
private fun sourceLabel(source: TranscriptSource): String = when (source) {
    TranscriptSource.BILIBILI_SUBTITLE -> "B站字幕"
    TranscriptSource.LOCAL_ASR -> "本地语音识别"
    TranscriptSource.CLOUD_ASR -> "云端语音识别"
}

/** 转写来源 → 徽章色调：字幕是原生的（强调），本地识别中立，云端识别提示数据出过本机。 */
private fun sourceTone(source: TranscriptSource): PillTone = when (source) {
    TranscriptSource.BILIBILI_SUBTITLE -> PillTone.ACCENT
    TranscriptSource.LOCAL_ASR -> PillTone.NEUTRAL
    TranscriptSource.CLOUD_ASR -> PillTone.WARNING
}

/** 写系统剪贴板；返回是否成功（某些系统/低版本在后台可能抛异常，失败让调用方提示用户）。 */
private fun copyToClipboard(context: Context, label: String, text: String): Boolean {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: return false
    return try {
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
        true
    } catch (e: RuntimeException) {
        false
    }
}

/**
 * 通过系统分享面板发送纯文本（SRT/VTT 导出的实现方式）。
 *
 * 为什么不写文件：本模块未配 FileProvider，写 cacheDir 后别家应用拿不到可读 URI；
 * `ACTION_SEND` 纯文本不需要任何额外依赖与权限，用户可直接分享到笔记/聊天/网盘。
 */
private fun sharePlainText(context: Context, subject: String, text: String) {
    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, subject)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    val chooser = Intent.createChooser(sendIntent, "分享转写文本")
    // 非 Activity 上下文启动 Activity 必须带 NEW_TASK，否则会抛 AndroidRuntimeException。
    if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(chooser)
    } catch (e: ActivityNotFoundException) {
        toast(context, "没有可用于分享的应用")
    } catch (e: RuntimeException) {
        toast(context, "分享失败，请重试")
    }
}

/** 轻量提示；Toast 在极少数受限上下文可能抛异常，静默处理，不影响主流程。 */
private fun toast(context: Context, message: String) {
    try {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    } catch (e: RuntimeException) {
        Unit
    }
}
