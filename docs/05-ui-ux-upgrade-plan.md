# BiliMind UI/UX 增量升级方案（阶段一审查 + 阶段二设计）

> 对应需求：Editorial Minimalism 编辑式极简设计系统、首页与解析流程重排、
> 仅转文字阅读页、总结/对话页重排、Android Quick Settings 磁贴、手机/平板自适应。
> 本文件是「现状审查 → 设计规范 → 实施切分」的唯一依据，**组件名与 Token 名以本文件为准**。
>
> **状态说明（2026-12-19，v0.1.1 构建 `39e75c9`）**：本文「一、现状审查」写于 `1a52b99` 之后，是历史快照；其中所列的页面重排/新建、路由、主题接入、Quick Settings 磁贴、解析模式、Token 与组件库，以及 P0 代码层缺口（OpenAI 兼容 provider、总结/对话引擎、ASR provider、ParserVideoRepository、AppGraph 装配）均已落地，BM25 检索也已装配为对话检索器；v0.1.0 已发布（签名 release APK + debug APK，Apache-2.0，见 README 与 `docs/release-notes-v0.1.0.md`），v0.1.1 补齐跨进程下载续传（见 `docs/release-notes-v0.1.1.md`）；状态以 README 第 2 节与 `docs/07-测试报告.md` 为准。**仍未落地**：本地 SenseVoice 运行时/模型（本地模型下载/管理入口已按用户决定回退）；首页磁铁动画经用户澄清「磁铁就是磁贴」不再实施（设计稿保留）。

> **v0.2.0 设计语言更新（2026-12-19，取代 2.1–2.3 的配色与圆角）**：
> - 配色改为**黑白灰 + 科技蓝**（`BiliMindPalette.kt`），跟随系统浅色/深色与 AMOLED 纯黑；强调色 `primary` 只用于主操作、选中态与链接。
> - 全局圆角改为**变曲率圆角**（`VariableCornerShape`，`core/ui/theme/VariableCornerShape.kt`）：四角用三次贝塞尔从边线平滑过渡到圆角，曲率随角度变化而非普通等曲率圆弧；按钮、卡片、弹窗、输入框、图表容器均使用 `BiliMindShapes`/`VariableCornerShape`。不使用普通连续曲率/squircle 方案。
> - 去掉说明性灰字：设置项与列表只保留标题与必要状态，操作说明合入 `contentDescription`/弹窗正文。
> - 13 寸平板（展开宽度 ≥ `Layout.expandedBreakpointDp`，840dp）使用宽屏双栏，首页/设置等主操作按钮高度放大到 56dp，触控目标 ≥ 48dp。
> - 快捷设置磁贴改为**应用内透明 Activity 悬浮卡片**（`TileOverlayActivity`），不再直接跳主界面；剪贴板里的链接由主界面或悬浮卡片用变曲率圆角 `AlertDialog` 确认（解析 / 仅转文字不解析 / 否）。
> - 设置新增「模型选择器」展开/收起（默认总结/对话模型）、清空历史（转写稿 + 总结 + 对话，保留视频/下载/模型/凭证）、下载并发 1–32。
> - 新增任意 http(s) 直链音视频解析（`DirectMediaLinkParser` + 缓存回填），转录阅读页可导出 TXT / DOCX。
> - 新增转写/总结/解析完成通知、前台服务实时进度、Shizuku 可选保活、完成通知后 1 分钟未回前台则结束进程、打开 App 自动续接未完成总结。
> - **v0.2.1 增量（2026-12-20，取代本文 2.1 的 Editorial Minimalism 与 v0.2.0 细节）**：
>   - 视觉向 Apple 克制感靠拢：全局变曲率圆角保持，按钮/标签圆角收敛为 10–12dp、卡片 18–20dp、弹窗 28dp；控件高度/字号随 WindowWidthClass 放大（13 寸平板按钮 ≥56dp、触控 ≥48dp）；窗口 ≥840dp 的设置页采用「左侧分区栏 + 右侧内容」双栏（侧栏 220–300dp），宽屏页面正文限宽 760dp。
>   - 彻底移除本地 SenseVoice ASR（引擎代码、设置项、回退开关）；ASR 区仅展示「DeepSeek 云端（唯一可用引擎）」。
>   - WorkBuddy 登录/刷新成功后自动拉取模型目录写入 ai_providers（保留用户字段），无需手工逐个添加模型。
>   - 应用图标换为新设计（浅蓝底 + 声波与文档图形，Adaptive Icon 前景矢量 + 多密度 mipmap PNG）。
>   - 对话 Markdown 渲染（标题/粗斜体/行内代码/代码块/列表/引用/链接/分隔线，流式半截容错）；总结页「继续对话」改为页内展开聊天面板（默认收起），保留上下文连续性，不再跳转新页面。
>   - 剪贴板链接与快捷磁贴确认弹窗改为：左「否」右「是」横排按钮 + 下方小字「仅转文本」（取代原先竖排三按钮）。

