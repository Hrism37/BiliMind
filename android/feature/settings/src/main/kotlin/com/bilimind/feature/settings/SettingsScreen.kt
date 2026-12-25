package com.bilimind.feature.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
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
import com.bilimind.core.ui.component.Badge
import com.bilimind.core.ui.component.BiliAlertDialog
import com.bilimind.core.ui.component.BiliTopBar
import com.bilimind.core.ui.component.ErrorCallout
import com.bilimind.core.ui.component.GroupedDivider
import com.bilimind.core.ui.component.GroupedRow
import com.bilimind.core.ui.component.GroupedSurface
import com.bilimind.core.ui.component.LargeTitleHeader
import com.bilimind.core.ui.component.PillTone
import com.bilimind.core.ui.component.PrimaryButton
import com.bilimind.core.ui.component.SectionHeader
import com.bilimind.core.ui.component.SegmentedControl
import com.bilimind.core.ui.component.TextAction
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.theme.Layout
import com.bilimind.core.ui.theme.LocalAdaptiveSizes
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.Space
import com.bilimind.core.ui.theme.VariableCornerShape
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
 * 返回 false 表示没有可用浏览器或系统拒绝启动，由调用方交回 ViewModel 中止轮询。
 */
private fun openWorkBuddyAuthUrl(context: Context, url: String): Boolean =
    try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: RuntimeException) {
        false
    }

