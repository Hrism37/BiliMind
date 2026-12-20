package com.bilimind.feature.models

import com.bilimind.core.ui.theme.VariableCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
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
 * AI 模型 / 服务商列表（Apple 分组设置风格）。
 *
 * 版式：
 * - 大标题「模型」+ 右上角显眼的蓝色「添加」主按钮；
 * - 每个服务商一张分组卡片（白底 / 深色卡片 + 大圆角），卡片里是名称、模型 ID、
 *   状态胶囊（类型 / 密钥状态 / 默认状态 / 不可用）、失效原因和操作区；
 * - 窄屏单列滚动；EXPANDED / LARGE 宽屏做列表-详情双栏：左侧服务商列表（当前选中高亮），
 *   右侧展示选中服务商的详情与全部操作。
 *
 * 保留的全部真实能力：列表、密钥/默认状态展示、添加入口、编辑、测试连接、
 * 设为总结/对话默认、删除（带二次确认）、错误条与连接测试面板。
 * 按钮全部直连 `ModelsViewModel` 的真实动作；测试连接的结果仍由
 * [ConnectionTestPanel] 按 `ConnectionTestReport` 原样渲染，不伪造通过。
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

    // 宽屏双栏的选中项（只存在于界面层，不影响任何业务状态）。
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = state.providers.firstOrNull { it.id == selectedId }
        ?: state.providers.firstOrNull()

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(
            title = "",
            onBack = onBack,
            showDivider = false,
        )

        // 大标题 + 主操作：添加按钮固定在标题右侧，不随列表滚动。
        ReadingColumn(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = Space.xs, bottom = Space.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "模型",
                        style = MaterialTheme.typography.headlineLarge,
                        color = extra.textPrimary,
                    )
                    if (state.providers.isNotEmpty()) {
                        Spacer(Modifier.heightIn(min = Space.xs))
                        Text(
                            text = "共 " + state.providers.size + " 项 · 已配置 " + configured,
                            style = MaterialTheme.typography.bodySmall,
                            color = extra.textSecondary,
                        )
                    }
                }
                Spacer(Modifier.width(Space.sm))
                Button(
                    onClick = onAdd,
                    modifier = Modifier.heightIn(min = 40.dp),
                    shape = VariableCornerShape(Radius.pill),
                    contentPadding = PaddingValues(horizontal = Space.lg, vertical = Space.xs),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ),
                ) {
                    Text(
                        text = "添加",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }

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

                adaptive.isTablet -> MasterDetailLayout(
                    providers = state.providers,
                    selected = selected,
                    onSelect = { selectedId = it.id },
                    busyIds = state.busyIds,
                    testingId = testingId,
                    onEdit = onEdit,
                    onSetDefaultForSummary = onSetDefaultForSummary,
                    onSetDefaultForChat = onSetDefaultForChat,
                    onRequestDelete = onRequestDelete,
                    onTestConnection = onTestConnection,
                    gutter = gutter,
                )

                else -> Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = gutter),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = adaptive.contentMaxWidth),
                        contentPadding = PaddingValues(
                            top = Space.xs,
                            bottom = Space.huge,
                        ),
                        verticalArrangement = Arrangement.spacedBy(Space.md),
                    ) {
                        itemsIndexed(
                            items = state.providers,
                            key = { _, provider -> provider.id },
                        ) { _, provider ->
                            ProviderCard(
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
 * 宽屏双栏：左侧服务商列表（选中项高亮），右侧选中服务商的详情卡片。
 * 只在 EXPANDED / LARGE 使用；两列都放进可滚动容器，内容多时各自滚动不互相顶掉。
 */
@Composable
private fun MasterDetailLayout(
    providers: List<AiProviderConfig>,
    selected: AiProviderConfig?,
    onSelect: (AiProviderConfig) -> Unit,
    busyIds: Set<String>,
    testingId: String?,
    onEdit: (AiProviderConfig) -> Unit,
    onSetDefaultForSummary: (String) -> Unit,
    onSetDefaultForChat: (String) -> Unit,
    onRequestDelete: (AiProviderConfig) -> Unit,
    onTestConnection: (String) -> Unit,
    gutter: androidx.compose.ui.unit.Dp,
) {
    val adaptive = LocalAdaptiveSizes.current
    val extra = LocalBiliMindExtra.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = gutter),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = adaptive.contentMaxWidth + adaptive.sidebarWidth + Space.xl),
        ) {
            // 左栏：列表
            Column(
                modifier = Modifier
                    .width(adaptive.sidebarWidth)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(VariableCornerShape(Radius.lg))
                        .background(MaterialTheme.colorScheme.surface),
                ) {
                    providers.forEachIndexed { index, provider ->
                        val isSelected = provider.id == selected?.id
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (isSelected) {
                                        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    } else {
                                        Color.Transparent
                                    },
                                )
                                .clickable { onSelect(provider) }
                                .padding(horizontal = Space.md, vertical = Space.md),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = providerLabel(provider),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (isSelected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        extra.textPrimary
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.heightIn(min = 2.dp))
                                Text(
                                    text = provider.modelId.ifBlank { "未填写模型 ID" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extra.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Icon(
                                imageVector = Icons.Outlined.KeyboardArrowRight,
                                contentDescription = null,
                                tint = if (isSelected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    extra.textTertiary
                                },
                            )
                        }
                        if (index < providers.lastIndex) {
                            HairlineDivider(modifier = Modifier.padding(horizontal = Space.md))
                        }
                    }
                }
            }

            Spacer(Modifier.width(Space.xl))

            // 右栏：选中服务商详情 + 全部操作
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                if (selected != null) {
                    ProviderDetailCard(
                        provider = selected,
                        busy = selected.id in busyIds,
                        testing = testingId == selected.id,
                        testRunning = testingId != null,
                        onEdit = onEdit,
                        onSetDefaultForSummary = onSetDefaultForSummary,
                        onSetDefaultForChat = onSetDefaultForChat,
                        onRequestDelete = onRequestDelete,
                        onTestConnection = onTestConnection,
                    )
                }
            }
        }
    }
}

