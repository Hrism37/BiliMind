package com.bilimind.feature.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.DarkMode
import com.bilimind.core.common.repo.LocalAsrModelInfo
import com.bilimind.core.common.repo.LocalAsrModelState
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.common.repo.UserPreferences
import com.bilimind.core.common.repo.WorkBuddyAccount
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
    val cookieSavedTick by viewModel.cookieSavedTick.collectAsStateWithLifecycle()
    val workBuddy by viewModel.workBuddy.collectAsStateWithLifecycle()
    val localAsrModel by viewModel.localAsrModel.collectAsStateWithLifecycle()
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
        onDefaultAsrProvider = viewModel::setDefaultAsrProvider,
        onAutoFallback = viewModel::setAutoFallback,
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
        localAsrModel = localAsrModel,
        localAsrModelInfo = viewModel.localAsrModelInfo,
        onDownloadLocalAsrModel = viewModel::downloadLocalAsrModel,
        onCancelLocalAsrModelDownload = viewModel::cancelLocalAsrModelDownload,
        onDeleteLocalAsrModel = viewModel::deleteLocalAsrModel,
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
    localAsrModel: LocalAsrModelState = LocalAsrModelState.NotInstalled,
    localAsrModelInfo: LocalAsrModelInfo? = null,
    onDownloadLocalAsrModel: () -> Unit = {},
    onCancelLocalAsrModelDownload: () -> Unit = {},
    onDeleteLocalAsrModel: () -> Unit = {},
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

                // 3. B站账号 ----------------------------------------------------
                SettingsSection("B站账号") {
                    CookieSettingRow(
                        configured = cookieConfigured,
                        notice = cookieNotice,
                        savedTick = cookieSavedTick,
                        onSave = onSaveCookie,
                        onDelete = onDeleteCookie,
                        onDismissNotice = onDismissCookieNotice,
                    )
                    HairlineDivider()
                }

                // 4. ASR --------------------------------------------------------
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

                // 4b. 本地语音模型 ----------------------------------------------
                // 下载由 AppGraph 里的进程级管理器驱动（不随设置页销毁而取消）；
                // 这里只展示状态流 + 转发动作。模型文件落在应用私有目录，不上传音频。
                LocalAsrModelSection(
                    state = localAsrModel,
                    info = localAsrModelInfo,
                    onDownload = onDownloadLocalAsrModel,
                    onCancel = onCancelLocalAsrModelDownload,
                    onDelete = onDeleteLocalAsrModel,
                )

                // 5. AI 模型 ----------------------------------------------------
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

                // 6. WorkBuddy 账号 ----------------------------------------------
                // 文案与限制说明在 WorkBuddyAccountSection 内：开放平台无移动应用类资质（R-01），
                // 授权可能因审核失败；授权后也只能用平台默认模型、不能用积分、不支持多轮 messages。
                SettingsSection("WorkBuddy 账号") {
                    WorkBuddyAccountSection(
                        state = workBuddy,
                        onStartLogin = onWorkBuddyStartLogin,
                        onCancelLogin = onWorkBuddyCancelLogin,
                        onLogout = onWorkBuddyLogout,
                        onDismissNotice = onDismissWorkBuddyNotice,
                    )
                    HairlineDivider()
                }

                // 7. 下载管理 ---------------------------------------------------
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

                // 8. 存储与缓存 -------------------------------------------------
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

                // 9. 隐私与安全 -------------------------------------------------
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
                        subtitle = "API Key、WorkBuddy 登录令牌与 B站 Cookie 由 Android Keystore 生成的密钥加密后保存在本机；" +
                            "界面不回填明文，日志对 key / token / cookie / authorization 字段自动打码。",
                    )
                    HairlineDivider()
                }

                // 10. 关于 -------------------------------------------------------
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

/**
 * 本地语音模型（SenseVoice）管理块：版本 / 体积 / 状态 / 下载进度 / 操作按钮。
 *
 * 为什么单独一个分区而不是塞进「ASR」里：这个区块有真实的状态机（未安装 / 下载中 /
 * 失败 / 已安装）和 240 MB 的体积代价，塞进「默认转写引擎」的选择行里会让「选引擎」
 * 和「装模型」两件事混在一起。用户先看到引擎选择，再看本地模型是否就绪。
 *
 * 状态全部来自本地模型管理器的 StateFlow，本块不持有下载协程——离开设置页
 * 下载继续，回到设置页从状态流恢复进度。
 */
