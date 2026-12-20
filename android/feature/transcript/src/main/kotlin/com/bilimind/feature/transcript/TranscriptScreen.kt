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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.export.TranscriptDocumentExporter
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.ui.component.EmptyState
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.ReaderParagraph
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.SearchField
import com.bilimind.core.ui.component.StatusPill
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.theme.IconSize
import com.bilimind.core.ui.theme.Layout
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.ReaderTokens
import com.bilimind.core.ui.theme.Space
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

/** 头部块在 LazyColumn 里的条目下标（item 0）；正文段落从 item 1 开始，所以段落下标要 +1。 */
private const val HEADER_ITEM_INDEX = 0
private const val SEGMENT_ITEM_OFFSET = 1

/** 滚动停稳判定窗口（毫秒）：连续滚动时每个窗口都会被新的滚动取消，只有停满才保存。 */
private const val SCROLL_SAVE_DEBOUNCE_MS = 500L

/** 段间距偏好（dp）允许的区间，与 ViewModel 侧钳制一致。 */
private const val MIN_PARAGRAPH_GAP_DP = 0
private const val MAX_PARAGRAPH_GAP_DP = 64

/**
 * 仅转文字的转写阅读页（plan §2.6）。
 *
 * 三态由 state 派生：Loading / Failed（error 或 errorInfo 非空）/ 空（missing 或 segments 为空）
 * 与 Loaded（有正文）。页面本身不持有业务状态，所有动作都回调给 ViewModel 或本页的
 * 纯展示动作（复制/分享用系统剪贴板与分享面板，不写文件、不依赖 FileProvider）。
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
    val extra = LocalBiliMindExtra.current
    val listState = rememberLazyListState()
    var menuExpanded by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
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

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = {
                Text(
                    text = "导出转写稿",
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
            },
            text = {
                Text(
                    text = "选择导出格式，保存到你想放的位置。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                )
            },
            confirmButton = {
                Column {
                    TextButton(
                        onClick = {
                            showExportDialog = false
                            requestExport(TranscriptExportFormat.TXT)
                        },
                    ) {
                        Text(
                            text = "导出 TXT 文本",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    TextButton(
                        onClick = {
                            showExportDialog = false
                            requestExport(TranscriptExportFormat.DOCX)
                        },
                    ) {
                        Text(
                            text = "导出 DOCX 文档",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) {
                    Text(
                        text = "取消",
                        style = MaterialTheme.typography.labelLarge,
                        color = extra.textSecondary,
                    )
                }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(
            title = state.title.ifBlank { "转写" },
            onBack = onBack,
            actions = {
                val adaptive = LocalAdaptiveSizes.current
                // 转写完成后把「导出」放在顶栏一级操作；未完成/加载中不显示导出入口。
                if (state.transcript != null && state.hasContent && !state.loading && state.error == null && state.errorInfo == null) {
                    TextButton(onClick = { showExportDialog = true }) {
                        Text(
                            text = "导出",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(adaptive.touchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.MoreVert,
                            contentDescription = "更多操作",
                            tint = extra.textPrimary,
                            modifier = Modifier.size(adaptive.icon),
                        )
                    }
                    TranscriptMoreMenu(
                        expanded = menuExpanded,
                        state = state,
                        context = context,
                        onDismiss = { menuExpanded = false },
                        onExportTxt = { requestExport(TranscriptExportFormat.TXT) },
                        onExportDocx = { requestExport(TranscriptExportFormat.DOCX) },
                    )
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
 * 顶栏「更多」菜单：复制全文 / 导出 TXT 文件 / 导出 DOCX 文档 / 导出 SRT / 导出 VTT。
 *
 * TXT/DOCX 通过 SAF `ACTION_CREATE_DOCUMENT` 保存到用户选择的位置，只要 `transcript != null` 即可用；
 * SRT/VTT 仍通过系统分享发送纯文本，可用性严格对齐 `state.canExportTimed`（至少一段真实句级时间）。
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

    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("复制全文") },
            enabled = hasContent,
            onClick = {
                onDismiss()
                val plain = transcript?.let { TranscriptExport.toPlainText(it.segments) } ?: ""
                val ok = copyToClipboard(context, "转写全文", plain)
                toast(context, if (ok) "已复制全文" else "复制失败，请重试")
            },
        )
        DropdownMenuItem(
            text = { Text("导出 TXT 文件") },
            enabled = canSaveDocument,
            onClick = {
                onDismiss()
                onExportTxt()
            },
        )
        DropdownMenuItem(
            text = { Text("导出 DOCX 文档") },
            enabled = canSaveDocument,
            onClick = {
                onDismiss()
                onExportDocx()
            },
        )
        DropdownMenuItem(
            text = { Text("导出 SRT") },
            enabled = exportable,
            onClick = {
                onDismiss()
                transcript?.let { value ->
                    TranscriptExport.toSrt(value)?.let { srt ->
                        sharePlainText(context, "视频转写 SRT", srt)
                    }
                }
            },
        )
        DropdownMenuItem(
            text = { Text("导出 VTT") },
            enabled = exportable,
            onClick = {
                onDismiss()
                transcript?.let { value ->
                    TranscriptExport.toVtt(value)?.let { vtt ->
                        sharePlainText(context, "视频转写 VTT", vtt)
                    }
                }
            },
        )
        if (!exportable) {
            // 禁用原因说明：告诉用户为什么 SRT/VTT 不可用，而不是让菜单项悄悄变灰。
            Text(
                text = if (transcript != null) {
                    "当前转写没有真实句级时间戳，不能导出 SRT / VTT"
                } else {
                    "还没有可导出的转写内容"
                },
                modifier = Modifier
                    .padding(horizontal = Space.lg, vertical = Space.sm)
                    .widthIn(max = 220.dp),
                style = MaterialTheme.typography.labelMedium,
                color = extra.textTertiary,
            )
        }
    }
}

/** 加载态：居中转圈 + 一句说明。 */
@Composable
private fun LoadingContent(modifier: Modifier = Modifier) {
    val extra = LocalBiliMindExtra.current
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = "正在加载转写…", // TODO: 抽取到字符串资源
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textSecondary,
            )
        }
    }
}

