package com.bilimind.feature.summary

import com.bilimind.core.ui.theme.VariableCornerShape
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.model.SummaryDoc
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.repo.SummaryStage
import com.bilimind.core.ui.component.EmptyState
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.MarkdownText
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.TopBar
import com.bilimind.feature.chat.ChatPanel
import com.bilimind.feature.chat.ChatViewModel
import com.bilimind.core.ui.theme.IconSize
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space
import kotlin.math.roundToInt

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
    )
}

/**
 * AI 总结页的纯展示层（五态：空态 / 生成中 / 流式输出 / 已完成 / 失败）。
 *
 * 排版决策：**不用聊天气泡**。完成态是文章式布局——视频标题用 `headlineMedium`，
 * 正文走 `ReadingColumn` + `MarkdownText`（core:ui 的轻量 Markdown 渲染），元信息压到 `bodySmall` + 三级文字色；
 * 章节来自 `parseSections(doc.sectionsJson)`，解析结果为空（JSON 为空/损坏/非数组）时
 * 回退为渲染 `doc.content`，任何情况下都不因 sectionsJson 坏掉而整页报错。
 * 为什么不用气泡：总结是长文阅读任务，气泡会把长段落切碎并浪费左右留白；文章式排版更适合回看。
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
) {
    val extra = LocalBiliMindExtra.current
    val context = LocalContext.current
    // 二次确认弹窗：重新生成会覆盖当前已保存的总结，属于不可逆操作，必须确认。
    var showRegenerateDialog by remember { mutableStateOf(false) }

    if (showRegenerateDialog) {
        AlertDialog(
            onDismissRequest = { showRegenerateDialog = false },
            title = {
                Text(
                    text = "重新生成总结？",
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
            },
            text = {
                Text(
                    text = "会重新调用模型并覆盖当前总结，原来的内容无法恢复。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRegenerateDialog = false
                        onRegenerate()
                    },
                ) {
                    Text(
                        text = "重新生成",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showRegenerateDialog = false }) {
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
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            // 总结页内展开聊天面板时，键盘弹起统一压缩整页（摘要 + 对话区），
            // 避免聊天面板自己再加一份 IME padding 后把列表挤没。
            .imePadding(),
    ) {
        TopBar(
            title = "AI 总结",
            onBack = onBack,
            subtitle = videoTitle.takeIf { it.isNotBlank() },
            actions = {
                when (state) {
                    SummaryUiState.Idle -> Unit
                    is SummaryUiState.Running -> {
                        TextButton(onClick = onCancel) {
                            Text(
                                text = "取消",
                                style = MaterialTheme.typography.labelLarge,
                                color = extra.textSecondary,
                            )
                        }
                    }
                    is SummaryUiState.Streaming -> {
                        TextButton(onClick = onCancel) {
                            Text(
                                text = "停止",
                                style = MaterialTheme.typography.labelLarge,
                                color = extra.textSecondary,
                            )
                        }
                    }
                    is SummaryUiState.Done -> {
                        TextButton(onClick = { copySummaryToClipboard(context, state.doc.content) }) {
                            Text(
                                text = "复制全文",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        TextButton(onClick = { showRegenerateDialog = true }) {
                            Text(
                                text = "重新生成",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    is SummaryUiState.Failed -> Unit
                }
            },
        )

        // 顶栏下方占满剩余高度；各状态内部自己决定滚动方式。
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (state) {
                SummaryUiState.Idle -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        EmptyState(
                            title = "还没有总结",
                            body = null,
                            actionLabel = "生成总结",
                            onAction = onGenerate,
                        )
                    }
                }

                is SummaryUiState.Running -> {
                    RunningContent(state = state, modifier = Modifier.fillMaxSize())
                }

                is SummaryUiState.Streaming -> {
                    // 可选中复制：流式阶段用户可能想立刻摘一段。
                    SelectionContainer {
                        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            ReadingColumn(modifier = Modifier.padding(vertical = Space.xl)) {
                                MarkdownText(text = state.text)
                            }
                        }
                    }
                }

                is SummaryUiState.Done -> {
                    DoneContent(
                        doc = state.doc,
                        videoTitle = videoTitle,
                        onOpenChat = onOpenChat,
                        modifier = Modifier.fillMaxSize(),
                        chatPanel = chatPanel,
                    )
                }

                is SummaryUiState.Failed -> {
                    Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        ReadingColumn(modifier = Modifier.padding(vertical = Space.xl)) {
                            if (state.error.detail == "missing_transcript") {
                                // 缺转写是「还没做前置步骤」，不是系统故障：给一个能直接开始的
                                // 主操作，而不是让用户对着「重试」猜该先去哪里。
                                EmptyState(
                                    title = "这条视频还没有转写稿",
                                    body = null,
                                    actionLabel = "开始转写并总结",
                                    onAction = onGoPrepare,
                                )
                                TextButton(onClick = onRetry) {
                                    Text(
                                        text = "已手动转写，重新检查",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = extra.textSecondary,
                                    )
                                }
                            } else {
                                ErrorCallout(error = state.error, onRetry = onRetry)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 生成中：一句中文阶段文案 + 真实进度条。
 * 百分比只在「分段总结」阶段展示——那是长视频耗时最长、最需要反馈的阶段；
 * 其它阶段很快过去，堆百分比反而制造焦虑。进度值来自引擎事件，不从 UI 侧造数。
 */
