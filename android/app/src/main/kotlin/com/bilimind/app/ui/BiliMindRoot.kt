package com.bilimind.app.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.bilimind.app.BuildConfig
import com.bilimind.app.R
import com.bilimind.app.di.AppGraph
import com.bilimind.app.tile.TileClipResult
import com.bilimind.app.tile.TileOverlayBridge
import com.bilimind.app.tile.TileRequest
import com.bilimind.app.tile.TileClipboard
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.repo.ParseMode
import com.bilimind.core.ui.component.rememberIsExpandedLayout
import com.bilimind.core.ui.theme.LocalBiliMindExtra
import com.bilimind.core.ui.theme.Radius
import com.bilimind.core.ui.theme.VariableCornerShape
import com.bilimind.feature.chat.ChatRoute
import com.bilimind.feature.chat.ChatViewModel
import com.bilimind.feature.chat.ChatViewModelFactory
import com.bilimind.feature.download.DownloadRoute
import com.bilimind.feature.download.DownloadViewModel
import com.bilimind.feature.download.DownloadViewModelFactory
import com.bilimind.feature.home.HomeRoute
import com.bilimind.feature.home.HomeViewModel
import com.bilimind.feature.library.LibraryRoute
import com.bilimind.feature.library.LibraryViewModel
import com.bilimind.feature.models.ModelEditScreen
import com.bilimind.feature.models.ModelsRoute
import com.bilimind.feature.models.ModelsViewModel
import com.bilimind.feature.models.ModelsViewModelFactory
import com.bilimind.feature.parse.ParseRoute
import com.bilimind.feature.parse.ParseViewModel
import com.bilimind.feature.settings.SettingsRoute
import com.bilimind.feature.settings.SettingsViewModel
import com.bilimind.feature.settings.SettingsViewModelFactory
import com.bilimind.feature.summary.SummaryRoute
import com.bilimind.feature.summary.SummaryViewModel
import com.bilimind.feature.summary.SummaryViewModelFactory
import com.bilimind.feature.transcript.TranscriptRoute
import com.bilimind.feature.transcript.TranscriptViewModel
import com.bilimind.feature.transcript.TranscriptViewModelFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 应用根导航（唯一 [NavHost]）。
 *
 * 路由结构见 `docs/05-ui-ux-upgrade-plan.md` §2.4：
 * 底部导航三个一级页（首页 / 资料库 / 下载）+ 其上压栈的解析、准备、阅读、总结、对话、
 * 设置、模型列表与编辑。设置从首页右上角进入、模型从设置进入（不占底部 tab）。
 *
 * 所有 ViewModel 在这里按「导航图」以工厂创建，构造依赖全部来自 [AppGraph]；
 * feature 模块只拿 `:core:common` 的接口，不碰具体实现。
 *
 * 快捷设置磁贴：剪贴板已由 `TileTapController` 在「窗口有焦点且未锁屏」时读过一次，
 * 这里只做**界面决策**（确认弹窗 / 预填首页输入 / 进首页），
 * 并在处理完后调用 [onTileRequestConsumed] 消费掉本次请求。
 */