---

## 一、现状审查（2026-12-18，`1a52b99` 之后）

工程：`/root/workspace/bilimind-work/android`，20 个 Gradle 模块，129 个 `.kt`，约 2.4 万行。

| 需求页面 | 现状 | 结论 |
|---|---|---|
| 首页 | `:app` 里还有旧版 `app/ui/home/HomeScreen.kt`（Canvas 画磁铁）；`:feature:home` 已有 `HomeScreen/HomeViewModel/LinkInputSheet/LinkValidation`，但 **app 根未接它** | 重做首页，接 feature/home |
| 视频解析详情 | `:feature:parse` 有 `ParseScreen/ParseViewModel`（分 P、解析状态）；**无路由** | 保留逻辑，重排视觉 + 接路由 |
| 转写阅读页 | `:feature:transcript` 只有 `TranscriptViewModel/TimestampFormatter`，**无 Screen** | 新写（本次重点） |
| AI 总结页 | `:feature:summary` 只有 `SummarySections.kt`（75 行） | 新写文章式布局 |
| AI 对话页 | `:feature:chat` **0 文件** | 新写 |
| 资料库 | 无 | 新建 `:feature:library` |
| 下载管理 | `:feature:download` 有 `DownloadListScreen/DownloadViewModel`，但 **`DownloadEngine` 未接线** | 重排 + 接引擎 |
| 模型管理 | `:feature:models` 有 `ModelsScreen/ModelEditScreen/ModelsViewModel/ConnectionTestPanel` | 接入并微调 |
| 设置 | `:feature:settings` 有 `SettingsScreen/SettingsViewModel`（8 组未拆） | 按 8 组重排 |
| 设计系统 | `:core:ui` 只有 `BiliMindTheme.kt` + `BiliMindPalette.kt`（色板 + 基础字号 + `Space` + `Radius`） | 扩展为 Token 体系 + 组件库 |
| 磁贴 | 无 | 新建 `:app` `tile/` + manifest |
| 仅转文字模式 | 无模式概念；`ParseScreen` 的 `onStartTranscribe` 是唯一出口 | 新增 `ParseMode` 枚举 + 跳过 LLM 的管线 |
| 路由 | `BiliMindRoot` 只有 4 个占位一级页 | 全量重接 + 次级路由 |
| 主题接入 | `MainActivity` 写死 `ThemeMode.SYSTEM, amoled=false` | 改为读 `PreferencesStore` |
| 代码层缺口 | 无 `OpenAiCompatibleAiProvider`、无 `VideoSummarizerImpl`/`VideoChatEngineImpl`、无 `AsrProvider` 实现、无 `ParserVideoRepository`、无 `AppGraph` 装配的 `AudioExtractor/Asr/Summarizer` | 同步补齐（P0） |

**可复用的已有业务接口**（不改签名，只增字段）：
`PreferencesStore`/`UserPreferences`、`VideoRepository`、`TranscriptRepository`、`DownloadRepository`（含 4 个引擎回报方法）、
`SummaryRepository`、`ChatRepository`、`AiModelRepository`、`RagRetriever`、`AiProvider`、`AsrProvider`、`AudioExtractor`、
`VideoSummarizer`、`VideoChatEngine`。

