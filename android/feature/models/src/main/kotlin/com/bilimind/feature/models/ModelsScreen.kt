package com.bilimind.feature.models

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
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
 * AI 模型 / 服务商列表。
 *
 * 布局取舍：手机竖屏优先，所以一张卡片内只放「身份 + 状态 + 两行操作」，
 * 不做横向表格。操作按钮排成两行而不是一行五个——五个中文按钮并排会挤到
 * 每个都只剩两三个字宽，点错概率高。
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

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        ModelsHeader(providers = state.providers, onBack = onBack)

        // 错误条固定贴顶部，不随列表滚走：操作失败时用户正看着某张卡片，
        // 提示被滚出屏幕就等于没提示。
        val errorMessage = state.error?.message
        if (errorMessage != null) {
            ErrorBanner(message = errorMessage, onDismiss = onDismissError)
        }

        // 测试结果也贴顶部：它是对「当前选中 provider」的一次性结论，
        // 跟着列表滚会让人以为它属于某张卡片。
        if (state.connectionTest !is ConnectionTestUi.Idle) {
            ConnectionTestPanel(
                test = state.connectionTest,
                onDismiss = onClearTestResult,
                modifier = Modifier.padding(
                    start = Space.lg,
                    end = Space.lg,
                    top = Space.sm,
                ),
            )
        }

        Box(modifier = Modifier.weight(1f)) {
            when {
                // 只在「一条都没有」时转圈；已有数据时刷新绝不显示全屏 loading，
                // 否则列表会闪没。
                state.loading && state.providers.isEmpty() -> LoadingBox()

                state.showEmpty -> EmptyProviders()

                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = Space.lg,
                        end = Space.lg,
                        top = Space.md,
                        bottom = Space.huge,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Space.md),
                ) {
                    items(items = state.providers, key = { it.id }) { provider ->
                        ProviderCard(
                            provider = provider,
                            busy = provider.id in state.busyIds,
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

        // 添加入口固定在底部：列表可能很长，把「新增」放在列表末尾意味着用户要滑到底。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.lg, vertical = Space.md),
        ) {
            TextButton(onClick = onAdd) {
                Text(
                    text = "＋ 添加服务商",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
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
                    text = "将删除「" + pending.displayName + "」的配置，"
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

/** 标题栏：返回 + 标题 + 一句量化概览。 */
@Composable
private fun ModelsHeader(
    providers: List<AiProviderConfig>,
    onBack: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val configured = providers.count { it.hasKey }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = Space.sm)) {
            Text(
                text = "返回",
                style = MaterialTheme.typography.labelLarge,
                color = extra.textSecondary,
            )
        }
        Spacer(Modifier.width(Space.xs))
        Text(
            text = "模型",
            style = MaterialTheme.typography.titleLarge,
            color = extra.textPrimary,
        )
        Spacer(Modifier.weight(1f))
        if (providers.isNotEmpty()) {
            Text(
                text = "共 " + providers.size + " 项 · 已配密钥 " + configured,
                style = MaterialTheme.typography.labelSmall,
                color = extra.textTertiary,
            )
        }
    }
}

/**
 * 一张服务商卡片。
 *
 * `disabledReason` 非空时整卡降透明度并显示原因：
 * 降透明度而不是直接隐藏，是因为用户需要知道「这条配置还在，只是现在不能用」，
 * 直接藏掉会让人以为配置丢了、于是重复添加一份。
 */
@Composable
private fun ProviderCard(
    provider: AiProviderConfig,
    busy: Boolean,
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
            .clip(RoundedCornerShape(Radius.lg))
            .background(MaterialTheme.colorScheme.surface)
            .padding(Space.lg)
            // 置灰只作用于内容，确认框是系统层弹窗，不受影响。
            .alpha(if (disabled) 0.55f else 1f),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        // 第一行：名称 + 类型徽标 + 密钥状态
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = provider.displayName.ifBlank { "未命名服务商" },
                style = MaterialTheme.typography.titleSmall,
                color = extra.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Spacer(Modifier.width(Space.sm))
            MiniChip(text = kindLabel(provider.kind), tint = kindTint(provider.kind))
            Spacer(Modifier.width(Space.xs))
            // hasKey 是**唯一**的密钥状态来源：它来自密钥库现问，不是缓存。
            // 界面这里只显示「有没有」，永远拿不到也不该拿到明文。
            MiniChip(
                text = if (provider.hasKey) "已配置" else "未配置",
                tint = if (provider.hasKey) extra.success else extra.warning,
            )
        }

        Text(
            text = provider.modelId.ifBlank { "未填写模型 ID" },
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        // 默认标记：两个 chip 各自独立，一个 provider 可以同时是两个默认。
        if (provider.isDefaultForSummary || provider.isDefaultForChat) {
            Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                if (provider.isDefaultForSummary) {
                    MiniChip(text = "总结默认", tint = MaterialTheme.colorScheme.primary)
                }
                if (provider.isDefaultForChat) {
                    MiniChip(text = "对话默认", tint = MaterialTheme.colorScheme.primary)
                }
            }
        }

        val reason = provider.disabledReason
        if (!reason.isNullOrBlank()) {
            Text(
                text = "不可用：" + reason,
                style = MaterialTheme.typography.bodySmall,
                color = extra.warning,
            )
        }

        Spacer(Modifier.height(Space.xs))

        // 第一组操作：编辑 / 测试 / 删除
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { onEdit(provider) },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = Space.sm),
            ) {
                Text(
                    text = "编辑",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (busy) extra.textTertiary else MaterialTheme.colorScheme.primary,
                )
            }
            TextButton(
                onClick = { onTestConnection(provider.id) },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = Space.sm),
            ) {
                Text(
                    text = "测试连接",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (busy) extra.textTertiary else extra.textSecondary,
                )
            }
            Spacer(Modifier.weight(1f))
            TextButton(
                onClick = { onRequestDelete(provider) },
                enabled = !busy,
                contentPadding = PaddingValues(horizontal = Space.sm),
            ) {
                Text(
                    text = "删除",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (busy) extra.textTertiary else extra.danger,
                )
            }
        }

        // 第二组操作：两个「设为默认」。已经默认的那一项不再显示按钮，
        // 避免点了没反应（仓库层会清空再设同一条，视觉上没有变化）。
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!provider.isDefaultForSummary) {
                TextButton(
                    onClick = { onSetDefaultForSummary(provider.id) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = Space.sm),
                ) {
                    Text(
                        text = "设为总结默认",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (busy) extra.textTertiary else extra.textSecondary,
                    )
                }
            }
            if (!provider.isDefaultForChat) {
                TextButton(
                    onClick = { onSetDefaultForChat(provider.id) },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = Space.sm),
                ) {
                    Text(
                        text = "设为对话默认",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (busy) extra.textTertiary else extra.textSecondary,
                    )
                }
            }
        }
    }
}

