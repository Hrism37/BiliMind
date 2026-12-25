package com.bilimind.feature.summary

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.export.TranscriptDocumentExporter
import com.bilimind.core.common.model.SummaryDoc
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.repo.SummaryStage
import com.bilimind.core.ui.component.BiliAlertDialog
import com.bilimind.core.ui.component.BiliTopBar
import com.bilimind.core.ui.component.GroupedSurface
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.LinearProgress
import com.bilimind.core.ui.component.LoadingIndicator
import com.bilimind.core.ui.component.MarkdownText
import com.bilimind.core.ui.component.PageContent
import com.bilimind.core.ui.component.PrimaryButton
import com.bilimind.core.ui.component.SecondaryButton
import com.bilimind.core.ui.component.TextAction
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space
import com.bilimind.core.ui.theme.VariableCornerShape
import com.bilimind.feature.chat.ChatPanel
import com.bilimind.feature.chat.ChatViewModel
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AI 总结页的 Route：只负责订阅状态、按路由参数触发加载、把回调接到 ViewModel。
 *
 * 为什么拆 Route / Screen：`SummaryScreen` 只吃不可变 state + 回调，便于预览/单测与 UI 复用；
 * Route 才持有 ViewModel，符合本工程 `TranscriptRoute` 等页面的既有约定。
 *
 * 加载约定：传了非空 [bvid] 时由 Route 调 `loadExisting`（有已存总结直接展示，没有则保持空态）；
 * 调用方若已自行调用 `viewModel.generate(...)` 或 `loadExisting(...)`，不要同时传 [bvid]，
 * 否则进入页面会重新加载并覆盖已有状态。
 *
 * @param viewModel 总结页 ViewModel
 * @param onBack 返回上一页
 * @param onOpenChat 「继续对话」入口；为默认空实现时按钮点击无副作用（由调用方决定是否接入对话页）
 * @param modifier 作用于页面根布局
 * @param bvid 可选：要加载的视频 bvid
 * @param partId 可选：分 P 的 cid；`0L` 表示交给仓库取默认分 P
 * @param chatViewModel 可选：同一对话的 ViewModel；非空时「继续对话」在总结页内展开聊天面板
 *   （复用同一 bvid 的历史会话），为空时仍走 [onOpenChat] 兼容旧调用方
 * @param sessionId 可选：指定会话 id；`0L` 表示自动复用该视频已有会话
 */
@Composable
fun SummaryRoute(
    viewModel: SummaryViewModel,
    onBack: () -> Unit,
    onOpenChat: () -> Unit = {},
    onGoPrepare: () -> Unit = {},
    modifier: Modifier = Modifier,
    bvid: String? = null,
    partId: Long = 0L,
    chatViewModel: ChatViewModel? = null,
    sessionId: Long = 0L,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val videoTitle by viewModel.videoTitle.collectAsStateWithLifecycle()
    val reasoning by viewModel.streamingReasoning.collectAsStateWithLifecycle()
    val transcript by viewModel.transcript.collectAsStateWithLifecycle()

    // 只在 bvid/partId 真的变化时重新加载；页面重组不该把正在生成的总结冲掉。
    LaunchedEffect(bvid, partId) {
        if (!bvid.isNullOrBlank()) {
            viewModel.loadExisting(bvid, partId)
        }
    }

    // 只有拿到 ChatViewModel 才启用「页内展开聊天面板」；否则保留 onOpenChat 旧路径。
    val chatPanel: (@Composable (Modifier) -> Unit)? = if (chatViewModel != null) {
        val chatVm = chatViewModel
        val panel: @Composable (Modifier) -> Unit = { panelModifier ->
            ChatPanel(
                viewModel = chatVm,
                modifier = panelModifier,
                bvid = bvid,
                sessionId = sessionId,
                // 键盘 insets 由 SummaryScreen 根布局统一消费，聊天面板不要重复加 padding。
                applyImePadding = false,
            )
        }
        panel
    } else {
        null
    }

    SummaryScreen(
        state = state,
        onBack = onBack,
        // 空态的「生成总结」按钮：ViewModel 内部会复用最近输入，或按 bvid 从本地仓库补齐
        // 视频/转写再生成；两者都拿不到时会给出明确错误，不伪造进度。
        onGenerate = viewModel::regenerate,
        onRetry = viewModel::retry,
        onCancel = viewModel::cancel,
        onRegenerate = viewModel::regenerate,
        onOpenChat = onOpenChat,
        onGoPrepare = onGoPrepare,
        videoTitle = videoTitle,
        modifier = modifier,
        chatPanel = chatPanel,
        reasoning = reasoning,
        transcript = transcript,
    )
}

