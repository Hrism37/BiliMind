package com.bilimind.feature.chat

import com.bilimind.core.ui.theme.VariableCornerShape
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.RetrievedSegment
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.MarkdownText
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.SectionLabel
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.theme.Layout
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/** 空态展示的示例问题（TODO: 后续抽到字符串资源；先固定 4 条覆盖「梗概/要点/结论/追问」常见意图）。 */
private val SAMPLE_QUESTIONS = listOf(
    "这个视频主要讲了什么？",
    "帮我整理视频里的关键要点",
    "视频里有哪些值得注意的结论？",
    "有哪些地方我可能没听懂？",
)

/** 引用片段摘要的最大字符数：引用块只是「线索」，完整内容留在转写/正文里，避免喧宾夺主。 */
private const val CITATION_SNIPPET_MAX_CHARS = 80

/** 折叠引用文本中的连续空白（换行/制表）为单个空格，便于单行展示。 */
private val WHITESPACE_REGEX = Regex("\\s+")

/**
 * AI 对话页的 Route：订阅 `uiState`、按路由参数触发历史加载、把回调接到 ViewModel。
 *
 * 加载约定：传了非空 [bvid] 时由 Route 调 `loadHistory(bvid, sessionId)`；
 * `sessionId = 0L` 表示自动复用该视频已有会话（`ChatRepository.sessionFor`），
 * 没有会话则保持空态，等首次发送时由 ViewModel 的 `ensureSession` 创建。
 * 同一 `(bvid, sessionId)` 重复触发不会重置状态（ViewModel 内部幂等），
 * 所以调用方不必担心重组把正在生成的回答冲掉。
 *
 * @param viewModel 对话页 ViewModel
 * @param onBack 返回上一页
 * @param onSeekToMs 点击带可信时间戳的引用片段时定位播放（毫秒）；`null` 表示不支持定位，时间标签仍会展示但不可点
 * @param modifier 作用于页面根布局
 * @param bvid 可选：视频 bvid
 * @param sessionId 可选：指定会话 id；`0L` 表示自动取已有会话
 * @param videoTitle 可选：顶栏标题兜底（ViewModel 从本地视频库取不到标题时使用）
 */
@Composable
fun ChatRoute(
    viewModel: ChatViewModel,
    onBack: () -> Unit,
    onSeekToMs: ((Long) -> Unit)? = null,
    modifier: Modifier = Modifier,
    bvid: String? = null,
    sessionId: Long = 0L,
    videoTitle: String? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(bvid, sessionId) {
        if (!bvid.isNullOrBlank()) {
            viewModel.loadHistory(bvid, sessionId)
        }
    }

    // 标题兜底：state.videoTitle（本地视频库）→ 路由参数 videoTitle → ChatScreen 内再回退为「AI 对话」。
    val fallbackTitle = videoTitle?.trim().orEmpty()
    val displayState = if (state.videoTitle.isBlank() && fallbackTitle.isNotEmpty()) {
        state.copy(videoTitle = fallbackTitle)
    } else {
        state
    }

    ChatScreen(
        state = displayState,
        onBack = onBack,
        onInputChange = viewModel::onInputChange,
        onSend = viewModel::send,
        onStop = viewModel::stop,
        onRegenerate = viewModel::regenerate,
        onClearConfirm = viewModel::clearSession,
        onSeekToMs = onSeekToMs,
        modifier = modifier,
    )
}

