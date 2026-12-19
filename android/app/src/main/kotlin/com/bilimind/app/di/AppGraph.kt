package com.bilimind.app.di

import android.content.Context
import android.app.ActivityManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.AudioExtractor
import com.bilimind.core.common.repo.AiModelRepository
import com.bilimind.core.common.repo.AiProvider
import com.bilimind.core.common.repo.ChatRepository
import com.bilimind.core.common.repo.DownloadRepository
import com.bilimind.core.common.repo.PreferencesStore
import com.bilimind.core.common.repo.RagRetriever
import com.bilimind.core.common.repo.ReaderPositionStore
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.repo.SummaryRepository
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.repo.WorkBuddyAccountGateway
import com.bilimind.core.common.repo.AsrProvider
import com.bilimind.core.common.repo.LocalAsrModelManager
import com.bilimind.core.common.repo.SecretKeys
import com.bilimind.core.common.repo.VideoChatEngine
import com.bilimind.core.common.repo.VideoSummarizer
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.getOrNull
import com.bilimind.core.database.BiliMindDatabase
import com.bilimind.core.database.DatabaseModule
import com.bilimind.core.database.prefs.DataStorePreferencesStore
import com.bilimind.core.database.prefs.DataStoreReaderPositionStore
import com.bilimind.core.database.repo.AiModelRepositoryImpl
import com.bilimind.core.database.repo.ChatRepositoryImpl
import com.bilimind.core.database.repo.DownloadRepositoryImpl
import com.bilimind.data.rag.Bm25RagRetriever
import com.bilimind.core.database.repo.SummaryRepositoryImpl
import com.bilimind.core.database.repo.TranscriptRepositoryImpl
import com.bilimind.core.database.repo.VideoRepositoryImpl
import com.bilimind.core.network.HttpClientFactory
import com.bilimind.core.security.SecurityModule
import com.bilimind.data.llm.ConnectionTester
import com.bilimind.data.llm.workbuddy.WorkBuddyAiProvider
import com.bilimind.data.llm.workbuddy.WorkBuddyAuth
import com.bilimind.data.llm.workbuddy.WorkBuddyCatalog
import com.bilimind.data.llm.workbuddy.WorkBuddyHttp
import com.bilimind.data.llm.openai.OpenAiCompatAiProvider
import com.bilimind.data.llm.summarize.VideoChatEngineImpl
import com.bilimind.data.llm.summarize.VideoSummarizerImpl
import com.bilimind.data.asr.AsrConfig
import com.bilimind.data.asr.AsrEngine
import com.bilimind.data.asr.AsrProviderFactory
import com.bilimind.data.asr.OkHttpModelFileFetcher
import com.bilimind.data.asr.SenseVoiceModelManager
import com.bilimind.data.asr.SenseVoiceBridgeReflective
import com.bilimind.data.media.AudioExtractorImpl
import com.bilimind.data.download.DownloadEngine
import com.bilimind.data.parser.BiliParser
import com.bilimind.data.parser.BiliParserImpl
import com.bilimind.app.pipeline.TranscribeCoordinator
import com.bilimind.app.pipeline.TranscribePipeline
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * 组合根：整个应用唯一的依赖装配点。
 *
 * 为什么手写而不是上 Hilt：
 * - 模块的依赖关系已经在 `docs/03-模块契约.md` 里固定成单向图，没有运行时替换需求，
 *   Hilt 在此只会增加一个注解处理器和一层不可见的生成代码。
 * - 手写让「谁依赖谁」在**一个文件**里一眼可见，排查循环依赖不需要读生成的代码。
 *
 * 生命周期：所有字段都是进程级单例，与 Application 同寿。**这里不放任何
 * 持有 Activity / View 引用的东西**，否则就是进程级泄漏。
 */
class AppGraph(context: Context) {

    private val appContext: Context = context.applicationContext

    val dispatchers: AppDispatchers = DefaultAppDispatchers

