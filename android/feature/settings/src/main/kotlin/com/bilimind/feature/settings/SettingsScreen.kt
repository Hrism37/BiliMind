package com.bilimind.feature.settings

import com.bilimind.core.ui.theme.VariableCornerShape
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.DarkMode
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.common.repo.UserPreferences
import com.bilimind.core.common.repo.WorkBuddyAccount
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.HairlineDivider
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.ReadingColumn
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.component.SectionLabel
import com.bilimind.core.ui.component.StatusPill
import com.bilimind.core.ui.component.TopBar
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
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
    val cookieConfigured by viewModel.cookieConfigured.collectAsStateWithLifecycle()
    val cookieNotice by viewModel.cookieNotice.collectAsStateWithLifecycle()
    val historyNotice by viewModel.historyNotice.collectAsStateWithLifecycle()
    val cookieSavedTick by viewModel.cookieSavedTick.collectAsStateWithLifecycle()
    val workBuddy by viewModel.workBuddy.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // 授权 URL 是一次性事件：先 consume 清空状态，再交给系统浏览器打开。用 authNonce 做 key，
    // 重新发起授权时即使 URL 未变也会再次触发；consume 只清 authUrl 不动 nonce，
    // 因此消费引发的重组不会重复打开浏览器。
    LaunchedEffect(workBuddy.authNonce) {
        val url = workBuddy.authUrl ?: return@LaunchedEffect
        viewModel.consumeWorkBuddyAuthUrl()
        val opened = openWorkBuddyAuthUrl(context, url)
        if (!opened) {
            // 打不开浏览器时轮询没有意义：授权页都出不来，用户不可能完成同意。
            viewModel.reportWorkBuddyAuthUrlOpenFailure(
                "无法打开浏览器完成 WorkBuddy 授权，请确认设备有可用的浏览器后重试。",
            )
        }
    }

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
        onKeepTempFiles = viewModel::setKeepTempFiles,
        onOpenModels = onOpenModels,
        appVersion = appVersion,
        onLastParseMode = viewModel::setLastParseMode,
        onDefaultSummaryProvider = viewModel::setDefaultSummaryProvider,
        onDefaultChatProvider = viewModel::setDefaultChatProvider,
        providers = providers,
        cookieConfigured = cookieConfigured,
        cookieNotice = cookieNotice,
        cookieSavedTick = cookieSavedTick,
        onSaveCookie = viewModel::saveCookie,
        onDeleteCookie = viewModel::deleteCookie,
        onDismissCookieNotice = viewModel::dismissCookieNotice,
        workBuddy = workBuddy,
        onWorkBuddyStartLogin = viewModel::startWorkBuddyLogin,
        onWorkBuddyCancelLogin = viewModel::cancelWorkBuddyLogin,
        onWorkBuddyLogout = viewModel::logoutWorkBuddy,
        onDismissWorkBuddyNotice = viewModel::dismissWorkBuddyNotice,
        onWorkBuddyRefreshModels = viewModel::refreshWorkBuddyModels,
        onClearHistory = viewModel::clearHistory,
        historyNotice = historyNotice,
    )
}

/**
 * 用系统浏览器打开 WorkBuddy 授权页。
 *
 * 为什么用 Intent 交给系统浏览器而不是内置 WebView / Custom Tabs：开放平台授权页需要用户在
 * 已有登录态的浏览器里确认授权，地址栏也能让用户核对域名；内置 WebView 会让用户难以确认
 * 自己在给谁授权，还得自己维护登录态。返回 false 表示没有可用浏览器或系统拒绝启动，
 * 由调用方交回 ViewModel 中止轮询。
 */
private fun openWorkBuddyAuthUrl(context: Context, url: String): Boolean =
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            // 设置页拿到的 context 不保证是 Activity（也可能是 Application）；
            // 非 Activity 上下文启动 Activity 必须带 NEW_TASK，否则抛 AndroidRuntimeException。
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: RuntimeException) {
        // 部分 ROM 对未知 scheme、被禁用的浏览器会抛 SecurityException 等运行时异常。
        false
    }

