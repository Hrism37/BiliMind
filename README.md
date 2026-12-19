# BiliMind

BiliMind 是一个 Android 原生（Kotlin + Jetpack Compose + Material 3）的 B 站视频 AI 解析与对话应用：粘贴一个 B 站链接，优先取字幕；没有字幕时提取音频并转写（DeepSeek 云端 ASR，或预留的 SenseVoice 本地 ASR），再生成 AI 总结，并围绕该视频进行带引用来源的多轮 RAG 对话。

> **项目状态（v0.2.0，2026-12-19）**：GitHub Actions 云编译（`assembleDebug assembleRelease` + `unit-tests`）由本仓库推送自动触发，测试与产物信息见本版本 [发布说明](docs/release-notes-v0.2.0.md)、[测试报告](docs/07-测试报告.md) 与 `/sdcard/DSH/BiliMind/release/`。项目自身以 **Apache-2.0** 开源（[LICENSE](LICENSE)、[NOTICE](NOTICE)）。**v0.2.0 变更**：① 修复音频提取 35% 卡死（增加解码/提取超时与进度上报，MP4/AAC 失败时回退系统 MediaExtractor/MediaCodec 通用解码，并修复采样率变化时的重采样错误）与流式输出中断（SSE 多行 data 拼接、流结束无终态时给出明确错误）；② UI/UX 大换新：黑白灰 + 科技蓝、跟随系统/AMOLED、全局**变曲率圆角**、去掉说明性灰字、13 寸平板大按钮与宽屏双栏；③ 快捷磁贴改为应用内悬浮卡片，剪贴板链接弹确认（解析 / 仅转文字不解析 / 否）；④ 支持 B 站链接与任意 http(s) 直链音视频（MP4/MP3/M4A/WebM 等，系统解码兜底）；⑤ 下载并发 1–32，模型选择器可展开/收起，设置可清空历史（转写稿 + 总结 + 对话）；⑥ 转写/总结/解析完成后发通知，后台前台服务实时进度，可选 Shizuku 保活，完成通知 1 分钟内未回到前台（含小窗）则结束进程；打开 App 自动续接未完成总结；⑦ 仅转文字完成后支持导出 TXT / DOCX。v0.1.2 已修复「音频下载完成后无法云端转写/总结」（`PrepareTaskManager` 应用级生命周期、失败不误删音频、DeepSeek 流式 Content-Type 正确）。核心链路（解析 → 字幕优先 / 音频分块下载 → 转写 → 长文总结 / RAG 对话 → 阅读导出）已装配。**仍有的缺口**：SenseVoice 本地推理未打包运行时与模型（不提供本地模型下载入口）、下载页不能新建任务、全套链路未在真机验证。请以本文档的「状态」列与 [测试报告](docs/07-测试报告.md) 为准，不要假设所有规划功能都已可用。

---

## 1. 核心流程

```
B站链接或任意 http(s) 直链音视频（首页输入 / 粘贴 / Quick Settings 磁贴悬浮卡片 / 系统分享）
   │
   ▼
链接解析（BV / AV / b23.tv / 多 P；WBI 签名；view + playurl 接口）
   │
   ▼
解析详情（标题、UP 主、分 P、时长、封面）── 选择模式：仅转文字 / AI 智能解析
   │
   ▼
字幕优先：尝试获取字幕轨道 ──成功──▶ 字幕转写稿落库（标注来源=字幕）
   │ 失败 / 无字幕（或需要登录）
   ▼
音频提取：下载音频流 → 自研 fMP4 demux + MediaCodec AAC 解码（失败或非 MP4 格式时
          回退系统 MediaExtractor/MediaCodec）→ 加窗 sinc 重采样为 16kHz mono PCM16 WAV → 能量端点切段
   │
   ▼
ASR 转写：DeepSeek 云端 ASR（/v1/tools/asr，≤120s/≤8MiB，110s 段 + 2s 重叠）
          或 SenseVoice 本地（需自备 sherpa-onnx 运行时与模型，见第 2 节）
   │
   ▼
转写阅读页（搜索高亮、字号行距、阅读位置；导出 TXT / DOCX / SRT / VTT）
   │
   ├──「AI 智能解析」模式──▶ AI 总结（Map-Reduce：分块摘要 → Reduce；防幻觉提示词）
   │
   └──▶ 围绕视频的 RAG 多轮对话（检索转写片段 → 带 [n] 引用回答，可点击跳转）
```

说明：

- 「仅转文字」模式只产出转写稿，不调用大模型；「AI 智能解析」模式转写后继续生成总结。
- 转录与检索数据保存在本机 Room 数据库；对话检索已装配 `data:rag` 的 BM25 实现（候选池 + 词频饱和/长度归一化/IDF 加权；候选池受 `LIKE` 召回限制，分数只在单次查询内可比，详见该模块 KDoc）。
- 音频提取的 fMP4 demux、重采样与切段为自研，不引入 FFmpeg / Media3。

---

## 2. 功能清单（按实际代码与装配状态）

图例：✅ 已实现且已接入应用；🟡 代码已实现、有单测，但当前未装配或不可达；🔴 未实现 / 仅有占位；⚠️ 已实现但有重要限制。

### 2.1 应用模块与功能