    /**
     * 进程级后台作用域：只服务应用启动期的恢复类任务（目前是 [restorePendingDownloadsOnStartup]）。
     *
     * 用 `SupervisorJob`：启动恢复失败不能连坐其它协程；与 [downloadEngine] 的引擎作用域同寿。
     */
    private val startupScope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    /**
     * 本地模型下载的后台作用域。
     *
     * 与设置页生命周期解耦：用户下载 SenseVoice 模型时可以离开设置页，下载继续；
     * 与 [startupScope] 分开，避免下载取消/失败影响启动恢复任务，反之亦然。
     */
    private val modelDownloadScope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    /**
     * 密钥存储。所有 token / API Key 的唯一落盘点。
     * 实现藏在 `:core:security`，对外只暴露 `:core:common` 的接口。
     */
    val secretStore: SecretStore = SecurityModule.createSecretStore(appContext, dispatchers)

    /**
     * 全应用唯一的 Room 实例。
     *
     * 必须 lazy：Room 的 `build()` 会同步打开 SQLite 文件并校验 schema，
     * 冷启动时放在 `onCreate` 里会直接拖慢首帧。用 lazy 把它推迟到第一次真正
     * 读数据库的时候（通常是首页的 `observeRecent()`）。
     */
    val database: BiliMindDatabase by lazy {
        DatabaseModule.create(appContext)
    }

    /**
     * 用户偏好（主题、下载并发、默认模型等）。
     *
     * 与 [database] 分开：DataStore 和 Room 是两套独立的持久化，
     * 混在一个延迟初始化里会让「只想读主题」也把 SQLite 打开。
     */
    val preferencesStore: PreferencesStore by lazy {
        DataStorePreferencesStore(appContext, dispatchers)
    }

    /**
     * 阅读位置存储（转写页的「上次读到第几段」）。
     *
     * 与 [preferencesStore] 分两个 DataStore：阅读位置写入频繁（滚动静止 500ms 一次），
     * 混在一起会让任何读偏好的收集都被阅读位置的写入反复唤醒。
     */
    val readerPositionStore: ReaderPositionStore by lazy {
        DataStoreReaderPositionStore(appContext, dispatchers)
    }

    // --- 仓库层 -------------------------------------------------------------
    // 全部 lazy，原因同上：冷启动只构造依赖图，不碰任何 IO。
    // 每个 Impl 只依赖 [database]（和 [secretStore]），互相之间不引用——
    // 这样将来换掉某一个实现时不会连带影响其他仓库。

    /**
     * B 站解析器（`:data:parser`）。取字幕/音频直链需要它，`VideoRepositoryImpl`
     * 不做网络，所以由下面的 [videoRepository] 通过 [ParserVideoRepository] 组合。
     */
    val biliParser: BiliParser by lazy {
        BiliParserImpl(cookieProvider = SecretBackedCookieProvider(secretStore))
    }

    val videoRepository: VideoRepository by lazy {
        ParserVideoRepository(
            parser = biliParser,
            local = VideoRepositoryImpl(database, dispatchers),
        )
    }

    val transcriptRepository: TranscriptRepository by lazy {
        TranscriptRepositoryImpl(database, dispatchers)
    }

    val downloadRepository: DownloadRepository by lazy {
        DownloadRepositoryImpl(database, dispatchers)
    }

    /**
     * 分块并发下载引擎：下载页与转写音频下载共用这一个实例。
     *
     * 为什么必须共享：引擎内部用 `activeJobs` 限制「同时最多 2 个任务」并按 taskId 缓存
     * spec，两个实例会各自维护名额、互相 abort 同一个 taskId；共用一个实例后
     * 转写里的音频任务也会出现在下载页，取消/进度语义一致。
     * 存储余量校验沿用引擎默认的 `usableSpaceFor`（与下载页一致）。
     */
    val downloadEngine: DownloadEngine by lazy {
        DownloadEngine(tasks = downloadRepository, dispatchers = dispatchers)
    }