/**
 * 设置页。
 *
 * 版式：Editorial Minimalism——[SectionLabel] 分组、行 + [HairlineDivider] 分隔，
 * 不把每一项包成一张卡片（卡片会把 8 组设置切成一堵墙，扫读时找不到组边界）。
 * 所有改动点击即生效、即落盘，没有「保存」按钮：设置项全是幂等的开关与档位，
 * 攒一批再保存只会制造「我改了但还没生效」的疑问。
 *
 * 参数兼容：既有参数保持旧签名顺序，新增参数全部带默认值追加在其后，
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
 * - [cookieConfigured] 只回显 B站 Cookie「有没有」，**不携带 Cookie 值**；
 *   [cookieSavedTick] 每次保存成功递增，用来通知界面清空输入草稿（失败时保留，方便重试）。
 * - [workBuddy] 是 WorkBuddy 账号分区的状态投影，同样**不携带 token**；授权 URL 由
 *   [SettingsRoute] 用 Intent 一次性交给系统浏览器打开。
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
    onKeepTempFiles: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    onOpenModels: (() -> Unit)? = null,
    appVersion: String = "",
    onLastParseMode: (ParseMode) -> Unit = {},
    onDefaultSummaryProvider: (String) -> Unit = {},
    onDefaultChatProvider: (String) -> Unit = {},
    providers: List<AiProviderConfig> = emptyList(),
    cookieConfigured: Boolean = false,
    cookieNotice: String? = null,
    cookieSavedTick: Int = 0,
    onSaveCookie: (String) -> Unit = {},
    onDeleteCookie: () -> Unit = {},
    onDismissCookieNotice: () -> Unit = {},
    workBuddy: WorkBuddyUiState = WorkBuddyUiState(),
    onWorkBuddyStartLogin: () -> Unit = {},
    onWorkBuddyCancelLogin: () -> Unit = {},
    onWorkBuddyLogout: () -> Unit = {},
    onDismissWorkBuddyNotice: () -> Unit = {},
    onWorkBuddyRefreshModels: () -> Unit = {},
    onClearHistory: () -> Unit = {},
    historyNotice: String? = null,
) {
    val extra = LocalBiliMindExtra.current
    var confirmClearHistory by remember { mutableStateOf(false) }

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
    // WorkBuddy 账号分区展示「当前仓库里同步了多少个 WorkBuddy 模型」，直接由 provider 列表派生，
    // 不在 ViewModel 里再维护一份可能过期的计数。
    val workBuddyModelCount = providers.count { it.kind == ProviderKind.WORKBUDDY }

    var selectedSectionName by rememberSaveable {
        mutableStateOf(SettingsSection.APPEARANCE.name)
    }
    val selectedSection = SettingsSection.entries.firstOrNull { it.name == selectedSectionName }
        ?: SettingsSection.APPEARANCE
    val expanded = rememberIsExpandedLayout()
    val adaptive = LocalAdaptiveSizes.current

    val errorBlock: @Composable () -> Unit = {
        val errorText = error
        if (errorText != null) {
            ErrorCallout(
                error = AppError(code = ErrorCode.UNKNOWN, message = errorText),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    onClick = onDismissError,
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
    }

    // 当前选中的设置分区的具体内容。手机端按顺序渲染全部分区，平板双栏只渲染选中分区。
    val sectionContent: @Composable (SettingsSection) -> Unit = { section ->
        when (section) {
            SettingsSection.APPEARANCE -> {
                ChoiceSettingRow(title = "外观") {
                    AppleSegmentedControl(
                        options = DarkMode.entries,
                        selected = preferences.darkMode,
                        onSelect = onDarkMode,
                        label = ::darkModeLabel,
                    )
                }
                HairlineDivider()
                SettingRow(title = "AMOLED 纯黑背景", enabled = amoledEnabled) {
                    Switch(
                        checked = preferences.amoledBlack,
                        onCheckedChange = onAmoled,
                        enabled = amoledEnabled,
                    )
                }
            }
            SettingsSection.VIDEO -> {
                ChoiceSettingRow(title = "默认解析模式") {
                    AppleSegmentedControl(
                        options = ParseMode.entries,
                        selected = preferences.lastParseMode,
                        onSelect = onLastParseMode,
                        label = ::parseModeLabel,
                    )
                }
                HairlineDivider()
                SettingRow(title = "保留临时文件") {
                    Switch(
                        checked = preferences.keepTempFiles,
                        onCheckedChange = onKeepTempFiles,
                    )
                }
                HairlineDivider()
                SettingRow(
                    title = "阅读偏好",
                    subtitle = "字号 " + formatScale(preferences.readerFontScale) +
                        "× · 行高 " + formatScale(preferences.readerLineHeightScale) +
                        "× · 段距 " + preferences.readerParagraphGapDp + " dp",
                )
            }
            SettingsSection.BILI_ACCOUNT -> {
                CookieSettingRow(
                    configured = cookieConfigured,
                    notice = cookieNotice,
                    savedTick = cookieSavedTick,
                    onSave = onSaveCookie,
                    onDelete = onDeleteCookie,
                    onDismissNotice = onDismissCookieNotice,
                )
            }
            SettingsSection.MODELS -> {
                SettingRow(
                    title = "模型管理",
                    subtitle = if (providers.isEmpty()) "未配置服务商" else "已配置 " + providers.size + " 个服务商",
                    onClick = onOpenModels,
                    showChevron = onOpenModels != null,
                ) {
                    if (onOpenModels == null) {
                        Text(
                            text = "未接入",
                            style = MaterialTheme.typography.labelLarge,
                            color = extra.textTertiary,
                        )
                    }
                }
                HairlineDivider()
                ChoiceSettingRow(title = "默认总结模型") {
                    ModelDefaultOptions(
                        providers = providers,
                        selectedId = summaryDefaultId,
                        onSelect = onDefaultSummaryProvider,
                    )
                }
                HairlineDivider()
                ChoiceSettingRow(title = "默认对话模型") {
                    ModelDefaultOptions(
                        providers = providers,
                        selectedId = chatDefaultId,
                        onSelect = onDefaultChatProvider,
                    )
                }
            }
            SettingsSection.WORKBUDDY -> {
                WorkBuddyAccountSection(
                    state = workBuddy,
                    modelCount = workBuddyModelCount,
                    onStartLogin = onWorkBuddyStartLogin,
                    onCancelLogin = onWorkBuddyCancelLogin,
                    onLogout = onWorkBuddyLogout,
                    onRefreshModels = onWorkBuddyRefreshModels,
                    onDismissNotice = onDismissWorkBuddyNotice,
                )
            }
            SettingsSection.DOWNLOAD -> {
                ChoiceSettingRow(title = "下载并发") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Space.md),
                    ) {
                        Slider(
                            value = preferences.downloadConcurrency.toFloat(),
                            onValueChange = { onDownloadConcurrency(it.roundToInt()) },
                            valueRange = CONCURRENCY_MIN.toFloat()..CONCURRENCY_MAX.toFloat(),
                            steps = CONCURRENCY_MAX - CONCURRENCY_MIN - 1,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = preferences.downloadConcurrency.toString() + " 路",
                            style = MaterialTheme.typography.titleSmall,
                            color = extra.textPrimary,
                        )
                    }
                }
                HairlineDivider()
                val currentChunkBytes = preferences.downloadChunkSizeBytes
                val chunkOptions = if (
                    currentChunkBytes in CHUNK_SIZE_OPTIONS_BYTES || currentChunkBytes <= 0L
                ) {
                    CHUNK_SIZE_OPTIONS_BYTES
                } else {
                    (CHUNK_SIZE_OPTIONS_BYTES + currentChunkBytes).sorted()
                }
                ChoiceSettingRow(
                    title = "分块大小",
                    subtitle = "当前 " + formatChunkSize(currentChunkBytes),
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
                SettingRow(title = "仅 Wi-Fi 下载") {
                    Switch(
                        checked = preferences.wifiOnlyDownload,
                        onCheckedChange = onWifiOnly,
                    )
                }
            }
            SettingsSection.HISTORY -> {
                SettingRow(title = "清空转写稿、总结与对话") {
                    TextButton(
                        onClick = { confirmClearHistory = true },
                        contentPadding = PaddingValues(horizontal = Space.sm, vertical = Space.xs),
                    ) {
                        Text(
                            text = "清空",
                            style = MaterialTheme.typography.labelLarge,
                            color = extra.danger,
                        )
                    }
                }
                if (historyNotice != null) {
                    Text(
                        text = historyNotice,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(bottom = Space.xs),
                    )
                }
            }
            SettingsSection.ABOUT -> {
                SettingRow(title = "BiliMind") {
                    Text(
                        text = appVersion.ifBlank { "—" },
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textSecondary,
                    )
                }
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        TopBar(title = "", onBack = onBack, showDivider = false)

        if (expanded) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .width(adaptive.sidebarWidth)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = Space.md),
                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    Text(
                        text = "设置",
                        style = MaterialTheme.typography.headlineLarge,
                        color = extra.textPrimary,
                        modifier = Modifier.padding(start = Space.sm, top = Space.sm, bottom = Space.md),
                    )
                    SettingsSection.entries.forEach { section ->
                        val selected = section == selectedSection
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = adaptive.touchTarget)
                                .clip(VariableCornerShape(Radius.md))
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                    else Color.Transparent,
                                )
                                .clickable { selectedSectionName = section.name }
                                .padding(horizontal = Space.lg, vertical = Space.sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = section.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = if (selected) MaterialTheme.colorScheme.primary else extra.textPrimary,
                            )
                        }
                    }
                    Spacer(Modifier.height(Space.xl))
                }

                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .background(extra.hairline),
                )

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState()),
                ) {
                    ReadingColumn(
                        maxWidth = 760.dp,
                        modifier = Modifier.padding(bottom = Space.huge),
                    ) {
                        Text(
                            text = selectedSection.title,
                            style = MaterialTheme.typography.headlineMedium,
                            color = extra.textPrimary,
                            modifier = Modifier.padding(top = Space.lg, bottom = Space.md),
                        )
                        errorBlock()
                        SettingsCard {
                            sectionContent(selectedSection)
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                ReadingColumn(modifier = Modifier.padding(bottom = Space.huge)) {
                    Text(
                        text = "设置",
                        style = MaterialTheme.typography.headlineLarge,
                        color = extra.textPrimary,
                        modifier = Modifier.padding(top = Space.xs, bottom = Space.md),
                    )
                    errorBlock()
                    SettingsSection.entries.forEach { section ->
                        SectionLabel(
                            text = section.title,
                            modifier = Modifier.padding(
                                start = adaptive.cardPadding,
                                end = adaptive.cardPadding,
                                top = Space.xl,
                                bottom = Space.sm,
                            ),
                        )
                        SettingsCard {
                            sectionContent(section)
                        }
                    }
                }
            }
        }
    }

    if (confirmClearHistory) {
        AlertDialog(
            onDismissRequest = { confirmClearHistory = false },
            shape = VariableCornerShape(Radius.lg),
            title = { Text("清空历史记录？") },
            text = { Text("将删除全部转写稿、AI 总结与对话记录，且无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearHistory = false
                    onClearHistory()
                }) { Text("清空", color = extra.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearHistory = false }) { Text("取消") }
            },
        )
    }
}

// ---------------------------------------------------------------------------
// 私有小组件
// ---------------------------------------------------------------------------

/** iPad 设置风格的分组卡片：变曲率圆角、表面色、行内分隔线。 */
@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(VariableCornerShape(Radius.lg))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = adaptive.cardPadding),
        content = content,
    )
}