| 模块 | 功能 | 状态 |
|---|---|---|
| `feature:home` | 首页：链接输入、行内粘贴、解析模式二选一（仅转文字 / AI 智能解析）、最近处理列表；13 寸平板双栏布局 | ✅（首页磁铁动画经用户澄清「磁铁就是磁贴」不实施，见 `docs/05` 规划） |
| Quick Settings 磁贴（`:app`） | 下拉磁贴点击后打开应用内悬浮卡片（`TileOverlayActivity`）读取剪贴板：`ValidLink` 弹「解析 / 仅转文字不解析 / 否」确认卡、`Suspicious` 预填输入框、`NoLink` 提示；主界面返回前台也检查剪贴板并去重弹同一确认框 | ✅ |
| 系统分享入口（`:app`） | 接收 `SEND text/plain`，带入链接 | ✅ |
| `feature:parse` | 链接校验、解析后的视频详情、分 P 选择、解析模式提示 | ✅ |
| `data:parser` | BV/AV/b23 链接解析、多 P 识别、WBI 签名、view/playurl 请求、字幕轨道获取；任意 http(s) 直链音视频（`DirectMediaLinkParser`，稳定哈希 bvid，进程内缓存直链，重启后需重新解析） | ✅ 解析逻辑与单测；Cookie 由「设置 → B 站 Cookie」提供（`SecretBackedCookieProvider`，Keystore 加密落盘）；⚠️ 未配置 Cookie 时为匿名请求，字幕常需登录而回退 ASR |
| `data:download` | 单视频分块并发 Range 下载、Range 探测、断点续传（`.part` 文件 + 进度库）、暂停/继续/取消、直链过期 401/403 刷新回调 | ✅ 引擎已装配（`AppGraph.downloadEngine`），转写音频下载走其分块并发 + 仅 Wi-Fi 校验；下载页用户动作经 `EngineBackedDownloadRepository` 路由到引擎；**支持跨进程续传**：进程重启后任务重置为暂停，点「继续」由 `DownloadRepository.loadSpec` 读回入队时持久化的 url / 脱敏 headers / 块数 / 并发，按 `.part` 断点续传（仅任务记录被删或损坏时如实提示重新添加） |
| `feature:download` | 下载任务列表：状态胶囊、阶段指示、进度/速度/ETA、模式与分块信息、失败重试/删除、恢复未完成任务 | ✅ 页面现在经引擎执行暂停/继续/重试/取消/删除（引擎 abort 协程并清理 `.part`）；⚠️ 页面不提供「新建下载任务」入口，任务由转写流程创建 |
| `data:media` | 自研 fMP4 demux（box 解析、moov/mdat、64 位 largesize、AAC 帧提取）→ MediaCodec AAC 解码 → 加窗 sinc 抗混叠重采样（Hann 窗）→ 16k mono PCM16 WAV → 能量端点切段；MP4/AAC 失败或直链为 MP3/WebM/MKV/FLAC/WAV 时回退系统 MediaExtractor/MediaCodec（`PlatformAudioExtractor`）；提取/解码带进度与 120s 无事件超时 | ✅ 已接入转写管线；真实样本 demux/解码待真机 |
| `data:asr` | ASR 配置、provider 工厂、时间戳合并、DeepSeek 云端 ASR（`/v1/tools/asr`，multipart `file`，≤120s、≤8MiB、180s 超时）、SenseVoice 反射桥接与本地 provider | ✅ DeepSeek；⚠️ 本地 SenseVoice 失败时按 `autoFallbackToAsr` 自动回退 DeepSeek 云端（`TranscribeCoordinator`）；🟡/🔴 SenseVoice 运行时与模型：**未打包 sherpa-onnx 与模型、无模型下载入口**，本地引擎会返回「本地语音识别组件未集成」 |
| `data:llm`（OpenAI 兼容） | OpenAI 兼容 / DeepSeek provider：流式 SSE 与非流式、`stream_options.include_usage`、超时 1s–300s 钳制、错误映射 | ✅ |
| `data:llm`（总结） | Map-Reduce 总结（`MAX_CHUNK_CHARS=2000`、`CHUNK_OVERLAP_CHARS=200`，默认上下文 32k、安全系数 0.6），笔记仍超限时树形合并；防幻觉提示词；章节结构（概述等） | ✅ |
| `data:llm`（对话） | RAG 对话：`topK=8`、历史最多 12 条消息、引用 `[n]` 编号与片段、流式、持久化 | ✅（实际检索器为 `core:database` 的关键词实现） |
| `data:rag` | BM25 索引/检索、中文分词 | ✅ 已装配（对话检索） |
| `data:llm`（WorkBuddy） | 非官方客户端协议：OAuth 三步、token 刷新、模型目录、SSE 流式、`stream=false` 在 provider 内聚合、错误码映射 | ⚠️ 协议层与单测已完成，OAuth 账号登录/轮询/退出已接入「设置 → WorkBuddy 账号」；仍属**非官方客户端协议**，存在账号风控与合规风险（见 5.3），未知 providerId 不会被静默回落 |
| `feature:summary` | 总结页：生成/失败重试/重新生成（二次确认覆盖）、流式输出、章节折叠、复制全文、可选中复制 | ✅ |
| `feature:chat` | 对话页：消息流、引用 chip（可点击 seek 到时间戳）、失败重试、清空二次确认、底部输入（最多 4 行）+ 发送/停止、复制引用 | ✅（点击跳转能否定位取决于转写是否有真实时间戳） |
| `feature:transcript` | 阅读页：搜索结果高亮与上下导航、字号/行距/段距调整、阅读位置记忆、复制全文、导出 TXT / DOCX（SAF `CreateDocument`）/ SRT / VTT（经系统分享） | ✅；⚠️ SRT/VTT 仅当转写为真实句级时间戳时可用，否则菜单禁用并提示 |
| `feature:library` | 资料库：标题/UP 主搜索、状态筛选、排序（最近/标题/时长）、封面、状态胶囊、空态与清除筛选 | ✅ |
| `feature:models` | 模型管理：新增/编辑/删除（二次确认）、设为总结/对话默认、密钥状态显示与修改、连接测试面板 | ✅ 管理；✅ 连接测试已接入真实探测（`ConnectionTestingAiModelRepository` 装饰器 → `ConnectionTester`：URL/网络/鉴权/模型/文本/流式 6 项，`allPassed` 不含流式项，面板把流式标为「不计入整体结论」） |
| `feature:settings` | 外观（跟随系统/浅色/深色、AMOLED 纯黑）、默认解析模式、自动回退 ASR、保留临时文件、默认 ASR 引擎、默认总结/对话模型（选择器可展开/收起）、下载并发 1–32、分块大小 1/2/4/8 MiB、仅 Wi-Fi、清空历史（转写稿 + 总结 + 对话）、**B 站 Cookie**、**WorkBuddy 账号授权**、Shizuku 可选保活、隐私说明、关于 | ✅ 设置读写；⚠️ 仅凭单测与静态检查验证，未在真机逐项走查 |
| 数据层 | Room（12 实体，迁移策略）、DataStore 偏好、读取位置存储 | ✅ |
| 安全 | AndroidKeyStore 生成 AES 密钥，AES/GCM/NoPadding 加密，密文 `base64(iv):base64(cipher)` 存 app 私有 SharedPreferences | ✅（真机锁屏/迁移行为待验证） |

