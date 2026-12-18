package com.bilimind.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.DarkMode
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.common.repo.UserPreferences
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
import kotlin.math.roundToInt

/**
 * 设置页的订阅入口：只做 StateFlow → UI 接线。
 *
 * [onOpenModels] 与 [appVersion] 是**必填**参数：feature 模块不能依赖 `:app`，
 * 既拿不到模型页的导航目标，也读不到 `com.bilimind.app.BuildConfig.VERSION_NAME`。
 * 做成必填而不是默认空值，是为了让 `:app` 漏接时在编译期就暴露，而不是上线后
 * 留下一个点了没反应的「管理」入口或永远显示「未接入」的版本号。
 */
@Composable
fun SettingsRoute(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenModels: () -> Unit,
    appVersion: String,
) {
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val providers by viewModel.providers.collectAsStateWithLifecycle()
    SettingsScreen(
        preferences = preferences,
        error = error,
        onBack = onBack,
        onDismissError = viewModel::dismissError,
        onDarkMode = viewModel::setDarkMode,
        onAmoled = viewModel::setAmoled,
        onDownloadConcurrency = viewModel::setDownloadConcurrency,
        onChunkSize = viewModel::setChunkSize,
        onWifiOnly = viewModel::setWifiOnly,
        onDefaultAsrProvider = viewModel::setDefaultAsrProvider,
        onAutoFallback = viewModel::setAutoFallback,
        onKeepTempFiles = viewModel::setKeepTempFiles,
        onOpenModels = onOpenModels,
        appVersion = appVersion,
        onLastParseMode = viewModel::setLastParseMode,
        onDefaultSummaryProvider = viewModel::setDefaultSummaryProvider,
        onDefaultChatProvider = viewModel::setDefaultChatProvider,
        providers = providers,
    )
}

/**
 * 设置页。
 *
 * 版式：Editorial Minimalism——[SectionLabel] 分组、行 + [HairlineDivider] 分隔，
 * 不把每一项包成一张卡片（卡片会把 8 组设置切成一堵墙，扫读时找不到组边界）。
 * 所有改动点击即生效、即落盘，没有「保存」按钮：设置项全是幂等的开关与档位，
 * 攒一批再保存只会制造「我改了但还没生效」的疑问。
 *
 * 参数兼容：前十三个参数保持旧签名顺序，新增参数全部带默认值追加在其后，
 * 旧的具名/位置调用（到 `modifier` 为止）仍然可编译。
 *
 * - [onOpenModels] 为 null 时「模型管理」行只显示「未接入」文本而不是假按钮；
 *   [SettingsRoute] 一定传入非空回调。
 * - [appVersion] 为空时版本行显示「版本信息未接入」，不编造版本号。
 * - [providers] 是模型仓库的只读投影；默认总结 / 对话模型选项由它生成。
 *   当 [providers] 非空时，选中态以模型仓库里的 `isDefaultForSummary` /
 *   `isDefaultForChat` 为准（模型页的「总结默认」PILL 读的是同一标记），
 *   这样两个页面不会各显示一个「默认」；列表为空（尚未注入仓库或正在加载）时
 *   退回偏好里的 `defaultSummaryProviderId` / `defaultChatProviderId`。
 */
