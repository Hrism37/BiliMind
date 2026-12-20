package com.bilimind.feature.models

import com.bilimind.core.ui.theme.VariableCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.SectionLabel
import com.bilimind.core.ui.component.StatusPill
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 服务商配置编辑页：新建与编辑共用一张 Apple 分组表单。
 *
 * 状态机与校验逻辑与旧实现保持一致，只换视觉：
 * - 顶栏用 [TopBar]，表单放在 [ReadingColumn]（宽屏限宽 680dp）；
 * - 每个分组是「缩进小标题 + 白底/深色卡片」；卡片内字段之间用发丝线分隔；
 * - 类型选择改为 Apple 分段控件（保留 RadioButton 语义）；
 * - 模型 ID 除了可手输，还提供「选择模型」展开 / 收起列表，点选即填入；
 * - 校验失败与「保存配置」固定在底部操作栏，保存按钮始终可见；
 * - API Key 删除 / 已存密钥删除使用红色文字（破坏性操作）。
 *
 * 三条不能动的安全约束：
 * 1. API Key 输入框**永远从空开始**，即使已有密钥；明文绝不上屏、不回填掩码。
 * 2. 新建阶段（`initial == null`）密钥栏禁用：仓库按配置 id 存密钥，还没有 id。
 * 3. 留空绝不触发保存密钥（否则仓库会把空串当作删除密钥）。
 */