### 2.2 明确的非目标与限制

- 不绕过 B 站登录、付费、充电、DRM 或地区/权限限制；不内置账号 Cookie。
- 不提供离线视频播放器；下载目标是音频/转写与总结所需数据。
- 不做应用商店上架配置（商店素材、隐私政策页等）；release 构建在 CI 用项目自有密钥签名，并开启 R8 混淆与资源压缩。

---

## 3. 架构

### 3.1 模块（共 21 个 Gradle 模块）

```
:app                    应用壳：MainActivity、AppGraph（手写 DI 装配）、路由/底部导航、磁贴、分享接收、主题
:core:common            纯模型与接口契约（AiModels、UserPreferences、AppResult/AppError、各 Repository 接口、SecretStore 接口）
:core:network           OkHttp / HttpClientFactory（B站 / 通用 / 流式）、JSON、日志脱敏
:core:database          Room 数据库、DAO、Repository 实现（含 AiModelRepositoryImpl、RagRetrieverImpl）、DataStore 实现
:core:security          自研 AndroidKeyStore + AES/GCM SecretStore
:core:ui                设计系统与通用 Compose 组件（主题/Token/标点/状态胶囊/错误条等）
:data:parser            B站链接解析、WBI 签名、view/playurl、字幕轨道
:data:download          分块并发下载引擎（RangeProbe / ChunkPlanner / ChunkedDownloader / 进度存储）
:data:media             fMP4 demux、AAC 解码、重采样、WAV、能量切段
:data:asr               ASR 配置/工厂、DeepSeek ASR、SenseVoice 反射桥接、时间戳合并
:data:llm               OpenAI 兼容 provider、DeepSeek/WorkBuddy、总结 Map-Reduce、RAG 对话引擎
:data:rag               BM25 索引与检索（已装配为对话检索器）
:feature:home           首页
:feature:parse          解析详情
:feature:download       下载列表
:feature:transcript     转写阅读
:feature:summary        AI 总结
:feature:chat           RAG 对话
:feature:models         模型管理
:feature:settings       设置
:feature:library        资料库
```

### 3.2 依赖方向

- `feature:*` **只依赖** `core:common` 与 `core:ui`（外加 Compose / Lifecycle / Navigation / Coil / coroutines 等库），不直接依赖 `data:*` 或 `:app`。
- `core:ui` 对外 `api(core:common)`；`core:database` 对外 `api(core:common)`。
- `data:*` 依赖 `core:common`；需要网络的依赖 `core:network`；`data:llm` 另依赖 `core:security`。
- 所有接口实现与具体装配集中在 `:app` 的 `AppGraph.kt`（手写 DI，无 Hilt/Dagger）：仓库实现、解析器、ASR 工厂、AI provider 路由、总结/对话引擎、转写编排都在这里创建并通过 ViewModelFactory 注入各 feature。

```mermaid
graph TD
    APP[:app<br/>AppGraph / Root / Tile]
    subgraph FEAT[feature:* 只依赖 core:common + core:ui]
      F1[home]
      F2[parse]
      F3[download]
      F4[transcript]
      F5[summary]
      F6[chat]
      F7[models]
      F8[settings]
      F9[library]
    end
    subgraph CORE[core:*]
      CC[core:common]
      CU[core:ui]
      CN[core:network]
      CD[core:database]
      CS[core:security]
    end
    subgraph DATA[data:*]
      DP[data:parser]
      DD[data:download]
      DM[data:media]
      DA[data:asr]
      DL[data:llm]
      DR[data:rag]
    end
    FEAT --> CC
    FEAT --> CU
    CU --> CC
    CD --> CC
    CN --> CC
    CS --> CC
    DP --> CC
    DP --> CN
    DD --> CC
    DD --> CN
    DM --> CC
    DA --> CC
    DA --> CN
    DL --> CC
    DL --> CN
    DL --> CS
    DR --> CC
    APP --> FEAT
    APP --> CORE
    APP --> DATA
```

### 3.3 关键装配关系（`AppGraph.kt`）

- `BiliParserImpl()`（默认匿名 Cookie）；`LinkParser`。
- `TranscribeCoordinator`（字幕优先 + 音频下载单流）→ `TranscribePipeline`（`data:media` 提取/切段 → `data:asr` provider → `TranscriptRepository`）。
- `aiProviderFor(config)`：`DEEPSEEK` 与 `OPENAI_COMPATIBLE` 都走 `OpenAiCompatAiProvider`；`WORKBUDDY` 走 `WorkBuddyAiProvider`。
- `routedAiProvider`：总结与对话可按各自默认 provider 选择不同的 `AiProvider`。
- `VideoSummarizerImpl`、`VideoChatEngineImpl(rag = core:database 的 RagRetrieverImpl)`。
- `aiModelRepository = AiModelRepositoryImpl(database, secretStore, dispatchers)`。
- `downloadRepository = DownloadRepositoryImpl(...)`；**未创建 `DownloadEngine`**。
- `asrBridge`：仅当 `SenseVoiceBridgeReflective.isSherpaOnnxAvailable()` 为真时创建，否则 null（本地 ASR 明确失败）。
- ASR 使用 `data:asr` provider id：`sensevoice_local` / `deepseek`；DeepSeek 的 Key 读取模型库里第一个已配置 Key 的 `DEEPSEEK` provider。