@Composable
private fun RunningContent(state: SummaryUiState.Running, modifier: Modifier = Modifier) {
    val extra = LocalBiliMindExtra.current
    val fraction = state.fraction.coerceIn(0f, 1f)
    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        ReadingColumn(modifier = Modifier.padding(vertical = Space.xxl)) {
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
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(VariableCornerShape(Radius.pill)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = extra.hairline,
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
 * 完成态：文章式排版。外层 `SelectionContainer` 让正文可自由选中复制。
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
) {
    val extra = LocalBiliMindExtra.current
    // 容错解析：sectionsJson 为空/非法/非数组都返回 emptyList，下面回退到 doc.content。
    // 用 remember 按 sectionsJson 记忆，重组时不重复解析。
    val sections = remember(doc.sectionsJson) { parseSections(doc.sectionsJson) }
    // 默认收起：不打扰「读总结」的主任务；点击「继续对话」后才组合聊天面板并触发历史加载。
    var chatExpanded by remember { mutableStateOf(false) }
    val summaryScrollState = rememberScrollState()

    // 禁止嵌套滚动：外层不用 verticalScroll 包住 LazyColumn，而是「摘要区 Box(weight) 内自己滚动
    // + 聊天面板 Box(weight) 内自己的 LazyColumn」并列，各自有界高度，展开后两者都能滚动。
    Column(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .weight(if (chatExpanded && chatPanel != null) 0.42f else 1f)
                .fillMaxWidth(),
        ) {
            SelectionContainer {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(summaryScrollState)) {
                    ReadingColumn(modifier = Modifier.padding(top = Space.xl, bottom = Space.xxl)) {
                        Text(
                            text = videoTitle.ifBlank { "总结" },
                            style = MaterialTheme.typography.headlineMedium,
                            color = extra.textPrimary,
                        )
                        Spacer(Modifier.height(Space.lg))
                        HairlineDivider()
                        Spacer(Modifier.height(Space.xl))

                        if (sections.isEmpty()) {
                            // sectionsJson 坏了也要能读：只展示原始正文，不让整页报错。
                            MarkdownText(text = doc.content)
                        } else {
                            sections.forEachIndexed { index, section ->
                                if (index > 0) Spacer(Modifier.height(Space.xl))
                                SectionBlock(section = section)
                            }
                        }

                        Spacer(Modifier.height(Space.xxl))
                        HairlineDivider()
                        Spacer(Modifier.height(Space.md))
                        MetaLine(doc = doc)
                        Spacer(Modifier.height(Space.lg))
                        if (!(chatExpanded && chatPanel != null)) {
                            TextButton(
                                onClick = {
                                    if (chatPanel != null) {
                                        chatExpanded = true
                                    } else {
                                        // 兼容旧调用：没注入 ChatViewModel 时仍交给导航回调处理。
                                        onOpenChat()
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 0.dp, vertical = Space.xs),
                            ) {
                                Text(
                                    text = "继续对话",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 页内聊天面板：只在展开且由 Route 注入了 ChatViewModel 时组合（组合即触发 loadHistory）。
        if (chatExpanded && chatPanel != null) {
            HairlineDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.lg, vertical = Space.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "接着总结继续问",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = extra.textSecondary,
                )
                TextButton(
                    onClick = { chatExpanded = false },
                    contentPadding = PaddingValues(horizontal = Space.sm, vertical = Space.xs),
                ) {
                    Text(
                        text = "收起对话",
                        style = MaterialTheme.typography.labelMedium,
                        color = extra.textSecondary,
                    )
                }
            }
            chatPanel(Modifier.weight(0.58f).fillMaxWidth())
        }
    }
}

/**
 * 单个章节块：标题行可点击折叠/展开（默认展开）。
 * 为什么默认展开：章节内容正是总结的价值所在，默认折叠会让 Done 页看起来空荡；
 * 折叠只用于长总结里快速跳过已读章节。
 */
@Composable
private fun SectionBlock(section: SummarySection, modifier: Modifier = Modifier) {
    val extra = LocalBiliMindExtra.current
    var expanded by remember(section.title, section.content) { mutableStateOf(true) }
    val chevron = if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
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
                modifier = Modifier.size(IconSize.md),
            )
        }
        if (expanded) {
            Spacer(Modifier.height(Space.xs))
            if (section.content.isNotBlank()) {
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
