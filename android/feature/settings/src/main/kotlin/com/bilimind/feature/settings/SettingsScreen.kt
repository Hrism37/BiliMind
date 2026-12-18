package com.bilimind.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.repo.DarkMode
import com.bilimind.core.common.repo.UserPreferences
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space

/**
 * 设置页的订阅入口：只做 StateFlow → UI 的接线。
 *
 * 与 [SettingsScreen] 分开的理由和其它页面一致：Screen 只吃纯数据 + 回调，
 * 便于预览与 UI 测试。
 */
@Composable
fun SettingsRoute(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
) {
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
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
    )
}

/**
 * 设置页。
 *
 * 结构取舍：四组（外观 / 下载 / 转写 / 关于）纵向排列，每个设置项是「左侧标题+副标题、
 * 右侧控件」的两栏行——手机小屏上这是唯一不需要横向滚动的排法。
 *
 * **所有改动即时生效、即时落盘**，没有「保存」按钮：设置项全是幂等的开关和档位，
 * 攒一批再保存只会制造「我改了但没生效」的疑问。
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
) {
    val extra = LocalBiliMindExtra.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // 顶栏自绘：只要返回 + 标题 + 一个说明，用 TopAppBar 会引入 Experimental。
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
                text = "设置",
                style = MaterialTheme.typography.titleLarge,
                color = extra.textPrimary,
            )
        }

        // 错误条贴顶部：「设置没保存成功」如果被滚出屏幕，用户会以为已经保存了。
        if (error != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(extra.danger.copy(alpha = 0.12f))
                    .padding(start = Space.lg, end = Space.sm, top = Space.sm, bottom = Space.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.danger,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismissError) {
                    Text(
                        text = "知道了",
                        style = MaterialTheme.typography.labelMedium,
                        color = extra.danger,
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.lg)
                .padding(bottom = Space.huge),
            verticalArrangement = Arrangement.spacedBy(Space.md),
        ) {
            // ================================================================
            // 外观
            // ================================================================
            GroupTitle("外观")

            // 主题三选。真实枚举是 DarkMode.SYSTEM / LIGHT / DARK（core:common）。
            SettingRow(
                title = "主题",
                subtitle = "跟随系统会随手机的深色模式切换。",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                    DarkMode.entries.forEach { mode ->
                        ChoicePill(
                            label = darkModeLabel(mode),
                            selected = preferences.darkMode == mode,
                            onClick = { onDarkMode(mode) },
                        )
                    }
                }
            }

            // AMOLED 只在深色下有意义：浅色主题本来就没有「纯黑背景」这个概念。
            // 禁用而不是隐藏——用户需要知道「有这个开关，只是现在不适用」，
            // 藏起来会让他在切到深色后找不到它。
            // 是否处于深色由「偏好 + 系统」共同决定，和 BiliMindTheme 的算法保持同一规则。
            // 这里直接用 isSystemInDarkTheme() 而不是读 LocalBiliMindExtra.isAmoled：
            // 后者反映的是「主题当前是否 AMOLED」，拿它判断可用性会形成自我指涉
            // （amoled 关着时它永远是 false，开关就永久禁用了）。
            val systemDark = isSystemInDarkTheme()
            val amoledEnabled = when (preferences.darkMode) {
                DarkMode.DARK -> true
                DarkMode.LIGHT -> false
                DarkMode.SYSTEM -> systemDark
            }
            SettingRow(
                title = "AMOLED 纯黑背景",
                subtitle = if (amoledEnabled) {
                    "把深色背景压到纯黑，OLED 屏更省电。"
                } else {
                    "仅在深色主题下可用：浅色主题没有纯黑背景可省。"
                },
                rowAlpha = if (amoledEnabled) 1f else 0.5f,
            ) {
                Switch(
                    checked = preferences.amoledBlack,
                    onCheckedChange = onAmoled,
                    enabled = amoledEnabled,
                )
            }

            // ================================================================
            // 下载
            // ================================================================
            GroupTitle("下载")

            SettingRow(
                title = "并发数",
                subtitle = "当前 " + preferences.downloadConcurrency + " 路。"
                    + "最多 " + CONCURRENCY_MAX + " 路——B站有风控，再多只会自我限流；"
                    + "最少 1 路，否则等于不下载。",
            ) {
                // 值文本放在滑块上方，因为滑块本身不显示数值。
                Text(
                    text = preferences.downloadConcurrency.toString(),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.width(28.dp),
                )
            }
            Slider(
                value = preferences.downloadConcurrency.toFloat(),
                onValueChange = { onDownloadConcurrency(it.toInt()) },
                // 1..8 共 8 个整数档：steps = 档位数 - 2 = 6。
                valueRange = CONCURRENCY_MIN.toFloat()..CONCURRENCY_MAX.toFloat(),
                steps = CONCURRENCY_MAX - CONCURRENCY_MIN - 1,
            )

            SettingRow(
                title = "分块大小",
                subtitle = "当前 " + formatChunkSize(preferences.downloadChunkSizeBytes)
                    + "。块越小越多连接、越容易续传，HTTP 开销也越大；"
                    + "实现层对小于 256 KB 的值会兜底抬到 256 KB。",
            ) {}
            Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                CHUNK_SIZE_OPTIONS_MB.forEach { mb ->
                    ChoicePill(
                        label = mb.toString() + " MB",
                        selected = preferences.downloadChunkSizeBytes == mb * MIB,
                        onClick = { onChunkSize(mb * MIB) },
                    )
                }
            }

            SettingRow(
                title = "仅 Wi-Fi 下载",
                subtitle = "关掉后允许用移动网络下载，注意流量。",
            ) {
                Switch(
                    checked = preferences.wifiOnlyDownload,
                    onCheckedChange = onWifiOnly,
                )
            }

            // ================================================================
            // 转写
            // ================================================================
            GroupTitle("转写")

            SettingRow(
                title = "默认转写引擎",
                subtitle = "只影响语音转文字，与总结/对话用的模型无关。",
            ) {}
            Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                // TODO(asr-ids)：选项来自 `UserPreferences.defaultAsrProviderId` 的默认值
                // "sensevoice_local" 与 docs/01 里 `id` 的注释（"sensevoice" | "deepseek"）。
                // `:data:asr` 目前还没有实现（模块内无源码），所以**没有权威的 provider id 清单**。
                // 等 ASR 实现落地后，应改为从注入的 `AsrProvider` 注册表枚举，而不是写死这两项。
                ASR_PROVIDER_OPTIONS.forEach { option ->
                    ChoicePill(
                        label = option.label,
                        selected = preferences.defaultAsrProviderId == option.id,
                        onClick = { onDefaultAsrProvider(option.id) },
                    )
                }
            }

            SettingRow(
                title = "转写失败时自动回退",
                subtitle = "字幕缺失或本地转写不可用时，自动换另一个引擎再试。",
            ) {
                Switch(
                    checked = preferences.autoFallbackToAsr,
                    onCheckedChange = onAutoFallback,
                )
            }

            SettingRow(
                title = "保留临时文件",
                subtitle = "保留中间音频与分块文件，便于排查问题，但会占更多存储。",
            ) {
                Switch(
                    checked = preferences.keepTempFiles,
                    onCheckedChange = onKeepTempFiles,
                )
            }

            // ================================================================
            // 关于
            // ================================================================
            GroupTitle("关于")

            SettingRow(
                title = "版本号",
                // feature 模块的 build.gradle.kts 里 `buildFeatures { buildConfig = false }`，
                // 所以这里既拿不到本模块的 BuildConfig，也不该去依赖 :app 的 BuildConfig
                // （那会让 feature 反向依赖宿主，依赖方向被破坏）。版本号由 :app 在接线时
                // 作为参数传入，或后续在 core:common 里放一个由 :app 填充的常量。
                subtitle = "由 :app 注入，当前未接入显示。",
            ) {}

            SettingRow(
                title = "开源许可证",
                subtitle = "第三方库列表与许可证文本。",
            ) {
                TextButton(onClick = { /* TODO(licenses)：接入许可证列表页 */ }) {
                    Text(
                        text = "查看",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            SettingRow(
                title = "关于 BiliMind",
                subtitle = "本地优先的 B站视频解析与 AI 总结工具。数据默认留在本机，"
                    + "只有 AI 请求会发往用户自己配置的服务商。",
            ) {}
        }
    }
}

