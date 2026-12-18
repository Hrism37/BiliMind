package com.bilimind.feature.models

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 服务商配置编辑页：新建与编辑共用一张表单。
 *
 * 状态机与校验逻辑与旧实现保持一致，只换视觉：
 * - 顶栏用 [TopBar]，表单放在 [ReadingColumn]（宽屏限宽 680dp）；
 * - 分组标题用 [SectionLabel]，字段用统一的 [FormField]；
 * - 密钥状态用 [StatusPill] 表达（已保存 / 未保存 / 先保存配置）；
 * - 校验失败用 [ErrorCallout]（AppError 包装，不带重试——校验错误重试无意义）；
 * - 「保存配置」是唯一的实心主按钮，其余动作是文字按钮。
 *
 * 三条不能动的安全约束：
 * 1. API Key 输入框**永远从空开始**，即使已有密钥；明文绝不上屏、不回填掩码。
 * 2. 新建阶段（`initial == null`）密钥栏禁用：仓库按配置 id 存密钥，还没有 id。
 * 3. 留空绝不触发保存密钥（否则仓库会把空串当作删除密钥）。
 */
@OptIn(ExperimentalLayoutApi::class)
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

    // API Key 输入框：**永远从空开始**，即使已经有密钥。
    var apiKeyInput by remember(initial?.id) { mutableStateOf("") }
    // 保存成功后 ViewModel 会把 epoch 加一，这里据此清空输入框。
    LaunchedEffect(keyInputEpoch) {
        if (keyInputEpoch > 0L) apiKeyInput = ""
    }

    var validationError by remember { mutableStateOf<String?>(null) }

    val hasKey = initial?.hasKey == true
    // 新建时还没有 id，仓库层要靠 id 存密钥，所以密钥栏在新建阶段是禁用的。
    val canManageKey = initial != null

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(
            title = if (initial == null) "添加服务商" else "编辑服务商",
            onBack = onBack,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            ReadingColumn(modifier = Modifier.padding(bottom = Space.huge)) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(Space.xl),
                ) {

                    // --- 类型 -------------------------------------------------
                    FormSection(title = "服务商类型") {
                        // 手写三个可选项而不用 SegmentedButton / FilterChip：
                        // 前者带 Experimental 注解，后者带图标与最小高度，在窄屏上都不如自绘可控。
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Space.sm),
                            verticalArrangement = Arrangement.spacedBy(Space.sm),
                        ) {
                            ProviderKind.entries.forEach { candidate ->
                                KindOption(
                                    label = kindLabelOf(candidate),
                                    isSelected = kind == candidate,
                                    onClick = { kind = candidate },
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
                        FormField(
                            label = "接口地址（Base URL）",
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            placeholder = "https://api.deepseek.com/v1",
                            keyboardType = KeyboardType.Uri,
                        )
                        FormField(
                            label = "模型 ID",
                            value = modelId,
                            onValueChange = { modelId = it },
                            placeholder = "例如 deepseek-chat",
                        )
                    }

                    // --- API Key ----------------------------------------------
                    FormSection(title = "API Key") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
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
                            Spacer(Modifier.width(Space.sm))
                            Text(
                                text = when {
                                    !canManageKey ->
                                        "先保存这条配置，再回来填 API Key：密钥是按配置 ID 存储的。"
                                    hasKey ->
                                        "已保存的密钥不会回填；留空则不修改。"
                                    else ->
                                        "还没有保存密钥。填入后点「保存密钥」。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = extra.textSecondary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        OutlinedTextField(
                            value = apiKeyInput,
                            onValueChange = { apiKeyInput = it },
                            label = { Text(text = if (hasKey) "已保存，留空则不修改" else "填入 API Key") },
                            singleLine = true,
                            enabled = canManageKey,
                            // 明文绝不上屏。连掩码也不回填——掩码同样泄漏密钥前缀/后缀。
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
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
                        Text(
                            text = "温度 " + formatTemperature(temperature) + "（0 最稳定，2 最发散）",
                            style = MaterialTheme.typography.bodySmall,
                            color = extra.textSecondary,
                        )
                        Slider(
                            value = temperature,
                            onValueChange = { temperature = it },
                            valueRange = TEMPERATURE_MIN..TEMPERATURE_MAX,
                            // 不设 steps：连续可调更适合调温度，分成几档反而限制用户。
                        )
                        FormField(
                            label = "最大输出 tokens",
                            value = maxOutputTokens,
                            onValueChange = { maxOutputTokens = it.filter { ch -> ch.isDigit() } },
                            placeholder = DEFAULT_MAX_OUTPUT_TOKENS.toString(),
                            keyboardType = KeyboardType.Number,
                        )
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
                            subtitle = "关掉后总结与对话都会走一次性返回，首字节更慢但兼容性更好。",
                            checked = supportsStream,
                            onCheckedChange = { supportsStream = it },
                        )
                        HairlineDivider()
                        SwitchRow(
                            title = "支持多轮对话",
                            subtitle = "关掉后该服务商只能用于一次性总结。",
                            checked = supportsMultiTurn,
                            onCheckedChange = { supportsMultiTurn = it },
                        )
                    }

                    // --- 校验与保存 -------------------------------------------
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(Space.md),
                    ) {
                        val errorText = validationError
                        if (errorText != null) {
                            // 校验错误没有「重试」语义，也不该伪装成可重试的系统错误：
                            // 只借 ErrorCallout 的视觉与文案层级，不传 onRetry。
                            ErrorCallout(
                                error = AppError(code = ErrorCode.UNKNOWN, message = errorText),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Button(
                            onClick = {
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
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(Radius.md),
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

/** 表单分组：SectionLabel 标题 + 纵向间距固定的字段区。 */
@Composable
private fun FormSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        SectionLabel(text = title)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
            content = content,
        )
    }
}

/** 一行输入。label 放外面而不是用 OutlinedTextField 的 label：占位与浮标同时出现会挤。 */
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
            placeholder = {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textTertiary,
                )
            },
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 两栏开关行：左侧标题 + 副标题，右侧开关。手机竖屏下比横排两个按钮清楚。 */
@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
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
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = extra.textPrimary,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
            )
        }
        Spacer(Modifier.width(Space.md))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * 类型选项：与设置页同样的单选药丸（磁石青描边 + 淡底色），
 * 带 RadioButton 角色与 selected 语义，不是只靠颜色区分选中态。
 */
@Composable
private fun KindOption(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val accent = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(Radius.pill)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(
                color = if (isSelected) accent.copy(alpha = 0.12f) else MaterialTheme.colorScheme.surface,
                shape = shape,
            )
            .border(
                width = 1.dp,
                color = if (isSelected) accent.copy(alpha = 0.6f) else extra.hairline,
                shape = shape,
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { this.selected = isSelected }
            .padding(horizontal = Space.md, vertical = Space.sm),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (isSelected) accent else extra.textSecondary,
            maxLines = 1,
        )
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
