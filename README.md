# BiliMind

BiliMind 是一个 Android 原生（Kotlin + Jetpack Compose + Material 3）的 B 站视频 AI 解析与对话应用：粘贴一个 B 站链接，优先取字幕；没有字幕时提取音频并转写（DeepSeek 云端 ASR，或预留的 SenseVoice 本地 ASR），再生成 AI 总结，并围绕该视频进行带引用来源的多轮 RAG 对话。

> **项目状态（v0.1.0 debug）**：当前构建可以编译出 debug APK，核心链路在代码层已实现。但有几项功能**尚未装配或缺少入口**（分块下载引擎、BM25 检索、连接测试、SenseVoice 本地推理、WorkBuddy 登录、Cookie 设置、首页磁铁动画），详见 [已知缺口](#12-已知缺口当前构建截至-066becd)。请以本文档的「状态」列与 [测试报告](docs/07-测试报告.md) 为准，不要假设所有规划功能都已可用。

---

## 1. 核心流程

```
B站链接（首页输入 / 粘贴 / Quick Settings 磁贴 / 系统分享）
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
音频提取：下载音频流（单流）→ 自研 fMP4 demux → MediaCodec AAC 解码
          → 加窗 sinc 重采样为 16kHz mono PCM16 WAV → 能量端点切段
   │
   ▼
ASR 转写：DeepSeek 云端 ASR（/v1/tools/asr，≤120s/≤8MiB，110s 段 + 2s 重叠）
          或 SenseVoice 本地（需自备 sherpa-onnx 运行时与模型，见第 2 节）
   │
   ▼
转写阅读页（搜索高亮、字号行距、阅读位置；导出 TXT / SRT / VTT）
   │
   ├──「AI 智能解析」模式──▶ AI 总结（Map-Reduce：分块摘要 → Reduce；防幻觉提示词）
   │
   └──▶ 围绕视频的 RAG 多轮对话（检索转写片段 → 带 [n] 引用回答，可点击跳转）
```

说明：

- 「仅转文字」模式只产出转写稿，不调用大模型；「AI 智能解析」模式转写后继续生成总结。
- 转录与检索数据保存在本机 Room 数据库；本机使用 `core:database` 的关键词检索（关键词 + 子串打分）。`data:rag` 的 BM25 实现已完成并有单测，但**当前未装配**。
- 音频提取的 fMP4 demux、重采样与切段为自研，不引入 FFmpeg / Media3。

---

## 2. 功能清单（按实际代码与装配状态）

图例：✅ 已实现且已接入应用；🟡 代码已实现、有单测，但当前未装配或不可达；🔴 未实现 / 仅有占位；⚠️ 已实现但有重要限制。

### 2.1 应用模块与功能

| 模块 | 功能 | 状态 |
|---|---|---|
| `feature:home` | 首页：链接输入、行内粘贴、解析模式二选一（仅转文字 / AI 智能解析）、最近处理列表 | ✅（首页磁铁 96dp 动画 🔴，见 `docs/05` 规划） |
| Quick Settings 磁贴（`:app`） | 下拉磁贴读取剪贴板：`ValidLink` 直接跳转解析、`Suspicious` 预填输入框、`NoLink` 提示；`TileTapController` 处理等待窗口焦点与预填 nonce | ✅ |
| 系统分享入口（`:app`） | 接收 `SEND text/plain`，带入链接 | ✅ |
| `feature:parse` | 链接校验、解析后的视频详情、分 P 选择、解析模式提示 | ✅ |
| `data:parser` | BV/AV/b23 链接解析、多 P 识别、WBI 签名、view/playurl 请求、字幕轨道获取 | ✅ 解析逻辑与单测；⚠️ 匿名 Cookie 下字幕常需登录（无 Cookie 入口，见 12.1） |
| `data:download` | 单视频分块并发 Range 下载、Range 探测、断点续传（`.part` 文件 + 进度库）、暂停/继续/取消、直链过期 401/403 刷新回调 | 🟡 引擎与 98 个单测已实现，**`AppGraph` 未创建 `DownloadEngine`**，下载页 UI 只驱动 `DownloadRepository` |
| `feature:download` | 下载任务列表：状态胶囊、阶段指示、进度/速度/ETA、模式与分块信息、失败重试/删除、恢复未完成任务 | 🟡 页面可打开，但引擎未装配，无法真正分块下载 |
| `data:media` | 自研 fMP4 demux（box 解析、moov/mdat、64 位 largesize、AAC 帧提取）→ MediaCodec AAC 解码 → 加窗 sinc 抗混叠重采样（Hann 窗）→ 16k mono PCM16 WAV → 能量端点切段 | ✅ 已接入转写管线；真实样本 demux/解码待真机 |
| `data:asr` | ASR 配置、provider 工厂、时间戳合并、DeepSeek 云端 ASR（`/v1/tools/asr`，multipart `file`，≤120s、≤8MiB、180s 超时）、SenseVoice 反射桥接与本地 provider | ✅ DeepSeek；🟡/🔴 SenseVoice：**未打包 sherpa-onnx 与模型、无模型下载入口**，本地引擎会返回「本地语音识别组件未集成」 |
| `data:llm`（OpenAI 兼容） | OpenAI 兼容 / DeepSeek provider：流式 SSE 与非流式、`stream_options.include_usage`、超时 1s–300s 钳制、错误映射 | ✅ |
| `data:llm`（总结） | Map-Reduce 总结（`MAX_CHUNK_CHARS=2000`、`CHUNK_OVERLAP_CHARS=200`，默认上下文 32k、安全系数 0.6），笔记仍超限时树形合并；防幻觉提示词；章节结构（概述等） | ✅ |
| `data:llm`（对话） | RAG 对话：`topK=8`、历史最多 12 条消息、引用 `[n]` 编号与片段、流式、持久化 | ✅（实际检索器为 `core:database` 的关键词实现） |
| `data:rag` | BM25 索引/检索、中文分词 | 🟡 未装配 |
| `data:llm`（WorkBuddy） | 非官方客户端协议：OAuth 三步、token 刷新、模型目录、SSE 流式、`stream=false` 在 provider 内聚合、错误码映射 | 🟡 协议层与单测已完成，**无登录 UI、无令牌绑定**，当前不可端到端使用（风险见 5.3） |
| `feature:summary` | 总结页：生成/失败重试/重新生成（二次确认覆盖）、流式输出、章节折叠、复制全文、可选中复制 | ✅ |
| `feature:chat` | 对话页：消息流、引用 chip（可点击 seek 到时间戳）、失败重试、清空二次确认、底部输入（最多 4 行）+ 发送/停止、复制引用 | ✅（点击跳转能否定位取决于转写是否有真实时间戳） |
| `feature:transcript` | 阅读页：搜索结果高亮与上下导航、字号/行距/段距调整、阅读位置记忆、复制全文、导出 TXT / SRT / VTT（经系统分享） | ✅；⚠️ SRT/VTT 仅当转写为真实句级时间戳时可用，否则菜单禁用并提示 |
| `feature:library` | 资料库：标题/UP 主搜索、状态筛选、排序（最近/标题/时长）、封面、状态胶囊、空态与清除筛选 | ✅ |
| `feature:models` | 模型管理：新增/编辑/删除（二次确认）、设为总结/对话默认、密钥状态显示与修改、连接测试面板 | ✅ 管理；🔴 **连接测试真实探测未实现**：`AiModelRepositoryImpl.testConnection` 恒返回「未装配」，面板会显示错误而非 6 项结果 |
| `feature:settings` | 外观（跟随系统/浅色/深色、AMOLED 纯黑）、默认解析模式、自动回退 ASR、保留临时文件、默认 ASR 引擎、默认总结/对话模型、下载并发 1–8、分块大小 1/2/4/8 MiB、仅 Wi-Fi、隐私说明、关于 | ✅ 设置读写；⚠️ 多项因引擎未装配或偏好未被消费而不生效（见 12.1） |
| 数据层 | Room（12 实体，迁移策略）、DataStore 偏好、读取位置存储 | ✅ |
| 安全 | AndroidKeyStore 生成 AES 密钥，AES/GCM/NoPadding 加密，密文 `base64(iv):base64(cipher)` 存 app 私有 SharedPreferences | ✅（真机锁屏/迁移行为待验证） |

### 2.2 明确的非目标与限制

- 不绕过 B 站登录、付费、充电、DRM 或地区/权限限制；不内置账号 Cookie。
- 不提供离线视频播放器；下载目标是音频/转写与总结所需数据。
- 不提供 release 签名、混淆与上架配置（当前仅 debug 构建）。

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
:data:rag               BM25 索引与检索（当前未装配）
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
| 应用版本 | `versionName = "0.1.0"`，`versionCode = 1`，包名 `com.bilimind.app`（debug 追加 `.debug` 后缀） |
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
  - **assemble**：JDK 17 → `./gradlew --no-daemon assembleDebug` → 上传 `bilimind-debug-apk`（APK，保留 14 天）与 `build-log`。
  - **unit-tests**：JDK 17 → `./gradlew --no-daemon --continue testDebugUnitTest` → 上传 `unit-test-reports`（日志、JUnit XML、HTML 报告，保留 7 天）。
- 最近一次成功的 assemble 产物：commit `8ed8340`，`bilimind-debug.apk`，**23,804,314 字节**；本地存档在 `/sdcard/DSH/BiliMind/release/`。
- `unit-tests` 最近一次运行结果**以 CI 为准**；截至本文档写作时为 failure（6 个用例，详见 [测试报告](docs/07-测试报告.md) 1.2）。

### 4.3 安装说明

```bash
adb install -r bilimind-debug.apk
```

- APK 为 **debug 签名**（Android Studio 自动生成的 debug keystore），仅用于测试与演示，**不可用于正式发布**；当前未开启代码混淆与资源压缩。
- 包名为 `com.bilimind.app.debug`（debug 构建追加 `.debug` 后缀），可与正式包并存（若后续有正式签名）。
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
| 连接测试 | UI 有 6 项面板（地址格式、网络可达、鉴权通过、模型可用、文本生成、流式输出；整体结论 `allPassed` 不含 `streamOk`），但**当前实现未接入真实探测**：`AiModelRepositoryImpl.testConnection` 恒返回 `PROVIDER_UNSUPPORTED`（「连接测试需要由 :data:ai 执行」）。因此目前点测试只会显示失败，不会逐项真实探测；不要依赖它判断配置是否可用 |

### 5.3 WorkBuddy（非官方客户端接口 —— 请务必阅读）

**先说结论：当前应用里的 WorkBuddy 还不能端到端使用，并且它走的是非官方接口，有账号风控风险。**

- **接口性质**：实现依据 `docs/04-workbuddy-protocol.md` 的真实凭据实测，访问 `copilot.tencent.com` 的客户端接口：
  - `POST /v2/plugin/auth/state`、`GET /v2/plugin/auth/token`、`GET /v2/plugin/auth/token/refresh`（OAuth 授权，无 PKCE）
  - `POST /v2/chat/completions`（对话；上游要求 `stream=true`，`stream=false` 会返回错误码 `11101`，客户端会在 provider 内聚合流式结果）
  - `GET /v3/config`（模型目录；必须携带 `WorkBuddy/5.8.3` 等 `PRODUCT_UA`，否则可能 403/12403）
  - `GET /v2/plugin/account`、`/v2/plugin/login/account`（账号资料）
  - 默认模型取 `agents[cli].models`（剔除别名），不硬编码模型 ID；`maxOutputTokens` 默认 8192、超时 180s
- **不是官方开放平台 API**：这是腾讯 WorkBuddy 客户端（CodeBuddy 体系）的私有网关协议，不是官方开放平台提供的第三方应用 API；存在账号被风控、接口随时变更、合规风险（`docs/02` R-01：没有「移动应用」类第三方应用资质）。因此不建议将 WorkBuddy 作为默认或唯一模型提供方；DeepSeek / OpenAI 兼容 provider 是主线。
- **认证与存储**：`WorkBuddyAuth` 完成 OAuth state → WebView 登录授权 → 轮询 token，refresh token 可能轮换并写回；accessToken / refreshToken / domain / expiresAt / uid / nickname 存 AndroidKeyStore 加密的 SecretStore（key 前缀 `workbuddy.cn.*`）。
- **当前接线状态（诚实说明）**：
  - `WorkBuddyAiProvider`、`WorkBuddyAuth`、`WorkBuddyCatalog` 已在 `data:llm` 实现，并在 `AppGraph` 注册为 `aiProviders["workbuddy"]`；协议层单测存在。
  - 但**全仓没有任何 UI / ViewModel 调用 OAuth 登录**；模型编辑页只提供通用「API Key」字段（存 `provider.<id>.api_key`），而 WorkBuddy provider 读取的是 `workbuddy.cn.access_token` 等键，**两者未绑定**。
  - 因此当前构建里 WorkBuddy 无法完成授权、也无法真正发出对话；需要 lead 决定是否补齐登录 UI 与令牌绑定，以及是否因合规风险降级。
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
| 连接测试 | 逐项探测 | 当前恒返回未装配（见 5.2） |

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

- CI 两个 job：`assemble`（debug APK，artifact `bilimind-debug-apk`）与 `unit-tests`（JVM 单测 `testDebugUnitTest`，artifact `unit-test-reports`），见 `.github/workflows/build.yml`。
- 单元测试是**纯 JVM**：只依赖 JUnit 4，不使用 Robolectric / 模拟器 / 真机；覆盖 13 个模块（`app`、`core:database`、`data:asr`、`data:download`、`data:llm`、`data:media`、`data:parser`、`data:rag`、`feature:chat`、`feature:download`、`feature:library`、`feature:parse`、`feature:transcript`）。
- 用例数（2026-12-18 23:42 快照）：45 个测试源文件（43 个含 `@Test`，2 个 fixture），共 **681 个 `@Test`**；逐模块统计见 [测试报告](docs/07-测试报告.md)。
- **CI 结果**：`assemble` 最近一次成功（commit `8ed8340`）；`unit-tests` 最近一次为 failure（6 个用例待修，见测试报告 1.2），最终结果以 GitHub Actions 最新一次为准。本文档不宣称「全部通过」。
- 未在 CI 验证、需真机手工验证的项目（完整步骤见 [测试报告](docs/07-测试报告.md) 第 2 节）：
  - B 站线上接口、WBI、字幕登录与风控（`-352`/412 等）；
  - 真实 `.m4s` 样本的 fMP4 demux、MediaCodec 解码、重采样与长音频切段；
  - SenseVoice 模型下载（未实现）、sherpa-onnx 集成、推理精度/内存/8MiB 约束；
  - DeepSeek ASR 与 LLM 的真实网络、超时、限流、长文本 Map-Reduce；
  - Keystore 真机行为（锁屏/改锁/备份迁移）、日志脱敏抽查；
  - WorkBuddy OAuth、token 刷新、风控与账号限制（且当前无 UI 入口）；
  - 分块下载与断点续传（且当前未装配）、进程回收恢复、弱网/直链过期；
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
│   └── 07-测试报告.md           已完成验证、待真机验证清单、覆盖矩阵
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

- **项目自身 LICENSE**：仓库目前**没有 `LICENSE` 文件**，默认保留所有权利；**建议发布前补上**（例如 Apache-2.0，或由所有者决定），并在 README 标明 SPDX 标识。
- 第三方依赖以 Apache-2.0 为主；**JUnit 4 为 EPL-1.0**；具体版本、模块与许可证表见 **[docs/06-许可证清单.md](docs/06-许可证清单.md)**。
- **SenseVoice 模型权重许可证未最终核实**（Hugging Face 元数据 `license=None`，LICENSE 原文未取到；见 `docs/asr-feasibility.md` 与 `docs/02` R-05b）。本仓库**不打包模型**；在许可证核实前不要打包或提供模型下载；若后续实现运行时下载，必须在 UI 显示来源与许可。
- 当前构建**没有**引入 sherpa-onnx / ONNX Runtime / FFmpeg 等第三方推理或媒体库；若后续引入，需补齐其许可证（sherpa-onnx 代码 Apache-2.0、ONNX Runtime MIT，需核实版本与 NOTICE）。
- 自研算法（fMP4 demux、重采样、能量切段、WBI 签名、BM25、提示词等）来源见 `docs/06-许可证清单.md` 第 6 节；均基于公开规范/资料或自研实现。

---

## 11. 免责声明与已知限制

- 本项目仅供学习、个人内容整理与技术研究；请只处理你有权访问的内容，**不绕过 B 站登录、付费、DRM、地区或权限控制**，不内置账号 Cookie，不逆向私有加密接口。
- 多 P / 合集：解析层识别多 P 并选择分 P，转写/总结/对话/阅读按 `(bvid, partId)` 维度存储；**合集整体批量处理未实现**；音频/字幕获取能力受接口与登录态限制。
- 未在真机验证的项目见第 8 节与 [测试报告](docs/07-测试报告.md) 第 2 节；尤其是本地 SenseVoice、真实媒体样本 demux/解码、B 站线上风控、WorkBuddy。
- debug APK **未混淆、未压缩资源、非发布签名**，可能包含调试信息；请勿用于正式分发。
- WorkBuddy 为非官方客户端协议，有账号风控与合规风险；当前构建也**无登录入口**，不可端到端使用。DeepSeek / OpenAI 兼容 provider 是推荐主线。
- 当前版本存在尚未装配的功能与已知缺口（见 12.1）；文档与代码如有出入，以代码为准，并欢迎在 issue 中报告。
- 模型生成内容（总结、回答）可能不准确；防幻觉提示词只能降低风险，请自行核对引用与原文，不要将其作为专业结论。

---

## 12. 已知缺口（当前构建，截至 `066becd`）

### 12.1 代码已实现但当前不可用 / 未装配

| 缺口 | 影响 | 相关位置 |
|---|---|---|
| `DownloadEngine` 未在 `AppGraph` 装配 | 下载页不能分块并发下载/断点续传；转写走单流音频下载 | `app/src/main/kotlin/com/bilimind/app/di/AppGraph.kt`、`feature/download` |
| `data:rag` BM25 未装配 | 对话使用数据库关键词+子串打分检索，召回有限 | `AppGraph.ragRetriever = RagRetrieverImpl` |
| `testConnection` 恒返回未装配 | 连接测试 6 项面板永远显示失败，无法验证 Key/模型 | `core/database/.../AiModelRepositoryImpl.kt:144` |
| SenseVoice 无 sherpa-onnx 运行时/模型/下载 | 设置默认「本地 SenseVoice」时实际转写会失败，需改用 DeepSeek ASR | `data:asr`、`AppGraph.asrBridge` |
| WorkBuddy 无登录 UI / 令牌绑定 | WorkBuddy 不可用；仅有协议实现与单测 | `feature/models`、`AppGraph.workBuddyAuth` |
| 无 B 站 Cookie 配置入口 | 匿名下字幕常拿不到，字幕优先回退 ASR/提示登录 | `BiliParserImpl()`、`SettingsScreen` |
| 「自动回退 ASR」开关未接线 | 开关只保存偏好，转写管线未消费（没有本地→云端回退逻辑） | `UserPreferences.autoFallbackToAsr`；`TranscribeCoordinator` |
| 首页磁铁动画未实现 | 首页为链接输入+粘贴+模式+最近列表；磁贴已实现 | `feature/home` |
| CI `unit-tests` 最近一次 failure | 6 个用例待修，见测试报告 1.2 | GitHub Actions |

### 12.2 文档与代码不一致提示

- `docs/01` 中「连接测试 6 步真实探测」「WorkBuddy 严格按官方能力」「首页磁铁 96dp 动画」「BM25 检索」等属于方案/规划描述；当前代码状态以本文第 2 节与 [测试报告](docs/07-测试报告.md) 为准。
- 需求文档「第十九章 A–F 验收清单」未保存在仓库，无法逐字对照；测试报告按能力域给出近似覆盖矩阵。
- 模块总数实际为 **21 个**（见 `android/settings.gradle.kts`），不是规划口径中的约 24 个。

> 发现问题可在 GitHub 仓库提交 issue；涉及账号与密钥的信息请先脱敏。