@Composable
fun BiliMindRoot(
    graph: AppGraph,
    tileRequests: kotlinx.coroutines.flow.StateFlow<TileRequest.Event?>,
    onTileRequestConsumed: (Long) -> Unit,
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val prefs by graph.preferencesStore.preferences.collectAsStateWithLifecycle(
        initialValue = com.bilimind.core.common.repo.UserPreferences(),
    )
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    // 模型列表与模型编辑共用同一个 ViewModel（编辑完返回时列表立即反映变化）。
    val modelsViewModel: ModelsViewModel = viewModel(
        factory = ModelsViewModelFactory(graph.aiModelRepository),
    )

    // 一级 tab 之间切换：单实例 + 保存/恢复各自状态（列表滚动位置、输入等）。
    val navigateTab: (BottomTab) -> Unit = { tab ->
        navController.navigate(tab.route) {
            popUpTo(navController.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    // 磁贴：可疑内容预填首页输入框的载荷与触发计数（nonce 变化才覆盖输入框）。
    var homePrefill by remember { mutableStateOf<String?>(null) }
    var homePrefillNonce by remember { mutableLongStateOf(0L) }
    var tileDialogEvent by remember { mutableStateOf<TileRequest.Event?>(null) }
    var clipboardDialogRaw by remember { mutableStateOf<String?>(null) }

    val tileEvent by tileRequests.collectAsStateWithLifecycle()
    LaunchedEffect(tileEvent?.id) {
        val event = tileEvent ?: return@LaunchedEffect
        when (event.result) {
            is TileClipResult.ValidLink, is TileClipResult.Suspicious -> tileDialogEvent = event
            TileClipResult.NoLink -> {
                // 情况 B：剪贴板里没有链接 → 进首页，让用户看到粘贴入口。
                onTileRequestConsumed(event.id)
                navigateTab(BottomTab.Home)
            }
        }
    }

    // 悬浮窗（TileOverlayActivity）发出的导航请求：由这里统一 navigate 并消费。
    val overlayRequest by TileOverlayBridge.requests.collectAsStateWithLifecycle()
    LaunchedEffect(overlayRequest?.id) {
        val request = overlayRequest ?: return@LaunchedEffect
        TileOverlayBridge.consume(request.id)
        navController.navigate(request.route)
    }

    tileDialogEvent?.let { event ->
        val result = event.result
        val raw = when (result) {
            is TileClipResult.ValidLink -> result.raw
            is TileClipResult.Suspicious -> result.raw
            TileClipResult.NoLink -> ""
        }
        val suspicious = result is TileClipResult.Suspicious
        AlertDialog(
            onDismissRequest = {
                onTileRequestConsumed(event.id)
                tileDialogEvent = null
            },
            shape = VariableCornerShape(Radius.lg),
            title = {
                Text(
                    stringResource(
                        if (suspicious) R.string.tile_suspicious_title else R.string.tile_confirm_title,
                    ),
                )
            },
            text = {
                Text(
                    if (suspicious) {
                        stringResource(R.string.tile_suspicious_hint) + "\n\n" + raw.take(120)
                    } else {
                        stringResource(R.string.tile_confirm_body, raw.take(120))
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onTileRequestConsumed(event.id)
                    tileDialogEvent = null
                    if (suspicious) {
                        // 情况 C：可疑内容 → 首页预填，由用户自己改。
                        homePrefill = raw
                        homePrefillNonce += 1
                        navigateTab(BottomTab.Home)
                    } else {
                        // 情况 A：确认是 B站链接 → 解析详情页（默认遵循上次模式）。
                        navController.navigate(Routes.parse(raw, ParseMode.AI))
                    }
                }) {
                    Text(
                        stringResource(
                            if (suspicious) R.string.tile_suspicious_edit else R.string.tile_confirm_parse,
                        ),
                    )
                }
            },
            dismissButton = {
                Row {
                    if (!suspicious) {
                        TextButton(onClick = {
                            onTileRequestConsumed(event.id)
                            tileDialogEvent = null
                            navController.navigate(Routes.parse(raw, ParseMode.TEXT_ONLY))
                        }) {
                            Text("仅转文字")
                        }
                    }
                    TextButton(onClick = {
                        onTileRequestConsumed(event.id)
                        tileDialogEvent = null
                    }) {
                        Text("否")
                    }
                }
            },
        )
    }

    // 打开应用（或切回前台）时读取一次剪贴板：发现链接时弹三选一确认框。
    val clipboardPrefs = remember {
        context.getSharedPreferences("bilimind_clipboard_prompt", Context.MODE_PRIVATE)
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val raw = TileClipboard.readNow(context)
                val result = TileClipboard.classify(raw)
                val lastPrompted = clipboardPrefs.getString("last_prompted", null)
                if (result is TileClipResult.ValidLink && result.raw != lastPrompted) {
                    clipboardPrefs.edit().putString("last_prompted", result.raw).apply()
                    clipboardDialogRaw = result.raw
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val clipboardRaw = clipboardDialogRaw
    if (tileDialogEvent == null && clipboardRaw != null) {
        // 为什么不用 AlertDialog：Material3 的 AlertDialog 只支持「取消在左、确认在右」的按钮槽位，
        // 无法在按钮行下方再放一行低权重的「仅转文本」。这里用 Dialog + Surface 自绘：
        // 主操作横排（左「否」右「是」），「仅转文本」作为按钮下方的小字入口。
        val dialogExtra = LocalBiliMindExtra.current
        Dialog(onDismissRequest = { clipboardDialogRaw = null }) {
            Surface(
                shape = VariableCornerShape(Radius.lg),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                ) {
                    Text(
                        text = "发现剪贴板链接",
                        style = MaterialTheme.typography.titleMedium,
                        color = dialogExtra.textPrimary,
                    )
                    Text(
                        text = clipboardRaw.take(160),
                        modifier = Modifier.padding(top = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = dialogExtra.textSecondary,
                    )
                    // 主操作：左「否」右「是」，与常见的「取消在左、确认在右」一致。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = { clipboardDialogRaw = null }) {
                            Text(
                                text = "否",
                                style = MaterialTheme.typography.labelLarge,
                                color = dialogExtra.textSecondary,
                            )
                        }
                        TextButton(onClick = {
                            clipboardDialogRaw = null
                            navController.navigate(Routes.parse(clipboardRaw, ParseMode.AI))
                        }) {
                            Text(
                                text = "是",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    // 仅转文本：按钮下方居中的小字入口（低权重，避免与「是」抢主操作）。
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        TextButton(
                            onClick = {
                                clipboardDialogRaw = null
                                navController.navigate(Routes.parse(clipboardRaw, ParseMode.TEXT_ONLY))
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = "仅转文本",
                                style = MaterialTheme.typography.labelMedium,
                                color = dialogExtra.textTertiary,
                            )
                        }
                    }
                }
            }
        }
    }

    val clipboard = remember(context) {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    }
    val readClipboardText: () -> String? = {
        val clip = clipboard?.primaryClip
        if (clip == null || clip.itemCount <= 0) {
            null
        } else {
            clip.getItemAt(0).coerceToText(context)?.toString()
        }
    }

    val showBottomBar = currentRoute in BottomTab.entries.map { it.route }
    val expandedLayout = rememberIsExpandedLayout()
    val extra = LocalBiliMindExtra.current

    // 一级导航随窗口宽度切换：手机/分屏用底部导航栏，≥840dp 的平板/大窗用左侧导航轨。
    // 断点来自窗口宽度类（Layout.expandedBreakpointDp），不按设备名判断；两套导航共用同一
    // NavigationBarItem/NavigationRailItem 语义与选中态，页面内容不再被底部栏占掉高度。
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (showBottomBar && !expandedLayout) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    BottomTab.entries.forEach { tab ->
                        val selected = currentRoute == tab.route
                        NavigationBarItem(
                            selected = selected,
                            onClick = { navigateTab(tab) },
                            icon = { Icon(tab.icon, contentDescription = null) },
                            label = { Text(stringResource(tab.labelRes)) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                unselectedIconColor = extra.textSecondary,
                                unselectedTextColor = extra.textSecondary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            ),
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (showBottomBar && expandedLayout) {
                NavigationRail(containerColor = MaterialTheme.colorScheme.surface) {
                    BottomTab.entries.forEach { tab ->
                        val selected = currentRoute == tab.route
                        NavigationRailItem(
                            selected = selected,
                            onClick = { navigateTab(tab) },
                            icon = { Icon(tab.icon, contentDescription = null) },
                            label = { Text(stringResource(tab.labelRes)) },
                            colors = NavigationRailItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.primary,
                                selectedTextColor = MaterialTheme.colorScheme.primary,
                                unselectedIconColor = extra.textSecondary,
                                unselectedTextColor = extra.textSecondary,
                                indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                            ),
                        )
                    }
                }
            }
            NavHost(
                navController = navController,
                startDestination = Routes.HOME,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
            ) {
            // ---------------------------------------------------------------- 一级：首页
            composable(Routes.HOME) {
                val vm: HomeViewModel = viewModel(
                    factory = viewModelFactory {
                        HomeViewModel(graph.videoRepository, graph.preferencesStore)
                    },
                )
                HomeRoute(
                    viewModel = vm,
                    onOpenVideo = { videoId ->
                        navController.navigate(Routes.summary(videoId, partId = 0L))
                    },
                    onOpenSearch = { navigateTab(BottomTab.Library) },
                    onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                    onPaste = readClipboardText,
                    onParse = { rawInput, mode ->
                        navController.navigate(Routes.parse(rawInput, mode))
                    },
                    prefillInput = homePrefill,
                    prefillNonce = homePrefillNonce,
                )
            }

            // -------------------------------------------------------------- 一级：资料库
            composable(Routes.LIBRARY) {
                val vm: LibraryViewModel = viewModel(
                    factory = viewModelFactory {
                        LibraryViewModel(
                            videoRepository = graph.videoRepository,
                            summaryRepository = graph.summaryRepository,
                            transcriptRepository = graph.transcriptRepository,
                            downloadRepository = graph.downloadRepository,
                        )
                    },
                )
                LibraryRoute(
                    viewModel = vm,
                    onOpenVideo = { videoId ->
                        navController.navigate(Routes.summary(videoId, partId = 0L))
                    },
                )
            }

            // ---------------------------------------------------------------- 一级：下载
            composable(Routes.DOWNLOADS) {
                val vm: DownloadViewModel = viewModel(
                    factory = DownloadViewModelFactory(graph.downloadUiRepository),
                )
                DownloadRoute(
                    viewModel = vm,
                    onBack = { navigateTab(BottomTab.Home) },
                    onOpenTranscribe = { bvid, partId ->
                        if (bvid.isNotBlank() && partId > 0L) {
                            navController.navigate(
                                Routes.prepare(bvid = bvid, partId = partId, mode = ParseMode.AI),
                            )
                        }
                    },
                )
            }

            // ------------------------------------------------------------------ 设置
            composable(Routes.SETTINGS) {
                val vm: SettingsViewModel = viewModel(
                    // secretStore 让设置页能保存/删除 B站 Cookie（加密存储）；不传则 Cookie 设置不可用。
                    // workBuddyAccountGateway 让设置页能发起 WorkBuddy OAuth 授权、轮询与退出；
                    // token 只留在 :app 适配器内，界面拿到的状态不含凭据。
                    factory = SettingsViewModelFactory(
                        graph.preferencesStore,
                        graph.aiModelRepository,
                        graph.secretStore,
                        graph.workBuddyAccountGateway,
                        graph.historyCleaner,
                    ),
                )
                SettingsRoute(
                    viewModel = vm,
                    onBack = { navController.popBackStack() },
                    onOpenModels = { navController.navigate(Routes.MODELS) },
                    appVersion = BuildConfig.VERSION_NAME,
                )
            }

            // ------------------------------------------------------------------ 模型列表 / 编辑
            composable(Routes.MODELS) {
                ModelsRoute(
                    viewModel = modelsViewModel,
                    onBack = { navController.popBackStack() },
                    onEditProvider = { provider ->
                        navController.navigate(Routes.modelEdit(provider?.id))
                    },
                )
            }
            composable(
                route = Routes.MODEL_EDIT,
                arguments = listOf(
                    navArgument("id") {
                        type = NavType.StringType
                        defaultValue = ""
                        nullable = true
                    },
                ),
            ) { entry ->
                val editId = entry.arguments?.getString("id").orEmpty()
                val state by modelsViewModel.uiState.collectAsStateWithLifecycle()
                val initial: AiProviderConfig? = state.providers.firstOrNull { it.id == editId }
                androidx.compose.foundation.layout.Box(modifier = Modifier.padding(16.dp)) {
                    ModelEditScreen(
                        initial = initial,
                        keyInputEpoch = state.keyInputEpoch,
                        onSaveConfig = { config ->
                            if (initial == null) {
                                modelsViewModel.addProvider(config)
                            } else {
                                modelsViewModel.updateProvider(config)
                            }
                            navController.popBackStack()
                        },
                        onSaveApiKey = { providerId, apiKey ->
                            modelsViewModel.saveApiKey(providerId, apiKey)
                        },
                        onDeleteApiKey = modelsViewModel::deleteApiKey,
                        onBack = { navController.popBackStack() },
                    )
                }
            }

            // ------------------------------------------------------------------ 解析详情
            composable(
                route = Routes.PARSE,
                arguments = listOf(
                    navArgument("raw") { type = NavType.StringType },
                    navArgument("mode") {
                        type = NavType.StringType
                        defaultValue = ParseMode.TEXT_ONLY.name
                    },
                ),
            ) { entry ->
                val rawInput = entry.arguments?.getString("raw").orEmpty().let(Uri::decode)
                val routeMode = runCatching {
                    ParseMode.valueOf(entry.arguments?.getString("mode") ?: "")
                }.getOrDefault(ParseMode.TEXT_ONLY)
                val vm: ParseViewModel = viewModel(
                    factory = viewModelFactory { ParseViewModel(graph.videoRepository) },
                )
                // 路由携带的 mode 优先（首页切到 AI 模式发起解析时）；没有/非法时回退到上次偏好。
                var mode by remember(entry.id) { mutableStateOf(routeMode) }
                ParseRoute(
                    viewModel = vm,
                    rawInput = rawInput,
                    mode = mode,
                    onModeChange = { next ->
                        mode = next
                    },
                    onStart = { bvid, cids, startMode ->
                        val cid = cids.firstOrNull() ?: return@ParseRoute
                        navController.navigate(
                            Routes.prepare(bvid = bvid, partId = cid, mode = startMode),
                        )
                    },
                    onBack = { navController.popBackStack() },
                )
            }

            // ------------------------------------------------------------------ 准备（字幕检查/下载/转写）
            composable(
                route = Routes.PREPARE,
                arguments = listOf(
                    navArgument("bvid") { type = NavType.StringType },
                    navArgument("partId") { type = NavType.LongType },
                    navArgument("mode") {
                        type = NavType.StringType
                        defaultValue = ParseMode.TEXT_ONLY.name
                    },
                ),
            ) { entry ->
                val bvid = entry.arguments?.getString("bvid").orEmpty()
                val partId = entry.arguments?.getLong("partId") ?: 0L
                val mode = runCatching {
                    ParseMode.valueOf(entry.arguments?.getString("mode") ?: "")
                }.getOrDefault(ParseMode.TEXT_ONLY)
                PrepareRoute(
                    manager = graph.prepareTaskManager,
                    bvid = bvid,
                    partId = partId,
                    onBack = { navController.popBackStack() },
                    onDone = {
                        // 无论哪种模式，先落阅读页（转写稿才是所有后续功能的基座）；
                        // AI 模式下再把总结页压上去，返回时回到阅读页。
                        navController.navigate(Routes.transcript(bvid, partId)) {
                            popUpTo(Routes.PREPARE) { inclusive = true }
                        }
                        if (mode == ParseMode.AI) {
                            navController.navigate(Routes.summary(bvid, partId))
                        }
                    },
                )
            }

            // ------------------------------------------------------------------ 仅转文字阅读页
            composable(
                route = Routes.TRANSCRIPT,
                arguments = listOf(
                    navArgument("bvid") { type = NavType.StringType },
                    navArgument("partId") { type = NavType.LongType },
                ),
            ) { entry ->
                val bvid = entry.arguments?.getString("bvid").orEmpty()
                val partId = entry.arguments?.getLong("partId") ?: 0L
                val vm: TranscriptViewModel = viewModel(
                    factory = TranscriptViewModelFactory(
                        repository = graph.transcriptRepository,
                        preferencesStore = graph.preferencesStore,
                        readerPositionStore = graph.readerPositionStore,
                        videoRepository = graph.videoRepository,
                    ),
                )
                TranscriptRoute(
                    viewModel = vm,
                    onBack = { navController.popBackStack() },
                    onSeekToMs = null,
                    bvid = bvid,
                    partId = partId,
                )
            }

            // ------------------------------------------------------------------ AI 总结页
            composable(
                route = Routes.SUMMARY,
                arguments = listOf(
                    navArgument("bvid") { type = NavType.StringType },
                    navArgument("partId") {
                        type = NavType.LongType
                        defaultValue = 0L
                    },
                ),
            ) { entry ->
                val bvid = entry.arguments?.getString("bvid").orEmpty()
                val partId = entry.arguments?.getLong("partId") ?: 0L
                val vm: SummaryViewModel = viewModel(
                    factory = SummaryViewModelFactory(
                        summarizer = graph.videoSummarizer,
                        summaryRepository = graph.summaryRepository,
                        summaryProvider = { graph.summaryProviderConfig() },
                        videoRepository = graph.videoRepository,
                        transcriptRepository = graph.transcriptRepository,
                    ),
                )
                // 总结页内「继续对话」需要与对话页相同的 ChatViewModel（同一 bvid 的会话复用），
                // 在当前 NavBackStackEntry 作用域内创建，随页面销毁；聊天面板默认收起、不主动加载历史。
                val chatVm: ChatViewModel = viewModel(
                    factory = ChatViewModelFactory(
                        chatEngine = graph.videoChatEngine,
                        chatRepository = graph.chatRepository,
                        chatProvider = { graph.chatProviderConfig() },
                        videoRepository = graph.videoRepository,
                    ),
                )
                val summaryScope = rememberCoroutineScope()
                SummaryRoute(
                    viewModel = vm,
                    onBack = { navController.popBackStack() },
                    onGoPrepare = {
                        summaryScope.launch {
                            val cid = if (partId > 0L) {
                                partId
                            } else {
                                graph.videoRepository.getVideo(bvid)?.parts?.firstOrNull()?.cid ?: 0L
                            }
                            if (cid > 0L) {
                                navController.navigate(
                                    Routes.prepare(bvid = bvid, partId = cid, mode = ParseMode.AI),
                                )
                            }
                        }
                    },
                    bvid = bvid,
                    partId = partId,
                    chatViewModel = chatVm,
                )
            }

            // ------------------------------------------------------------------ AI 对话页
            composable(
                route = Routes.CHAT,
                arguments = listOf(
                    navArgument("bvid") { type = NavType.StringType },
                    navArgument("partId") {
                        type = NavType.LongType
                        defaultValue = 0L
                    },
                ),
            ) { entry ->
                val bvid = entry.arguments?.getString("bvid").orEmpty()
                val partId = entry.arguments?.getLong("partId") ?: 0L
                val vm: ChatViewModel = viewModel(
                    factory = ChatViewModelFactory(
                        chatEngine = graph.videoChatEngine,
                        chatRepository = graph.chatRepository,
                        chatProvider = { graph.chatProviderConfig() },
                        videoRepository = graph.videoRepository,
                    ),
                )
                ChatRoute(
                    viewModel = vm,
                    onBack = { navController.popBackStack() },
                    onSeekToMs = null,
                    bvid = bvid,
                )
            }
            }
        }
    }
}

/** 底部导航的一级页面。 */
private enum class BottomTab(
    val route: String,
    val labelRes: Int,
    val icon: ImageVector,
) {
    Home("home", R.string.nav_home, Icons.Outlined.Home),
    Library("library", R.string.nav_library, Icons.Outlined.AutoStories),
    Downloads("downloads", R.string.nav_downloads, Icons.Outlined.Download),
}

/** 全部路由与带参数的构造。路径里的原始终端输入用 [Uri.encode] 转义。 */
private object Routes {
    const val HOME = "home"
    const val LIBRARY = "library"
    const val DOWNLOADS = "downloads"
    const val SETTINGS = "settings"
    const val MODELS = "models"
    const val MODEL_EDIT = "models/edit?id={id}"
    const val PARSE = "parse/{raw}?mode={mode}"
    const val PREPARE = "prepare/{bvid}/{partId}?mode={mode}"
    const val TRANSCRIPT = "transcript/{bvid}/{partId}"
    const val SUMMARY = "summary/{bvid}?partId={partId}"
    const val CHAT = "chat/{bvid}?partId={partId}"

    fun parse(raw: String, mode: ParseMode): String =
        "parse/${Uri.encode(raw)}?mode=${mode.name}"

    fun modelEdit(id: String?): String =
        if (id.isNullOrBlank()) "models/edit" else "models/edit?id=${Uri.encode(id)}"

    fun prepare(bvid: String, partId: Long, mode: ParseMode): String =
        "prepare/$bvid/$partId?mode=${mode.name}"

    fun transcript(bvid: String, partId: Long): String = "transcript/$bvid/$partId"

    fun summary(bvid: String, partId: Long): String = "summary/$bvid?partId=$partId"

    fun chat(bvid: String, partId: Long): String = "chat/$bvid?partId=$partId"
}

/** 用 lambda 构造 ViewModel 的通用工厂（feature 模块不需要暴露自己的 Factory 也能用）。 */
private inline fun <reified VM : ViewModel> viewModelFactory(
    crossinline create: () -> VM,
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        @Suppress("UNCHECKED_CAST")
        return create() as T
    }
}
