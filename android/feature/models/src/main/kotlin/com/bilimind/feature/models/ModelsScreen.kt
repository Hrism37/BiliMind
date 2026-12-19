package com.bilimind.feature.models

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.ui.component.EmptyState
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.StatusPill
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.theme.Layout
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Space

/**
 * 模型页的订阅入口：只做 StateFlow → UI 的接线。
 *
 * 与 [ModelsScreen] 分开，原因和解析页/下载页一致：Screen 只吃纯数据 + 回调，
 * 写预览和 UI 测试时可以直接喂各种状态，不必构造 ViewModel 与协程环境。
 *
 * [onEditProvider] 传 null 表示「新建」，传配置表示「编辑」——
 * 用同一个回调而不是两个，是因为编辑页本来就是同一张表单。
 */
@Composable
fun ModelsRoute(
    viewModel: ModelsViewModel,
    onBack: () -> Unit,
    onEditProvider: (AiProviderConfig?) -> Unit,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    ModelsScreen(
        state = state,
        onBack = onBack,
        onAdd = { onEditProvider(null) },
        onEdit = { onEditProvider(it) },
        onSetDefaultForSummary = viewModel::setDefaultForSummary,
        onSetDefaultForChat = viewModel::setDefaultForChat,
        onRequestDelete = viewModel::requestDelete,
        onCancelDelete = viewModel::cancelDelete,
        onConfirmDelete = viewModel::confirmDelete,
        onTestConnection = viewModel::testConnection,
        onClearTestResult = viewModel::clearTestResult,
        onDismissError = viewModel::dismissError,
    )
}

/**
 * AI 模型 / 服务商列表。
 *
 * 版式：Editorial Minimalism——[TopBar] + 行 + [HairlineDivider]，不再把每个服务商
 * 包成一张带圆角底色的卡片：服务商常常是三五个，卡片之间的间距与底色会在小屏上
 * 吃掉一半高度，行式列表能让名称、状态、模型 ID 纵向对齐、扫读更快。
 *
 * 保留的全部真实能力：列表、密钥/默认状态展示、添加入口、编辑、测试连接、
 * 设为总结/对话默认、删除（带二次确认）、错误条与连接测试面板。
 * 按钮全部直连 `ModelsViewModel` 的真实动作；测试连接的结果仍由
 * [ConnectionTestPanel] 按 `ConnectionTestReport` 原样渲染，不伪造通过。
 *
 * 与旧签名的差异只有一处：`modifier` 仍在原位置保持默认值，其余参数未变，
 * 旧调用方无需改动。
 */