/**
 * Apple 分段控件：浅色轨道 + 白色滑块，单选语义。
 *
 * 为什么不用一排药丸：外观、解析模式都是 2–3 个互斥档位，分段控件能一眼看出
 * 「当前在哪一档」，也不需要在文字后面猜哪个是已选。
 */
@Composable
private fun <T> AppleSegmentedControl(
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    label: (T) -> String,
    modifier: Modifier = Modifier,
) {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(VariableCornerShape(Radius.sm))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(2.dp)
            .selectableGroup(),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            options.forEach { option ->
                val isSelected = option == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 36.dp)
                        .clip(VariableCornerShape(Radius.xs))
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent,
                        )
                        .selectable(
                            selected = isSelected,
                            role = Role.RadioButton,
                            onClick = { onSelect(option) },
                        )
                        .padding(horizontal = Space.xs, vertical = Space.sm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label(option),
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = if (isSelected) extra.textPrimary else extra.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private enum class SettingsSection(val title: String) {
    APPEARANCE("外观"),
    VIDEO("视频处理"),
    BILI_ACCOUNT("B站账号"),
    MODELS("AI 模型"),
    WORKBUDDY("WorkBuddy 账号"),
    DOWNLOAD("下载管理"),
    HISTORY("历史记录"),
    ABOUT("关于"),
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
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: (() -> Unit)? = null,
    showChevron: Boolean = false,
    control: (@Composable () -> Unit)? = null,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = adaptive.listRowMinHeight)
            .then(
                if (onClick != null && enabled) {
                    Modifier.clickable(role = Role.Button, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .alpha(if (enabled) 1f else 0.5f),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = if (enabled) extra.textPrimary else extra.textTertiary,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enabled) extra.textSecondary else extra.textTertiary,
                )
            }
        }
        if (showChevron) {
            Spacer(Modifier.width(Space.xs))
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = extra.textTertiary,
                modifier = Modifier.size(adaptive.icon),
            )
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
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = Space.sm),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = extra.textPrimary,
        )
        if (!subtitle.isNullOrBlank()) {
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
    val shape = VariableCornerShape(Radius.pill)
    Box(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(shape)
            .background(
                color = if (isSelected) {
                    accent.copy(alpha = 0.14f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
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
    var expanded by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(VariableCornerShape(Radius.sm))
                .clickable(enabled = providers.isNotEmpty()) { expanded = !expanded }
                .padding(horizontal = Space.xs, vertical = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                selected != null -> StatusPill(text = "已选", tone = PillTone.ACCENT)
                dangling -> StatusPill(text = "已失效", tone = PillTone.WARNING)
                selectedId.isNotBlank() -> StatusPill(text = "已选", tone = PillTone.ACCENT)
                else -> StatusPill(text = "未指定", tone = PillTone.NEUTRAL)
            }
            Spacer(Modifier.width(Space.sm))
            Text(
                text = when {
                    selected != null -> providerLabel(selected)
                    dangling -> "已失效"
                    selectedId.isNotBlank() -> selectedId
                    else -> "未选择"
                },
                style = MaterialTheme.typography.titleSmall,
                color = if (dangling) extra.warning else extra.textTertiary,
                modifier = Modifier.weight(1f),
            )
            if (providers.isNotEmpty()) {
                Icon(
                    imageVector = if (expanded) {
                        Icons.Outlined.KeyboardArrowUp
                    } else {
                        Icons.Outlined.KeyboardArrowDown
                    },
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(LocalAdaptiveSizes.current.icon),
                )
            }
        }
        if (expanded && providers.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(VariableCornerShape(Radius.md))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(Space.xs),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                providers.forEach { provider ->
                    val isSelected = provider.id == selectedId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 44.dp)
                            .clip(VariableCornerShape(Radius.sm))
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.surface else Color.Transparent,
                            )
                            .clickable(role = Role.RadioButton) {
                                onSelect(provider.id)
                                expanded = false
                            }
                            .padding(horizontal = Space.md, vertical = Space.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = providerLabel(provider),
                                style = MaterialTheme.typography.bodyMedium,
                                color = extra.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (provider.modelId.isNotBlank()) {
                                Text(
                                    text = provider.modelId,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extra.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(LocalAdaptiveSizes.current.icon),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * B站 Cookie 设置块：状态 + 遮蔽输入 + 保存 / 删除。
 *
 * 三条安全约束（与模型页的 API Key 同一套思路）：
 * 1. 输入框永远从空开始，**不回填**已保存的 Cookie——连掩码也不回填，掩码同样泄漏长度与前缀；
 * 2. 用 [PasswordVisualTransformation] 遮蔽输入，草稿用 `remember` 而不是 `rememberSaveable`：
 *    后者会把凭据写进系统保存的实例状态，可能落盘或被跨进程带出；
 * 3. 只有保存成功（[savedTick] 递增）才清空输入草稿；失败时保留内容，用户不用重新复制。
 *
 * 为什么「留空不修改」：输入为空时保存按钮禁用，ViewModel 里再兜一次底；删除只能点
 * 「删除已保存的 Cookie」，误点保存不会把已配好的 Cookie 清掉。
 */
@Composable
private fun CookieSettingRow(
    configured: Boolean,
    notice: String?,
    savedTick: Int,
    onSave: (String) -> Unit,
    onDelete: () -> Unit,
    onDismissNotice: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    // 不用 rememberSaveable：Cookie 是登录凭据，不该进入系统保存的实例状态（可能落盘）。
    var draft by remember { mutableStateOf("") }

    // 每次成功保存 savedTick +1，只清成功的那一次；失败时保留草稿。
    // 首次进入或旋转重建时 tick 可能已大于 0，但草稿本来就是空的，清空无副作用。
    LaunchedEffect(savedTick) {
        if (savedTick > 0) draft = ""
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "B站 Cookie",
                style = MaterialTheme.typography.titleMedium,
                color = extra.textPrimary,
            )
            Spacer(Modifier.width(Space.sm))
            StatusPill(
                text = if (configured) "已配置" else "未配置",
                tone = if (configured) PillTone.SUCCESS else PillTone.NEUTRAL,
            )
        }
        OutlinedTextField(
            value = draft,
            onValueChange = { value ->
                draft = value
                // 用户重新输入时收起上一次的成功回执，避免「已保存」和正在编辑的新值同时出现。
                if (notice != null) onDismissNotice()
            },
            placeholder = {
                Text(
                    text = "粘贴 SESSDATA 等 Cookie（留空不修改）",
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textTertiary,
                )
            },
            singleLine = true,
            shape = VariableCornerShape(Radius.sm),
            // 设置页可能被旁人看到或被录屏；Cookie 等价于登录凭据，绝不显示明文。
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { onSave(draft) },
                enabled = draft.isNotBlank(),
                contentPadding = PaddingValues(horizontal = Space.sm),
            ) {
                Text(
                    text = "保存 Cookie",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (draft.isNotBlank()) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        extra.textTertiary
                    },
                )
            }
            if (configured) {
                TextButton(
                    onClick = onDelete,
                    contentPadding = PaddingValues(horizontal = Space.sm),
                ) {
                    Text(
                        text = "删除已保存的 Cookie",
                        style = MaterialTheme.typography.labelLarge,
                        color = extra.danger,
                    )
                }
            }
        }
        if (!notice.isNullOrBlank()) {
            Text(
                text = notice,
                style = MaterialTheme.typography.bodySmall,
                color = extra.success,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// WorkBuddy 账号分区
// ---------------------------------------------------------------------------

/**
 * WorkBuddy 账号分区：连接状态 + 发起/取消授权 + 退出 + 能力与资质限制说明。
 *
 * 为什么把限制说明写在分区里而不是只在文档里：开放平台没有「手机 App / Web 应用」类第三方
 * 应用资质（docs/02-风险清单.md R-01），本项目只能按「硬件接入」注册，审核可能不过；
 * 且授权后 capabilities 也受限（docs/01-技术实施方案.md 6.5：不支持选择模型、不支持使用
 * 你的积分、不支持多轮 messages 数组）。不提前说清楚，用户遇到授权失败时只会以为是自己
 * 操作错了，或者以为连接成功后能当通用大模型用。
 */
@Composable
private fun WorkBuddyAccountSection(
    state: WorkBuddyUiState,
    modelCount: Int,
    onStartLogin: () -> Unit,
    onCancelLogin: () -> Unit,
    onLogout: () -> Unit,
    onRefreshModels: () -> Unit,
    onDismissNotice: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "账号状态",
                style = MaterialTheme.typography.titleSmall,
                color = extra.textPrimary,
            )
            Spacer(Modifier.width(Space.sm))
            when {
                !state.available -> StatusPill(text = "不可用", tone = PillTone.NEUTRAL)
                state.authorizing -> StatusPill(text = "授权中", tone = PillTone.WARNING)
                state.loading -> StatusPill(text = "读取中", tone = PillTone.NEUTRAL)
                state.account.loggedIn && isWorkBuddyExpired(state.account) ->
                    StatusPill(text = "已过期", tone = PillTone.WARNING)
                state.account.loggedIn -> StatusPill(text = "已连接", tone = PillTone.SUCCESS)
                else -> StatusPill(text = "未连接", tone = PillTone.NEUTRAL)
            }
        }
        if (!state.available) {
            Text(
                text = "未接入",
                style = MaterialTheme.typography.titleSmall,
                color = extra.textTertiary,
            )
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    state.authorizing -> {
                        TextButton(
                            onClick = onCancelLogin,
                            contentPadding = PaddingValues(horizontal = Space.sm),
                        ) {
                            Text(
                                text = "取消授权",
                                style = MaterialTheme.typography.labelLarge,
                                color = extra.danger,
                            )
                        }
                    }
                    state.account.loggedIn -> {
                        if (isWorkBuddyExpired(state.account)) {
                            // 授权过期后旧的 token 已不能用；重新授权会覆盖旧凭据，不必先退出。
                            TextButton(
                                onClick = onStartLogin,
                                enabled = !state.loading,
                                contentPadding = PaddingValues(horizontal = Space.sm),
                            ) {
                                Text(
                                    text = "重新连接",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (state.loading) {
                                        extra.textTertiary
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                )
                            }
                        }
                        TextButton(
                            onClick = onLogout,
                            enabled = !state.loading,
                            contentPadding = PaddingValues(horizontal = Space.sm),
                        ) {
                            Text(
                                text = "退出登录",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (state.loading) extra.textTertiary else extra.danger,
                            )
                        }
                        // 目录可能随订阅/灰度变化，也可能上次同步失败；这里给出显式刷新入口。
                        TextButton(
                            onClick = onRefreshModels,
                            enabled = !state.loading && !state.modelSyncing,
                            contentPadding = PaddingValues(horizontal = Space.sm),
                        ) {
                            Text(
                                text = if (state.modelSyncing) "同步中…" else "刷新模型",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (state.loading || state.modelSyncing) {
                                    extra.textTertiary
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                    }
                    else -> {
                        TextButton(
                            onClick = onStartLogin,
                            enabled = !state.loading,
                            contentPadding = PaddingValues(horizontal = Space.sm),
                        ) {
                            Text(
                                text = "连接 WorkBuddy",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (state.loading) {
                                    extra.textTertiary
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                    }
                }
            }
            if (state.account.loggedIn) {
                Text(
                    text = buildWorkBuddyAccountLine(state.account),
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textSecondary,
                )
            }
            when {
                state.account.loggedIn && state.modelSyncing -> {
                    Text(
                        text = "正在同步 WorkBuddy 模型目录…",
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
                state.account.loggedIn && state.modelSyncError == null && modelCount > 0 -> {
                    Text(
                        text = "已同步 WorkBuddy 模型 " + modelCount + " 个",
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
                state.account.loggedIn && state.modelSyncError == null -> {
                    Text(
                        text = "尚未同步 WorkBuddy 模型，可点「刷新模型」重试",
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textTertiary,
                    )
                }
            }
        }

        // 账号回执与模型同步回执分开展示：两者可能同时存在（例如刚连上但目录拉取失败），
        // 合成一条会导致后写入的错误把「已连接」盖掉，用户看不到真实状态。
        val accountText = state.notice ?: state.accountError
        val syncText = state.modelSyncError ?: state.modelSyncNotice
        val accountTextIsError = accountText != null && state.notice == null
        val syncTextIsError = syncText != null && state.modelSyncError != null
        if (!accountText.isNullOrBlank() || !syncText.isNullOrBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    if (!accountText.isNullOrBlank()) {
                        Text(
                            text = accountText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (accountTextIsError) extra.danger else extra.textSecondary,
                        )
                    }
                    if (!syncText.isNullOrBlank()) {
                        Text(
                            text = syncText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (syncTextIsError) extra.danger else extra.textSecondary,
                        )
                    }
                }
                TextButton(
                    onClick = onDismissNotice,
                    contentPadding = PaddingValues(horizontal = Space.sm),
                ) {
                    Text(
                        text = "知道了",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

    }
}

/**
 * 已连接账号的摘要行。昵称/域名/UID 都可能缺失（平台未返回或资料拉取失败），
 * 缺失的字段整项省略，不显示「null」或空标签。
 */
private fun buildWorkBuddyAccountLine(account: WorkBuddyAccount): String {
    val name = account.nickname?.takeIf { it.isNotBlank() } ?: "WorkBuddy 账号"
    val parts = mutableListOf("已连接：" + name)
    account.domain?.takeIf { it.isNotBlank() }?.let { parts += "域名 " + it }
    account.uid?.takeIf { it.isNotBlank() }?.let { parts += "UID " + maskWorkBuddyUid(it) }
    formatWorkBuddyExpiry(account.expiresAtEpochSeconds)?.let { parts += it }
    return parts.joinToString("；")
}

/**
 * uid 只做部分回显：设置页可能被旁人看到或被截屏，完整账号 id 没必要露出来，
 * 用户能凭前后几位辨认自己的账号即可。
 */
private fun maskWorkBuddyUid(uid: String): String = when {
    uid.length <= 4 -> "****"
    else -> uid.take(2) + "****" + uid.takeLast(2)
}

/**
 * 授权是否已过期：`expiresAtEpochSeconds == 0` 表示平台未下发 expiresIn，一律不算过期，
 * 与 [formatWorkBuddyExpiry] 同口径；异常大的时间戳按「未过期」处理，避免设置页崩溃。
 */
private fun isWorkBuddyExpired(account: WorkBuddyAccount): Boolean {
    val expiresAt = account.expiresAtEpochSeconds
    if (expiresAt <= 0L) return false
    return try {
        !Instant.ofEpochSecond(expiresAt).isAfter(Instant.now())
    } catch (e: RuntimeException) {
        false
    }
}

/**
 * 把凭据过期时间（epoch 秒）格式化成可读文案。
 *
 * 0 表示平台下发时没有 expiresIn（WorkBuddyAuth 写 0），**不是「已过期」**：返回 null
 * 让调用方整句省略，绝不能拿 0 去和当前时间比较后显示过期。
 */
private fun formatWorkBuddyExpiry(expiresAtEpochSeconds: Long): String? {
    if (expiresAtEpochSeconds <= 0L) return null
    return try {
        val instant = Instant.ofEpochSecond(expiresAtEpochSeconds)
        val expired = !instant.isAfter(Instant.now())
        val formatted = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())
            .format(instant)
        if (expired) "授权已于 " + formatted + " 过期，请退出后重新连接" else "授权有效期至 " + formatted
    } catch (e: RuntimeException) {
        // 极端时间戳（超出 java.time 范围）格式化失败时宁可不显示，也不能让设置页崩掉。
        null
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

/** 与 `DataStorePreferencesStore` / `SettingsViewModel` 同值：1 路是下限，32 路是上限。 */
private const val CONCURRENCY_MIN = 1
private const val CONCURRENCY_MAX = 32

private const val KIB = 1024L
private const val MIB = 1024L * 1024L

/** 分块大小档位：1 / 2 / 4 / 8 MB（旧的 2 MB 默认仍在新档位里）。 */
private val CHUNK_SIZE_OPTIONS_BYTES: List<Long> =
    listOf(1L, 2L, 4L, 8L).map { it * MIB }