/** 失败态：可读错误块（ErrorCallout 自己决定是否显示「重试」按钮）+ 恢复提示。 */
@Composable
private fun ErrorContent(
    error: AppError,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    ReadingColumn(modifier = modifier.fillMaxWidth().padding(top = Space.lg)) {
        ErrorCallout(error = error, onRetry = onRetry)
        Spacer(Modifier.height(Space.md))
        Text(
            // TODO: 抽取到字符串资源
            text = "如果一直失败，返回上一页重新解析这个视频后再试。",
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
        )
    }
}

/** 空态：没有转写时给引导而不是报错。文案固定为「还没有转写内容」+ 返回。 */
@Composable
private fun EmptyContent(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        EmptyState(
            title = "还没有转写内容", // TODO: 抽取到字符串资源
            body = "这个视频（或分 P）还没有生成转写稿。可以返回上一页，重新解析后选择「仅转文字」。",
            actionLabel = "返回",
            onAction = onBack,
        )
    }
}

/**
 * 正文区：头部块 + 段落列表 + 底部工具条。
 *
 * 布局选择 `LazyColumn` 而不是 `Column + verticalScroll`：转写稿动辄上千段，
 * 惰性渲染才不会在打开时一次性测量全部段落（长视频会明显卡顿）。
 * 头部块作为第 0 项参与滚动（而不是固定在列表上方），这样阅读时把头部滚走能多出
 * 一整屏正文空间；搜索按钮再从底部工具条滚回第 0 项。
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
    val scope = rememberCoroutineScope()
    val keyword = state.keyword
    val highlight = keyword.trim().ifBlank { null }

    // 字号 = ReaderTokens.bodySize（17sp）× 字号倍率；行高 = ReaderTokens.bodyLineHeight（28sp）× 行距倍率。
    // 行距倍率由 ReaderDisplay.scaleForPreset 把三档 1.5 / 1.65 / 1.8 映射成相对基准 28sp（≈1.65×字号）
    // 的倍率 0.91 / 1.0 / 1.09，因此默认档（倍率 1.0）下基准行高与字号倍率无关、保持 28sp。
    // 说明：字号放大到 1.35 时固定 28sp 行高会略紧（约 1.22 倍字号），若后续想改为随字号等比缩放，
    // 只需在下面乘上 fontScale——当前按 plan 的「缩放 = lineHeightScale」字面实现。
    val fontScale = state.fontScale.coerceIn(ReaderDisplay.MIN_FONT_SCALE, ReaderDisplay.MAX_FONT_SCALE)
    val lineHeightScale = state.lineHeightScale.takeIf { it.isFinite() && it > 0f } ?: 1f
    val paragraphFontSize = ReaderTokens.bodySize * fontScale
    val paragraphLineHeight = ReaderTokens.bodyLineHeight * lineHeightScale
    val paragraphGap = state.paragraphGapDp.coerceIn(MIN_PARAGRAPH_GAP_DP, MAX_PARAGRAPH_GAP_DP).dp

    // 恢复阅读位置：只在每次加载完成（restoreToken 变化）或屏幕重建时执行一次。
    // 位置 0 不滚动（保持头部块在顶部，阅读体验比直接停在第一段更自然）。
    LaunchedEffect(state.restoreToken) {
        if (state.segments.isEmpty()) return@LaunchedEffect
        val target = state.restoreSegmentIndex ?: return@LaunchedEffect
        if (target <= 0) return@LaunchedEffect
        val lastItemIndex = state.segments.lastIndex + SEGMENT_ITEM_OFFSET
        val itemIndex = (target + SEGMENT_ITEM_OFFSET).coerceAtMost(lastItemIndex)
        listState.scrollToItem(itemIndex)
    }

    // 滚动停稳后保存位置：snapshotFlow 取 firstVisibleItemIndex，distinctUntilChanged 去重，
    // collectLatest + delay 实现防抖——滚动过程中每一次变化都会取消上一个还没到期的保存，
    // 只有停下满 SCROLL_SAVE_DEBOUNCE_MS 才真正写到 ReaderPositionStore。
    LaunchedEffect(state.bvid, state.partId, state.segments.size) {
        if (state.segments.isEmpty()) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex }
            .distinctUntilChanged()
            .collectLatest { firstVisibleItem ->
                delay(SCROLL_SAVE_DEBOUNCE_MS)
                val segmentIndex = (firstVisibleItem - SEGMENT_ITEM_OFFSET)
                    .coerceAtLeast(0)
                    .coerceAtMost(state.segments.lastIndex)
                onSavePosition(segmentIndex)
            }
    }

    // 命中跳转：只由 matchScrollToken 触发（用户点上一处/下一处时自增）。
    // 不在输入关键词时自动滚动：搜索框在头部项里，输入时滚到远处的命中会把头部项移出组合，
    // 输入框失焦、软键盘收起，用户就没法继续打字了。
    LaunchedEffect(state.matchScrollToken) {
        if (state.matchScrollToken == 0L) return@LaunchedEffect
        val segmentIndex = state.matchIndices.getOrNull(state.matchIndex) ?: return@LaunchedEffect
        val lastItemIndex = state.segments.lastIndex + SEGMENT_ITEM_OFFSET
        val itemIndex = (segmentIndex + SEGMENT_ITEM_OFFSET).coerceIn(0, lastItemIndex)
        listState.animateScrollToItem(itemIndex)
    }

    Column(modifier = modifier.fillMaxWidth()) {
        ReadingColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = Space.lg, bottom = Space.xxl),
            ) {
                item(key = "transcript-header") {
                    HeaderBlock(
                        state = state,
                        onKeywordChange = onKeywordChange,
                        onClearSearch = onClearSearch,
                        onPrevMatch = onPrevMatch,
                        onNextMatch = onNextMatch,
                    )
                    Spacer(Modifier.height(Space.lg))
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
                        onSeekToMs = onSeekToMs,
                    )
                    // 段间距读偏好 readerParagraphGapDp；最后一段后面不加，避免底部多一截空白。
                    if (index != state.segments.lastIndex) {
                        Spacer(Modifier.height(paragraphGap))
                    }
                }
            }
        }
        HairlineDivider()
        BottomToolbar(
            fontScale = fontScale,
            lineHeightScale = lineHeightScale,
            onFontScaleDelta = onFontScaleDelta,
            onLineHeightPreset = onLineHeightPreset,
            onSearchClick = {
                // 搜索框在头部块（item 0）：从底部工具条点搜索时先滚回顶部，
                // 否则输入框已在屏幕外，用户不知道该往哪儿输入。
                scope.launch { listState.animateScrollToItem(HEADER_ITEM_INDEX) }
            },
        )
    }
}

/**
 * 头部块：标题（headlineMedium）、`UP 主 · 时长 · 段数 · 字数` 元信息、来源/完成状态胶囊、搜索条。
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

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineMedium,
            color = extra.textPrimary,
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
                StatusPill(text = sourceLabel(source), tone = sourceTone(source))
            }
            // 能渲染正文就说明这份转写已经生成完成；失败/缺失走的是另外的状态分支。
            StatusPill(text = "转写完成", tone = PillTone.SUCCESS) // TODO: 抽取到字符串资源
        }
        Spacer(Modifier.height(Space.md))
        SearchField(
            value = state.keyword,
            onValueChange = onKeywordChange,
            placeholder = "搜索转写内容",
            onClear = onClearSearch,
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

/** 搜索命中计数「第 N / M 处」+ 上/下跳转。 */
@Composable
private fun MatchNavigationRow(
    state: TranscriptUiState,
    onPrevMatch: () -> Unit,
    onNextMatch: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val count = state.matchIndices.size
    val label = when {
        count == 0 -> "没有匹配" // TODO: 抽取到字符串资源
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
        IconButton(onClick = onPrevMatch, enabled = count > 0) {
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowUp,
                contentDescription = "上一处匹配",
                tint = if (count > 0) extra.textPrimary else extra.textTertiary,
            )
        }
        IconButton(onClick = onNextMatch, enabled = count > 0) {
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowDown,
                contentDescription = "下一处匹配",
                tint = if (count > 0) extra.textPrimary else extra.textTertiary,
            )
        }
    }
}