/**
 * AI 总结页的纯展示层（五态：空态 / 生成中 / 流式输出 / 已完成 / 失败）。
 *
 * 0.3 设计：顶栏只留返回、标题与当前状态最必要的操作；正文在分组卡片里用 `MarkdownText`
 * 渲染（core:ui 的轻量 Markdown 渲染），元信息压到 `bodySmall` + 三级文字色；
 * 章节来自 `parseSections(doc.sectionsJson)`，解析结果为空（JSON 为空/损坏/非数组）时
 * 回退为渲染 `doc.content`，任何情况下都不因 sectionsJson 坏掉而整页报错。
 *
 * 转写稿区块在所有状态都保留（Idle / Running / Streaming / Done / Failed）：导出 TXT / DOCX
 * 与查看全文由外层 [TranscriptActions] 提供，`.2.3` 修过的可用性不回退。
 *
 * @param state 当前五态之一
 * @param onBack 顶栏返回
 * @param onGenerate 空态「生成总结」按钮
 * @param onRetry 失败态重试
 * @param onCancel 生成中/流式输出时的「取消 / 停止」
 * @param onRegenerate 完成态顶栏「重新生成」（已由外层二次确认后触发）
 * @param onOpenChat 完成态底部「继续对话」入口
 * @param videoTitle 视频标题（`SummaryDoc` 不带标题，所以由外部传入）
 * @param modifier 根布局修饰符
 * @param chatPanel 可选：页内展开的聊天面板（由 SummaryRoute 用同一 ChatViewModel 构造）；
 *   非空时「继续对话」展开面板、自动加载历史，不跳转新页面；为空时走 [onOpenChat]
 */