### 3.4 导航

- 底部导航一级页：首页（`home`）、资料库（`library`）、下载（`downloads`）。
- 其他路由：`settings`、`models`、`models/edit?id=...`、`parse/{raw}?mode=`、`prepare/{bvid}/{partId}?mode=`、`transcript/{bvid}/{partId}`、`summary/{bvid}?partId=`、`chat/{bvid}?partId=`。

### 3.5 技术栈与版本（来自 `gradle/libs.versions.toml` 与 `app/build.gradle.kts`）

| 项 | 版本 |
|---|---|
| Kotlin | 2.2.21 |
| KSP | 2.2.21-2.0.5 |
| Android Gradle Plugin | 8.13.2 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 26 |
| JVM 目标 | 17（`sourceCompatibility` / `targetCompatibility` / `jvmTarget`） |
| 应用版本 | `versionName = "0.1.2"`，`versionCode = 3`，包名 `com.bilimind.app`（debug 追加 `.debug` 后缀） |
| Jetpack Compose BOM | 2026.02.00（ui / foundation / material3 / icons） |
| Navigation Compose | 2.9.5 |
| Lifecycle | 2.10.0 |
| Activity Compose | 1.12.4 |
| Core KTX | 1.18.0 |
| Room | 2.8.5（runtime / ktx / compiler） |
| DataStore Preferences | 1.3.0 |
| WorkManager | 2.12.0（`data:download` 声明，当前主代码未使用） |
| Security Crypto | 1.1.0（`core:security` 声明，当前未直接调用，密钥实现自研） |
| OkHttp / logging-interceptor | 5.4.0 |
| kotlinx-coroutines | 1.11.0 |
| kotlinx-serialization-json | 1.9.0 |
| Coil | 3.4.0（compose + network-okhttp） |
| JUnit 4 | 4.13.2（仅测试） |

> 版本锁定原因见 toml 注释：Lifecycle 2.11.x 需 compileSdk 37；OkHttp 5.5.x 需 minCompileSdk 37；serialization 1.12+ 需 Kotlin 2.4 元数据。改动这些版本前请先核对兼容矩阵。

---

## 4. 构建与安装

### 4.1 Android Studio（推荐）

1. 安装 **JDK 17**（Temurin 17 或 Android Studio 自带 JBR 17）。
2. Android Studio 打开 `android/` 目录（不是仓库根）。
3. 等待 Gradle Sync 完成（首次会下载 AGP 8.13.2 / Kotlin 2.2.21 / Compose BOM 等依赖）。
4. 选择 `app` 配置，Build → Build APK(s)（或 Run 到真机）。
5. 产物默认在 `android/app/build/outputs/apk/debug/app-debug.apk`。

> 本项目不要求在本机命令行执行 Gradle；Android Studio 的 Sync/Build 即可。命令行构建交给 GitHub Actions 完成（见 4.2）。

### 4.2 GitHub Actions（CI）

- 工作流：[`.github/workflows/build.yml`](.github/workflows/build.yml)。
- 触发：push 到 `main` 且改动 `android/**` 或 workflow；也可在 Actions 页面手动 `workflow_dispatch`。
- 两个 job：
  - **assemble**：JDK 17 → `./gradlew --no-daemon assembleDebug assembleRelease` → 上传 `bilimind-debug-apk`（debug APK）、`bilimind-release-apk`（release APK，保留 14 天）与 `build-log`。
  - **unit-tests**：JDK 17 → `./gradlew --no-daemon --continue testDebugUnitTest` → 上传 `unit-test-reports`（日志、JUnit XML、HTML 报告，保留 7 天）。
- release 签名：CI 从仓库 secrets 读取 keystore（`RELEASE_KEYSTORE_BASE64`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`）并注入环境变量；本地没有这些变量时 release 回退 debug 签名。签名密钥与口令由维护者保管，**不在仓库内**。
- 最近一次成功的 assemble 产物：commit `39e75c9`（run `50430926790`，耗时 4m38s）：
  - debug APK `bilimind-debug-39e75c9.apk`，**23,919,061 字节**（SHA-256 `a79c68da…`），debug 签名、未混淆；
  - release APK `bilimind-release-0.1.1.apk`，**2,388,747 字节**（SHA-256 `36407a36…`），R8 混淆 + 资源压缩 + 项目密钥签名（v2，`apksigner` 校验通过）。
  本地存档在 `/sdcard/DSH/BiliMind/release/`，同时挂在 [GitHub Release `v0.1.1`](https://github.com/Hrism37/BiliMind/releases/tag/v0.1.1) 上；版本说明见 [docs/release-notes-v0.1.1.md](docs/release-notes-v0.1.1.md)（上一版见 [v0.1.0 发布说明](docs/release-notes-v0.1.0.md)）。
- `unit-tests` 最近一次运行（同 commit）为 **success**：46 个测试套件、**710 个用例，0 失败 0 错误 0 跳过**；逐模块统计见 [测试报告](docs/07-测试报告.md) 1.2。

### 4.3 安装说明

```bash
# debug（包名 com.bilimind.app.debug，可与 release 并存）
adb install -r bilimind-debug.apk
# release（包名 com.bilimind.app，R8 混淆 + 资源压缩 + 项目密钥签名）
adb install -r bilimind-release-0.1.1.apk
```

- **release APK**：包名 `com.bilimind.app`，versionName `0.1.1`（versionCode 2），由项目 release 密钥签名（证书 SHA-256 指纹 `D7:64:FE:ED:8B:39:AC:5F:A9:DE:8C:58:09:DE:D7:8F:C5:DC:02:1E:92:60:6E:D5:D6:C6:2E:92:69:9B:4E:9F`），开启 R8 混淆与资源压缩（`isMinifyEnabled` + `isShrinkResources`）。从 v0.1.0 升级可直接覆盖安装（同一密钥）；卸载重装会丢失本地数据。
- **debug APK**：包名 `com.bilimind.app.debug`（追加 `.debug` 后缀），debug 签名、未混淆、未压缩资源，仅用于测试与演示，**不可用于正式发布**。
- **GitHub Release**：<https://github.com/Hrism37/BiliMind/releases/tag/v0.1.1> 附 release 与 debug APK，可直接下载安装；历史版本 [v0.1.0](https://github.com/Hrism37/BiliMind/releases/tag/v0.1.0)。SHA-256、签名指纹与验证状态见 [v0.1.1 发布说明](docs/release-notes-v0.1.1.md)。
- 权限：`INTERNET`、`ACCESS_NETWORK_STATE`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS`、`WAKE_LOCK`；**不申请存储权限**（应用私有目录 + 系统分享导出）。