@Composable
fun SettingsScreen(
    preferences: UserPreferences,
    error: String?,
    onBack: () -> Unit,
    onDismissError: () -> Unit,
    onDarkMode: (DarkMode) -> Unit,
    onAmoled: (Boolean) -> Unit,
    onDownloadConcurrency: (Int) -> Unit,
    onChunkSize: (Long) -> Unit,
    onWifiOnly: (Boolean) -> Unit,
    onDefaultAsrProvider: (String) -> Unit,
    onAutoFallback: (Boolean) -> Unit,
    onKeepTempFiles: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onOpenModels: (() -> Unit)? = null,
    appVersion: String = "",
    onLastParseMode: (ParseMode) -> Unit = {},
    onDefaultSummaryProvider: (String) -> Unit = {},
    onDefaultChatProvider: (String) -> Unit = {},
    providers: List<AiProviderConfig> = emptyList(),
) {
    val extra = LocalBiliMindExtra.current

    // AMOLED 纯黑只在深色下有意义：浅色主题没有纯黑背景可省电。跟随系统时
    // 按系统当前是否深色推导，用户不必先把主题切成「深色」才能开这一项。
    val amoledEnabled = preferences.darkMode == DarkMode.DARK ||
        (preferences.darkMode == DarkMode.SYSTEM && isSystemInDarkTheme())

    // 先看模型仓库的默认标记，再退回偏好：双写后两处一致，但模型页可以单独改标记，
    // 以仓库为准才能让「刚刚在模型页设的默认」回到设置页时立刻显示出来。
    val summaryDefaultId = if (providers.isNotEmpty()) {
        providers.firstOrNull { it.isDefaultForSummary }?.id.orEmpty()
    } else {
        preferences.defaultSummaryProviderId
    }
    val chatDefaultId = if (providers.isNotEmpty()) {
        providers.firstOrNull { it.isDefaultForChat }?.id.orEmpty()
    } else {
        preferences.defaultChatProviderId
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(title = "设置", onBack = onBack)

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            // ErrorCallout 没有关闭按钮；设置页的错误条会一直挂着，补一个「知道了」，
            // 用户下次成功写入时也会自动清掉。
            val errorText = error
            if (errorText != null) {
                ReadingColumn(modifier = Modifier.padding(top = Space.sm)) {
                    ErrorCallout(
                        error = AppError(code = ErrorCode.UNKNOWN, message = errorText),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(
                        onClick = onDismissError,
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

            ReadingColumn(modifier = Modifier.padding(bottom = Space.huge)) {

                // 1. 外观 ------------------------------------------------------
                SettingsSection("外观") {
                    ChoiceSettingRow(
                        title = "暗色模式",
                        subtitle = "「跟随系统」会随手机的深色模式自动切换。",
                    ) {
                        SelectPillGroup {
                            DarkMode.entries.forEach { mode ->
                                SelectPill(
                                    label = darkModeLabel(mode),
                                    isSelected = preferences.darkMode == mode,
                                    onClick = { onDarkMode(mode) },
                                )
                            }
                        }
                    }
                    HairlineDivider()
                    SettingRow(
                        title = "AMOLED 纯黑背景",
                        subtitle = if (amoledEnabled) {
                            "深色下把背景压到纯黑，OLED 屏更省电。"
                        } else {
                            "仅在深色或跟随系统的深色环境下可用。"
                        },
                        enabled = amoledEnabled,
                    ) {
                        Switch(
                            checked = preferences.amoledBlack,
                            onCheckedChange = onAmoled,
                            enabled = amoledEnabled,
                        )
                    }
                    HairlineDivider()
                }

                // 2. 视频处理 --------------------------------------------------
                SettingsSection("视频处理") {
                    ChoiceSettingRow(
                        title = "默认解析模式",
                        subtitle = "AI 模式转写后继续生成总结；仅转文字只保留转写稿，不调用大模型。",
                    ) {
                        SelectPillGroup {
                            ParseMode.entries.forEach { mode ->
                                SelectPill(
                                    label = parseModeLabel(mode),
                                    isSelected = preferences.lastParseMode == mode,
                                    onClick = { onLastParseMode(mode) },
                                )
                            }
                        }
                    }
                    HairlineDivider()
                    SettingRow(
                        title = "自动回退 ASR",
                        subtitle = "字幕缺失或本地转写不可用时，自动换另一个引擎再试。",
                    ) {
                        Switch(
                            checked = preferences.autoFallbackToAsr,
                            onCheckedChange = onAutoFallback,
                        )
                    }
                    HairlineDivider()
                    SettingRow(
                        title = "保留临时文件",
                        subtitle = "保留中间音频与分块文件，便于排查问题，但会占更多存储。",
                    ) {
                        Switch(
                            checked = preferences.keepTempFiles,
                            onCheckedChange = onKeepTempFiles,
                        )
                    }
                    HairlineDivider()
                    // 阅读偏好的编辑入口在转写阅读页的排版栏里（ReaderDisplay 的档位），
                    // 设置页只做只读回显，避免同一份偏好出现两套不一致的档位。
                    SettingRow(
                        title = "阅读偏好",
                        subtitle = "字号 " + formatScale(preferences.readerFontScale) +
                            "× · 行高 " + formatScale(preferences.readerLineHeightScale) +
                            "× · 段距 " + preferences.readerParagraphGapDp +
                            " dp。在阅读页的排版栏里调整，这里只读展示当前值。",
                    )
                    HairlineDivider()
                }

                // 3. ASR --------------------------------------------------------
                SettingsSection("ASR") {
                    ChoiceSettingRow(
                        title = "默认转写引擎",
                        subtitle = "只影响语音转文字，与总结、对话使用的模型无关。",
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
                            SelectPillGroup {
                                ASR_PROVIDER_OPTIONS.forEach { option ->
                                    SelectPill(
                                        label = option.label,
                                        isSelected = preferences.defaultAsrProviderId == option.id,
                                        onClick = { onDefaultAsrProvider(option.id) },
                                    )
                                }
                            }
                            AsrStatusLine(preferences.defaultAsrProviderId)
                        }
                    }
                    HairlineDivider()
                }

                // 4. AI 模型 ----------------------------------------------------
                SettingsSection("AI 模型") {
                    SettingRow(
                        title = "模型管理",
                        subtitle = if (providers.isEmpty()) {
                            "服务商、API Key 与连接测试都在模型页维护。"
                        } else {
                            "已配置 " + providers.size + " 个服务商；增删改、密钥与连接测试在模型页维护。"
                        },
                    ) {
                        if (onOpenModels != null) {
                            TextButton(
                                onClick = onOpenModels,
                                contentPadding = PaddingValues(horizontal = Space.sm, vertical = Space.xs),
                            ) {
                                Text(
                                    text = "管理",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        } else {
                            Text(
                                text = "未接入",
                                style = MaterialTheme.typography.labelLarge,
                                color = extra.textTertiary,
                            )
                        }
                    }
                    HairlineDivider()
                    ChoiceSettingRow(
                        title = "默认总结模型",
                        subtitle = "总结任务默认使用哪个服务商；会同步模型页的「总结默认」标记。",
                    ) {
                        ModelDefaultOptions(
                            providers = providers,
                            selectedId = summaryDefaultId,
                            onSelect = onDefaultSummaryProvider,
                        )
                    }
                    HairlineDivider()
                    ChoiceSettingRow(
                        title = "默认对话模型",
                        subtitle = "多轮对话默认使用哪个服务商；会同步模型页的「对话默认」标记。",
                    ) {
                        ModelDefaultOptions(
                            providers = providers,
                            selectedId = chatDefaultId,
                            onSelect = onDefaultChatProvider,
                        )
                    }
                    HairlineDivider()
                }

                // 5. 下载管理 ---------------------------------------------------
                SettingsSection("下载管理") {
                    ChoiceSettingRow(
                        title = "下载并发",
                        subtitle = "当前 " + preferences.downloadConcurrency +
                            " 路。最多 8 路——B站有风控，再多只会自我限流；最少 1 路，否则等于不下载。",
                    ) {
                        SelectPillGroup {
                            (CONCURRENCY_MIN..CONCURRENCY_MAX).forEach { count ->
                                SelectPill(
                                    label = count.toString() + " 路",
                                    isSelected = preferences.downloadConcurrency == count,
                                    onClick = { onDownloadConcurrency(count) },
                                )
                            }
                        }
                    }
                    HairlineDivider()
                    val currentChunkBytes = preferences.downloadChunkSizeBytes
                    // 偏好里可能是历史值或非 1/2/4/8 MB 的合法值：把它也放进选项里，
                    // 否则当前值没有任何一个药丸被选中，用户会以为设置丢了。
                    val chunkOptions = if (
                        currentChunkBytes in CHUNK_SIZE_OPTIONS_BYTES || currentChunkBytes <= 0L
                    ) {
                        CHUNK_SIZE_OPTIONS_BYTES
                    } else {
                        (CHUNK_SIZE_OPTIONS_BYTES + currentChunkBytes).sorted()
                    }
                    ChoiceSettingRow(
                        title = "分块大小",
                        subtitle = "当前 " + formatChunkSize(currentChunkBytes) +
                            "。块越小连接越多、续传越细，HTTP 开销也越大；小于 256 KB 的值会被抬到 256 KB。",
                    ) {
                        SelectPillGroup {
                            chunkOptions.forEach { bytes ->
                                SelectPill(
                                    label = formatChunkSize(bytes),
                                    isSelected = currentChunkBytes == bytes,
                                    onClick = { onChunkSize(bytes) },
                                )
                            }
                        }
                    }
                    HairlineDivider()
                    SettingRow(
                        title = "仅 Wi-Fi 下载",
                        subtitle = "关掉后允许用移动网络下载，注意流量。",
                    ) {
                        Switch(
                            checked = preferences.wifiOnlyDownload,
                            onCheckedChange = onWifiOnly,
                        )
                    }
                    HairlineDivider()
                }

                // 6. 存储与缓存 -------------------------------------------------
                SettingsSection("存储与缓存") {
                    // 这里没有放「清理缓存」按钮：feature/settings 既没有缓存目录的访问能力，
                    // 也没有接入真实的清理用例。放一个点不动的按钮比没有按钮更糟，
                    // 所以只如实说明当前能力边界与可行的替代路径。
                    SettingRow(
                        title = "缓存与清理",
                        subtitle = "当前版本尚未接入缓存统计与清理能力：这里不显示估算的缓存大小，" +
                            "也不提供清理按钮。可在系统设置 → 应用 → BiliMind → 存储里清除应用缓存；" +
                            "下载与转写产生的临时文件受「保留临时文件」开关控制。",
                    )
                    HairlineDivider()
                }

                // 7. 隐私与安全 -------------------------------------------------
                SettingsSection("隐私与安全") {
                    SettingRow(
                        title = "本地优先",
                        subtitle = "默认转写使用本机 SenseVoice，不上传音频；解析、下载与转写稿都只存在本机。",
                    )
                    HairlineDivider()
                    SettingRow(
                        title = "云端调用会发送什么",
                        subtitle = "使用云端转写或云端模型时，待处理文本会发送给你在「AI 模型」里配置的服务商；" +
                            "除此之外不向其它第三方上报数据。",
                    )
                    HairlineDivider()
                    SettingRow(
                        title = "凭据存储",
                        subtitle = "API Key 与 WorkBuddy 登录令牌由 Android Keystore 生成的密钥加密后保存在本机；" +
                            "界面不回填明文，日志对 key / token / cookie / authorization 字段自动打码。",
                    )
                    HairlineDivider()
                }

                // 8. 关于 --------------------------------------------------------
                SettingsSection("关于") {
                    SettingRow(
                        title = "版本",
                        subtitle = if (appVersion.isBlank()) {
                            "版本信息未接入（由路由层传入 appVersion）。"
                        } else {
                            "BiliMind " + appVersion
                        },
                    )
                    HairlineDivider()
                    SettingRow(
                        title = "开源组件与许可证",
                        subtitle = "界面与基础设施基于 Kotlin、Jetpack Compose、AndroidX（Room / DataStore / WorkManager / Lifecycle）、" +
                            "OkHttp 与 kotlinx.coroutines 等开源组件；具体许可证条款以各组件上游仓库为准。",
                    )
                    HairlineDivider()
                    SettingRow(
                        title = "关于 BiliMind",
                        subtitle = "本地优先的 B 站视频解析、转写与 AI 总结工具。数据默认留在本机，" +
                            "只有你主动配置的云端请求会离开设备。",
                    )
                    HairlineDivider()
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 私有小组件
// ---------------------------------------------------------------------------

/** 一个设置分组：SectionLabel + 行列表。行与行之间由调用方显式放 [HairlineDivider]。 */
@Composable
private fun SettingsSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    SectionLabel(
        text = title,
        modifier = Modifier.padding(top = Space.xl, bottom = Space.xs),
    )
    Column(modifier = Modifier.fillMaxWidth(), content = content)
}

/**
 * 开关行：左侧标题 + 副标题，右侧开关。
 *
 * [enabled] 为 false 时整行降透明度并把标题压灰：开关本身不可点、原因也写在副标题里，
 * 用户不会去猜「为什么点了没反应」。
 */
@Composable
private fun SettingRow(
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    control: (@Composable () -> Unit)? = null,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = Space.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) extra.textPrimary else extra.textTertiary,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(Space.xs))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enabled) extra.textSecondary else extra.textTertiary,
                )
            }
        }
        if (control != null) {
            Spacer(Modifier.width(Space.md))
            Box(modifier = Modifier.alpha(if (enabled) 1f else 0.5f)) {
                control()
            }
        }
    }
}

/**
 * 选择行：标题 + 副标题在上，选项（药丸组 / 状态行）在下。
 *
 * 为什么不用「左标题右控件」：并发有 8 个选项、模型列表可能十几个服务商，
 * 挤在右栏在手机宽度下必然换行或截断；上下排布对长中文副标题也更友好。
 */
@Composable
private fun ChoiceSettingRow(
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = Space.md),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = extra.textPrimary,
        )
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
            )
        }
        Spacer(Modifier.height(Space.sm))
        content()
    }
}