/**
 * 单个段落块：段首标签 + 正文（可选中复制）。
 *
 * 段首标签规则：
 * - `SENTENCE_LEVEL` 且 `startTime != null` → `[mm:ss]`（textTertiary 小字号），可按 `onSeekToMs` 跳转；
 * - 其它（`CHUNK_LEVEL` / `UNKNOWN` / 缺 `startTime`）→ 只显示「第 N 段」，**绝不显示任何时间**。
 *   分块时间不是句级时间，写出来就是伪造精度。
 */
@Composable
private fun SegmentBlock(
    index: Int,
    segment: TranscriptSegment,
    highlight: String?,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    onSeekToMs: ((Long) -> Unit)?,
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
        Modifier.clickable(onClickLabel = "跳转到视频此处") { seekCallback(startMs) }
    } else {
        Modifier
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(clickModifier)
            .padding(vertical = 2.dp),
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
 * 底部轻量工具条：字号 A- / 百分比 / A+、行距三档、搜索按钮。
 *
 * 改动全部回调 ViewModel 写进 `PreferencesStore`（真实落盘），工具条只展示 state。
 * 用文字按钮而不是 IconButton：A- / A+ 与「1.5 / 1.65 / 1.8」直接可读，不用图标猜语义。
 */
@Composable
private fun BottomToolbar(
    fontScale: Float,
    lineHeightScale: Float,
    onFontScaleDelta: (Float) -> Unit,
    onLineHeightPreset: (Float) -> Unit,
    onSearchClick: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val expanded = rememberIsExpandedLayout()
    val toolbarPadding = adaptive.screenGutter
    val currentPreset = ReaderDisplay.nearestPreset(lineHeightScale)
    val canShrink = fontScale > ReaderDisplay.MIN_FONT_SCALE + 0.001f
    val canGrow = fontScale < ReaderDisplay.MAX_FONT_SCALE - 0.001f

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(adaptive.touchTarget)
            .padding(horizontal = toolbarPadding),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = adaptive.contentMaxWidth)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolbarTextButton(
                text = "A−",
                enabled = canShrink,
                onClick = { onFontScaleDelta(-ReaderDisplay.FONT_SCALE_STEP) },
            )
            Text(
                text = Math.round(fontScale * 100f).toString() + "%",
                style = MaterialTheme.typography.labelMedium,
                color = extra.textSecondary,
                modifier = Modifier.padding(horizontal = Space.xs),
            )
            ToolbarTextButton(
                text = "A+",
                enabled = canGrow,
                onClick = { onFontScaleDelta(ReaderDisplay.FONT_SCALE_STEP) },
            )
            Spacer(Modifier.width(Space.sm))
            Text(
                text = "行距", // TODO: 抽取到字符串资源
                style = MaterialTheme.typography.labelMedium,
                color = extra.textTertiary,
            )
            ReaderDisplay.LINE_HEIGHT_PRESETS.forEach { preset ->
                val selected = preset == currentPreset
                Text(
                    text = ReaderDisplay.labelForPreset(preset),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) MaterialTheme.colorScheme.primary else extra.textSecondary,
                    modifier = Modifier
                        .clickable { onLineHeightPreset(preset) }
                        .padding(horizontal = 6.dp, vertical = 10.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = onSearchClick,
                modifier = Modifier.size(adaptive.touchTarget),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Search,
                    contentDescription = "搜索转写内容",
                    tint = extra.textSecondary,
                    modifier = Modifier.size(adaptive.icon),
                )
            }
        }
    }
}

/** 工具条文字按钮：禁用时用 textTertiary，避免看起来还能点。 */
@Composable
private fun ToolbarTextButton(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = if (enabled) extra.textPrimary else extra.textTertiary,
        modifier = Modifier
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = Space.sm, vertical = 12.dp),
    )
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

/** 转写来源 → 胶囊文案（硬编码中文，TODO: 抽取到字符串资源）。 */
private fun sourceLabel(source: TranscriptSource): String = when (source) {
    TranscriptSource.BILIBILI_SUBTITLE -> "B站字幕"
    TranscriptSource.LOCAL_ASR -> "本地语音识别"
    TranscriptSource.CLOUD_ASR -> "云端语音识别"
}

/** 转写来源 → 胶囊色调：字幕是原生的（强调），本地识别中立，云端识别提示数据出过本机。 */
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
 * 通过系统分享面板发送纯文本（「导出」的实现方式）。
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
    val chooser = Intent.createChooser(sendIntent, "分享转写文本") // TODO: 抽取到字符串资源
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