/** 小圆角标签。手写而不用 AssistChip：后者带最小高度与图标位，在这张卡里太占地方。 */
@Composable
private fun MiniChip(text: String, tint: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Radius.pill))
            .background(tint.copy(alpha = 0.14f))
            .padding(horizontal = Space.sm, vertical = 2.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 1,
        )
    }
}

/** 类型徽标文案。写成穷尽 when，`ProviderKind` 加成员时编译器会报错提醒补文案。 */
private fun kindLabel(kind: ProviderKind): String = when (kind) {
    ProviderKind.DEEPSEEK -> "DeepSeek"
    ProviderKind.OPENAI_COMPATIBLE -> "兼容 API"
    ProviderKind.WORKBUDDY -> "WorkBuddy"
}

/** 类型徽标配色。同样穷尽，新增 kind 必须显式指定颜色而不是落到默认分支。 */
@Composable
private fun kindTint(kind: ProviderKind): Color {
    val extra = LocalBiliMindExtra.current
    return when (kind) {
        ProviderKind.DEEPSEEK -> MaterialTheme.colorScheme.primary
        ProviderKind.OPENAI_COMPATIBLE -> extra.textSecondary
        ProviderKind.WORKBUDDY -> extra.biliPink
    }
}

/** 空态：明确说明下一步做什么，而不是转一个永远转不完的圈。 */
@Composable
private fun EmptyProviders() {
    val extra = LocalBiliMindExtra.current
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Space.sm),
            modifier = Modifier.padding(horizontal = Space.xl),
        ) {
            Text(
                text = "还没有服务商",
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
            )
            Text(
                text = "点下面的「添加服务商」，填一个 DeepSeek、OpenAI 兼容服务"
                    + "或 WorkBuddy 的配置即可开始。",
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textSecondary,
            )
        }
    }
}

/** 加载占位：只在完全没数据时出现。 */
@Composable
private fun LoadingBox() {
    val extra = LocalBiliMindExtra.current
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "正在读取配置…",
            style = MaterialTheme.typography.bodyMedium,
            color = extra.textTertiary,
        )
    }
}

/** 顶部错误条。带「知道了」，因为错误不会自己消失（uiState 里一直挂着）。 */
@Composable
private fun ErrorBanner(message: String, onDismiss: () -> Unit) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(extra.danger.copy(alpha = 0.12f))
            .padding(start = Space.lg, end = Space.sm, top = Space.sm, bottom = Space.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = extra.danger,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onDismiss) {
            Text(
                text = "知道了",
                style = MaterialTheme.typography.labelMedium,
                color = extra.danger,
            )
        }
    }
}