/**
 * 设置页（0.3 设计系统）。
 *
 * 参数兼容：既有参数保持旧签名顺序，新增参数全部带默认值追加在其后，
 * 旧的具名/位置调用（到 `modifier` 为止）仍然可编译。
 *
 * 所有改动点击即生效、即落盘，没有「保存」按钮。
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
    val adaptive = LocalAdaptiveSizes.current
    val expanded = rememberIsExpandedLayout()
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
    // WorkBuddy 账号分区展示「当前仓库里同步了多少个 WorkBuddy 模型」，直接由 provider 列表派生。
    val workBuddyModelCount = providers.count { it.kind == ProviderKind.WORKBUDDY }

    val errorBlock: @Composable () -> Unit = {
        val errorText = error
        if (errorText != null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = Space.sm),
                verticalArrangement = Arrangement.spacedBy(Space.xs),
            ) {
                ErrorCallout(
                    error = AppError(code = ErrorCode.UNKNOWN, message = errorText),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextAction(text = "知道了", onClick = onDismissError)
                }
            }
        }
    }

    val appearanceContent: @Composable () -> Unit = {
        AppearanceGroup(
            preferences = preferences,
            amoledEnabled = amoledEnabled,
            onDarkMode = onDarkMode,
            onAmoled = onAmoled,
        )
    }
    val videoContent: @Composable () -> Unit = {
        VideoGroup(
            preferences = preferences,
            onLastParseMode = onLastParseMode,
            onDownloadConcurrency = onDownloadConcurrency,
            onChunkSize = onChunkSize,
            onWifiOnly = onWifiOnly,
            onKeepTempFiles = onKeepTempFiles,
        )
    }
    val accountContent: @Composable () -> Unit = {
        WorkBuddyGroup(
            state = workBuddy,
            modelCount = workBuddyModelCount,
            onStartLogin = onWorkBuddyStartLogin,
            onCancelLogin = onWorkBuddyCancelLogin,
            onLogout = onWorkBuddyLogout,
            onRefreshModels = onWorkBuddyRefreshModels,
            onDismissNotice = onDismissWorkBuddyNotice,
        )
    }
    val modelsContent: @Composable () -> Unit = {
        ModelsGroup(
            providers = providers,
            onOpenModels = onOpenModels,
            summaryDefaultId = summaryDefaultId,
            chatDefaultId = chatDefaultId,
            onDefaultSummaryProvider = onDefaultSummaryProvider,
            onDefaultChatProvider = onDefaultChatProvider,
        )
    }
    val cookieContent: @Composable () -> Unit = {
        CookieGroup(
            configured = cookieConfigured,
            notice = cookieNotice,
            savedTick = cookieSavedTick,
            onSave = onSaveCookie,
            onDelete = onDeleteCookie,
            onDismissNotice = onDismissCookieNotice,
        )
    }
    val otherContent: @Composable () -> Unit = {
        OtherGroup(
            appVersion = appVersion,
            historyNotice = historyNotice,
            onClearHistoryClick = { confirmClearHistory = true },
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        BiliTopBar(title = "", onBack = onBack, showDivider = false)

        // 大标题固定在顶部，内容区滚动；宽屏时分两栏，各自独立滚动。
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = if (expanded) Layout.wideContentWidth else adaptive.contentMaxWidth)
                    .fillMaxWidth()
                    .padding(horizontal = adaptive.screenGutter),
            ) {
                LargeTitleHeader(
                    title = "设置",
                    modifier = Modifier.padding(top = Space.xs, bottom = Space.sm),
                )
                errorBlock()
            }
        }

        if (expanded) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(max = Layout.wideContentWidth)
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .padding(horizontal = adaptive.screenGutter),
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = Space.huge),
                    ) {
                        appearanceContent()
                        videoContent()
                    }
                    Spacer(Modifier.width(Space.xl))
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = Space.huge),
                    ) {
                        accountContent()
                        modelsContent()
                        cookieContent()
                        otherContent()
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier
                        .widthIn(max = adaptive.contentMaxWidth)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = adaptive.screenGutter, vertical = Space.xs)
                        .padding(bottom = Space.huge),
                ) {
                    accountContent()
                    appearanceContent()
                    videoContent()
                    modelsContent()
                    cookieContent()
                    otherContent()
                }
            }
        }
    }

    if (confirmClearHistory) {
        BiliAlertDialog(
            title = "清空历史记录？",
            message = "将删除全部转写稿、AI 总结与对话记录，且无法恢复。",
            confirmLabel = "清空",
            onConfirm = {
                confirmClearHistory = false
                onClearHistory()
            },
            onDismiss = { confirmClearHistory = false },
            destructive = true,
        )
    }
}

// ---------------------------------------------------------------------------
// 分组
// ---------------------------------------------------------------------------

/** 分组标题 + 新组件分组卡片（无阴影、变曲率圆角）。 */
@Composable
private fun SettingsGroup(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    val adaptive = LocalAdaptiveSizes.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = Space.xl),
        verticalArrangement = Arrangement.spacedBy(Space.sm),
    ) {
        SectionHeader(
            title = title,
            modifier = Modifier.padding(horizontal = adaptive.cardPadding),
        )
        GroupedSurface {
            content()
        }
    }
}

@Composable
private fun AppearanceGroup(
    preferences: UserPreferences,
    amoledEnabled: Boolean,
    onDarkMode: (DarkMode) -> Unit,
    onAmoled: (Boolean) -> Unit,
) {
    SettingsGroup(title = "外观") {
        ChoiceBlock(title = "主题") {
            SegmentedControl(
                options = DarkMode.entries.map(::darkModeLabel),
                selectedIndex = DarkMode.entries.indexOf(preferences.darkMode).coerceAtLeast(0),
                onSelect = { index -> onDarkMode(DarkMode.entries[index]) },
            )
        }
        SettingSwitchRow(
            title = "AMOLED 纯黑背景",
            checked = preferences.amoledBlack,
            onCheckedChange = onAmoled,
            enabled = amoledEnabled,
            showDivider = false,
        )
    }
}