@Composable
fun ModelEditScreen(
    initial: AiProviderConfig?,
    keyInputEpoch: Long,
    onSaveConfig: (AiProviderConfig) -> Unit,
    onSaveApiKey: (providerId: String, apiKey: String) -> Unit,
    onDeleteApiKey: (providerId: String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current

    var kind by remember(initial) { mutableStateOf(initial?.kind ?: ProviderKind.DEEPSEEK) }
    var displayName by remember(initial) { mutableStateOf(initial?.displayName ?: "") }
    var baseUrl by remember(initial) { mutableStateOf(initial?.baseUrl ?: "") }
    var modelId by remember(initial) { mutableStateOf(initial?.modelId ?: "") }
    // Slider 用 Float（组件只吃 Float），保存时才转回 Double。
    var temperature by remember(initial) {
        mutableFloatStateOf((initial?.temperature ?: DEFAULT_TEMPERATURE).toFloat())
    }
    var maxOutputTokens by remember(initial) {
        mutableStateOf((initial?.maxOutputTokens ?: DEFAULT_MAX_OUTPUT_TOKENS).toString())
    }
    var timeoutMs by remember(initial) {
        mutableStateOf((initial?.timeoutMs ?: DEFAULT_TIMEOUT_MS).toString())
    }
    var supportsStream by remember(initial) { mutableStateOf(initial?.supportsStream ?: true) }
    var supportsMultiTurn by remember(initial) { mutableStateOf(initial?.supportsMultiTurn ?: true) }
    // 模型选择列表展开状态：纯界面态，不进业务层。
    var modelsExpanded by rememberSaveable { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }

    // API Key 输入框：**永远从空开始**，即使已经有密钥。
    var apiKeyInput by remember(initial?.id) { mutableStateOf("") }
    // 保存成功后 ViewModel 会把 epoch 加一，这里据此清空输入框。
    LaunchedEffect(keyInputEpoch) {
        if (keyInputEpoch > 0L) apiKeyInput = ""
    }

    val hasKey = initial?.hasKey == true
    // 新建时还没有 id，仓库层要靠 id 存密钥，所以密钥栏在新建阶段是禁用的。
    val canManageKey = initial != null

    val save: () -> Unit = {
        val problem = validate(
            baseUrl = baseUrl,
            modelId = modelId,
            temperature = temperature,
            maxOutputTokens = maxOutputTokens,
            timeoutMs = timeoutMs,
        )
        validationError = problem
        if (problem == null) {
            onSaveConfig(
                buildConfig(
                    initial = initial,
                    kind = kind,
                    displayName = displayName,
                    baseUrl = baseUrl,
                    modelId = modelId,
                    temperature = temperature,
                    maxOutputTokens = maxOutputTokens,
                    timeoutMs = timeoutMs,
                    supportsStream = supportsStream,
                    supportsMultiTurn = supportsMultiTurn,
                ),
            )
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(
            title = if (initial == null) "添加服务商" else "编辑服务商",
            onBack = onBack,
            showDivider = false,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            ReadingColumn(modifier = Modifier.padding(bottom = Space.xxl)) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(Space.xl),
                ) {
                    // --- 类型 -------------------------------------------------
                    FormSection(title = "服务商类型") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(VariableCornerShape(Radius.sm))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(3.dp),
                        ) {
                            ProviderKind.entries.forEach { candidate ->
                                SegmentedOption(
                                    label = kindLabelOf(candidate),
                                    isSelected = kind == candidate,
                                    onClick = { kind = candidate },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    // --- 基本信息 ---------------------------------------------
                    FormSection(title = "基本信息") {
                        FormField(
                            label = "显示名称",
                            value = displayName,
                            onValueChange = { displayName = it },
                            placeholder = "例如 DeepSeek 官方",
                        )
                        HairlineDivider()
                        FormField(
                            label = "接口地址（Base URL）",
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            placeholder = "https://api.deepseek.com/v1",
                            keyboardType = KeyboardType.Uri,
                        )
                        HairlineDivider()
                        FormField(
                            label = "模型 ID",
                            value = modelId,
                            onValueChange = { modelId = it },
                            placeholder = "例如 deepseek-chat",
                        )
                        ModelPicker(
                            kind = kind,
                            currentModelId = modelId,
                            initialModelId = initial?.modelId,
                            expanded = modelsExpanded,
                            onToggle = { modelsExpanded = !modelsExpanded },
                            onSelect = { modelId = it },
                        )
                    }

                    // --- API Key ----------------------------------------------
                    if (kind == ProviderKind.WORKBUDDY) {
                        // WorkBuddy 的模型统一使用设置页里的账号授权 token，没有单独的 API Key。
                        FormSection(title = "账号授权") {
                            StatusPill(text = "使用 WorkBuddy 登录态", tone = PillTone.NEUTRAL)
                            Text(
                                text = "无需填写 API Key，在设置页完成 WorkBuddy 登录即可。",
                                style = MaterialTheme.typography.bodySmall,
                                color = extra.textSecondary,
                            )
                        }
                    } else FormSection(title = "API Key") {
                        StatusPill(
                            text = when {
                                !canManageKey -> "先保存配置"
                                hasKey -> "密钥已保存"
                                else -> "尚未保存密钥"
                            },
                            tone = when {
                                !canManageKey -> PillTone.NEUTRAL
                                hasKey -> PillTone.SUCCESS
                                else -> PillTone.WARNING
                            },
                        )
                        OutlinedTextField(
                            value = apiKeyInput,
                            onValueChange = { apiKeyInput = it },
                            placeholder = {
                                Text(
                                    text = if (hasKey) "已保存，留空则不修改" else "填入 API Key",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = extra.textTertiary,
                                )
                            },
                            singleLine = true,
                            enabled = canManageKey,
                            textStyle = MaterialTheme.typography.bodyLarge,
                            shape = VariableCornerShape(Radius.sm),
                            // 明文绝不上屏。连掩码也不回填——掩码同样泄漏密钥前缀/后缀。
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = {
                                    val id = initial?.id
                                    // 只在用户真的输入了内容时才保存：留空绝不触发写入，
                                    // 否则空串会被仓库层当作「删除密钥」。
                                    if (id != null && apiKeyInput.isNotBlank()) {
                                        onSaveApiKey(id, apiKeyInput)
                                    }
                                },
                                enabled = canManageKey && apiKeyInput.isNotBlank(),
                                contentPadding = PaddingValues(horizontal = Space.sm),
                            ) {
                                Text(
                                    text = "保存密钥",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (canManageKey && apiKeyInput.isNotBlank()) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        extra.textTertiary
                                    },
                                )
                            }
                            Spacer(Modifier.weight(1f))
                            if (hasKey) {
                                TextButton(
                                    onClick = { initial?.id?.let(onDeleteApiKey) },
                                    contentPadding = PaddingValues(horizontal = Space.sm),
                                ) {
                                    Text(
                                        text = "删除已存密钥",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = extra.danger,
                                    )
                                }
                            }
                        }
                    }

                    // --- 生成参数 ---------------------------------------------
                    FormSection(title = "生成参数") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "温度",
                                style = MaterialTheme.typography.bodyLarge,
                                color = extra.textPrimary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = formatTemperature(temperature),
                                style = MaterialTheme.typography.bodyMedium,
                                color = extra.textSecondary,
                            )
                        }
                        Slider(
                            value = temperature,
                            onValueChange = { temperature = it },
                            valueRange = TEMPERATURE_MIN..TEMPERATURE_MAX,
                            // 不设 steps：连续可调更适合调温度，分成几档反而限制用户。
                        )
                        HairlineDivider()
                        FormField(
                            label = "最大输出 tokens",
                            value = maxOutputTokens,
                            onValueChange = { maxOutputTokens = it.filter { ch -> ch.isDigit() } },
                            placeholder = DEFAULT_MAX_OUTPUT_TOKENS.toString(),
                            keyboardType = KeyboardType.Number,
                        )
                        HairlineDivider()
                        FormField(
                            label = "超时（毫秒）",
                            value = timeoutMs,
                            onValueChange = { timeoutMs = it.filter { ch -> ch.isDigit() } },
                            placeholder = DEFAULT_TIMEOUT_MS.toString(),
                            keyboardType = KeyboardType.Number,
                        )
                    }

                    // --- 能力开关 ---------------------------------------------
                    FormSection(title = "能力") {
                        SwitchRow(
                            title = "支持流式输出",
                            checked = supportsStream,
                            onCheckedChange = { supportsStream = it },
                        )
                        HairlineDivider()
                        SwitchRow(
                            title = "支持多轮对话",
                            checked = supportsMultiTurn,
                            onCheckedChange = { supportsMultiTurn = it },
                        )
                    }
                }
            }
        }

        // 底部固定操作栏：校验错误 + 保存按钮，长表单滑到哪都能直接保存。
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background),
        ) {
            HairlineDivider()
            ReadingColumn(
                modifier = Modifier.padding(top = Space.sm, bottom = Space.md),
            ) {
                val errorText = validationError
                if (errorText != null) {
                    // 校验错误没有「重试」语义，也不该伪装成可重试的系统错误：
                    // 只借 ErrorCallout 的视觉与文案层级，不传 onRetry。
                    ErrorCallout(
                        error = AppError(code = ErrorCode.UNKNOWN, message = errorText),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = Space.sm),
                    )
                }
                Button(
                    onClick = save,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = adaptive.buttonMinHeight),
                    shape = VariableCornerShape(Radius.md),
                ) {
                    Text(
                        text = "保存配置",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 校验与组装：纯函数，便于单测、也便于把「界面按下按钮」与「配置如何构造」分开。
// ---------------------------------------------------------------------------

/**
 * 校验表单。返回 null 表示通过，否则返回给用户看的中文原因。
 *
 * 只校验**能确定错**的东西（空值、协议、范围）。不去探测地址是否真的可达——
 * 那是「连接测试」的职责，在这里假装验证会让用户以为地址已被确认可用。
 */
private fun validate(
    baseUrl: String,
    modelId: String,
    temperature: Float,
    maxOutputTokens: String,
    timeoutMs: String,
): String? {
    if (baseUrl.isBlank()) return "接口地址不能为空"
    val trimmed = baseUrl.trim()
    if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
        return "接口地址必须以 http:// 或 https:// 开头"
    }
    // 明文 http 允许（本地自建的兼容服务常见），但提醒一句——不阻断。
    if (modelId.isBlank()) return "模型 ID 不能为空"
    if (temperature < TEMPERATURE_MIN || temperature > TEMPERATURE_MAX) {
        return "温度必须在 " + TEMPERATURE_MIN + " 到 " + TEMPERATURE_MAX + " 之间"
    }
    val tokens = maxOutputTokens.toIntOrNull()
    if (tokens == null || tokens <= 0) return "最大输出 tokens 必须是正整数"
    val timeout = timeoutMs.toLongOrNull()
    if (timeout == null || timeout <= 0L) return "超时必须为正整数毫秒"
    return null
}

/**
 * 组装要落库的配置。
 *
 * `hasKey` 传的是**原有值**：本方法不写密钥，仓库层也明确忽略这个字段，
 * 这里保持原值只是为了让 UI 状态一致（避免「保存后密钥状态闪成未配置」）。
 *
 * 新建时 id 用时间戳生成：id 是主键，必须唯一；空串会让新建项互相覆盖。
 */
private fun buildConfig(
    initial: AiProviderConfig?,
    kind: ProviderKind,
    displayName: String,
    baseUrl: String,
    modelId: String,
    temperature: Float,
    maxOutputTokens: String,
    timeoutMs: String,
    supportsStream: Boolean,
    supportsMultiTurn: Boolean,
): AiProviderConfig {
    val id = initial?.id
        ?: ("provider_" + System.currentTimeMillis().toString())
    return AiProviderConfig(
        id = id,
        kind = kind,
        displayName = displayName.trim().ifBlank { kindDefaultName(kind) },
        baseUrl = baseUrl.trim(),
        modelId = modelId.trim(),
        hasKey = initial?.hasKey == true,
        supportsStream = supportsStream,
        supportsMultiTurn = supportsMultiTurn,
        maxContextTokens = initial?.maxContextTokens,
        temperature = temperature.toDouble(),
        maxOutputTokens = maxOutputTokens.toIntOrNull() ?: DEFAULT_MAX_OUTPUT_TOKENS,
        timeoutMs = timeoutMs.toLongOrNull() ?: DEFAULT_TIMEOUT_MS,
        isDefaultForSummary = initial?.isDefaultForSummary == true,
        isDefaultForChat = initial?.isDefaultForChat == true,
        disabledReason = initial?.disabledReason,
    )
}

/** 名字留空时的兜底，避免列表里出现一行没有标题的服务商。 */
private fun kindDefaultName(kind: ProviderKind): String = when (kind) {
    ProviderKind.DEEPSEEK -> "DeepSeek"
    ProviderKind.OPENAI_COMPATIBLE -> "兼容 API"
    ProviderKind.WORKBUDDY -> "WorkBuddy"
}

/** 与 ModelsScreen 的同名映射保持一致；两处都穷尽 when，加 kind 时都会报错。 */
private fun kindLabelOf(kind: ProviderKind): String = when (kind) {
    ProviderKind.DEEPSEEK -> "DeepSeek"
    ProviderKind.OPENAI_COMPATIBLE -> "兼容 API"
    ProviderKind.WORKBUDDY -> "WorkBuddy"
}

/**
 * 「选择模型」的可展开候选列表：常见模型 ID 建议，点选直接填入模型 ID 输入框。
 * 手输永远可用，候选项只做快捷填充；当前已保存的模型 ID 不在建议里时补到最前。
 */
private fun modelSuggestions(kind: ProviderKind, currentId: String?): List<String> {
    val presets = when (kind) {
        ProviderKind.DEEPSEEK -> listOf("deepseek-chat", "deepseek-reasoner")
        ProviderKind.WORKBUDDY -> listOf("deepseek-chat")
        ProviderKind.OPENAI_COMPATIBLE -> listOf(
            "gpt-4o-mini",
            "gpt-4o",
            "qwen-plus",
            "glm-4-plus",
        )
    }
    val current = currentId?.trim().orEmpty()
    return if (current.isNotBlank() && current !in presets) listOf(current) + presets else presets
}

/** "0.70" 这种两位小数，够用且不会因浮点误差显示成 0.69999999。 */
private fun formatTemperature(value: Float): String {
    val scaled = (value * 100f).toInt()
    val intPart = scaled / 100
    val frac = scaled % 100
    val fracText = if (frac < 10) "0" + frac else frac.toString()
    return intPart.toString() + "." + fracText
}

// ---------------------------------------------------------------------------
// 私有小组件
// ---------------------------------------------------------------------------

/** 表单分组：缩进小标题 + 卡片容器（surface 底 + 大圆角）。 */
@Composable
private fun FormSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        SectionLabel(
            text = title,
            modifier = Modifier.padding(horizontal = Space.xs),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(VariableCornerShape(Radius.lg))
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = adaptive.cardPadding, vertical = Space.md),
            verticalArrangement = Arrangement.spacedBy(Space.md),
            content = content,
        )
    }
}