---

## 5. API 配置说明

所有模型与密钥都在应用内「设置 → 模型管理」维护；首次使用需手动添加至少一个 provider。

### 5.1 DeepSeek

| 项 | 说明 |
|---|---|
| 服务类型 | 「DeepSeek」 |
| Base URL | 官方地址填 `https://api.deepseek.com`（编辑页占位提示为 `https://api.deepseek.com/v1`，两者都可用）。客户端会归一化：以版本段（`/v1`、`/v4` 等）结尾则直接拼 `/chat/completions`；否则补 `/v1/chat/completions` |
| API Key | 在模型编辑页填入；存 AndroidKeyStore + AES/GCM，不落明文、不写日志 |
| 模型 ID | 例如 `deepseek-chat`（按 DeepSeek 控制台实际可用模型填写） |
| 流式 / 多轮 | 默认开启；可关闭流式走非流式 |
| 默认模型 | 在模型列表或设置页分别指定「总结默认」与「对话默认」；路由层允许总结与对话用不同 provider |
| DeepSeek ASR | 固定请求 `https://api.deepseek.com/v1/tools/asr`（`AsrConfig.CLOUD_ENDPOINT`），multipart 字段 `file`，WAV 16k mono；Key 取自模型库里**第一个带 Key 的 DeepSeek provider**，不单独保存 ASR Key；超时 180s；**单请求上限 120s / 8MiB**，超过会被客户端拒绝；长音频按推荐 **110s 段 + 2s 重叠**切分后合并；响应无时间戳，时间戳需靠本地合成（当前转写标记的时间戳类型需按实际来源区分） |

> 注意：DeepSeek ASR 返回的文本不带逐句时间戳；若阅读页显示 CHUNK 级时间戳，则 SRT/VTT 导出会被禁用并提示原因。

### 5.2 OpenAI 兼容 API

| 项 | 说明 |
|---|---|
| 服务类型 | 「OpenAI 兼容」 |
| 显示名称 | 任意，用于列表展示 |
| Base URL | 必填，必须以 `http://` 或 `https://` 开头；同样做 `/chat/completions` 归一化（含版本段结尾直接拼，否则补 `/v1`） |
| API Key | 保存后只显示「密钥已保存」；留空编辑则保留原 Key |
| 模型 ID | 例如对方服务提供的模型标识 |
| 流式 | 开关，默认开；开启时用 SSE 解析，支持 `stream_options.include_usage` |
| 多轮 | 开关，默认开（客户端侧会组装历史消息，最多 12 条） |
| 最大上下文 | 数据模型有 `maxContextTokens` 字段，但**模型编辑页当前没有输入控件**：新建时为空（null）；未填时总结使用内置 32k 上下文预算与 0.6 安全系数（`MIN_CONTEXT_TOKENS=2048`、`MIN_CHUNK_CHARS=400`、`MAX_CHUNK_CHARS=2000`、`CHUNK_OVERLAP_CHARS=200`） |
| 温度 / 最大输出 / 超时 | 温度 0.7（滑杆 0–2）、最大输出 4096、超时 60,000 ms；provider 侧把超时钳制在 1s–300s |
| 连接测试 | UI 6 项面板（地址格式、网络可达、鉴权通过、模型可用、文本生成、流式输出）。`AppGraph` 用 `ConnectionTestingAiModelRepository` 装饰器接管：点击后由 `ConnectionTester` 发出真实请求并逐项回报；整体结论 `allPassed` 不含 `streamOk`，流式被跳过时顶部提示为「基本通过（流式输出未验证）」，流式失败时点为「未通过」并点明原因 |

### 5.3 WorkBuddy（非官方客户端接口 —— 请务必阅读）

**先说结论：当前应用已提供 WorkBuddy 的 OAuth 账号授权入口（「设置 → WorkBuddy 账号」），但它走的是非官方客户端接口，有账号风控与合规风险，可能随时失效。**

- **接口性质**：实现依据 `docs/04-workbuddy-protocol.md` 的真实凭据实测，访问 `copilot.tencent.com` 的客户端接口：
  - `POST /v2/plugin/auth/state`、`GET /v2/plugin/auth/token`、`GET /v2/plugin/auth/token/refresh`（OAuth 授权，无 PKCE）
  - `POST /v2/chat/completions`（对话；上游要求 `stream=true`，`stream=false` 会返回错误码 `11101`，客户端会在 provider 内聚合流式结果）
  - `GET /v3/config`（模型目录；必须携带 `WorkBuddy/5.8.3` 等 `PRODUCT_UA`，否则可能 403/12403）
  - `GET /v2/plugin/account`、`/v2/plugin/login/account`（账号资料）
  - 默认模型取 `agents[cli].models`（剔除别名），不硬编码模型 ID；`maxOutputTokens` 默认 8192、超时 180s