/**
 * 可内嵌的对话面板：订阅同一个 [ChatViewModel]、按 (bvid, sessionId) 加载历史，
 * 只渲染「消息列表 + 错误条 + 输入栏」，不带头部 TopBar。
 *
 * 给「AI 总结页内继续对话」复用：与 [ChatRoute] 共用同一个 ViewModel/Repository 会话
 * （同一 bvid、sessionId = 0L 自动复用已有会话），因此历史和后续问答是连续的。
 *
 * @param viewModel 对话 ViewModel（由调用方按 ChatViewModelFactory 创建并持有）
 * @param modifier 作用于面板根布局；需要由父布局给出有界高度（如 `Modifier.weight(1f)`）
 * @param bvid 可选：视频 bvid，非空时触发 `loadHistory`
 * @param sessionId 可选：指定会话 id；`0L` 表示自动取已有会话
 * @param onSeekToMs 点击带可信时间戳的引用片段时定位播放（毫秒）
 * @param applyImePadding 是否在面板内部处理 IME insets；嵌在已统一处理 IME 的页面里时传 false
 */
@Composable
fun ChatPanel(
    viewModel: ChatViewModel,
    modifier: Modifier = Modifier,
    bvid: String? = null,
    sessionId: Long = 0L,
    onSeekToMs: ((Long) -> Unit)? = null,
    applyImePadding: Boolean = true,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(bvid, sessionId) {
        if (!bvid.isNullOrBlank()) {
            viewModel.loadHistory(bvid, sessionId)
        }
    }

    ChatBody(
        state = state,
        onInputChange = viewModel::onInputChange,
        onSend = viewModel::send,
        onStop = viewModel::stop,
        onRegenerate = viewModel::regenerate,
        onSeekToMs = onSeekToMs,
        modifier = modifier,
        applyImePadding = applyImePadding,
    )
}

/**
 * AI 对话页的纯展示层（吃不可变 [ChatUiState] + 回调）。
 *
 * 排版决策：**不用大气泡**。
 * - 用户消息靠右、`surfaceVariant` 浅色小圆角底，只做「谁在说」的区分；
 * - AI 消息左对齐走 `MarkdownText` 正文排版（`textPrimary`），支持标题/粗体/斜体/列表/代码块/
 *   引用/链接/分隔线，像读一段答案而不是聊天气泡，并包 `SelectionContainer` 支持长按复制；
 * - 引用片段放在回答上方，用 2dp 左竖线（`hairline`）的轻量引用块，每条 `[mm:ss] 摘要`；
 *   **时间标签只在时间戳可信且存在时出现**（`TimestampLabel.labelFor` 返回 null 就只显示文本），
 *   这是防伪造时间戳的展示闸口之一。
 * - 底部固定输入区，根布局 `imePadding()` 跟随键盘；生成中发送按钮变「停止」。
 * - 空态给出 4 个示例问题，点击直接提问。
 * - 顶栏标题为视频标题，空则「AI 对话」；右侧「清空」经二次确认弹窗后回调 [onClearConfirm]。
 *
 * @param state 当前 UI 状态
 * @param onBack 返回
 * @param onInputChange 输入框文本变化
 * @param onSend 发送问题；入参是当前输入文本（ViewModel 会 trim、校验模型配置成功后清空 `state.input`）
 * @param onStop 停止生成（取消当前请求，保留用户消息）
 * @param onRegenerate 重新生成最后一条回答（仅最后一条 AI 消息显示该操作）
 * @param onClearConfirm 清空当前会话（已通过二次确认）
 * @param onSeekToMs 点击带可信时间戳的引用片段时定位播放（毫秒）
 * @param modifier 作用于根布局
 */