---

## 二、设计方案

### 2.1 设计语言：Editorial Minimalism

- 排版优先于装饰：无渐变、无发光、无玻璃拟态、无大面积阴影、无「每块都成卡片」。
- 中性与纸感底色，**磁石青（magnet teal）** 作为唯一强调色，只用于主操作与当前选中；B 站粉仅用于极少数来源标识。
- 4dp 基准间距；手机左右留白 20dp；长文阅读宽度上限 680dp；对话上限 720dp。
- 分割线一律 `HairlineDivider()`（1px，`extra.hairline`），不用厚阴影分隔。
- 列表用「行 + 细分隔线」而不是「大卡片」；封面用 16:9 小图（如 96×54dp）。
- 动效只用于：页面切换（短）、弹窗、进度平滑、流式文字、状态切换；全部尊重系统动画缩放。

### 2.2 Design Tokens（`:core:ui`，`com.bilimind.core.ui.theme`）

保留现有公开符号不变（`BiliMindTheme(mode, amoled, content)`、`LocalBiliMindExtra`、`BiliMindExtraColors`、`ThemeMode`、`Space`、`Radius`、`BiliMindTypography`）。

**新增 Token 对象**（放 `Tokens.kt`）：

```kotlin
object IconSize { val xs = 14.dp; val sm = 16.dp; val md = 18.dp; val lg = 20.dp; val xl = 24.dp }
object Elevation { val none = 0.dp; val raised = 1.dp; val sheet = 3.dp }
object Layout {
    val phoneGutter = 20.dp
    val tabletGutter = 32.dp
    val maxContentWidth = 680.dp      // 阅读/总结正文最大宽度
    val maxDialogueWidth = 720.dp     // 对话页最大宽度
    val expandedBreakpointDp = 840    // 宽度 ≥ 此值使用双栏/平板布局
}
object ReaderTokens {
    val bodySize = 17.sp
    val bodyLineHeight = 28.sp        // ≈1.65×
    val paragraphGap = 16.dp
    val titleSize = 22.sp
    val metaSize = 12.sp
}
```

**Typography（覆盖 `BiliMindTypography`）**：

| 样式 | 字号 / 行高 | 用途 |
|---|---|---|
| displaySmall | 28sp / 34 | 首页大标题（可选） |
| headlineLarge | 30sp / 38 | 页面主标题 |
| headlineMedium | 24sp / 31 | 视频标题 |
| headlineSmall | 20sp / 28 | 分区大标题 |
| titleLarge | 18sp / 26 | 行长标题 |
| titleMedium | 16sp / 24 | 卡片/列表标题 |
| titleSmall | 14sp / 20 | 小节标题 |
| bodyLarge | 17sp / 28 | 阅读正文 |
| bodyMedium | 15sp / 24 | 普通正文 |
| bodySmall | 13sp / 20 | 辅助说明 |
| labelLarge | 13sp / 18 | 按钮 |
| labelMedium | 12sp / 16 | 标签 |
| labelSmall | 11sp / 14 | 元信息 |

**Shapes**：`extraSmall=4dp, small=6dp, medium=10dp, large=14dp, extraLarge=20dp`。
**ColorScheme 映射**：`background=Paper`（深色 `PaperDark`，AMOLED `PureBlack`）、`surface=Surface`、
`primary=Magnet`、`onPrimary` 白/深、`primaryContainer=MagnetContainer`、`outline=Hairline`、
`onSurface=Ink`、`onSurfaceVariant=Slate`、`surfaceVariant=Surface`。
`BiliMindExtraColors` 保持 9 个字段同时新增：`successContainer`、`warningContainer`、`dangerContainer`（可选，带默认值）。

### 2.3 组件清单（`:core:ui`，包 `com.bilimind.core.ui.component`）