- **不是官方开放平台 API**：这是腾讯 WorkBuddy 客户端（CodeBuddy 体系）的私有网关协议，不是官方开放平台提供的第三方应用 API；存在账号被风控、接口随时变更、合规风险（`docs/02` R-01：没有「移动应用」类第三方应用资质）。因此不建议将 WorkBuddy 作为默认或唯一模型提供方；DeepSeek / OpenAI 兼容 provider 是主线。
- **认证与存储**：`WorkBuddyAuth` 完成 OAuth state → WebView 登录授权 → 轮询 token，refresh token 可能轮换并写回；accessToken / refreshToken / domain / expiresAt / uid / nickname 存 AndroidKeyStore 加密的 SecretStore（key 前缀 `workbuddy.cn.*`）。
- **当前接线状态（2026-12-19 更新）**：
  - `WorkBuddyAiProvider`、`WorkBuddyAuth`、`WorkBuddyCatalog` 已在 `data:llm` 实现，并在 `AppGraph` 注册为 `aiProviders["workbuddy"]`；协议层单测存在。
  - 登录入口已接入「设置 → WorkBuddy 账号」：`SettingsViewModel` 调用 `WorkBuddyAuth` 完成 state → 打开 `authUrl`（WebView/Custom Tab）→ 轮询 token → 刷新/退出；令牌写入 AndroidKeyStore 加密的 SecretStore（`workbuddy.cn.access_token` 等键），`WorkBuddyAiProvider` 直接读取同一套键。
  - 模型编辑页仍以通用「API Key」字段服务 DeepSeek / 自定义 OpenAI 兼容服务；WorkBuddy 无需填写 API Key（目录由 `WorkBuddyCatalog` 拉取）。
  - **用户决策（2026-12-19）**：WorkBuddy 保持非官方接入即可，不追求官方开放平台接口；继续保留非官方协议实现与风险提示。
- **能力边界**：作为统一 `AiProvider` 提供流式与非流式调用，不消费积分；模型目录、错误码映射、账号资料以 `docs/04-workbuddy-protocol.md` 为准。请勿把它当作稳定能力承诺。

---

## 6. 模型配置说明

三类 provider 共用一套字段（`AiModels.kt` / `ModelEditScreen.kt`）：

| 字段 | 含义 | 默认值 / 约束 |
|---|---|---|
| 服务类型 `kind` | `DEEPSEEK` / `OPENAI_COMPATIBLE` / `WORKBUDDY` | 新建时选择 |
| 显示名称 | 列表展示名 | 必填（校验后保存） |
| Base URL | 接口根地址 | 必填，须 `http://` 或 `https://`；OpenAI/DeepSeek 自动补 `/v1/chat/completions` |
| 模型 ID | 请求 body 的 `model` | 必填（如 `deepseek-chat`） |
| API Key | 密钥 | 存 SecretStore；列表只显示是否已保存；编辑留空表示不修改 |
| 温度 | 采样温度 | 0.7（滑杆 0–2） |
| 最大输出 tokens | `max_tokens` | 4096 |
| 超时 | 请求超时 | 60,000 ms（provider 钳制 1s–300s） |
| 流式 | 是否请求 SSE 流 | 默认开 |
| 多轮 | 是否允许携带历史 | 默认开（对话历史最多 12 条） |
| 最大上下文 | 上下文 token 预算 | 数据层存在，**编辑页暂未提供输入**，新建为 null；总结用内置 32k 预算 |
| 总结默认 / 对话默认 | 路由标记 | 可在列表设标记，也可在设置页选；设置页与模型库双向同步；偏好失效时回退到 `isDefaultFor*` 标记 |
| 连接测试 | 逐项探测 | 已接入真实探测（`ConnectionTester`，见 5.2） |

WorkBuddy 的 token 不通过通用 API Key 字段管理（见 5.3）；其模型 ID 目录由 `WorkBuddyCatalog` 拉取，`ModelEditScreen` 当前未接入目录下拉。

---

## 7. 数据与隐私

- **API Key 与 WorkBuddy 令牌**：
  - 只用 Android Keystore 生成/持有 AES 密钥（`AES/GCM/NoPadding`，128-bit tag），密文以 `base64(iv):base64(ciphertext)` 写入 app 私有 SharedPreferences（`MODE_PRIVATE`）；**不存明文**；`allowBackup=false`、`fullBackupContent=false`，减少备份/迁移泄露面。
  - 不写日志；错误信息与日志路径做脱敏（网络层不打印完整请求体/响应体，Key 不进 `AppError.detail`）。
  - 设备锁屏/密钥失效行为：当前 setUserAuthenticationRequired 未启用（无锁屏门槛），锁机/迁移后的行为以真机验证为准。
- **音频与转写数据**：默认本地处理（本地 ASR、本地 Room 存储、应用私有目录缓存），不上传；**但当前构建未集成 SenseVoice 推理运行时，默认的「本地 SenseVoice」选项实际会失败**，用户需改选 DeepSeek 云端 ASR（或等待后续集成 sherpa-onnx 与模型）。使用 DeepSeek ASR 时，音频会发送给 DeepSeek；使用总结/对话时，转写文本与问题会发送给所选 LLM 服务商。请在「模型管理」中自行配置服务商并了解其隐私政策。
- **网络请求**：B 站解析使用公开 Web 接口（带 Referer/UA），不携带内置账号 Cookie；当前为匿名访问，字幕获取在有登录要求时会提示失败。不绕过 DRM、付费、登录或地区限制。
- **导出**：TXT/SRT/VTT 通过系统分享发送到用户选择的 App/位置，应用不申请存储权限。
- **WorkBuddy 风险**：使用非官方客户端协议，授权 token 在本机加密保存，但请求会携带 token 访问 `copilot.tencent.com`；存在账号风控与协议合规风险，详见 5.3。

---

## 8. 测试说明