@Composable
fun ChatScreen(
    state: ChatUiState,
    onBack: () -> Unit,
    onInputChange: (String) -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onRegenerate: () -> Unit,
    onClearConfirm: () -> Unit,
    onSeekToMs: ((Long) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current

    // 清空会话的二次确认：清空会删除已持久化的全部消息，属于不可逆操作。
    var showClearDialog by remember { mutableStateOf(false) }
    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = {
                Text(
                    text = "清空会话？",
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                )
            },
            text = {
                Text(
                    text = "当前对话的全部消息会被删除，且无法恢复。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textSecondary,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        onClearConfirm()
                    },
                ) {
                    Text(
                        text = "清空",
                        style = MaterialTheme.typography.labelLarge,
                        color = extra.danger,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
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
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(
            title = state.videoTitle.ifBlank { "AI 对话" },
            onBack = onBack,
            actions = {
                // 没有消息（且没在生成）时清空没有意义，不展示入口。
                if (state.messages.isNotEmpty() || state.isGenerating) {
                    TextButton(onClick = { showClearDialog = true }) {
                        Text(
                            text = "清空",
                            style = MaterialTheme.typography.labelLarge,
                            color = extra.textSecondary,
                        )
                    }
                }
            },
        )

        // 消息区 + 错误条 + 输入栏：抽成 ChatBody，供对话页与总结页内嵌面板复用。
        ChatBody(
            state = state,
            onInputChange = onInputChange,
            onSend = onSend,
            onStop = onStop,
            onRegenerate = onRegenerate,
            onSeekToMs = onSeekToMs,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

/**
 * 对话展示主体（纯展示 + 回调）：消息列表 / 空态 / 错误条 / 输入栏，不包含顶栏。
 *
 * 根布局 `imePadding()` 跟随键盘，父布局需给出有界高度（如 `weight(1f)` 或固定高度）。
 * 用于 [ChatScreen] 与 [ChatPanel]，也便于单独嵌入其它页面（如总结页内继续对话）。
 *
 * @param state 当前 UI 状态
 * @param onInputChange 输入框文本变化
 * @param onSend 发送问题；入参是当前输入文本
 * @param onStop 停止生成
 * @param onRegenerate 重新生成最后一条回答
 * @param onSeekToMs 点击带可信时间戳的引用片段时定位播放（毫秒）
 * @param modifier 作用于根布局
 * @param applyImePadding 是否在根布局处理 IME insets（独立使用为 true；嵌入已处理 IME 的页面为 false）
 */
@Composable
fun ChatBody(
    state: ChatUiState,
    onInputChange: (String) -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onRegenerate: () -> Unit,
    onSeekToMs: ((Long) -> Unit)? = null,
    modifier: Modifier = Modifier,
    applyImePadding: Boolean = true,
) {
    val extra = LocalBiliMindExtra.current
    val context = LocalContext.current
    val listState = rememberLazyListState()

    // 自动跟随到底部：消息条数变化（新问题/新回答占位）或最后一条正文增长（流式逐字）时触发。
    // scrollToItem 会被列表夹到最大可滚动距离，所以短内容时不会把页面顶上去，长回答时看到最新一行。
    val lastMessage = state.messages.lastOrNull()
    val lastLength = (lastMessage?.content?.length ?: 0) + (lastMessage?.reasoning?.length ?: 0)
    LaunchedEffect(state.messages.size, lastLength) {
        if (state.messages.isNotEmpty()) {
            listState.scrollToItem(state.messages.lastIndex)
        }
    }

    // 仅最后一条 AI 回答允许「重新生成」（ViewModel 的 regenerate 基于最后一条用户问题重问）。
    val lastAssistantId = state.messages.lastOrNull { it.role == ChatRole.ASSISTANT }?.id

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            // 键盘适配：IME 弹起时压缩消息区，输入区始终贴在键盘上方。
            .then(if (applyImePadding) Modifier.imePadding() else Modifier),
    ) {
        // 消息区占满剩余高度：空态居中提示，有消息时 LazyColumn（key = 消息 id，流式更新不重建列表）。
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (state.messages.isEmpty()) {
                ChatEmptyState(
                    onAsk = { question -> onSend(question) },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = Space.lg, bottom = Space.lg),
                    verticalArrangement = Arrangement.spacedBy(Space.lg),
                ) {
                    items(items = state.messages, key = { it.id }) { message ->
                        val isStreamingPlaceholder = state.isGenerating &&
                            message.role == ChatRole.ASSISTANT &&
                            message.id == lastMessage?.id &&
                            message.content.isEmpty()
                        ChatMessageItem(
                            message = message,
                            isStreamingPlaceholder = isStreamingPlaceholder,
                            canRegenerate = !state.isGenerating &&
                                message.role == ChatRole.ASSISTANT &&
                                message.id == lastAssistantId,
                            onCopy = {
                                copyToClipboard(
                                    context = context,
                                    text = message.content,
                                    successMessage = "已复制回答",
                                )
                            },
                            onRegenerate = onRegenerate,
                            onSeekToMs = onSeekToMs,
                        )
                    }
                }
            }
        }

        // 错误条放在输入区上方（不遮挡消息，也不替换已有对话内容）。
        // 仅当最后一个消息是用户消息（即本次回答失败/未产出）时提供「重试」，重试复用 regenerate。
        state.error?.let { error ->
            val canRetry = !state.isGenerating && state.messages.lastOrNull()?.role == ChatRole.USER
            ReadingColumn(modifier = Modifier.padding(vertical = Space.sm)) {
                ErrorCallout(
                    error = error,
                    onRetry = if (canRetry) onRegenerate else null,
                )
            }
        }

        HairlineDivider()
        ChatInputBar(
            input = state.input,
            isGenerating = state.isGenerating,
            onInputChange = onInputChange,
            onSend = { onSend(state.input) },
            onStop = onStop,
        )
    }
}

/**
 * 空态：一行标题 + 说明 + 4 个示例问题（点击直接提问，不需要先填输入框）。
 * 外层可滚动，防止小屏 + 大字体时示例问题被裁掉。
 */
@Composable
private fun ChatEmptyState(
    onAsk: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val gutter = if (rememberIsExpandedLayout()) Layout.tabletGutter else Layout.phoneGutter
    Box(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = Layout.maxDialogueWidth)
                .fillMaxWidth()
                .padding(horizontal = gutter, vertical = Space.xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "对着视频提问",
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
                textAlign = TextAlign.Center,
            )
            SectionLabel(
                text = "可以这样问",
                modifier = Modifier.fillMaxWidth().padding(top = Space.xl, bottom = Space.xs),
            )
            SAMPLE_QUESTIONS.forEach { question ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Space.xs)
                        .clip(VariableCornerShape(Radius.md))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(1.dp, extra.hairline, VariableCornerShape(Radius.md))
                        .clickable { onAsk(question) }
                        .padding(horizontal = Space.lg, vertical = Space.md),
                ) {
                    Text(
                        text = question,
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textPrimary,
                    )
                }
            }
        }
    }
}

