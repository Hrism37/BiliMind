# feature:library —— 资料库

BiliMind 的「资料库」模块：列出已解析的视频记录，支持搜索（标题 / UP 主）、按状态筛选、按最近 / 标题 / 时长排序、删除记录（二次确认 + 可选删除本地文件）。界面遵循 Editorial Minimalism（见 `docs/05-ui-ux-upgrade-plan.md` §2.9、§2.2–2.3）。

## 模块边界

- 只依赖 `:core:common`（模型 + 仓库接口）与 `:core:ui`（主题 + 共用组件），**不**依赖 `:core:database`、`:data:*`。
- 所有数据经 `VideoRepository` / `SummaryRepository` / `TranscriptRepository` / `DownloadRepository` 接口获取。
- 不持有业务以外的状态；列表由仓库 `observeRecent` 的 Flow 推送驱动，删除后不手动改本地列表。

## 文件

| 文件 | 职责 |
| --- | --- |
| `LibraryFilters.kt` | `LibraryFilter`（全部 / 有总结 / 仅转写 / 失败）、`LibrarySort`（最近 / 标题 / 时长）、`LibraryStatus`、纯函数 `filterAndSortVideos` |
| `LibraryFormatting.kt` | 纯函数 `formatDuration`、`buildMetaLine`（`UP主 · 时长`） |
| `LibraryViewModel.kt` | `LibraryUiState`、`LibraryViewModel`（订阅列表与下载任务、推导每条记录状态、筛选排序、删除） |
| `LibraryScreen.kt` | `LibraryRoute` + `LibraryScreen` + 私有子组件（头部搜索/筛选/排序、视频行、封面、错误条、删除确认弹窗） |
| `src/test/.../LibraryFiltersTest.kt` | 筛选/搜索/排序纯逻辑单测（17 例） |
| `src/test/.../LibraryFormattingTest.kt` | 时长与元信息行格式化单测（9 例） |

## 装配方式

```kotlin
val viewModel: LibraryViewModel = viewModel(factory = viewModelFactory {
    initializer {
        LibraryViewModel(
            videoRepository = container.videoRepository,
            summaryRepository = container.summaryRepository,
            transcriptRepository = container.transcriptRepository,
            downloadRepository = container.downloadRepository,
        )
    }
})

LibraryRoute(
    viewModel = viewModel,
    onOpenVideo = { bvid -> navController.navigate("video/$bvid") }, // 实际路由由导航层决定
)
```

`LibraryViewModel` 构造签名：

```kotlin
class LibraryViewModel(
    private val videoRepository: VideoRepository,
    private val summaryRepository: SummaryRepository,
    private val transcriptRepository: TranscriptRepository,
    private val downloadRepository: DownloadRepository,
) : ViewModel()
```

## 状态与数据推导（只用真实字段）

`VideoInfo` 可用字段：`bvid`、`aid`、`title`、`ownerName`、`coverUrl: String?`、`desc`、`durationMs: Long`、`parts: List<VideoPart>`（`cid`/`page`/`title`/`durationMs`）、`subtitleTracks`、`fetchedAt`、`sourceNote`。`VideoInfo` **没有**总结正文、转写内容、解析失败标记或下载状态。

因此每条记录的 [LibraryStatus] 由 ViewModel 侧另查三张表推导：

| 状态胶囊 / 筛选 | 真实来源 |
| --- | --- |
| 有总结 | `SummaryRepository.getSummary(bvid) != null` |
| 仅转写 | 无总结，且任一分 P `TranscriptRepository.getTranscript(bvid, cid) != null` |
| 下载失败 | `DownloadRepository.observeTasks()` 中存在 `bvid` 相同且 `state == DownloadState.FAILED` 的任务 |
| 最近排序 | 不重排，保留 `VideoRepository.observeRecent(200)` 的顺序（仓库按 `lastAccessedAt DESC` 排序） |

没有可展示总结正文的列表数据，因此平板下保持单栏，仅由 `ReadingColumn` 限宽（不编造双栏详情）。

## 已知缺口（需上游/装配层处理）

1. **「解析失败」没有持久化记录**：数据库没有解析失败表，`VideoInfo` 也无失败标记。因此「失败」筛选目前只表示**下载任务失败**（`DownloadState.FAILED`）；解析失败的视频不会出现在资料库里，也无法被筛选。若要支持解析失败记录，需在 schema 增加失败记录或状态字段。
2. **`deleteVideo(deleteLocalFiles)` 目前不删文件**：`VideoRepositoryImpl.deleteVideo` 只清数据库（事务内删总结/转写/聊天/下载任务/视频），注释写明删文件由应用层负责，`deleteLocalFiles` 参数当前被忽略。资料库把用户的勾选原样透传给仓库，不绕过仓库直接操作文件；要让勾选生效需在应用层仓库包装里实现文件清理。
3. **`SummaryRepository` / `TranscriptRepository` 没有批量状态接口**：只能逐条 `getSummary`，以及无总结时逐分 P `getTranscript`。200 条上限内每条 1–2 次 Room 查询；若记录量继续增长，建议上游增加 `observeSummarizedBvids()` / `observeTranscriptedBvids()` 之类的集合接口。
4. **`core:common` 没有「数据库读取失败」错误码**：列表订阅失败时用 `ErrorCode.UNKNOWN` + `retryable = true` + 固定中文提示。
5. **中文文案硬编码**：尚未接 `strings.xml`，所有用户可见中文都标了 `TODO 抽取`。

## 已验证 / 未验证

- 未运行 gradle / kotlinc（按任务约束）。已做静态检查：括号配平、无未用 import（`getValue`/`setValue` 为 `by` 委托所需）、无 `!!`、无 `com.bilimind.data.*` / `com.bilimind.core.database.*` import、`AppResult` 用 `when` 穷尽分支、扩展函数显式 import。
- 组件签名对照 `core/ui/.../component/DesignComponents.kt` 与 `theme/Tokens.kt`、`BiliMindTheme.kt` 逐项核对。