@Composable
fun SummaryScreen(
    state: SummaryUiState,
    onBack: () -> Unit,
    onGenerate: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onRegenerate: () -> Unit,
    onOpenChat: () -> Unit = {},
    onGoPrepare: () -> Unit = {},
    videoTitle: String = "",
    modifier: Modifier = Modifier,
    chatPanel: (@Composable (Modifier) -> Unit)? = null,
    reasoning: String = "",
    transcript: Transcript? = null,
) {
    val context = LocalContext.current
    // 二次确认弹窗：重新生成会覆盖当前已保存的总结，属于不可逆操作，必须确认。
    var showRegenerateDialog by remember { mutableStateOf(false) }

    if (showRegenerateDialog) {
        BiliAlertDialog(
            title = "重新生成总结？",
            message = "会重新调用模型并覆盖当前总结，原来的内容无法恢复。",
            confirmLabel = "重新生成",
            onConfirm = {
                showRegenerateDialog = false
                onRegenerate()
            },
            onDismiss = { showRegenerateDialog = false },
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            // 总结页内展开聊天面板时，键盘弹起统一压缩整页（摘要 + 对话区），
            // 避免聊天面板自己再加一份 IME padding 后把列表挤没。
            .imePadding(),
    ) {
        BiliTopBar(
            title = "AI 总结",
            onBack = onBack,
            subtitle = videoTitle.takeIf { it.isNotBlank() },
            actions = {
                when (state) {
                    SummaryUiState.Idle -> Unit
                    is SummaryUiState.Running -> {
                        TextAction(text = "取消", onClick = onCancel)
                    }
                    is SummaryUiState.Streaming -> {
                        TextAction(text = "停止", onClick = onCancel)
                    }
                    is SummaryUiState.Done -> {
                        TextAction(
                            text = "复制",
                            onClick = { copySummaryToClipboard(context, state.doc.content) },
                        )
                        TextAction(
                            text = "重新生成",
                            onClick = { showRegenerateDialog = true },
                        )
                    }
                    is SummaryUiState.Failed -> Unit
                }
            },
        )

        // 顶栏下方占满剩余高度；各状态内部自己决定滚动方式。
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (state) {
                SummaryUiState.Idle -> {
                    SummaryIdleContent(
                        transcript = transcript,
                        videoTitle = videoTitle,
                        onGenerate = onGenerate,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                is SummaryUiState.Running -> {
                    RunningContent(
                        state = state,
                        reasoning = reasoning,
                        transcript = transcript,
                        videoTitle = videoTitle,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                is SummaryUiState.Streaming -> {
                    StreamingContent(
                        state = state,
                        reasoning = reasoning,
                        transcript = transcript,
                        videoTitle = videoTitle,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                is SummaryUiState.Done -> {
                    DoneContent(
                        doc = state.doc,
                        videoTitle = videoTitle,
                        onOpenChat = onOpenChat,
                        reasoning = reasoning,
                        transcript = transcript,
                        modifier = Modifier.fillMaxSize(),
                        chatPanel = chatPanel,
                    )
                }

                is SummaryUiState.Failed -> {
                    FailedContent(
                        state = state,
                        videoTitle = videoTitle,
                        transcript = transcript,
                        onGoPrepare = onGoPrepare,
                        onRetry = onRetry,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

/** 空态：一张卡片 + 主按钮；有转写稿时下方附转写稿导出区块。 */
@Composable
private fun SummaryIdleContent(
    transcript: Transcript?,
    videoTitle: String,
    onGenerate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    if (transcript == null) {
        Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            PageContent(maxWidth = 460.dp) {
                GroupedSurface(
                    modifier = Modifier.fillMaxWidth(),
                    padding = PaddingValues(adaptive.cardPadding),
                ) {
                    Text(
                        text = "还没有总结",
                        style = MaterialTheme.typography.titleMedium,
                        color = extra.textPrimary,
                    )
                    Spacer(Modifier.height(Space.lg))
                    PrimaryButton(text = "生成总结", onClick = onGenerate)
                }
            }
        }
    } else {
        Column(modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            PageContent {
                Spacer(Modifier.height(Space.xl))
                GroupedSurface(
                    modifier = Modifier.fillMaxWidth(),
                    padding = PaddingValues(adaptive.cardPadding),
                ) {
                    Text(
                        text = "还没有总结",
                        style = MaterialTheme.typography.titleMedium,
                        color = extra.textPrimary,
                    )
                    Spacer(Modifier.height(Space.lg))
                    PrimaryButton(text = "生成总结", onClick = onGenerate)
                }
                Spacer(Modifier.height(Space.lg))
                TranscriptActions(transcript = transcript, videoTitle = videoTitle)
                Spacer(Modifier.height(Space.xxl))
            }
        }
    }
}

/**
 * 生成中：进度卡片（阶段文案 + 真实进度条）+ 可选的思考过程与转写稿区块。
 * 百分比只在「分段总结」阶段展示——那是长视频耗时最长、最需要反馈的阶段；
 * 其它阶段很快过去，堆百分比反而制造焦虑。进度值来自引擎事件，不从 UI 侧造数。
 */
@Composable
private fun RunningContent(
    state: SummaryUiState.Running,
    modifier: Modifier = Modifier,
    reasoning: String = "",
    transcript: Transcript? = null,
    videoTitle: String = "",
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val fraction = state.fraction.coerceIn(0f, 1f)
    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        PageContent {
            Spacer(Modifier.height(Space.xl))
            GroupedSurface(
                modifier = Modifier.fillMaxWidth(),
                padding = PaddingValues(adaptive.cardPadding),
            ) {
                Text(
                    text = stageLabel(state.stage),
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
                if (state.stage == SummaryStage.CHUNK_SUMMARIZING) {
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        text = (fraction * 100).roundToInt().toString() + "%",
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textSecondary,
                    )
                }
                Spacer(Modifier.height(Space.lg))
                LinearProgress(progress = fraction)
            }
            if (reasoning.isNotEmpty()) {
                Spacer(Modifier.height(Space.md))
                ThinkingProcess(reasoning = reasoning, streaming = true)
            }
            if (transcript != null) {
                Spacer(Modifier.height(Space.md))
                TranscriptActions(transcript = transcript, videoTitle = videoTitle)
            }
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

/** 流式输出：轻量「生成中」提示 + 思考过程 + 已输出的总结正文卡片。 */
@Composable
private fun StreamingContent(
    state: SummaryUiState.Streaming,
    modifier: Modifier = Modifier,
    reasoning: String = "",
    transcript: Transcript? = null,
    videoTitle: String = "",
) {
    val adaptive = LocalAdaptiveSizes.current
    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        PageContent {
            Spacer(Modifier.height(Space.xl))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LoadingIndicator(size = 16.dp)
                Spacer(Modifier.width(Space.sm))
                Text(
                    text = "生成中",
                    style = MaterialTheme.typography.labelMedium,
                    color = LocalBiliMindExtra.current.textSecondary,
                )
            }
            if (reasoning.isNotEmpty()) {
                Spacer(Modifier.height(Space.md))
                ThinkingProcess(reasoning = reasoning, streaming = false)
            }
            Spacer(Modifier.height(Space.md))
            // 可选中复制：流式阶段用户可能想立刻摘一段；思考过程放在选区之外。
            SelectionContainer {
                GroupedSurface(
                    modifier = Modifier.fillMaxWidth(),
                    padding = PaddingValues(adaptive.cardPadding),
                ) {
                    MarkdownText(text = state.text)
                }
            }
            if (transcript != null) {
                Spacer(Modifier.height(Space.md))
                TranscriptActions(transcript = transcript, videoTitle = videoTitle)
            }
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

/** 失败态：缺转写给「开始转写并总结」主操作，其余错误给「重试」；有转写稿时保留导出区块。 */
@Composable
private fun FailedContent(
    state: SummaryUiState.Failed,
    videoTitle: String,
    transcript: Transcript?,
    onGoPrepare: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        PageContent {
            Spacer(Modifier.height(Space.xl))
            GroupedSurface(
                modifier = Modifier.fillMaxWidth(),
                padding = PaddingValues(adaptive.cardPadding),
            ) {
                if (state.error.detail == "missing_transcript") {
                    // 缺转写是「还没做前置步骤」，不是系统故障：给一个能直接开始的
                    // 主操作，而不是让用户对着「重试」猜该先去哪里。
                    Text(
                        text = "这条视频还没有转写稿",
                        style = MaterialTheme.typography.titleMedium,
                        color = extra.textPrimary,
                    )
                    Spacer(Modifier.height(Space.lg))
                    PrimaryButton(text = "开始转写并总结", onClick = onGoPrepare)
                    Spacer(Modifier.height(Space.xs))
                    TextAction(
                        text = "已手动转写，重新检查",
                        onClick = onRetry,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text(
                        text = "生成失败",
                        style = MaterialTheme.typography.titleMedium,
                        color = extra.textPrimary,
                    )
                    Spacer(Modifier.height(Space.sm))
                    Text(
                        text = state.error.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textSecondary,
                    )
                    Spacer(Modifier.height(Space.lg))
                    PrimaryButton(text = "重试", onClick = onRetry)
                }
            }
            if (transcript != null) {
                Spacer(Modifier.height(Space.md))
                TranscriptActions(transcript = transcript, videoTitle = videoTitle)
            }
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

/**
 * 思考过程块：思考中显示「正在思考…」+ 实时内容（次级文字色、可滚动、高度上限 220dp）；
 * 正文开始后收进可展开的「思考过程」区域。思考文本不参与总结正文、复制全文与落库。
 */
@Composable
private fun ThinkingProcess(
    reasoning: String,
    streaming: Boolean,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    var userExpanded by remember { mutableStateOf(false) }
    val expanded = streaming || userExpanded
    val reasoningScroll = rememberScrollState()
    LaunchedEffect(reasoning.length, streaming) {
        if (streaming) {
            // 等新文本完成布局后再贴底，避免总是差一行的滞后。
            withFrameNanos { }
            reasoningScroll.scrollTo(reasoningScroll.maxValue)
        }
    }
    val chevron = if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(VariableCornerShape(Radius.lg))
            .background(extra.surfaceMuted)
            .padding(horizontal = Space.md, vertical = Space.xs),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(enabled = !streaming) { userExpanded = !userExpanded }
                .padding(vertical = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (streaming) {
                LoadingIndicator(size = 16.dp)
                Spacer(Modifier.width(Space.sm))
            }
            Text(
                text = if (streaming) "正在思考…" else "思考过程",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = if (streaming) MaterialTheme.colorScheme.primary else extra.textSecondary,
                fontWeight = FontWeight.Medium,
            )
            if (!streaming) {
                Icon(
                    imageVector = chevron,
                    contentDescription = if (expanded) "收起思考过程" else "展开思考过程",
                    tint = extra.textTertiary,
                    modifier = Modifier.size(adaptive.icon),
                )
            }
        }
        if (expanded) {
            Text(
                text = reasoning,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .verticalScroll(reasoningScroll),
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
            )
        }
    }
}

/** 阶段文案映射。每个 `SummaryStage` 都必须有分支，新增枚举值时这里会编译报错提醒补文案。 */
private fun stageLabel(stage: SummaryStage): String = when (stage) {
    SummaryStage.ESTIMATING_TOKENS -> "正在估算文本长度"
    SummaryStage.CHUNK_SUMMARIZING -> "正在分段总结"
    SummaryStage.REDUCING -> "正在合并各段总结"
    SummaryStage.FINALIZING -> "正在生成最终结果"
}

/**
 * 完成态：文章式排版（标题 + 章节卡片），下方元信息、转写稿导出与「继续对话」。
 *
 * 聊天面板默认收起；展开后：
 * - 紧凑屏：摘要区与聊天区上下分栏（0.42 / 0.58），各自滚动、不嵌套；
 * - 宽屏（expanded）：左右两栏（左摘要、右聊天），宽度对半、各自滚动。
 *
 * @param doc 已落库/已生成的总结文档
 * @param videoTitle 视频标题；为空时退回通用标题
 * @param onOpenChat 「继续对话」回调
 * @param chatPanel 可选：页内聊天面板；非空时点击「继续对话」展开，不调用 [onOpenChat]
 */
@Composable
private fun DoneContent(
    doc: SummaryDoc,
    videoTitle: String,
    onOpenChat: () -> Unit,
    modifier: Modifier = Modifier,
    chatPanel: (@Composable (Modifier) -> Unit)? = null,
    reasoning: String = "",
    transcript: Transcript? = null,
) {
    val adaptive = LocalAdaptiveSizes.current
    val expandedLayout = adaptive.isExpandedLayout
    // 容错解析：sectionsJson 为空/非法/非数组都返回 emptyList，下面回退到 doc.content。
    // 用 remember 按 sectionsJson 记忆，重组时不重复解析。
    val sections = remember(doc.sectionsJson) { parseSections(doc.sectionsJson) }
    // 默认收起：不打扰「读总结」的主任务；点击「继续对话」后才组合聊天面板并触发历史加载。
    var chatExpanded by remember { mutableStateOf(false) }
    val summaryScrollState = rememberScrollState()
    val chatVisible = chatExpanded && chatPanel != null

    val article: @Composable () -> Unit = {
        SummaryArticle(
            doc = doc,
            sections = sections,
            videoTitle = videoTitle,
            reasoning = reasoning,
            transcript = transcript,
            chatVisible = chatVisible,
            onContinueChat = {
                if (chatPanel != null) {
                    chatExpanded = true
                } else {
                    // 兼容旧调用：没注入 ChatViewModel 时仍交给导航回调处理。
                    onOpenChat()
                }
            },
        )
    }

    if (expandedLayout && chatVisible && chatPanel != null) {
        Row(
            modifier = modifier
                .fillMaxSize()
                .padding(horizontal = adaptive.screenGutter, vertical = Space.md),
            horizontalArrangement = Arrangement.spacedBy(Space.xl),
        ) {
            // 左栏：摘要独立滚动，高度有界。
            Column(modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(summaryScrollState)) {
                article()
                Spacer(Modifier.height(Space.xxl))
            }
            // 右栏：聊天面板自带 LazyColumn，独立滚动，不与摘要滚动嵌套。
            Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                ChatInlineHeader(
                    onCollapse = { chatExpanded = false },
                    modifier = Modifier.padding(vertical = Space.xs),
                )
                chatPanel(Modifier.weight(1f).fillMaxWidth())
            }
        }
    } else {
        Column(modifier = modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .weight(if (chatVisible && chatPanel != null) 0.42f else 1f)
                    .fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(summaryScrollState)) {
                    PageContent {
                        Spacer(Modifier.height(Space.lg))
                        article()
                        Spacer(Modifier.height(Space.xxl))
                    }
                }
            }
            // 页内聊天面板：只在展开且由 Route 注入了 ChatViewModel 时组合（组合即触发 loadHistory）。
            if (chatVisible && chatPanel != null) {
                HairlineDivider()
                ChatInlineHeader(
                    onCollapse = { chatExpanded = false },
                    modifier = Modifier.padding(horizontal = adaptive.screenGutter, vertical = Space.xs),
                )
                chatPanel(Modifier.weight(0.58f).fillMaxWidth())
            }
        }
    }
}

/** 摘要正文：标题、思考过程、章节卡片、元信息、转写稿导出与「继续对话」。 */
@Composable
private fun SummaryArticle(
    doc: SummaryDoc,
    sections: List<SummarySection>,
    videoTitle: String,
    reasoning: String,
    transcript: Transcript?,
    chatVisible: Boolean,
    onContinueChat: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = videoTitle.ifBlank { "总结" },
            style = MaterialTheme.typography.headlineMedium,
            color = extra.textPrimary,
        )
        Spacer(Modifier.height(Space.lg))
        if (reasoning.isNotEmpty()) {
            ThinkingProcess(reasoning = reasoning, streaming = false)
            Spacer(Modifier.height(Space.lg))
        }
        // 思考过程不属于正文：选区只包住总结正文，避免被复制进总结。
        SelectionContainer {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(Space.md),
            ) {
                if (sections.isEmpty()) {
                    // sectionsJson 坏了也要能读：只展示原始正文，不让整页报错。
                    GroupedSurface(
                        modifier = Modifier.fillMaxWidth(),
                        padding = PaddingValues(adaptive.cardPadding),
                    ) {
                        MarkdownText(text = doc.content)
                    }
                } else {
                    sections.forEach { section ->
                        SectionBlock(section = section)
                    }
                }
            }
        }
        Spacer(Modifier.height(Space.lg))
        MetaLine(doc = doc)
        Spacer(Modifier.height(Space.md))
        TranscriptActions(transcript = transcript, videoTitle = videoTitle)
        if (!chatVisible) {
            Spacer(Modifier.height(Space.lg))
            PrimaryButton(text = "继续对话", onClick = onContinueChat)
        }
    }
}

/** 页内聊天面板的窄标题条：说明当前区域 + 收起按钮（触达 ≥48dp）。 */
@Composable
private fun ChatInlineHeader(
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "继续对话",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            color = LocalBiliMindExtra.current.textSecondary,
        )
        TextAction(text = "收起", onClick = onCollapse)
    }
}

/** 完成态转写稿区块（分组卡片）：查看全文 + 导出 TXT / DOCX（SAF CreateDocument）。 */
@Composable
private fun TranscriptActions(
    transcript: Transcript?,
    videoTitle: String,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showTranscript by remember { mutableStateOf(false) }
    val title = videoTitle.ifBlank { "视频转写" }

    fun handleExportResult(uri: Uri?, format: SummaryExportFormat) {
        if (uri == null) return
        val current = transcript ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                writeTranscriptDocument(context, uri, current, title, format)
            }
            Toast.makeText(context, if (ok) "已导出转写稿" else "导出失败，请重试", Toast.LENGTH_SHORT).show()
        }
    }

    val txtLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(TranscriptDocumentExporter.TXT_MIME),
    ) { uri -> handleExportResult(uri, SummaryExportFormat.TXT) }
    val docxLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(TranscriptDocumentExporter.DOCX_MIME),
    ) { uri -> handleExportResult(uri, SummaryExportFormat.DOCX) }

    fun requestExport(format: SummaryExportFormat) {
        val current = transcript ?: return
        val fileName = TranscriptDocumentExporter.fileName(title, current.videoId, format.extension)
        when (format) {
            SummaryExportFormat.TXT -> txtLauncher.launch(fileName)
            SummaryExportFormat.DOCX -> docxLauncher.launch(fileName)
        }
    }

    GroupedSurface(
        modifier = modifier.fillMaxWidth(),
        padding = PaddingValues(horizontal = adaptive.cardPadding, vertical = Space.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "转写稿",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
                fontWeight = FontWeight.SemiBold,
            )
            if (transcript != null) {
                TextAction(text = "查看全文", onClick = { showTranscript = true })
            }
        }
        if (transcript == null) {
            Text(
                text = "暂无转写稿",
                modifier = Modifier.padding(bottom = Space.sm),
                style = MaterialTheme.typography.bodySmall,
                color = extra.textTertiary,
            )
        } else {
            Spacer(Modifier.height(Space.sm))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = Space.sm),
                horizontalArrangement = Arrangement.spacedBy(Space.sm),
            ) {
                PrimaryButton(
                    text = "导出 TXT",
                    onClick = { requestExport(SummaryExportFormat.TXT) },
                    modifier = Modifier.weight(1f),
                )
                SecondaryButton(
                    text = "导出 DOCX",
                    onClick = { requestExport(SummaryExportFormat.DOCX) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (showTranscript) {
        val current = transcript ?: return
        TranscriptDialog(
            text = transcriptBody(current),
            onDismiss = { showTranscript = false },
            onExportTxt = { requestExport(SummaryExportFormat.TXT) },
            onExportDocx = { requestExport(SummaryExportFormat.DOCX) },
        )
    }
}

/** 转写稿全文弹窗：无阴影、surfaceContainerHigh、大圆角；内容可滚动并可选中复制。 */
@Composable
private fun TranscriptDialog(
    text: String,
    onDismiss: () -> Unit,
    onExportTxt: () -> Unit,
    onExportDocx: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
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
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .clip(VariableCornerShape(Radius.xxl))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(Space.xl),
            ) {
                Text(
                    text = "转写稿",
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
                Spacer(Modifier.height(Space.md))
                SelectionContainer {
                    Text(
                        text = text,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .verticalScroll(rememberScrollState()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textPrimary,
                    )
                }
                Spacer(Modifier.height(Space.md))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.sm),
                ) {
                    SecondaryButton(
                        text = "导出 TXT",
                        onClick = onExportTxt,
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryButton(
                        text = "导出 DOCX",
                        onClick = onExportDocx,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(Space.sm))
                PrimaryButton(text = "关闭", onClick = onDismiss)
            }
        }
    }
}

private enum class SummaryExportFormat(val extension: String) {
    TXT("txt"),
    DOCX("docx"),
}

/** 转写正文：按 orderIndex 稳定排序、每段一行（不含时间码，避免伪造成句级时间）。 */
private fun transcriptBody(transcript: Transcript): String =
    transcript.segments.sortedBy { it.orderIndex }.joinToString("\n") { it.text }

/** 把转写稿写入用户通过 SAF 选定的 Uri；失败返回 false，不抛给界面。 */
private fun writeTranscriptDocument(
    context: Context,
    uri: Uri,
    transcript: Transcript,
    videoTitle: String,
    format: SummaryExportFormat,
): Boolean {
    return try {
        val body = transcriptBody(transcript)
        val bytes = when (format) {
            SummaryExportFormat.TXT ->
                TranscriptDocumentExporter.toTxt(videoTitle.ifBlank { "视频转写" }, body).toByteArray(Charsets.UTF_8)
            SummaryExportFormat.DOCX ->
                TranscriptDocumentExporter.toDocx(videoTitle.ifBlank { "视频转写" }, body)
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
 * 单个章节块（分组卡片）：标题行可点击折叠/展开（默认展开），高亮行 ≥ listRowMinHeight。
 * 默认展开：章节内容正是总结的价值所在；折叠只用于长总结里快速跳过已读章节。
 */
@Composable
private fun SectionBlock(section: SummarySection, modifier: Modifier = Modifier) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    var expanded by remember(section.title, section.content) { mutableStateOf(true) }
    val chevron = if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown

    GroupedSurface(
        modifier = modifier.fillMaxWidth(),
        padding = PaddingValues(horizontal = adaptive.cardPadding),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = adaptive.listRowMinHeight)
                .clickable { expanded = !expanded }
                .padding(vertical = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = section.title.ifBlank { "总结" },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
                fontWeight = FontWeight.SemiBold,
            )
            Icon(
                imageVector = chevron,
                contentDescription = if (expanded) "收起章节" else "展开章节",
                tint = extra.textTertiary,
                modifier = Modifier.size(adaptive.icon),
            )
        }
        if (expanded && section.content.isNotBlank()) {
            Column(modifier = Modifier.padding(bottom = Space.md)) {
                MarkdownText(text = section.content)
            }
        }
    }
}

/**
 * 低权重的元信息行：模型、提示词版本、转写来源。
 * 为什么压到 `bodySmall` + 三级文字色：这些是排查/溯源信息，不该和正文抢注意力。
 */
@Composable
private fun MetaLine(doc: SummaryDoc, modifier: Modifier = Modifier) {
    val extra = LocalBiliMindExtra.current
    val parts = buildList {
        if (doc.modelLabel.isNotBlank()) add("模型 " + doc.modelLabel)
        if (doc.promptVersion.isNotBlank()) add("提示词 " + doc.promptVersion)
        add(transcriptSourceLabel(doc.transcriptSource))
    }
    Text(
        text = parts.joinToString(" · "),
        modifier = modifier.fillMaxWidth(),
        style = MaterialTheme.typography.bodySmall,
        color = extra.textTertiary,
    )
}

/** 转写来源的中文说明。用 `when` 穷尽分支：新增来源枚举值时必须补中文文案。 */
private fun transcriptSourceLabel(source: TranscriptSource): String = when (source) {
    TranscriptSource.BILIBILI_SUBTITLE -> "来自B站字幕"
    TranscriptSource.LOCAL_ASR -> "本地语音识别"
    TranscriptSource.CLOUD_ASR -> "云端语音识别"
}

/** 复制总结全文到系统剪贴板；剪贴板服务不可用时给出可见反馈而不是静默失败。 */
private fun copySummaryToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    if (manager == null) {
        Toast.makeText(context, "复制失败：剪贴板不可用", Toast.LENGTH_SHORT).show()
        return
    }
    manager.setPrimaryClip(ClipData.newPlainText("AI 总结", text))
    Toast.makeText(context, "已复制总结全文", Toast.LENGTH_SHORT).show()
}