@Composable
fun ModelsScreen(
    state: ModelsUiState,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (AiProviderConfig) -> Unit,
    onSetDefaultForSummary: (String) -> Unit,
    onSetDefaultForChat: (String) -> Unit,
    onRequestDelete: (AiProviderConfig) -> Unit,
    onCancelDelete: () -> Unit,
    onConfirmDelete: () -> Unit,
    onTestConnection: (String) -> Unit,
    onClearTestResult: () -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val gutter = adaptive.screenGutter
    // WorkBuddy 凭据在加密存储的 WorkBuddy 账号键下，不在 apiKey(id) 键下，
    // hasKey 恒为 false；把它算进「已配置」才不会被误报成 0。
    val configured = state.providers.count { it.hasKey || it.kind == ProviderKind.WORKBUDDY }

    // 正在探测的 provider：来自 ConnectionTestUi.Running 自带的 providerId。
    // 用它把「测试连接」按钮在该行显示成「探测中…」并禁掉其它行的测试按钮，
    // 与 ModelsViewModel.testConnection 里「Running 时直接 return」的防重入一致。
    val testingId = (state.connectionTest as? ConnectionTestUi.Running)?.providerId
    val testedProviderName = providerIdOf(state.connectionTest)?.let { id ->
        state.providers.firstOrNull { it.id == id }?.let { providerLabel(it) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(
            title = "模型",
            onBack = onBack,
            subtitle = if (state.providers.isEmpty()) {
                null
            } else {
                "共 " + state.providers.size + " 项 · 已配置 " + configured
            },
            actions = {
                // 添加入口放顶栏而不是列表末尾：列表可能很长，放末尾意味着要滑到底。
                TextButton(
                    onClick = onAdd,
                    modifier = Modifier.heightIn(min = adaptive.buttonMinHeight),
                    contentPadding = PaddingValues(horizontal = Space.sm),
                ) {
                    Text(
                        text = "添加",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
        )

        // 错误条与测试结果固定贴顶部，不随列表滚走：
        // 操作失败时用户正看着某一行，提示被滚出屏幕就等于没提示；
        // 测试结果是对「某一个 provider」的一次性结论，跟着列表滚会让人以为它属于当前行。
        val error = state.error
        val test = state.connectionTest
        if (error != null || test !is ConnectionTestUi.Idle) {
            ReadingColumn(modifier = Modifier.padding(top = Space.xs)) {
                if (error != null) {
                    ErrorBanner(error = error, onDismiss = onDismissError)
                }
                if (test !is ConnectionTestUi.Idle) {
                    ConnectionTestPanel(
                        test = test,
                        onDismiss = onClearTestResult,
                        providerName = testedProviderName,
                        modifier = Modifier.padding(top = if (error != null) Space.sm else Space.xs),
                    )
                }
            }
        }

        Box(modifier = Modifier.weight(1f)) {
            when {
                // 只在「一条都没有」时显示加载态；已有数据时刷新绝不显示全屏 loading，
                // 否则列表会闪没。
                state.loading && state.providers.isEmpty() -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    EmptyState(title = "正在读取配置…", body = null)
                }

                state.showEmpty -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    EmptyState(
                        title = "还没有服务商",
                        body = null,
                        actionLabel = "添加服务商",
                        onAction = onAdd,
                    )
                }

                else -> Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = gutter),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxHeight()
                            .widthIn(max = adaptive.contentMaxWidth)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(
                            top = Space.xs,
                            bottom = Space.huge,
                        ),
                    ) {
                        itemsIndexed(
                            items = state.providers,
                            key = { _, provider -> provider.id },
                        ) { index, provider ->
                            Column {
                                ProviderRow(
                                    provider = provider,
                                    busy = provider.id in state.busyIds,
                                    testing = testingId == provider.id,
                                    testRunning = testingId != null,
                                    onEdit = onEdit,
                                    onSetDefaultForSummary = onSetDefaultForSummary,
                                    onSetDefaultForChat = onSetDefaultForChat,
                                    onRequestDelete = onRequestDelete,
                                    onTestConnection = onTestConnection,
                                )
                                if (index < state.providers.lastIndex) {
                                    HairlineDivider()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val pending = state.pendingDelete
    if (pending != null) {
        AlertDialog(
            onDismissRequest = onCancelDelete,
            title = { Text(text = "删除服务商") },
            text = {
                Text(
                    text = "将删除「" + providerLabel(pending) + "」的配置，"
                        + "并一并删除已保存的 API Key。此操作不可恢复。",
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirmDelete) {
                    Text(text = "删除", color = extra.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = onCancelDelete) {
                    Text(text = "取消", color = extra.textSecondary)
                }
            },
        )
    }
}

/**
 * 一行服务商。
 *
 * `disabledReason` 非空时整行降透明度并显示原因：
 * 降透明度而不是直接隐藏，是因为用户需要知道「这条配置还在，只是现在不能用」，
 * 直接藏掉会让人以为配置丢了、于是重复添加一份。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderRow(
    provider: AiProviderConfig,
    busy: Boolean,
    testing: Boolean,
    testRunning: Boolean,
    onEdit: (AiProviderConfig) -> Unit,
    onSetDefaultForSummary: (String) -> Unit,
    onSetDefaultForChat: (String) -> Unit,
    onRequestDelete: (AiProviderConfig) -> Unit,
    onTestConnection: (String) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val disabled = !provider.disabledReason.isNullOrBlank()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // 置灰只作用于内容，确认框是系统层弹窗，不受影响。
            .alpha(if (disabled) 0.6f else 1f)
            .padding(vertical = Space.lg),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        // 身份 + 状态：名称单独一行，状态药丸换行排，小屏上不会把名称挤成一两个字宽。
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            Text(
                text = providerLabel(provider),
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                StatusPill(text = kindLabel(provider.kind), tone = PillTone.NEUTRAL)
                // hasKey 是**唯一**的密钥状态来源：它来自密钥库现问，不是缓存。
                // 界面只显示「有没有」，永远拿不到也不该拿到明文。
                // WorkBuddy 不用 apiKey 存储：凭据是账号授权 token，曾按 hasKey 显示
                // 「未配置密钥」会误导用户以为还要填 Key，这里直接标明走账号授权。
                if (provider.kind == ProviderKind.WORKBUDDY) {
                    StatusPill(text = "账号授权", tone = PillTone.SUCCESS)
                } else {
                    StatusPill(
                        text = if (provider.hasKey) "已配置密钥" else "未配置密钥",
                        tone = if (provider.hasKey) PillTone.SUCCESS else PillTone.WARNING,
                    )
                }
                // 默认标记各自独立：一个 provider 可以同时是两个默认。
                // 用 ACCENT 而不是另造颜色，让「默认」成为整页唯一的强调信息。
                if (provider.isDefaultForSummary) {
                    StatusPill(text = "总结默认", tone = PillTone.ACCENT)
                }
                if (provider.isDefaultForChat) {
                    StatusPill(text = "对话默认", tone = PillTone.ACCENT)
                }
                if (disabled) {
                    StatusPill(text = "不可用", tone = PillTone.WARNING)
                }
            }
        }

        Text(
            text = provider.modelId.ifBlank { "未填写模型 ID" },
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        val reason = provider.disabledReason
        if (!reason.isNullOrBlank()) {
            Text(
                text = "不可用的原因：" + reason,
                style = MaterialTheme.typography.bodySmall,
                color = extra.warning,
            )
        }

        // 第一组操作：编辑 / 测试连接 / 删除。
        Row(verticalAlignment = Alignment.CenterVertically) {
            RowAction(
                label = "编辑",
                enabled = !busy,
                onClick = { onEdit(provider) },
            )
            RowAction(
                label = if (testing) "探测中…" else "测试连接",
                enabled = !busy && !testRunning,
                tint = extra.textSecondary,
                onClick = { onTestConnection(provider.id) },
            )
            Spacer(Modifier.weight(1f))
            RowAction(
                label = "删除",
                enabled = !busy,
                tint = extra.danger,
                onClick = { onRequestDelete(provider) },
            )
        }

        // 第二组操作：两个「设为默认」。已经默认的那一项不再显示按钮，
        // 避免点了没反应（仓库层会清空再设同一条，视觉上没有变化）；
        // 两项都已是默认时整行不渲染，不留空白。
        if (!provider.isDefaultForSummary || !provider.isDefaultForChat) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Space.xs),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                if (!provider.isDefaultForSummary) {
                    RowAction(
                        label = "设为总结默认",
                        enabled = !busy,
                        tint = extra.textSecondary,
                        onClick = { onSetDefaultForSummary(provider.id) },
                    )
                }
                if (!provider.isDefaultForChat) {
                    RowAction(
                        label = "设为对话默认",
                        enabled = !busy,
                        tint = extra.textSecondary,
                        onClick = { onSetDefaultForChat(provider.id) },
                    )
                }
            }
        }
    }
}

/**
 * 行内文字动作。
 *
 * 手写 TextButton 而不是 IconButton：这些动作（设为总结默认、测试连接）没有
 * 一眼能懂的通用图标，中文文字按钮在小屏上比猜图标可靠。禁用态统一压成
 * textTertiary，和可用态拉开对比；点击热区仍保留 TextButton 的最小高度。
 */
@Composable
private fun RowAction(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    tint: Color? = null,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val resolvedTint = when {
        !enabled -> extra.textTertiary
        tint != null -> tint
        else -> MaterialTheme.colorScheme.primary
    }
    TextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.heightIn(min = adaptive.buttonMinHeight),
        contentPadding = PaddingValues(horizontal = Space.sm, vertical = Space.xs),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = resolvedTint,
            maxLines = 1,
        )
    }
}

/** 顶部错误条：复用 [ErrorCallout] 的视觉，再补一个「知道了」——错误不会自己消失。 */
@Composable
private fun ErrorBanner(
    error: AppError,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    Column(modifier = modifier.fillMaxWidth()) {
        ErrorCallout(
            error = error,
            modifier = Modifier.fillMaxWidth(),
        )
        TextButton(
            onClick = onDismiss,
            modifier = Modifier.align(Alignment.End),
            contentPadding = PaddingValues(horizontal = Space.sm),
        ) {
            Text(
                text = "知道了",
                style = MaterialTheme.typography.labelLarge,
                color = extra.textSecondary,
            )
        }
    }
}

/** 取出测试状态对应的 provider id（Idle 时为 null）。 */
private fun providerIdOf(test: ConnectionTestUi): String? = when (test) {
    ConnectionTestUi.Idle -> null
    is ConnectionTestUi.Running -> test.providerId
    is ConnectionTestUi.Done -> test.providerId
    is ConnectionTestUi.Failed -> test.providerId
}

/** 类型徽标文案。写成穷尽 when，`ProviderKind` 加成员时编译器会报错提醒补文案。 */
private fun kindLabel(kind: ProviderKind): String = when (kind) {
    ProviderKind.DEEPSEEK -> "DeepSeek"
    ProviderKind.OPENAI_COMPATIBLE -> "兼容 API"
    ProviderKind.WORKBUDDY -> "WorkBuddy"
}

/** 服务商显示名：留空时退回类型名，避免出现一个没有标题的行。 */
private fun providerLabel(provider: AiProviderConfig): String {
    val name = provider.displayName.trim()
    return name.ifBlank { kindLabel(provider.kind) }
}