@Composable
private fun VideoGroup(
    preferences: UserPreferences,
    onLastParseMode: (ParseMode) -> Unit,
    onDownloadConcurrency: (Int) -> Unit,
    onChunkSize: (Long) -> Unit,
    onWifiOnly: (Boolean) -> Unit,
    onKeepTempFiles: (Boolean) -> Unit,
) {
    val currentChunkBytes = preferences.downloadChunkSizeBytes
    val chunkOptions = if (
        currentChunkBytes in CHUNK_SIZE_OPTIONS_BYTES || currentChunkBytes <= 0L
    ) {
        CHUNK_SIZE_OPTIONS_BYTES
    } else {
        (CHUNK_SIZE_OPTIONS_BYTES + currentChunkBytes).sorted()
    }

    SettingsGroup(title = "视频处理") {
        ChoiceBlock(title = "默认解析模式") {
            SegmentedControl(
                options = ParseMode.entries.map(::parseModeLabel),
                selectedIndex = ParseMode.entries.indexOf(preferences.lastParseMode).coerceAtLeast(0),
                onSelect = { index -> onLastParseMode(ParseMode.entries[index]) },
            )
        }
        ChoiceBlock(
            title = "下载并发",
            trailingText = preferences.downloadConcurrency.toString() + " 路",
        ) {
            Slider(
                value = preferences.downloadConcurrency.toFloat(),
                onValueChange = { onDownloadConcurrency(it.roundToInt()) },
                valueRange = CONCURRENCY_MIN.toFloat()..CONCURRENCY_MAX.toFloat(),
                steps = CONCURRENCY_MAX - CONCURRENCY_MIN - 1,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        ChoiceBlock(
            title = "分块大小",
            trailingText = formatChunkSize(currentChunkBytes),
        ) {
            SegmentedControl(
                options = chunkOptions.map(::formatChunkSize),
                selectedIndex = chunkOptions.indexOf(currentChunkBytes).coerceAtLeast(0),
                onSelect = { index -> onChunkSize(chunkOptions[index]) },
            )
        }
        SettingSwitchRow(
            title = "仅 Wi-Fi 下载",
            checked = preferences.wifiOnlyDownload,
            onCheckedChange = onWifiOnly,
        )
        SettingSwitchRow(
            title = "保留临时文件",
            checked = preferences.keepTempFiles,
            onCheckedChange = onKeepTempFiles,
        )
        GroupedRow(
            title = "阅读偏好",
            subtitle = "字号 " + formatScale(preferences.readerFontScale) +
                "× · 行高 " + formatScale(preferences.readerLineHeightScale) +
                "× · 段距 " + preferences.readerParagraphGapDp + " dp",
            showDivider = false,
        )
    }
}

@Composable
private fun ModelsGroup(
    providers: List<AiProviderConfig>,
    onOpenModels: (() -> Unit)?,
    summaryDefaultId: String,
    chatDefaultId: String,
    onDefaultSummaryProvider: (String) -> Unit,
    onDefaultChatProvider: (String) -> Unit,
) {
    SettingsGroup(title = "模型管理") {
        if (onOpenModels != null) {
            GroupedRow(
                title = "模型管理",
                subtitle = if (providers.isEmpty()) {
                    "未配置服务商"
                } else {
                    "已配置 " + providers.size + " 个服务商"
                },
                trailingIcon = Icons.Outlined.KeyboardArrowRight,
                onClick = onOpenModels,
                showDivider = true,
            )
        } else {
            GroupedRow(
                title = "模型管理",
                trailingText = "未接入",
                showDivider = true,
            )
        }
        ChoiceBlock(title = "默认总结模型") {
            ModelDefaultOptions(
                providers = providers,
                selectedId = summaryDefaultId,
                onSelect = onDefaultSummaryProvider,
            )
        }
        ChoiceBlock(title = "默认对话模型", showDivider = false) {
            ModelDefaultOptions(
                providers = providers,
                selectedId = chatDefaultId,
                onSelect = onDefaultChatProvider,
            )
        }
    }
}

@Composable
private fun CookieGroup(
    configured: Boolean,
    notice: String?,
    savedTick: Int,
    onSave: (String) -> Unit,
    onDelete: () -> Unit,
    onDismissNotice: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    // 不用 rememberSaveable：Cookie 是登录凭据，不该进入系统保存的实例状态（可能落盘）。
    var draft by remember { mutableStateOf("") }

    // 每次成功保存 savedTick +1，只清成功的那一次；失败时保留草稿。
    LaunchedEffect(savedTick) {
        if (savedTick > 0) draft = ""
    }

    SettingsGroup(title = "B站 Cookie") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = adaptive.cardPadding, vertical = Space.md),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge(
                    text = if (configured) "已配置" else "未配置",
                    tone = if (configured) PillTone.SUCCESS else PillTone.NEUTRAL,
                )
                Spacer(Modifier.width(Space.sm))
                Text(
                    text = if (configured) "已保存到加密存储" else "粘贴 Cookie 以启用登录态",
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            SecretTextField(
                value = draft,
                onValueChange = { value ->
                    draft = value
                    // 用户重新输入时收起上一次的成功回执。
                    if (notice != null) onDismissNotice()
                },
                placeholder = "粘贴 SESSDATA 等 Cookie（留空不修改）",
            )
            PrimaryButton(
                text = "保存 Cookie",
                onClick = { onSave(draft) },
                enabled = draft.isNotBlank(),
            )
            if (configured) {
                TextAction(
                    text = "删除已保存的 Cookie",
                    onClick = onDelete,
                    destructive = true,
                )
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
}

@Composable
private fun OtherGroup(
    appVersion: String,
    historyNotice: String?,
    onClearHistoryClick: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    SettingsGroup(title = "其他") {
        GroupedRow(
            title = "关于版本",
            trailingText = appVersion.ifBlank { "—" },
            showDivider = true,
        )
        GroupedRow(
            title = "清空历史",
            subtitle = "转写稿、总结与对话",
            trailingIcon = Icons.Outlined.KeyboardArrowRight,
            onClick = onClearHistoryClick,
            destructive = true,
            showDivider = false,
        )
        if (!historyNotice.isNullOrBlank()) {
            Text(
                text = historyNotice,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(
                    horizontal = adaptive.cardPadding,
                    vertical = Space.sm,
                ),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 账号分区
// ---------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkBuddyGroup(
    state: WorkBuddyUiState,
    modelCount: Int,
    onStartLogin: () -> Unit,
    onCancelLogin: () -> Unit,
    onLogout: () -> Unit,
    onRefreshModels: () -> Unit,
    onDismissNotice: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current

    SettingsGroup(title = "账户") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = adaptive.cardPadding, vertical = Space.md),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "WorkBuddy",
                    style = MaterialTheme.typography.bodyLarge,
                    color = extra.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                WorkBuddyStatusBadge(state)
            }

            if (!state.available) {
                Text(
                    text = "未接入",
                    style = MaterialTheme.typography.bodyMedium,
                    color = extra.textTertiary,
                )
            } else {
                if (state.account.loggedIn) {
                    Text(
                        text = buildWorkBuddyAccountLine(state.account),
                        style = MaterialTheme.typography.bodySmall,
                        color = extra.textSecondary,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Space.xs),
                    verticalArrangement = Arrangement.spacedBy(Space.xs),
                ) {
                    when {
                        state.authorizing -> {
                            TextAction(
                                text = "取消授权",
                                onClick = onCancelLogin,
                                destructive = true,
                            )
                        }
                        state.account.loggedIn -> {
                            if (isWorkBuddyExpired(state.account)) {
                                // 授权过期后旧的 token 已不能用；重新授权会覆盖旧凭据，不必先退出。
                                TextAction(
                                    text = "重新连接",
                                    onClick = onStartLogin,
                                    enabled = !state.loading,
                                )
                            }
                            TextAction(
                                text = "退出登录",
                                onClick = onLogout,
                                enabled = !state.loading,
                                destructive = true,
                            )
                            // 目录可能随订阅/灰度变化，也可能上次同步失败；这里给出显式刷新入口。
                            TextAction(
                                text = if (state.modelSyncing) "同步中…" else "刷新模型",
                                onClick = onRefreshModels,
                                enabled = !state.loading && !state.modelSyncing,
                            )
                        }
                        else -> {
                            PrimaryButton(
                                text = "连接 WorkBuddy",
                                onClick = onStartLogin,
                                enabled = !state.loading,
                                loading = state.loading,
                            )
                        }
                    }
                }
                when {
                    state.account.loggedIn && state.modelSyncing -> {
                        Text(
                            text = "正在同步模型目录…",
                            style = MaterialTheme.typography.bodySmall,
                            color = extra.textSecondary,
                        )
                    }
                    state.account.loggedIn && state.modelSyncError == null && modelCount > 0 -> {
                        Text(
                            text = "已同步 " + modelCount + " 个模型",
                            style = MaterialTheme.typography.bodySmall,
                            color = extra.textSecondary,
                        )
                    }
                    state.account.loggedIn && state.modelSyncError == null -> {
                        Text(
                            text = "尚未同步模型，可点「刷新模型」",
                            style = MaterialTheme.typography.bodySmall,
                            color = extra.textTertiary,
                        )
                    }
                }
            }

            // 账号回执与模型同步回执分开展示：两者可能同时存在，合并会互相覆盖。
            val accountText = state.notice ?: state.accountError
            val syncText = state.modelSyncError ?: state.modelSyncNotice
            val accountTextIsError = accountText != null && state.notice == null
            val syncTextIsError = syncText != null && state.modelSyncError != null
            if (!accountText.isNullOrBlank() || !syncText.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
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
                    TextAction(text = "知道了", onClick = onDismissNotice)
                }
            }
        }
    }
}

@Composable
private fun WorkBuddyStatusBadge(state: WorkBuddyUiState) {
    val text: String
    val tone: PillTone
    when {
        !state.available -> {
            text = "不可用"
            tone = PillTone.NEUTRAL
        }
        state.authorizing -> {
            text = "授权中"
            tone = PillTone.WARNING
        }
        state.loading -> {
            text = "读取中"
            tone = PillTone.NEUTRAL
        }
        state.account.loggedIn && isWorkBuddyExpired(state.account) -> {
            text = "已过期"
            tone = PillTone.WARNING
        }
        state.account.loggedIn -> {
            text = "已连接"
            tone = PillTone.SUCCESS
        }
        else -> {
            text = "未连接"
            tone = PillTone.NEUTRAL
        }
    }
    Badge(text = text, tone = tone)
}

// ---------------------------------------------------------------------------
// 通用行组件
// ---------------------------------------------------------------------------

@Composable
private fun SettingSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    showDivider: Boolean = true,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = adaptive.listRowMinHeight)
                .padding(horizontal = adaptive.cardPadding, vertical = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) extra.textPrimary else extra.textTertiary,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(Space.md))
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                enabled = enabled,
            )
        }
        if (showDivider) {
            GroupedDivider(startInset = adaptive.cardPadding)
        }
    }
}