/**
 * 自动换行的药丸组。
 *
 * 用 [FlowRow] 而不是横向滚动：手机竖屏宽度放不下 8 个并发档位或一长串服务商名，
 * 换行后所有选项都在视野里，不需要用户猜到右边还有内容。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SelectPillGroup(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Space.sm),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
        content = content,
    )
}

/**
 * 单选药丸：选中 = 磁石青描边 + 淡底色；未选中 = 表面底 + 细线描边。
 *
 * 单选框语义（Role.RadioButton + selected）让 TalkBack 能读出「已选中」，
 * 不是只靠颜色区分；这也是这里不用普通 TextButton 的原因。
 */
@Composable
private fun SelectPill(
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
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = if (isSelected) accent else extra.textSecondary,
            maxLines = 1,
        )
    }
}

/**
 * 默认模型选择：状态行（当前 / 未指定 / 已失效）+ 服务商药丸组。
 *
 * 「已失效」分支真实存在：用户删掉模型页里的某个服务商后，偏好里的 id 或数据库标记
 * 可能指向已不存在的数据；这时必须明说并让用户重选，而不是让所有药丸都未选中、
 * 看起来像「什么也没选」。
 */
@Composable
private fun ModelDefaultOptions(
    providers: List<AiProviderConfig>,
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val selected = providers.firstOrNull { it.id == selectedId }
    val dangling = selectedId.isNotBlank() && providers.isNotEmpty() && selected == null
    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            when {
                selected != null -> StatusPill(text = "已选", tone = PillTone.ACCENT)
                dangling -> StatusPill(text = "已失效", tone = PillTone.WARNING)
                selectedId.isNotBlank() -> StatusPill(text = "已选", tone = PillTone.ACCENT)
                else -> StatusPill(text = "未指定", tone = PillTone.NEUTRAL)
            }
            Spacer(Modifier.width(Space.sm))
            Text(
                text = when {
                    selected != null -> "当前默认：" + providerLabel(selected)
                    dangling -> "记录的服务商已不在列表里，重新选一个。"
                    selectedId.isNotBlank() -> "当前默认：" + selectedId
                    else -> "还没有选择默认服务商。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (dangling) extra.warning else extra.textTertiary,
                modifier = Modifier.weight(1f),
            )
        }
        if (providers.isNotEmpty()) {
            SelectPillGroup {
                providers.forEach { provider ->
                    SelectPill(
                        label = providerLabel(provider),
                        isSelected = provider.id == selectedId,
                        onClick = { onSelect(provider.id) },
                    )
                }
            }
        } else {
            Text(
                text = "还没有可选的服务商：先到「模型管理」添加，再回来选默认。",
                style = MaterialTheme.typography.bodySmall,
                color = extra.textTertiary,
            )
        }
    }
}