/**
 * 单条消息。
 * - 用户：右对齐、`surfaceVariant` 浅色小圆角底（没有头像/气泡尾巴，只做发言方区分）。
 * - AI：左对齐文章式正文（`MarkdownText` + `SelectionContainer`），上方引用块，下方「复制 / 重新生成」。
 * - SYSTEM：低权重小字（一般不会出现在对话列表，兜底展示）。
 */
@Composable
private fun ChatMessageItem(
    message: ChatUiMessage,
    isStreamingPlaceholder: Boolean,
    canRegenerate: Boolean,
    onCopy: () -> Unit,
    onRegenerate: () -> Unit,
    onSeekToMs: ((Long) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    ReadingColumn(modifier = modifier) {
        when (message.role) {
            ChatRole.USER -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Box(
                        modifier = Modifier
                            .widthIn(max = 320.dp)
                            .background(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = VariableCornerShape(Radius.md),
                            )
                            .padding(horizontal = Space.md, vertical = Space.sm),
                    ) {
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodyMedium,
                            color = extra.textPrimary,
                        )
                    }
                }
            }

            ChatRole.ASSISTANT -> {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // 引用块在正文上方：先给「依据」，再读回答。
                    if (message.citations.isNotEmpty()) {
                        CitationBlock(
                            citations = message.citations,
                            onSeekToMs = onSeekToMs,
                            modifier = Modifier.padding(bottom = Space.sm),
                        )
                    }
                    if (message.reasoning.isNotEmpty()) {
                        ThinkingBlock(
                            reasoning = message.reasoning,
                            isStreaming = isStreamingPlaceholder,
                            modifier = Modifier.padding(bottom = if (message.content.isNotEmpty()) Space.sm else 0.dp),
                        )
                    }
                    if (message.content.isNotEmpty()) {
                        // AI 输出是 Markdown：标题/粗体/斜体/列表/代码块/引用/链接等交给 MarkdownText。
                        // 包 SelectionContainer，长按可选中复制正文。
                        SelectionContainer {
                            MarkdownText(
                                text = message.content,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (isStreamingPlaceholder && message.reasoning.isEmpty()) {
                        // 刚按下发送、还没收到第一个字：给一个低权重占位，避免一片空白像卡住。
                        Text(
                            text = "正在思考…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = extra.textTertiary,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = Space.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = onCopy,
                            enabled = message.content.isNotBlank(),
                            contentPadding = PaddingValues(horizontal = Space.sm, vertical = Space.xs),
                        ) {
                            Text(
                                text = "复制",
                                style = MaterialTheme.typography.labelMedium,
                                color = extra.textSecondary,
                            )
                        }
                        if (canRegenerate) {
                            TextButton(
                                onClick = onRegenerate,
                                contentPadding = PaddingValues(horizontal = Space.sm, vertical = Space.xs),
                            ) {
                                Text(
                                    text = "重新生成",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }

            ChatRole.SYSTEM -> {
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textTertiary,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * 思考过程块：思考中显示「正在思考…」+ 实时内容（次级文字色、可滚动、最多 220dp）；
 * 正文开始后自动收起为「思考过程」标题，可展开回看。思考文本不属于正文，不参与复制。
 */
@Composable
private fun ThinkingBlock(
    reasoning: String,
    isStreaming: Boolean,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    var userExpanded by remember { mutableStateOf(false) }
    val expanded = isStreaming || userExpanded
    val reasoningScroll = rememberScrollState()
    LaunchedEffect(reasoning.length, isStreaming) {
        if (isStreaming) {
            // 等新文本完成布局后再贴底，避免总是差一行的滞后。
            withFrameNanos { }
            reasoningScroll.scrollTo(reasoningScroll.maxValue)
        }
    }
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
                .clickable(enabled = !isStreaming) { userExpanded = !userExpanded }
                .padding(vertical = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (isStreaming) "正在思考…" else "思考过程",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = if (isStreaming) MaterialTheme.colorScheme.primary else extra.textSecondary,
                fontWeight = FontWeight.Medium,
            )
            if (!isStreaming) {
                Text(
                    text = if (expanded) "收起" else "展开",
                    style = MaterialTheme.typography.labelMedium,
                    color = extra.textTertiary,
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

/**
 * 引用片段块：左侧 2dp 竖线（`hairline`）+ 每条 `[mm:ss] 摘要`。
 *
 * **防伪造时间戳的关键闸口**：时间标签与点击定位都只认 [labelFor] 的结果——
 * `timestampType == UNKNOWN` 或 `startTime == null` 时 `labelFor` 返回 null，
 * 这里就不显示任何时间文本，也不可点击定位；即使 `startTime` 有值，只有
 * `timestampType` 可信才会展示。`RetrievedSegment.text` 是引用原文，截断成一行摘要。
 */
@Composable
private fun CitationBlock(
    citations: List<RetrievedSegment>,
    onSeekToMs: ((Long) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    Column(modifier = modifier.fillMaxWidth()) {
        SectionLabel(
            text = "引用片段",
            modifier = Modifier.padding(bottom = Space.xs),
        )
        // height(IntrinsicSize.Min) 让左侧竖线填满整个引用块的高度（不依赖固定高度）。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
        ) {
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .fillMaxHeight()
                    .background(extra.hairline),
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = Space.sm),
            ) {
                citations.forEachIndexed { index, segment ->
                    CitationRow(
                        segment = segment,
                        onSeekToMs = onSeekToMs,
                        modifier = Modifier.padding(vertical = if (index == 0) 0.dp else Space.xs),
                    )
                }
            }
        }
    }
}

/**
 * 单条引用：`[mm:ss] 摘录`。时间不可信时不显示时间；有可信时间且回调存在时可点击定位。
 */
@Composable
private fun CitationRow(
    segment: RetrievedSegment,
    onSeekToMs: ((Long) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    // 时间标签来自 labelFor：它是唯一判断「时间是否可信」的地方，这里不自行读取 startTime 展示。
    val clockLabel = labelFor(segment)
    val seekStartMs = if (clockLabel != null) segment.startTime else null
    val seekAction: (() -> Unit)? = if (seekStartMs != null && onSeekToMs != null) {
        { onSeekToMs(seekStartMs) }
    } else {
        null
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (seekAction != null) Modifier.clickable(onClick = seekAction) else Modifier)
            .padding(vertical = Space.xs),
        verticalAlignment = Alignment.Top,
    ) {
        if (clockLabel != null) {
            Text(
                text = "[$clockLabel]",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(end = Space.sm),
            )
        }
        Text(
            text = citationSnippet(segment.text),
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
            modifier = Modifier.weight(1f),
        )
    }
}

/** 把引用原文折叠空白并截断到 [CITATION_SNIPPET_MAX_CHARS] 字以内（超长补「…」）。 */
private fun citationSnippet(raw: String): String {
    val compact = raw.trim().replace(WHITESPACE_REGEX, " ")
    return if (compact.length <= CITATION_SNIPPET_MAX_CHARS) {
        compact
    } else {
        compact.take(CITATION_SNIPPET_MAX_CHARS).trimEnd() + "…"
    }
}

/**
 * 底部输入区：多行输入框（最多 4 行）+ 发送/停止按钮。
 * 生成中按钮变「停止」；输入框仍可编辑（发送会被 ViewModel 忽略，避免并发提问）。
 */
@Composable
private fun ChatInputBar(
    input: String,
    isGenerating: Boolean,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val gutter = if (rememberIsExpandedLayout()) Layout.tabletGutter else Layout.phoneGutter
    val canSend = input.isNotBlank()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = Layout.maxDialogueWidth)
                .fillMaxWidth()
                .padding(horizontal = gutter, vertical = Space.sm),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = onInputChange,
                modifier = Modifier.weight(1f),
                placeholder = {
                    Text(
                        text = "问点什么关于这个视频的问题…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textTertiary,
                    )
                },
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = extra.textPrimary),
                maxLines = 4,
                shape = VariableCornerShape(Radius.lg),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = extra.hairline,
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    cursorColor = MaterialTheme.colorScheme.primary,
                ),
            )
            Spacer(Modifier.width(Space.sm))
            if (isGenerating) {
                FilledTonalButton(
                    onClick = onStop,
                    modifier = Modifier.heightIn(min = adaptive.buttonMinHeight),
                    shape = VariableCornerShape(Radius.pill),
                    contentPadding = PaddingValues(horizontal = Space.md, vertical = Space.sm),
                ) {
                    Text(
                        text = "停止",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            } else {
                Button(
                    onClick = onSend,
                    enabled = canSend,
                    modifier = Modifier.heightIn(min = adaptive.buttonMinHeight),
                    shape = VariableCornerShape(Radius.pill),
                    contentPadding = PaddingValues(horizontal = Space.md, vertical = Space.sm),
                ) {
                    Text(
                        text = "发送",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

/** 复制到系统剪贴板；剪贴板不可用时用 Toast 明确告知失败（不静默吞掉）。 */
private fun copyToClipboard(context: Context, text: String, successMessage: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    if (manager == null) {
        Toast.makeText(context, "复制失败：剪贴板不可用", Toast.LENGTH_SHORT).show()
        return
    }
    manager.setPrimaryClip(ClipData.newPlainText("BiliMind 对话", text))
    Toast.makeText(context, successMessage, Toast.LENGTH_SHORT).show()
}