// ---------------------------------------------------------------------------
// 小组件（本文件私有）
// ---------------------------------------------------------------------------

/** 分组标题。比正文更小、全大写式克制，只做分隔不抢视觉。 */
@Composable
private fun GroupTitle(text: String) {
    val extra = LocalBiliMindExtra.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = extra.textTertiary,
        modifier = Modifier.padding(top = Space.lg),
    )
}

/**
 * 两栏设置行：左标题+副标题，右控件。
 *
 * [rowAlpha] 用来表现「该项当前不可用」，作用于整行文字而**不作用于控件本身**——
 * 控件的 enabled 状态由调用方设置，两者叠加才是完整的禁用表达。
 */
@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    rowAlpha: Float = 1f,
    control: @Composable () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .alpha(rowAlpha),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = extra.textPrimary,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = extra.textTertiary,
            )
        }
        Spacer(Modifier.width(Space.md))
        control()
    }
}

/** 单选药丸。选中时描边色 + 淡底，未选中是普通文字块。 */
@Composable
private fun ChoicePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val accent = MaterialTheme.colorScheme.primary
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(Radius.pill))
            .background(if (selected) accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = Space.md, vertical = Space.sm),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) accent else extra.textSecondary,
        )
    }
}

// ---------------------------------------------------------------------------
// 纯函数映射与常量
// ---------------------------------------------------------------------------