| 组件 | 签名要点 | 说明 |
|---|---|---|
| `HairlineDivider` | `@Composable fun HairlineDivider(modifier: Modifier = Modifier, color: Color = LocalBiliMindExtra.current.hairline)` | 1px 分割线 |
| `SectionLabel` | `(text: String, modifier: Modifier = Modifier)` | 12sp 分区小标签 |
| `StatusPill` | `(text: String, tone: PillTone, modifier: Modifier = Modifier)`；`enum class PillTone { NEUTRAL, ACCENT, SUCCESS, WARNING, DANGER }` | 圆角小标签，容器色 + 文字色 |
| `ErrorCallout` | `(error: AppError, modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null)` | 可读中文 + 重试按钮；**带重试只在 retryable 时显示** |
| `EmptyState` | `(title: String, body: String?, modifier: Modifier = Modifier, actionLabel: String? = null, onAction: (() -> Unit)? = null)` | 克制空态（无插画） |
| `ReadingColumn` | `(modifier: Modifier = Modifier, maxWidth: Dp = Layout.maxContentWidth, content: @Composable ColumnScope.() -> Unit)` | 自适应居中列 + 左右留白 |
| `rememberIsExpandedLayout()` | `@Composable fun rememberIsExpandedLayout(): Boolean` | 依 `LocalConfiguration.screenWidthDp >= Layout.expandedBreakpointDp`（或 `currentWindowAdaptiveInfo` 不可用时用前者） |
| `SearchField` | `(value: String, onValueChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier, onClear: (() -> Unit)? = null)` | 阅读/资料库共用搜索条 |
| `TopBar` | `(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {})` | 轻量顶栏（返回 + 标题 + 操作） |
| `ReaderParagraph` | `(text: String, modifier: Modifier = Modifier, highlight: String? = null, highlightColor: Color = ...)` | 按 ReaderTokens 排版且支持关键词高亮 |

> `app/ui/home/HomeScreen.kt` 旧版 `Canvas` 磁铁与 `app/ui/placeholder` 在新根导航接通后删除（或停用）。

### 2.4 页面结构图

```
BiliMindRoot (Scaffold + NavigationBar)
├── home        首页（一级）     HomeRoute
├── library     资料库（一级）   LibraryRoute
├── downloads   下载（一级）     DownloadRoute
├── settings    设置（一级）     SettingsRoute
├── parse/{raw}         解析详情 → ParseRoute（分 P、流程阶段、开始）
├── transcript/{bvid}/{cid}     仅转文字阅读页 → TranscriptRoute
├── summary/{bvid}              AI 总结页 → SummaryRoute
├── chat/{bvid}                 AI 对话页 → ChatRoute
├── models                   模型列表（一级或从设置进入）→ ModelsRoute
├── models/edit/{id?}        模型编辑 → ModelEditRoute
└── tile 入口：MainActivity 带 extras → 确认弹窗 → parse/{raw}
```

底部导航三个一级 tab：**首页 / 资料库 / 下载**（设置放首页右上角；模型管理从设置进入）。
首页顶栏：左 `BiliMind`，右「搜索」与「设置」。

### 2.5 首页布局

1. 顶栏：`BiliMind` 品牌字 + 搜索图标 + 设置图标。
2. `解析一个视频`（headlineSmall/24）。
3. 链接输入框（多行/单行，圆角 `Radius.md`，细边框 `outline`）+ 行内「粘贴」按钮。
4. 解析模式二选一（**横排两项，不是大卡片**）：
   - `仅转文字` —— 「只出转写稿，不调用 AI；不需要 LLM Key」(`PillTone.NEUTRAL`)
   - `AI 智能解析` —— 「转写后生成总结与对话；需要配置模型」(`PillTone.ACCENT` 选中)
   - 记忆上次模式（`UserPreferences.lastParseMode`），每次可改。
5. 主按钮 `解析`（禁用态：输入为空）。
6. `最近处理` 列表（非卡片）：每条 96×54dp 封面 + 标题最多 2 行 + `UP主 · 状态/时间`；点击进 parse/summary。
7. 空态：一句话 + 无插画。
8. 删除记录沿用二次确认，含「同时删除本地文件」选项。

### 2.6 仅转文字阅读页（TranscriptReader）