/** ASR 当前选择的来源与状态说明。 */
@Composable
private fun AsrStatusLine(providerId: String) {
    val extra = LocalBiliMindExtra.current
    val option = ASR_PROVIDER_OPTIONS.firstOrNull { it.id == providerId }
    Row(verticalAlignment = Alignment.CenterVertically) {
        StatusPill(
            text = when {
                option != null -> option.kindText
                providerId.isBlank() -> "未选择"
                else -> "未识别"
            },
            tone = option?.tone ?: PillTone.NEUTRAL,
        )
        Spacer(Modifier.width(Space.sm))
        Text(
            text = if (option != null) {
                "当前：" + option.label + "。实际能否转写、失败后是否自动换引擎（见「自动回退 ASR」），" +
                    "取决于应用装配的 ASR 实现。"
            } else {
                "当前值「" + providerId.ifBlank { "空" } + "」不在可选列表里，重新选择即可修正。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = extra.textTertiary,
            modifier = Modifier.weight(1f),
        )
    }
}

// ---------------------------------------------------------------------------
// 纯映射函数（便于单测，也与其它页面的标签保持一致）
// ---------------------------------------------------------------------------

private fun darkModeLabel(mode: DarkMode): String = when (mode) {
    DarkMode.SYSTEM -> "跟随系统"
    DarkMode.LIGHT -> "浅色"
    DarkMode.DARK -> "深色"
}

private fun parseModeLabel(mode: ParseMode): String = when (mode) {
    ParseMode.AI -> "AI 模式"
    ParseMode.TEXT_ONLY -> "仅转文字"
}

private fun kindName(kind: ProviderKind): String = when (kind) {
    ProviderKind.DEEPSEEK -> "DeepSeek"
    ProviderKind.OPENAI_COMPATIBLE -> "兼容 API"
    ProviderKind.WORKBUDDY -> "WorkBuddy"
}

/** 服务商选项名：显示名留空时退回类型名，避免出现一颗没有文字的空白药丸。 */
private fun providerLabel(provider: AiProviderConfig): String {
    val name = provider.displayName.trim()
    return name.ifBlank { kindName(provider.kind) }
}

/** 把 0.85 这类倍率显示成「0.85」，整数倍率不丢一位小数（1 → 1.0）。 */
private fun formatScale(value: Float): String {
    val hundredths = (value * 100f).roundToInt()
    val whole = hundredths / 100
    val frac = hundredths % 100
    return when {
        frac == 0 -> whole.toString() + ".0"
        frac % 10 == 0 -> whole.toString() + "." + (frac / 10)
        else -> whole.toString() + "." + frac.toString().padStart(2, '0')
    }
}

/** 分块大小展示：整数 MB 显示 MB，否则按 KB，再否则原样字节。 */
private fun formatChunkSize(bytes: Long): String = when {
    bytes <= 0L -> "未知"
    bytes % MIB == 0L -> (bytes / MIB).toString() + " MB"
    bytes % KIB == 0L -> (bytes / KIB).toString() + " KB"
    else -> bytes.toString() + " 字节"
}

// ---------------------------------------------------------------------------
// 常量与选项表
// ---------------------------------------------------------------------------

/** 与 `DataStorePreferencesStore` / `SettingsViewModel` 同值：1 路是下限，8 路是风控上限。 */
private const val CONCURRENCY_MIN = 1
private const val CONCURRENCY_MAX = 8

private const val KIB = 1024L
private const val MIB = 1024L * 1024L

/** 分块大小档位：1 / 2 / 4 / 8 MB（旧的 2 MB 默认仍在新档位里）。 */
private val CHUNK_SIZE_OPTIONS_BYTES: List<Long> =
    listOf(1L, 2L, 4L, 8L).map { it * MIB }

/**
 * ASR 引擎选项。
 *
 * 目前 `:data:asr` 只提供本地 SenseVoice（`AsrConfig` / `SenseVoiceBridge`），
 * 云端选项在偏好与既有设置页里已经存在（`deepseek`），因此保留可选；
 * 状态说明里如实写「取决于应用装配的 ASR 实现」，不承诺一定能用。
 */
private data class AsrOption(
    val id: String,
    val label: String,
    val kindText: String,
    val tone: PillTone,
)

private val ASR_PROVIDER_OPTIONS: List<AsrOption> = listOf(
    AsrOption(id = "sensevoice_local", label = "本地 SenseVoice", kindText = "本地", tone = PillTone.ACCENT),
    AsrOption(id = "deepseek", label = "DeepSeek 云端", kindText = "云端", tone = PillTone.NEUTRAL),
)