/** 一行输入。label 放外面，避免占位与浮标同时出现挤在一起。 */
@Composable
private fun FormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    val extra = LocalBiliMindExtra.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
        )
        Spacer(Modifier.height(Space.xs))
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge,
            placeholder = {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textTertiary,
                )
            },
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            shape = VariableCornerShape(Radius.sm),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 两栏开关行：左侧标题，右侧开关。手机竖屏下比横排两个按钮清楚。 */
@Composable
private fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = extra.textPrimary,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(Space.md))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * 类型选项：Apple 分段控件里的一段，选中为白底/卡片色 + 主文字。
 * 带 RadioButton 角色与 selected 语义，不是只靠颜色区分选中态。
 */
@Composable
private fun SegmentedOption(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    Box(
        modifier = modifier
            .clip(VariableCornerShape(Radius.xs))
            .background(
                if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent,
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = isSelected }
            .padding(horizontal = Space.xs, vertical = Space.sm),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (isSelected) extra.textPrimary else extra.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 模型选择器：一个可展开 / 收起的行，展开后列出 [modelSuggestions]；
 * 点选候选项直接回填模型 ID（纯快捷填充，不改变手输与校验逻辑）。
 */
@Composable
private fun ModelPicker(
    kind: ProviderKind,
    currentModelId: String,
    initialModelId: String?,
    expanded: Boolean,
    onToggle: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val primary = MaterialTheme.colorScheme.primary
    val options = remember(kind, initialModelId) {
        modelSuggestions(kind, initialModelId)
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClick = onToggle)
                .padding(vertical = Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (expanded) "收起模型列表" else "选择模型",
                style = MaterialTheme.typography.labelLarge,
                color = primary,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (expanded) {
                    Icons.Outlined.KeyboardArrowUp
                } else {
                    Icons.Outlined.KeyboardArrowDown
                },
                contentDescription = if (expanded) "收起模型列表" else "展开模型列表",
                tint = primary,
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(VariableCornerShape(Radius.sm))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                options.forEachIndexed { index, option ->
                    val isSelected = currentModelId.trim() == option
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.RadioButton) { onSelect(option) }
                            .semantics { this.selected = isSelected }
                            .padding(horizontal = Space.md, vertical = Space.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = option,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (isSelected) primary else extra.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (isSelected) {
                            Spacer(Modifier.width(Space.sm))
                            Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = "已选择",
                                tint = primary,
                            )
                        }
                    }
                    if (index < options.lastIndex) {
                        HairlineDivider(modifier = Modifier.padding(horizontal = Space.md))
                    }
                }
            }
        }
    }
}

// --- 默认值 -----------------------------------------------------------------
//
// 这些是有意的产品默认，不是从别处抄来的常量：
// 温度 0.7 适合总结这类需要稳定又要有点表达力的任务；
// 4096 输出 token 覆盖绝大多数总结；超时 60s 给长文本留够时间。
private const val DEFAULT_TEMPERATURE = 0.7
private const val DEFAULT_MAX_OUTPUT_TOKENS = 4096
private const val DEFAULT_TIMEOUT_MS = 60_000L
private const val TEMPERATURE_MIN = 0f
private const val TEMPERATURE_MAX = 2f