@Composable
private fun LocalAsrModelSection(
    state: LocalAsrModelState,
    info: LocalAsrModelInfo?,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val extra = LocalBiliMindExtra.current
    SettingsSection("本地语音模型") {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = Space.md),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "SenseVoice 本地语音识别",
                    style = MaterialTheme.typography.titleSmall,
                    color = extra.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                when (state) {
                    is LocalAsrModelState.Installed -> StatusPill("已安装", PillTone.SUCCESS)
                    is LocalAsrModelState.Downloading -> StatusPill("下载中", PillTone.ACCENT)
                    is LocalAsrModelState.Failed -> StatusPill("下载失败", PillTone.DANGER)
                    LocalAsrModelState.NotInstalled -> StatusPill("未安装", PillTone.NEUTRAL)
                }
            }
            Spacer(Modifier.height(Space.xs))
            Text(
                text = if (info == null) {
                    "当前版本未接入本地模型管理，无法下载或删除模型。"
                } else {
                    "版本 " + info.label + "，约 " + formatModelSize(info.totalBytes) +
                        "。模型从 HuggingFace 镜像下载，仅存应用私有目录；本地识别不上传音频。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = extra.textSecondary,
            )
            if (info != null) {
                when (state) {
                    LocalAsrModelState.NotInstalled -> {
                        Spacer(Modifier.height(Space.sm))
                        TextButton(
                            onClick = onDownload,
                            contentPadding = PaddingValues(horizontal = Space.sm),
                        ) {
                            Text("下载模型")
                        }
                    }
                    is LocalAsrModelState.Downloading -> {
                        Spacer(Modifier.height(Space.sm))
                        LinearProgressIndicator(
                            progress = { state.progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(Radius.pill)),
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = extra.hairline,
                        )
                        Spacer(Modifier.height(Space.xs))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = (state.currentFileName ?: "模型") + " · " +
                                    formatModelSize(state.downloadedBytes) + " / " +
                                    formatModelSize(state.totalBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = extra.textTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = onCancel,
                                contentPadding = PaddingValues(horizontal = Space.sm),
                            ) {
                                Text("取消下载")
                            }
                        }
                    }
                    is LocalAsrModelState.Failed -> {
                        Spacer(Modifier.height(Space.sm))
                        ErrorCallout(
                            error = AppError(code = ErrorCode.UNKNOWN, message = state.message),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (state.retryable) {
                                    "已下载的部分会保留，重试时自动续传。"
                                } else {
                                    "请检查网络或镜像地址后重新下载。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = extra.textTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = onDownload,
                                contentPadding = PaddingValues(horizontal = Space.sm),
                            ) {
                                Text(if (state.retryable) "重试下载" else "重新下载")
                            }
                        }
                    }
                    is LocalAsrModelState.Installed -> {
                        Spacer(Modifier.height(Space.sm))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "已占用 " + formatModelSize(state.totalBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = extra.textTertiary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = onDelete,
                                contentPadding = PaddingValues(horizontal = Space.sm),
                            ) {
                                Text("删除模型")
                            }
                        }
                    }
                }
            }
        }
        HairlineDivider()
    }
}

/** 模型体积展示：239,549,735 字节 → "228.5 MiB"（与任务说明里的体积口径一致）。 */
private fun formatModelSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    if (bytes >= MIB) {
        val tenths = (bytes * 10.0 / MIB).roundToInt()
        return (tenths / 10).toString() + "." + (tenths % 10) + " MiB"
    }
    return ((bytes + KIB - 1) / KIB).toString() + " KiB"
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
                style = MaterialTheme.typography.titleSmall,
                color = extra.textPrimary,
            )
            Spacer(Modifier.width(Space.sm))
            StatusPill(
                text = if (configured) "已配置" else "未配置",
                tone = if (configured) PillTone.SUCCESS else PillTone.NEUTRAL,
            )
        }
        Text(
            text = "用于需要登录才能取到的字幕、高码率音频等。Cookie 只经 Android Keystore 加密保存在本机、" +
                "不上传；解析请求会自动带上。未配置时按匿名访问，部分内容可能取不到。",
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
        )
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
    onStartLogin: () -> Unit,
    onCancelLogin: () -> Unit,
    onLogout: () -> Unit,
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
        Text(
            text = workBuddyStatusText(state),
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
        )

        if (!state.available) {
            Text(
                text = "当前版本未接入 WorkBuddy 账号服务，无法在这里连接或管理 WorkBuddy 账号。",
                style = MaterialTheme.typography.bodySmall,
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
        }

        // 回执优先于读取错误：操作结果（已连接/已取消/失败原因）比旧的后台读取错误更贴近当下。
        val noticeText = state.notice ?: state.accountError
        if (!noticeText.isNullOrBlank()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = noticeText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.notice == null && state.accountError != null) {
                        extra.danger
                    } else {
                        extra.textSecondary
                    },
                    modifier = Modifier.weight(1f),
                )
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

        // 限制说明始终展示（不论是否已连接）：用户需要在授权前就知道授权后能做什么、不能做什么。
        Text(
            text = "平台资质限制：WorkBuddy 开放平台目前只有「硬件接入」「积分兑换」两类第三方应用，" +
                "没有手机 App / Web 应用类资质（风险清单 R-01）。本项目只能按「硬件接入」注册，" +
                "审核可能不通过；若审核不过或授权失败，这里的连接将无法使用，但不影响 DeepSeek 与其他模型服务。",
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
        )
        Text(
            text = "能力限制：授权后 WorkBuddy 仅作为备用模型通道，不支持选择模型（只能用平台默认模型）、" +
                "不支持扣除你的积分、不支持多轮 messages 数组；需要这些能力时请使用其他模型服务。",
            style = MaterialTheme.typography.bodySmall,
            color = extra.textSecondary,
        )
        Text(
            text = "连接后 OAuth 凭据只经 Android Keystore 加密保存在本机、不上传；授权页在系统浏览器中打开，" +
                "完成后回到本页自动刷新。授权等待期间离开本页会自动取消，不在后台继续轮询。",
            style = MaterialTheme.typography.bodySmall,
            color = extra.textTertiary,
        )
    }
}

/** 账号分区的状态说明文案；纯函数，便于单测与其它页面复用同一口径。 */
private fun workBuddyStatusText(state: WorkBuddyUiState): String {
    val account = state.account
    return when {
        !state.available -> "未接入 WorkBuddy 账号服务。"
        state.authorizing -> "已打开浏览器授权页，请在浏览器中登录并确认授权；完成后回到本页会自动刷新。" +
            "若离开本页（返回上一级），本次授权会自动取消。"
        state.loading -> "正在读取 WorkBuddy 账号信息…"
        account.loggedIn -> buildWorkBuddyAccountLine(account)
        else -> "未连接。点击「连接 WorkBuddy」会在系统浏览器中打开授权页，授权完成后自动保存凭据。"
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