@Composable
private fun ChoiceBlock(
    title: String,
    trailingText: String? = null,
    showDivider: Boolean = true,
    content: @Composable () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = adaptive.cardPadding, vertical = Space.md),
            verticalArrangement = Arrangement.spacedBy(Space.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = extra.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                if (!trailingText.isNullOrBlank()) {
                    Spacer(Modifier.width(Space.sm))
                    Text(
                        text = trailingText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = extra.textSecondary,
                    )
                }
            }
            content()
        }
        if (showDivider) {
            GroupedDivider(startInset = adaptive.cardPadding)
        }
    }
}

/**
 * 默认模型选择：状态徽标 + 当前选项 + 可展开的服务商列表。
 *
 * 「已失效」分支真实存在：用户删掉服务商后偏好/数据库标记可能指向已不存在的数据，
 * 必须明说并让用户重选，而不是看起来像「什么也没选」。
 */
@Composable
private fun ModelDefaultOptions(
    providers: List<AiProviderConfig>,
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    val adaptive = LocalAdaptiveSizes.current
    val selected = providers.firstOrNull { it.id == selectedId }
    val dangling = selectedId.isNotBlank() && providers.isNotEmpty() && selected == null
    var expanded by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = adaptive.buttonMinHeight)
                .clip(VariableCornerShape(Radius.md))
                .background(extra.surfaceElevated)
                .clickable(enabled = providers.isNotEmpty()) { expanded = !expanded }
                .padding(horizontal = Space.md, vertical = Space.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                selected != null -> Badge(text = "已选", tone = PillTone.ACCENT)
                dangling -> Badge(text = "已失效", tone = PillTone.WARNING)
                selectedId.isNotBlank() -> Badge(text = "已选", tone = PillTone.ACCENT)
                else -> Badge(text = "未指定", tone = PillTone.NEUTRAL)
            }
            Spacer(Modifier.width(Space.sm))
            Text(
                text = when {
                    selected != null -> providerLabel(selected)
                    dangling -> "已失效"
                    selectedId.isNotBlank() -> selectedId
                    else -> "未选择"
                },
                style = MaterialTheme.typography.bodyLarge,
                color = if (dangling) extra.warning else extra.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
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
                    modifier = Modifier.size(adaptive.icon),
                )
            }
        }
        if (expanded && providers.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(VariableCornerShape(Radius.md))
                    .background(extra.surfaceElevated)
                    .padding(Space.xs),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                providers.forEach { provider ->
                    val isSelected = provider.id == selectedId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = adaptive.touchTarget)
                            .clip(VariableCornerShape(Radius.sm))
                            .background(
                                if (isSelected) extra.surfaceMuted else Color.Transparent,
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
                                modifier = Modifier.size(adaptive.icon),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 遮蔽输入框：与 BiliTextField 同一视觉语言，但额外支持 PasswordVisualTransformation。
 * BiliTextField 没有 visualTransformation 参数，凭据字段必须遮蔽，不能退化成明文。
 */
@Composable
private fun SecretTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    enabled: Boolean = true,
) {
    val extra = LocalBiliMindExtra.current
    TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = extra.textPrimary),
        placeholder = {
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodyLarge,
                color = extra.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        // 设置页可能被旁人看到或被录屏；Cookie 等价于登录凭据，绝不显示明文。
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        shape = VariableCornerShape(Radius.md),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = extra.surfaceElevated,
            unfocusedContainerColor = extra.surfaceElevated,
            disabledContainerColor = extra.surfacePressed,
            focusedIndicatorColor = MaterialTheme.colorScheme.primary,
            unfocusedIndicatorColor = extra.hairline,
            disabledIndicatorColor = extra.hairline,
            focusedTextColor = extra.textPrimary,
            unfocusedTextColor = extra.textPrimary,
            cursorColor = MaterialTheme.colorScheme.primary,
        ),
    )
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

/** uid 只做部分回显，用户能凭前后几位辨认自己的账号即可。 */
private fun maskWorkBuddyUid(uid: String): String = when {
    uid.length <= 4 -> "****"
    else -> uid.take(2) + "****" + uid.takeLast(2)
}

/** 授权是否已过期：`expiresAtEpochSeconds == 0` 表示平台未下发 expiresIn，一律不算过期。 */
private fun isWorkBuddyExpired(account: WorkBuddyAccount): Boolean {
    val expiresAt = account.expiresAtEpochSeconds
    if (expiresAt <= 0L) return false
    return try {
        !Instant.ofEpochSecond(expiresAt).isAfter(Instant.now())
    } catch (e: RuntimeException) {
        false
    }
}

/** 凭据过期时间（epoch 秒）→ 可读文案；0 表示平台未下发，返回 null 让调用方省略。 */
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
// 纯映射函数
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