/**
 * `DarkMode` → 中文标签。
 *
 * 写成穷尽 `when` 而不是查表：枚举将来加成员时编译器会强制补文案，
 * 查表则会静默回落到默认值，界面上出现一个叫「系统」的错误选项。
 */
private fun darkModeLabel(mode: DarkMode): String = when (mode) {
    DarkMode.SYSTEM -> "跟随系统"
    DarkMode.LIGHT -> "浅色"
    DarkMode.DARK -> "深色"
}

/** 把字节数显示成 "2 MB" / "512 KB"，用于副标题里的当前值。 */
private fun formatChunkSize(bytes: Long): String {
    if (bytes <= 0L) return "未知"
    return if (bytes % MIB == 0L) {
        (bytes / MIB).toString() + " MB"
    } else {
        (bytes / 1024L).toString() + " KB"
    }
}

/**
 * 转写引擎选项。
 *
 * **这是一个推断列表，不是权威清单**：`UserPreferences.defaultAsrProviderId` 的默认值是
 * `"sensevoice_local"`，`docs/01-技术实施方案.md` 里 `AsrProvider.id` 的注释写的是
 * `"sensevoice" | "deepseek"`，而 `:data:asr` 模块目前没有源码。
 * 取交集 + 默认值，只列这两项，等实现落地后改为从注册表枚举。
 */
private val ASR_PROVIDER_OPTIONS: List<AsrOption> = listOf(
    AsrOption(id = "sensevoice_local", label = "本地 SenseVoice"),
    AsrOption(id = "deepseek", label = "DeepSeek 云端"),
)

private data class AsrOption(val id: String, val label: String)

/**
 * 与 `DataStorePreferencesStore` 中的同名常量保持一致。
 *
 * 那两处是 private 的读时兜底，这里是写时收口；两边同值才不会出现
 * 「设置页显示 9、读回来却是 8」这种对不上的现象。
 */
private const val CONCURRENCY_MIN = 1
private const val CONCURRENCY_MAX = 8

/** 分块选项：1 / 2 / 4 / 8 MB。下限 256 KB 由实现兜底，不作为可选项。 */
private val CHUNK_SIZE_OPTIONS_MB: List<Long> = listOf(1L, 2L, 4L, 8L)

private const val MIB = 1024L * 1024L