- CI 两个 job：`assemble`（debug + release APK，artifacts `bilimind-debug-apk` / `bilimind-release-apk`）与 `unit-tests`（JVM 单测 `testDebugUnitTest`，artifact `unit-test-reports`），见 `.github/workflows/build.yml`。
- 单元测试是**纯 JVM**：只依赖 JUnit 4，不使用 Robolectric / 模拟器 / 真机；覆盖 13 个模块（`app`、`core:database`、`data:asr`、`data:download`、`data:llm`、`data:media`、`data:parser`、`data:rag`、`feature:chat`、`feature:download`、`feature:library`、`feature:parse`、`feature:transcript`）。
- 用例数（CI run `50430926790`，commit `39e75c9` 的 `unit-test-reports` 汇总）：**46 个测试套件，710 个用例，0 失败 0 错误 0 跳过**；逐模块统计见 [测试报告](docs/07-测试报告.md)。
- **CI 结果**：`assemble` 与 `unit-tests` 最近一次均 **success**（commit `39e75c9`，run `50430926790`；assemble 4m38s、unit-tests 2m33s）。v0.1.1 相对 v0.1.0 的代码差异为跨进程续传修复（`loadSpec` + 版本号）与 2 个新单测。之后仅文档/工具提交（`b94ebad` 等）不触发 CI。注意：这只代表「能编译 + 纯 JVM 逻辑通过」，不代表真机功能已验证。
- 未在 CI 验证、需真机手工验证的项目（完整步骤见 [测试报告](docs/07-测试报告.md) 第 2 节）：
  - B 站线上接口、WBI、字幕登录与风控（`-352`/412 等）；
  - 真实 `.m4s` 样本的 fMP4 demux、MediaCodec 解码、重采样与长音频切段；
  - SenseVoice 模型下载（未实现）、sherpa-onnx 集成、推理精度/内存/8MiB 约束；
  - DeepSeek ASR 与 LLM 的真实网络、超时、限流、长文本 Map-Reduce；
  - Keystore 真机行为（锁屏/改锁/备份迁移）、日志脱敏抽查；
  - WorkBuddy OAuth、token 刷新、风控与账号限制（已提供「设置 → WorkBuddy 账号」入口，需真实账号验证）；
  - 分块下载与断点续传（已装配：转写音频走引擎、下载页动作经引擎）、**进程重启后点「继续」的跨进程续传**、弱网/直链过期；
  - 首页/磁贴/分享/通知/前台与后台限制、平板双栏与旋转、深浅色/AMOLED；
  - 导出文件在系统文件管理/第三方 App 中的可读性、阅读位置恢复。

---

## 9. 目录结构与文档索引

```
BiliMind/
├── README.md                    本文件
├── .github/workflows/build.yml  CI：assemble + unit-tests
├── docs/
│   ├── 01-技术实施方案.md        总体架构、解析/下载/音频/ASR/模型/总结/对话/数据库/异常/UI 规划
│   ├── 02-风险清单.md            R-01..R-13 风险与待决策项
│   ├── 03-模块契约.md            模块依赖方向、包名、核心类型与实现约定
│   ├── 04-workbuddy-protocol.md  WorkBuddy 实测协议（端点、OAuth、模型目录、错误码、边界）
│   ├── 05-ui-ux-upgrade-plan.md  UI/UX 增量升级方案与实施切分
│   ├── asr-feasibility.md        音频/ASR 可行性：sherpa-onnx、模型、分段、解码、DeepSeek ASR、内存
│   ├── workbuddy-feasibility.md  WorkBuddy 接入可行性与积分机制调研
│   ├── 06-许可证清单.md         依赖许可证、模型权重许可、自研算法来源、合规提示
│   ├── 07-测试报告.md           已完成验证、待真机验证清单、覆盖矩阵
│   ├── 08-子代理对话记录.md      领队与 26 个子代理的协作对话整理（按子代理分节，虚线分隔）
│   ├── release-notes-v0.1.1.md  v0.1.1 发布说明（跨进程续传修复；下载、校验、已知限制）
│   └── release-notes-v0.1.0.md  v0.1.0 发布说明（历史版本，含 release 签名与 LICENSE 首版记录）
└── android/                     Android 工程（21 个 Gradle 模块）
    ├── settings.gradle.kts
    ├── build.gradle.kts
    ├── gradle/libs.versions.toml
    ├── app/                     应用壳、AppGraph、Root、Tile、Manifest
    ├── core/{common,network,database,security,ui}
    ├── data/{parser,download,media,asr,llm,rag}
    └── feature/{home,parse,download,transcript,summary,chat,models,settings,library}
```

---

## 10. 许可证

- **项目自身 LICENSE**：**Apache-2.0**（`SPDX-License-Identifier: Apache-2.0`），全文见仓库根 [LICENSE](LICENSE)，版权声明 `Copyright 2026 BiliMind`，归属声明见 [NOTICE](NOTICE)。
- 第三方依赖以 Apache-2.0 为主；**JUnit 4 为 EPL-1.0**；具体版本、模块与许可证表见 **[docs/06-许可证清单.md](docs/06-许可证清单.md)**。
- **SenseVoice 模型权重许可证已核实（2026-12-19）**：官方模型卡指向 FunASR 模型开源协议 v1.1（可自由使用/修改/分享，但 §2.2 要求署名来源与作者、保留模型名称；§3 为免责声明；维护者澄清遵守协议时允许商用官方权重）；SenseVoice 源码为 MIT；ModelScope 元数据标 Apache-2.0 与 HF 不一致；sherpa-onnx 作者转换版无独立许可文本，需另行核对。原文存档见 [docs/licenses/](./docs/licenses/README.md)，详述见 `docs/06` 第 5 节与 `docs/02` R-05b。本仓库**不打包、不下载模型**；若后续分发官方或转换权重，须在「关于/开源许可」页显示署名、来源与许可。
- 当前构建**没有**引入 sherpa-onnx / ONNX Runtime / FFmpeg 等第三方推理或媒体库；若后续引入，需补齐其许可证（sherpa-onnx 代码 Apache-2.0、ONNX Runtime MIT，需核实版本与 NOTICE）。
- 自研算法（fMP4 demux、重采样、能量切段、WBI 签名、BM25、提示词等）来源见 `docs/06-许可证清单.md` 第 6 节；均基于公开规范/资料或自研实现。

---