- 顶栏：返回 + 视频标题（单行省略）+ 「更多」菜单（复制全文 / TXT / SRT / VTT）。
- 头部块：视频标题（headlineMedium）、UP 主 · 时长、转写来源徽标（`B站字幕`/`本地 SenseVoice`/`DeepSeek ASR`）+ 完成状态。
- 搜索条：`SearchField`，匹配计数 `第 N/M 处`，上下跳转（`LazyListState.animateScrollToItem`）。
- 正文：`ReadingColumn` 内逐段 `ReaderParagraph`；段与段之间 `paragraphGap`；**不使用聊天气泡、不给每段套卡片**。
- 时间戳：仅当 `segment.timestampType == SENTENCE_LEVEL && startTime != null` 时在段首显示 `[mm:ss]`（`textTertiary`，小字号）；`CHUNK_LEVEL` / `UNKNOWN` **不显示时间**（真实分块时间只在「更多 → 导出 SRT/VTT」时按块级可导出并明确标注）。
- 底部工具条（轻量）：字号 −/＋（0.85×–1.35×，步进 0.1）、行距（1.5/1.65/1.8）、搜索。
- 阅读位置：`ReaderPositionStore.save(bvid, cid, firstVisibleSegmentIndex)`，重新进入恢复并 scrollToItem。
- 导出：
  - TXT：始终可导出（段首带真实时间戳，无则不写）。
  - SRT / VTT：**仅 `SENTENCE_LEVEL` 字幕/句级 ASR 时可用**，否则菜单禁用并附说明「当前转写没有真实句级时间戳」。
- 空态 / 失败态 / 无转写：给出明确原因 + 去解析/重试。

### 2.7 AI 总结页

文章式布局，无气泡：顶栏（返回/复制/重新生成）→ 视频标题 → 核心概括（headlineMedium）→ 摘要段落 → 章节（可折叠，`sectionsJson` 解析；解析失败只显示 `content`）→ 元信息（模型、promptVersion、来源）低权重。
`SummaryStage` 阶段进度条：ESTIMATING_TOKENS/CHUNK_SUMMARIZING/REDUCING/FINALIZING 各有文案 + 真实 fraction 进度条；`Done(doc)` 后展示。

### 2.8 AI 对话页

- 无大气泡：用户消息右侧浅色细条/底、AI 消息左对齐正文；引用片段用轻量引用块（左侧 2dp 竖线 + `[mm:ss] 文本`，仅真实时间戳显示）。
- 输入框固定底部 + IME padding；生成中发送按钮变「停止」。
- 消息操作：复制 / 重新生成；空态给 3–4 个示例问题；顶栏「清空会话」二次确认；模型标签次级位置。

### 2.9 资料库（`:feature:library`，新模块）

文件管理器式列表：搜索（标题/UP 主）、筛选（全部/有总结/仅转写/失败）、排序（最近/标题/时长）；行式列表（16:9 封面 + 标题 + 元信息 + 状态），点击进详情；滑动或菜单删除（二次确认，可选删本地文件）。
数据源：`VideoRepository.observeRecent(limit = 200)`。

### 2.10 下载与设置

- 下载：高密度任务列表；每项 标题 / 阶段 / 进度条 + 百分比 / 速度 / 已下载大小 / 下载模式（分块并发 or 普通流式）/ 失败原因（`ErrorCallout`）+ 操作（暂停/继续/重试/取消）；阶段用 `steps` 式指示而非一个转圈。
- 设置 8 组：外观（暗色模式/AMOLED）、视频处理（仅转文字/自动回退 ASR/保留临时文件/阅读偏好）、ASR（默认 provider + 状态）、AI 模型（入口到 ModelsRoute + 默认总结/对话 provider 选择）、下载管理（并发 1–8、分块大小、仅 Wi‑Fi）、存储与缓存（缓存大小、清理）、隐私与安全（说明文案：本地优先；云端需告知）、关于（版本、许可证）。

### 2.11 Quick Settings 磁贴（`:app`）

- `BiliMindTileService : TileService`，manifest：
  ```xml
  <service android:name=".tile.BiliMindTileService"
      android:icon="@drawable/ic_tile_magnet"
      android:label="@string/tile_label"
      android:permission="android.permission.BIND_QUICK_SETTINGS_TILE"
      android:exported="true">
      <intent-filter><action android:name="android.service.quicksettings.action.QS_TILE"/></intent-filter>
  </service>
  ```