    /**
     * 下载页 UI 用的仓库门面：暂停/继续/取消/恢复走 [downloadEngine]，观察与入队走仓库。
     *
     * 不直接把 [downloadRepository] 交给页面：那只改数据库状态，正在跑的引擎协程收不到
     * 暂停/取消信号，也不会清理 `.part` 临时文件。详见 [EngineBackedDownloadRepository]。
     */
    val downloadUiRepository: DownloadRepository by lazy {
        EngineBackedDownloadRepository(delegate = downloadRepository, engine = downloadEngine)
    }

    /**
     * 应用启动时调用一次：把上次进程残留的 `DOWNLOADING` / `MERGING` 任务重置为 `PAUSED`。
     *
     * 为什么不让下载页进入时自己调：页面每次进入都重置会把用户刚点的「继续」又打回暂停。
     * 用进程级作用域（与引擎同生命周期），不阻塞 `Application.onCreate`。
     */
    fun restorePendingDownloadsOnStartup() {
        startupScope.launch {
            try {
                when (val result = downloadEngine.restorePending()) {
                    is AppResult.Success ->
                        if (result.data > 0) {
                            AppLogger.i(TAG, "启动恢复：${result.data} 个未完成任务已重置为暂停")
                        }
                    is AppResult.Failure ->
                        AppLogger.w(TAG, "启动恢复失败：" + result.error.logLine())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e(TAG, "启动恢复抛异常：" + e::class.java.simpleName, e)
            }
        }
    }

    val summaryRepository: SummaryRepository by lazy {
        SummaryRepositoryImpl(database, dispatchers)
    }

    val chatRepository: ChatRepository by lazy {
        ChatRepositoryImpl(database, dispatchers)
    }

    /**
     * 模型与 provider 配置仓库。
     *
     * 它需要 [secretStore]：`hasKey` 不在数据库里存，而是每次向密钥库现问，
     * 避免「用户删了 Key，列表还显示已配置」。
     */
    val aiModelRepository: AiModelRepository by lazy {
        ConnectionTestingAiModelRepository(
            delegate = AiModelRepositoryImpl(database, secretStore, dispatchers),
            secretStore = secretStore,
            tester = ConnectionTester(secretStore = secretStore),
        )
    }

    /**
     * 对话检索器。
     *
     * 使用 `:data:rag` 的 BM25 实现（候选池 + 词频饱和/长度归一化/IDF 加权）；此前用的是
     * `:core:database` 的朴素实现（逐关键词委托给 `TranscriptRepository.searchSegments`，
     * score 固定）。装配点集中在这个文件，换实现只改这一行，上层无感知。
     * 代价：候选池受 `LIKE` 召回限制，IDF 在候选池上统计，分数只在单次查询内可比。
     */
    val ragRetriever: RagRetriever by lazy {
        // BM25 排序（候选池 + 词频饱和/长度归一化/IDF 加权）优于纯子串命中；契约缺口与代价见
        // Bm25RagRetriever 的 KDoc（候选池由 LIKE 召回限制、分数只在单次查询内可比）。
        Bm25RagRetriever(transcriptRepository, dispatchers)
    }

    /**
     * 音频提取器（fMP4 demux → AAC 解码 → 重采样 16k mono WAV → 切块）。
     *
     * 共享同一个实例：AacDecoder 内部缓存 MediaCodec，反复 new 会反复建解码器。
     */
    val audioExtractor: AudioExtractor by lazy {
        AudioExtractorImpl(dispatchers)
    }

    /** WorkBuddy 传输层。共享全局连接池（`HttpClientFactory.generic`）。 */
    val workBuddyHttp: WorkBuddyHttp by lazy {
        WorkBuddyHttp(HttpClientFactory.generic)
    }

    /**
     * WorkBuddy 模型目录读取器。
     *
     * 之所以按需 lazy：只有用户点开模型页或发起 AI 请求时才需要，
     * 冷启动阶段不构造它可以让首页更快出画面。
     */
    val workBuddyCatalog: WorkBuddyCatalog by lazy {
        WorkBuddyCatalog(workBuddyHttp)
    }

    /**
     * WorkBuddy 授权与凭据管理。
     *
     * 它需要 [SecretStore] 才能读写 token，所以必须在 `secretStore` 之后构造；
     * 用 lazy 是为了把 Keystore 的初始化推迟到真正要用 AI 的时候。
     */
    val workBuddyAuth: WorkBuddyAuth by lazy {
        WorkBuddyAuth(workBuddyHttp, secretStore)
    }

    /**
     * WorkBuddy 账号网关：设置页经此完成 OAuth 授权、轮询与退出。
     *
     * 用适配器而不是直接把 WorkBuddyAuth 交给设置页：feature 模块不能依赖 data:llm，
     * 且 token 只留在组合根与加密存储里，界面拿到的 WorkBuddyAccount 不含任何凭据。
     */
    val workBuddyAccountGateway: WorkBuddyAccountGateway by lazy {
        WorkBuddyAccountGatewayAdapter(workBuddyAuth)
    }

    /**
     * OpenAI 兼容 / DeepSeek provider。
     *
     * 两家共用这一个实现：DeepSeek 的 `/v1/chat/completions` 与 OpenAI 协议一致，
     * 差异（baseUrl、modelId、apiKey）全在 [AiProviderConfig] 里，由 provider 实现读取。
     */
    val openAiCompatProvider: AiProvider by lazy {
        OpenAiCompatAiProvider(secretStore, HttpClientFactory.generic)
    }

    /**
     * 所有可用的 AI provider，按 [AiProvider.id] 索引。
     *
     * 为什么用 Map 而不是 `when (config.kind)`：新增一家 provider 时只需要在这里
     * 加一行，调用方按 id 取即可，不会出现"忘了在某个 when 里补分支"的漏网。
     */
    val aiProviders: Map<String, AiProvider> by lazy {
        listOf(
            WorkBuddyAiProvider(workBuddyHttp, workBuddyAuth),
            openAiCompatProvider,
        ).associateBy { it.id }
    }

    /** 按 provider id 找注册表里的实现（"workbuddy" / "openai_compat"）。 */
    fun aiProviderFor(providerId: String): AiProvider? = aiProviders[providerId]

    /**
     * 按用户配置的 [AiProviderConfig.kind] 选实现。
     *
     * 为什么不按 `config.id` 查 [aiProviders]：`config.id` 是数据库生成的动态 id
     * （`provider_<ts>`），与实现的静态 id 不是一回事；真正决定协议的是 kind。
     * 这里没有对应 kind 时返回 null，由调用方给出「该类型暂不支持」的可读错误。
     */
    fun aiProviderFor(config: AiProviderConfig): AiProvider? = when (config.kind) {
        ProviderKind.WORKBUDDY -> aiProviders["workbuddy"]
        ProviderKind.DEEPSEEK, ProviderKind.OPENAI_COMPATIBLE -> openAiCompatProvider
    }

    /**
     * 总结 / 对话引擎的「按 config.kind 路由」委托。
     *
     * 引擎构造只收一个 [AiProvider]，而用户可能让总结走 WorkBuddy、对话走 DeepSeek；
     * 路由发生在每次请求的 `config.kind` 上（见 [RoutingAiProvider]）。
     */
    val routedAiProvider: AiProvider by lazy {
        RoutingAiProvider { kind -> aiProviderFor(kind) }
    }

    private fun aiProviderFor(kind: ProviderKind): AiProvider? = when (kind) {
        ProviderKind.WORKBUDDY -> aiProviders["workbuddy"]
        ProviderKind.DEEPSEEK, ProviderKind.OPENAI_COMPATIBLE -> openAiCompatProvider
    }

    /** 视频总结器（切块、Map-Reduce、章节组装）。 */
    val videoSummarizer: VideoSummarizer by lazy {
        VideoSummarizerImpl(provider = routedAiProvider, dispatchers = dispatchers)
    }

    /** 视频对话引擎（RAG 检索 + 上下文组装 + 流式回答）。 */
    val videoChatEngine: VideoChatEngine by lazy {
        VideoChatEngineImpl(
            provider = routedAiProvider,
            rag = ragRetriever,
            chatRepository = chatRepository,
            dispatchers = dispatchers,
        )
    }

    /**
     * 解析当前默认「总结」模型配置；每次请求现读（用户改默认立即生效）。
     *
     * 解析顺序：偏好里的 `defaultSummaryProviderId` → 配置中的 `isDefaultForSummary` 标记 → null。
     * `disabledReason != null` 的 provider 视为不可用返回 null，由页面展示错误提示，
     * 而不是发起一次必然失败的请求再报错。
     */
    suspend fun summaryProviderConfig(): AiProviderConfig? =
        resolveDefaultProvider(isSummary = true)

    /** 解析当前默认「对话」模型配置；规则与 [summaryProviderConfig] 相同。 */
    suspend fun chatProviderConfig(): AiProviderConfig? =
        resolveDefaultProvider(isSummary = false)

    private suspend fun resolveDefaultProvider(isSummary: Boolean): AiProviderConfig? {
        val providers = aiModelRepository.observeProviders().first()
        val prefs = preferencesStore.preferences.first()
        val preferredId = if (isSummary) prefs.defaultSummaryProviderId else prefs.defaultChatProviderId
        val chosen = preferredId
            .takeIf { it.isNotBlank() }
            ?.let { id -> providers.firstOrNull { it.id == id } }
            ?: providers.firstOrNull { if (isSummary) it.isDefaultForSummary else it.isDefaultForChat }
            ?: return null
        return chosen.takeIf { it.disabledReason == null }
    }

    /**
     * 本地 SenseVoice 桥。只在 sherpa-onnx 动态库可用时创建；否则为 null，
     * 本地 provider 会在 prepare() 报「模型/库缺失」，而不是在装配期崩溃。
     */
    private val asrBridge: SenseVoiceBridgeReflective? by lazy {
        if (SenseVoiceBridgeReflective.isSherpaOnnxAvailable()) SenseVoiceBridgeReflective() else null
    }

    /** SenseVoice 模型目录（模型下载/导入也写到这里，与 AsrConfig KDoc 约定一致）。 */
    val asrModelDir: String by lazy {
        File(appContext.noBackupFilesDir, "asr/sensevoice").absolutePath
    }

    /**
     * SenseVoice 本地模型的下载与管理器（进程级单例）。
     *
     * - 文件落在 [asrModelDir]：下载完成后 [createAsrProvider] 现读目录即可看到，无需刷新缓存。
     * - 下载协程跑在 [modelDownloadScope]，不随设置页销毁而取消；设置页通过 [LocalAsrModelManager.state]
     *   观察进度，回到页面时自动显示当前状态。
     * - 用 [HttpClientFactory.download]（60s 读超时）而不是 generic：模型文件 240 MB，默认 30s 读超时
     *   在慢网络上会反复超时。
     */
    val senseVoiceModelManager: LocalAsrModelManager by lazy {
        SenseVoiceModelManager(
            modelDir = File(asrModelDir),
            fetcher = OkHttpModelFileFetcher(HttpClientFactory.download),
            scope = modelDownloadScope,
        )
    }

    /**
     * 现读密钥、现建 ASR provider。
     *
     * 不缓存云端 provider：DeepSeek Key 在构造 AsrConfig 时被静态捕获进客户端，
     * 缓存会继续用旧 Key。每次转写前调用一次即可（本地 provider 构造很轻）。
     * 用户选择本地但设备内存不足时，[AsrConfig.effectiveEngine] 会自动降级到云端。
     */
    suspend fun createAsrProvider(providerId: String): AsrProvider {
        val deepSeekKey = readDeepSeekKey()
        val am = appContext.getSystemService(ActivityManager::class.java)
        val config = AsrConfig(
            engine = if (providerId == "deepseek") AsrEngine.CLOUD_DEEPSEEK else AsrEngine.LOCAL_SENSE_VOICE,
            modelDir = asrModelDir,
            cloudApiKey = deepSeekKey,
            isLowRamDevice = am?.isLowRamDevice ?: false,
            memoryClassMb = am?.memoryClass ?: 192,
        )
        return AsrProviderFactory.createForProviderId(
            providerId = providerId,
            config = config,
            bridge = asrBridge,
            http = null,
        )
    }

    /** 读 DeepSeek（kind = DEEPSEEK）那行的 API Key；没有配置时返回空串。 */
    private suspend fun readDeepSeekKey(): String {
        val providers = aiModelRepository.observeProviders().first()
        val deepSeek = providers.firstOrNull { it.kind == ProviderKind.DEEPSEEK && it.hasKey }
            ?: providers.firstOrNull { it.kind == ProviderKind.DEEPSEEK }
            ?: return ""
        return secretStore.get(SecretKeys.apiKey(deepSeek.id)).getOrNull().orEmpty()
    }

    /**
     * 转写管线：音频提取 → 切块 ASR → Transcript 落库。
     *
     * 每次转写用 [createAsrProvider] 现建 provider（Key 现读），不在这里缓存。
     */
    val transcribePipeline: TranscribePipeline by lazy {
        TranscribePipeline(
            extractor = audioExtractor,
            asrProviderFactory = { id -> createAsrProvider(id) },
            transcriptRepository = transcriptRepository,
        )
    }

    /**
     * 解析后的「字幕优先、无字幕走 ASR」编排（解析页点「开始」→ 阅读/总结页）。
     *
     * 中间音频与切块 WAV 放应用缓存目录 `cacheDir/transcribe`，不占用户存储配额；
     * 是否保留音频由偏好 `keepTempFiles` 决定（在 Coordinator 收尾处处理）。
     */
    val transcribeCoordinator: TranscribeCoordinator by lazy {
        TranscribeCoordinator(
            parser = biliParser,
            pipeline = transcribePipeline,
            transcriptRepository = transcriptRepository,
            preferences = preferencesStore,
            dispatchers = dispatchers,
            cacheDir = File(appContext.cacheDir, "transcribe"),
            downloadEngine = downloadEngine,
            downloadRepository = downloadRepository,
            // 判定「仅 Wi-Fi 下载」：Wi-Fi 与以太网都算不计费网络。
            // 拿不到 ConnectivityManager / activeNetwork / NetworkCapabilities 时返回 false
            // （按离线/计费网络处理），宁可拦下让用户连 Wi-Fi，也不在移动数据上偷跑几 MB 音频。
            isOnWifi = {
                val manager = appContext.getSystemService(ConnectivityManager::class.java)
                val network = manager?.activeNetwork
                val capabilities =
                    if (manager != null && network != null) manager.getNetworkCapabilities(network) else null
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                    capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            },
        )
    }

    init {
        AppLogger.i(TAG, "依赖图已建立 version=${BuildConfigVersion.NAME}")
    }

    private companion object {
        const val TAG = "AppGraph"
    }
}

/**
 * 版本号通过 `:app` 的 BuildConfig 提供。
 *
 * 单独包一层是为了让 `AppGraph` 不直接依赖生成类——这样在 IDE 尚未完成
 * 一次构建时也能正常解析符号，减少"红屏但代码没错"的干扰。
 */
internal object BuildConfigVersion {
    const val NAME: String = com.bilimind.app.BuildConfig.VERSION_NAME
}