/**
 * 宽屏右栏的详情卡片：身份 + 状态 + 关键字段 + 操作。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderDetailCard(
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
    val adaptive = LocalAdaptiveSizes.current
    val disabled = !provider.disabledReason.isNullOrBlank()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(VariableCornerShape(Radius.lg))
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(adaptive.cardPadding),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            Text(
                text = providerLabel(provider),
                style = MaterialTheme.typography.headlineSmall,
                color = extra.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            ProviderMetaPills(provider = provider)
            DetailLine(label = "服务商类型", value = kindLabel(provider.kind))
            DetailLine(
                label = "模型 ID",
                value = provider.modelId.ifBlank { "未填写模型 ID" },
            )
            val reason = provider.disabledReason
            if (!reason.isNullOrBlank()) {
                Text(
                    text = "不可用原因：" + reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.warning,
                )
            }
        }
        HairlineDivider(modifier = Modifier.padding(horizontal = adaptive.cardPadding))
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.sm, vertical = Space.xs),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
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
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(Space.md))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = extra.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 窄屏的一张服务商分组卡片：点标题行进入编辑，操作区提供全部真实动作。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderCard(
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
    val adaptive = LocalAdaptiveSizes.current
    val disabled = !provider.disabledReason.isNullOrBlank()
    val shape = VariableCornerShape(Radius.lg)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            // 置灰只作用于内容，确认框是系统层弹窗，不受影响。
            .alpha(if (disabled) 0.6f else 1f)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !busy) { onEdit(provider) }
                .padding(
                    start = adaptive.cardPadding,
                    end = Space.sm,
                    top = Space.md,
                    bottom = Space.md,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                Text(
                    text = providerLabel(provider),
                    style = MaterialTheme.typography.titleMedium,
                    color = extra.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // hasKey 是**唯一**的密钥状态来源：它来自密钥库现问，不是缓存。
                // 界面只显示「有没有」，永远拿不到也不该拿到明文。
                ProviderMetaPills(provider = provider)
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
                        text = "不可用原因：" + reason,
                        style = MaterialTheme.typography.labelSmall,
                        color = extra.warning,
                    )
                }
            }
            Spacer(Modifier.width(Space.xs))
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowRight,
                contentDescription = "编辑",
                tint = extra.textTertiary,
            )
        }
        HairlineDivider(modifier = Modifier.padding(horizontal = adaptive.cardPadding))
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xs, vertical = Space.xs),
            horizontalArrangement = Arrangement.spacedBy(Space.xs),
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
    }
}

/**
 * 状态胶囊组：类型 / 密钥状态 / 默认标记 / 不可用。
 *
 * 默认标记各自独立：一个 provider 可以同时是两个默认。
 * 用 ACCENT 让「默认」成为整页唯一的强调信息。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderMetaPills(provider: AiProviderConfig) {
    val disabled = !provider.disabledReason.isNullOrBlank()
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        StatusPill(text = kindLabel(provider.kind), tone = PillTone.NEUTRAL)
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

/**
 * 操作区：编辑 / 测试连接 / 删除 + 未成为默认时的「设为默认」。
 *
 * 第一组操作顺序固定：测试连接（蓝色文字）、编辑、删除（红色文字）；
 * 删除放最后，避免误触。已默认的那一项不再显示按钮（仓库层会清空再设同一条，
 * 视觉上没有变化）；两项都已是默认时整行不渲染，不留空白。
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
    val extra = LocalBiliMindExtra.current
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Space.xs),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        RowAction(
            label = if (testing) "探测中…" else "测试连接",
            enabled = !busy && !testRunning,
            onClick = { onTestConnection(provider.id) },
        )
        RowAction(
            label = "编辑",
            enabled = !busy,
            onClick = { onEdit(provider) },
        )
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
        RowAction(
            label = "删除",
            enabled = !busy,
            tint = extra.danger,
            onClick = { onRequestDelete(provider) },
        )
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