- 点击：API 34+ 用 `startActivityAndCollapse(PendingIntent.getActivity(...))`；低版本 `startActivityAndCollapse(intent)`（加 `FLAG_ACTIVITY_NEW_TASK`）。Intent 带 `EXTRA_TILE_REQUEST = true`。
- MainActivity `onCreate`/`onNewIntent`（singleTop）→ 记下 `tileRequest`；**在真正获得焦点后**（`onWindowFocusChanged(hasFocus=true)` 且 `tileRequest` 未消费）读取一次剪贴板（`ClipboardManager.primaryClip`），随后立刻 `tileRequest = null`。**禁止在 TileService 中读剪贴板、禁止后台轮询**。
- 判定（`LinkValidation.isBilibiliLink` 纯函数）：
  - 有效链接 → Compose 对话框「检测到 B站链接」+ 链接（过长截断）+ 「解析」「取消」；解析 → 跳转 `parse/{encodedRaw}`；取消 → 关闭对话框到首页。
  - 无链接 → 首页并聚焦输入框、显示粘贴入口。
  - 可疑内容（含 bilibili/BV/av 字样但校验不过）→ 首页并预填输入，由用户修改。
- 连续点击：singleTop + `tileRequest` 去重（只处理一次；若已在前台直接复用现有 Activity）。
- 锁屏：若 `KeyguardManager.isKeyguardLocked`，不主动读剪贴板，等解锁后再处理。

### 2.12 解析流程与两种模式

```
LinkInput(raw, mode) → ParseScreen(解析中→Loaded)
   ├─ 用户选 P → 「开始」
   ├─ mode == TEXT_ONLY:
   │     B站字幕有 → 保存 Transcript(SENTENCE_LEVEL) → 阅读页
   │     无字幕 → 下载音频 → AudioExtractor → AsrProvider（本地 SenseVoice / DeepSeek）
   │              → TimestampMerger → 保存 Transcript → 阅读页（跳过总结，不调用 LLM）
   └─ mode == AI:
         同上得到 Transcript → SummaryScreen（VideoSummarizer Map-Reduce）
                             → ChatScreen（RagRetriever + VideoChatEngine）
```
`ParseMode` 枚举放 `core:common`：`enum class ParseMode { TEXT_ONLY, AI }`，`UserPreferences.lastParseMode: ParseMode = AI`。
管线编排放 `:app`（`app/pipeline/TranscribePipeline.kt`），只依赖 core 接口。

---

## 三、实施切分（写作用域，互不重叠）

| 流 | 模块/路径 | 负责人 |
|---|---|---|
| 设计 Token + 组件库 | `core/ui/` | media-builder |
| 总结/对话引擎 + 提示词 + 单测 | `data/llm/summarize/` + test | catalog-builder |
| ASR Provider（SenseVoice 本地 + DeepSeek 云端） | `data/asr/` | asr-research |
| OpenAI 兼容 / DeepSeek provider（`OpenAiCompatAiProvider`） | `data/llm/openai/` + test | wire-builder |
| 转写阅读页 + 导出 + 阅读偏好 | `feature/transcript/` | db-builder |
| 总结页 + 对话页 | `feature/summary/`、`feature/chat/` | sec-builder |
| 首页 + 解析详情重排（模式选择） | `feature/home/`、`feature/parse/` | parser-builder |
| 下载页 + 设置页 + 模型页接入 | `feature/download/`、`feature/settings/`、`feature/models/` | wb-research |
| 资料库新模块 | `feature/library/` + `settings.gradle.kts` | wb-research（或 lead） |
| 契约扩展（UserPreferences/ReaderPositionStore/ParseMode） | `core/common/`、`core/database/prefs/` | lead |
| AppGraph 装配 + 路由 + Tile + MainActivity 剪贴板 + 主题接入 + 管线 | `app/` | lead |
| 文档/测试报告/APK | `docs/`、`.github/` | lead |
