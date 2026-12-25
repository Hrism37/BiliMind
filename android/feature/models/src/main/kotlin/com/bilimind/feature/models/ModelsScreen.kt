package com.bilimind.feature.models

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.ui.component.Badge
import com.bilimind.core.ui.component.BiliAlertDialog
import com.bilimind.core.ui.component.BiliTopBar
import com.bilimind.core.ui.component.EmptyState
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.GroupedDivider
import com.bilimind.core.ui.component.GroupedSurface
import com.bilimind.core.ui.component.LargeTitleHeader
import com.bilimind.core.ui.component.LoadingState
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.PrimaryButton
import com.bilimind.core.ui.component.TextAction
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
 * AI 模型 / 服务商列表（0.3 设计系统）。
 *
 * 版式：
 * - 顶栏返回 + 大标题「模型」+ 右上「添加」主按钮；
 * - 所有服务商在一张无阴影分组卡片里，一行一个：名称、类型 / 密钥 / 启用 / 默认
 *   Badge、模型信息、不可用原因，点行进入编辑，行下保留测试连接 / 设为默认 / 删除；
 * - 窄屏单列滚动，内容按 AdaptiveSizes 限宽居中；错误条与连接测试结果固定在顶部。
 *
 * 保留的全部真实能力：列表、密钥/默认/启用状态展示、添加入口、编辑、测试连接、
 * 设为总结/对话默认、删除（带二次确认）、错误条与连接测试面板。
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
    val adaptive = LocalAdaptiveSizes.current
    val gutter = adaptive.screenGutter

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
        BiliTopBar(title = "", onBack = onBack, showDivider = false)

        // 大标题 + 主操作固定在顶部，不随列表滚动。
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = adaptive.contentMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = gutter),
            ) {
                LargeTitleHeader(
                    title = "模型",
                    modifier = Modifier.padding(top = Space.xs, bottom = Space.sm),
                    actions = {
                        PrimaryButton(
                            text = "添加",
                            onClick = onAdd,
                            fillWidth = false,
                        )
                    },
                )
                // 错误条与测试结果固定贴顶部，不随列表滚走：操作失败时用户正看着某一行，
                // 提示被滚出屏幕就等于没提示；测试结果是一次性结论。
                val error = state.error
                val test = state.connectionTest
                if (error != null) {
                    ErrorBanner(
                        error = error,
                        onDismiss = onDismissError,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (test !is ConnectionTestUi.Idle) {
                    ConnectionTestPanel(
                        test = test,
                        onDismiss = onClearTestResult,
                        providerName = testedProviderName,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = if (error != null) Space.sm else Space.xs),
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            when {
                // 只在「一条都没有」时显示加载态；已有数据时刷新绝不显示全屏 loading，
                // 否则列表会闪没。
                state.loading && state.providers.isEmpty() -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    LoadingState(label = "正在读取配置…")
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
                    Column(
                        modifier = Modifier
                            .widthIn(max = adaptive.contentMaxWidth)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(top = Space.xs, bottom = Space.huge),
                    ) {
                        GroupedSurface {
                            state.providers.forEachIndexed { index, provider ->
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
                                    showDivider = index < state.providers.lastIndex,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val pending = state.pendingDelete
    if (pending != null) {
        BiliAlertDialog(
            title = "删除服务商",
            message = "将删除「" + providerLabel(pending) + "」的配置，"
                + "并一并删除已保存的 API Key。此操作不可恢复。",
            confirmLabel = "删除",
            onConfirm = onConfirmDelete,
            onDismiss = onCancelDelete,
            destructive = true,
        )
    }
}

/**
 * 一条服务商：名称 / 状态 / 模型信息 + 行内操作。
 * 整行点击进入编辑；操作区保留测试连接、设为默认和删除全部真实动作。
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
    showDivider: Boolean,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val disabled = !provider.disabledReason.isNullOrBlank()

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = adaptive.listRowMinHeight)
                .clickable(enabled = !busy) { onEdit(provider) }
                .padding(
                    start = adaptive.cardPadding,
                    end = Space.sm,
                    top = Space.md,
                    bottom = Space.sm,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    // 置灰只作用于内容，确认框是独立弹窗，不受影响。
                    .alpha(if (disabled) 0.6f else 1f),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                Text(
                    text = providerLabel(provider),
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ProviderBadges(provider = provider)
                Text(
                    text = if (provider.modelId.isNotBlank()) {
                        "1 个模型 · " + provider.modelId
                    } else {
                        "0 个模型 · 未填写模型 ID"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val reason = provider.disabledReason
                if (!reason.isNullOrBlank()) {
                    Text(
                        text = "不可用原因：" + reason,
                        style = MaterialTheme.typography.labelSmall,
                        color = extra.warning,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(Space.xs))
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowRight,
                contentDescription = "编辑",
                tint = extra.textTertiary,
                modifier = Modifier.size(adaptive.icon),
            )
        }
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = Space.xs,
                    end = adaptive.cardPadding,
                    bottom = Space.xs,
                ),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
            verticalArrangement = Arrangement.spacedBy(Space.xs),
        ) {
            ProviderActions(
                provider = provider,
                busy = busy,
                testing = testing,
                testRunning = testRunning,
                onEdit = onEdit,
                onSetDefaultForSummary = onSetDefaultForSummary,
                onSetDefaultForChat = onSetDefaultForChat,
                onRequestDelete = onRequestDelete,
                onTestConnection = onTestConnection,
            )
        }
        if (showDivider) {
            GroupedDivider(startInset = adaptive.cardPadding)
        }
    }
}

/**
 * 状态徽标组：类型 / 密钥状态 / 启用状态 / 默认标记 / 不可用。
 * 默认标记各自独立：一个 provider 可以同时是两个默认。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderBadges(provider: AiProviderConfig) {
    val disabled = !provider.disabledReason.isNullOrBlank()
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        Badge(text = kindLabel(provider.kind), tone = PillTone.NEUTRAL)
        // WorkBuddy 不用 apiKey 存储：凭据是账号授权 token，曾按 hasKey 显示
        // 「未配置密钥」会误导用户以为还要填 Key，这里直接标明走账号授权。
        if (provider.kind == ProviderKind.WORKBUDDY) {
            Badge(text = "账号授权", tone = PillTone.SUCCESS)
        } else {
            Badge(
                text = if (provider.hasKey) "已配置密钥" else "未配置密钥",
                tone = if (provider.hasKey) PillTone.SUCCESS else PillTone.WARNING,
            )
        }
        Badge(
            text = if (disabled) "未启用" else "已启用",
            tone = if (disabled) PillTone.WARNING else PillTone.SUCCESS,
        )
        if (provider.isDefaultForSummary) {
            Badge(text = "总结默认", tone = PillTone.ACCENT)
        }
        if (provider.isDefaultForChat) {
            Badge(text = "对话默认", tone = PillTone.ACCENT)
        }
    }
}

/**
 * 操作区：测试连接 / 编辑 / 设为默认 / 删除。
 * 第一组操作顺序固定：测试连接、编辑、设为默认、删除（放最后，避免误触）。
 * 已默认的那一项不再显示按钮；两项都已是默认时只保留测试/编辑/删除。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderActions(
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
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        TextAction(
            text = if (testing) "探测中…" else "测试连接",
            onClick = { onTestConnection(provider.id) },
            enabled = !busy && !testRunning,
        )
        TextAction(
            text = "编辑",
            onClick = { onEdit(provider) },
            enabled = !busy,
        )
        if (!provider.isDefaultForSummary) {
            TextAction(
                text = "设为总结默认",
                onClick = { onSetDefaultForSummary(provider.id) },
                enabled = !busy,
            )
        }
        if (!provider.isDefaultForChat) {
            TextAction(
                text = "设为对话默认",
                onClick = { onSetDefaultForChat(provider.id) },
                enabled = !busy,
            )
        }
        TextAction(
            text = "删除",
            onClick = { onRequestDelete(provider) },
            enabled = !busy,
            destructive = true,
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
    Column(modifier = modifier.fillMaxWidth()) {
        ErrorCallout(
            error = error,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.CenterEnd,
        ) {
            TextAction(text = "知道了", onClick = onDismiss)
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