## 11. 免责声明与已知限制

- 本项目仅供学习、个人内容整理与技术研究；请只处理你有权访问的内容，**不绕过 B 站登录、付费、DRM、地区或权限控制**，不内置账号 Cookie，不逆向私有加密接口。
- 多 P / 合集：解析层识别多 P 并选择分 P，转写/总结/对话/阅读按 `(bvid, partId)` 维度存储；**合集整体批量处理未实现**；音频/字幕获取能力受接口与登录态限制。
- 未在真机验证的项目见第 8 节与 [测试报告](docs/07-测试报告.md) 第 2 节；尤其是本地 SenseVoice、真实媒体样本 demux/解码、B 站线上风控、WorkBuddy。
- debug APK **未混淆、未压缩资源、非发布签名**，可能包含调试信息，请勿用于正式分发；release APK 已开启 R8 混淆与资源压缩并由项目密钥签名，同样建议仅自用/小范围分发，正式上架前仍需补齐商店素材与隐私政策页。
- WorkBuddy 为非官方客户端协议，有账号风控与合规风险；当前构建已在「设置 → WorkBuddy 账号」提供 OAuth 授权入口，但仍属非官方客户端，接口可能随时变更或触发风控，请谨慎使用。DeepSeek / OpenAI 兼容 provider 是推荐主线。
- 当前版本存在尚未装配的功能与已知缺口（见 12.1）；文档与代码如有出入，以代码为准，并欢迎在 issue 中报告。
- 模型生成内容（总结、回答）可能不准确；防幻觉提示词只能降低风险，请自行核对引用与原文，不要将其作为专业结论。

---

## 12. 已知缺口（当前构建，截至 `39e75c9`）

> 本版已接入：BM25 对话检索、连接测试 6 项真实探测、B 站 Cookie 设置入口、WorkBuddy 账号 OAuth 登录、转写引擎分块下载 / 仅 Wi-Fi 校验 / 本地失败自动回退云端、下载页动作接入 `DownloadEngine`、冷启动恢复残留下载任务、**跨进程下载续传**（v0.1.1：`DownloadRepository.loadSpec` 读回入队时落库的 url / 脱敏 headers / 块数 / 并发，`DownloadEngine.resume` 回落续传）。CI 最近一次 `assemble` 与 `unit-tests` 均通过（run `50430926790`，commit `39e75c9`，710 个 JVM 单测，0 失败）。以下为**仍未打通或仅限文档能力**的部分。

### 12.1 仍未打通 / 有明确限制的能力

| 缺口 | 影响 | 相关位置 |
|---|---|---|
| SenseVoice 无 sherpa-onnx 运行时 / 模型 / 下载入口 | 设置默认「本地 SenseVoice」时实际转写会失败（`autoFallbackToAsr` 默认开启，会自动回退 DeepSeek 云端）；无模型下载/导入 UI（本地模型下载/管理入口已按用户 2026-12-19 决定回退，当前不提供） | `data:asr`、`AppGraph.asrBridge`、`AppGraph.senseVoiceModelDir` |
| 下载页不能新建任务 | 下载任务由转写流程创建，下载页只管理已有任务（暂停/继续/重试/取消/删除）；跨进程续传已支持（`DownloadRepository.loadSpec` 从 `download_tasks` 读回入队时落库的 url / 脱敏 headers / 块数 / 并发），仅任务记录不存在时才需重新添加 | `feature/download`、`data/download/DownloadEngine.kt`、`core/common/.../Repositories.kt` |
| 首页磁铁动画（已澄清为磁贴，不实施） | 首页为链接输入+粘贴+模式+最近列表；Quick Settings 磁贴已实现；用户已确认「磁铁就是磁贴」，设计稿中的磁铁动画不再实施 | `feature/home` |
| 本地 ASR 模型分发义务 | 权重许可已核实（2026-12-19）：官方权重按 FunASR 模型开源协议 v1.1，分发时须署名来源与作者、保留模型名称；转换版条款另核。当前构建不打包/不分发权重 | `docs/licenses/`、`docs/06-许可证清单.md` |
| 全链路未在真机验证 | Android 系统 API、真实网络/风控、真实媒体样本、真实模型只能「编译 + JVM 单测通过」，不等于功能已验证 | `docs/07-测试报告.md` §2 |
| WorkBuddy 非官方协议 | 已可 OAuth 登录（设置 → WorkBuddy 账号），但属非官方客户端协议，有账号风控 / 合规风险，接口可能变更；**用户 2026-12-19 确认保持非官方接入即可** | `docs/04-workbuddy-protocol.md` |

### 12.2 文档与代码不一致提示

- `docs/01` 中「首页磁铁 96dp 动画」已标注为历史方案（用户已澄清「磁铁就是磁贴」，不再实施）；其余能力（BM25 检索、连接测试、WorkBuddy 账号、B 站 Cookie、分块下载、自动回退）已按本文第 2 节与 [测试报告](docs/07-测试报告.md) 的当前状态接线。
- BM25 检索是「候选池上的 BM25」：候选池通过 `TranscriptRepository.searchSegments` 的 `LIKE` 召回，未命中的片段进不了候选池；IDF/avgdl 在候选池上统计，分数只在单次查询内可比（见 `data/rag/Bm25RagRetriever.kt` KDoc）。若后续要真正的全库 BM25，需给 `TranscriptRepository` 补 `getAllSegments(bvid)`。
- 需求文档「第十九章 A–F 验收清单」未保存在仓库，无法逐字对照；测试报告按能力域给出近似覆盖矩阵。
- 模块总数实际为 **21 个**（见 `android/settings.gradle.kts`），不是规划口径中的约 24 个。
- `docs/05-ui-ux-upgrade-plan.md` 是 UI/UX 增量规划文档，其中「排期 / 验收」不代表已全部落地；现状以本文第 2 节为准。

> 发现问题可在 GitHub 仓库提交 issue；涉及账号与密钥的信息请先脱敏。
