# BiliMind v0.2.0 发布说明

- **发布日期**：2026-12-19
- **版本**：`0.2.0` ／ `0.2.0-debug`（versionCode 4）；**minSdk 26（Android 8.0+）**，targetSdk / compileSdk 36
- **构建**：GitHub Actions `build` 工作流（推送 main 自动触发）

## 1. 修复

- **音频提取在 35% 卡住**：
  - 提取/解码阶段新增进度上报（`ProgressAudioExtractor`），管线把真实百分比显示到任务卡片；
  - AAC 解码器连续 120 秒没有任何 PCM/结束/错误事件即抛出可读中文错误，不再无限等待；
  - 提取阶段整体 5 分钟超时；外部取消透传；
  - 内置 fMP4/AAC 提取失败（非 MP4、损坏、无 AAC）时回退到系统 `MediaExtractor` + `MediaCodec` 通用解码，支持 MP3/M4A/WebM/MKV/FLAC/WAV 等容器；
  - 修复解码器输出采样率与声明不一致时整段音高跑偏的问题；采样率中途变化时重建重采样器。
- **流式输出中断**：
  - SSE 按事件边界累积多行 `data:` 再派发（`SseDataAccumulator`），不再把多行 data 截断或拼成一帧错位；
  - 流在没有任何终态事件（Done/Failed）就结束时返回明确错误，不再静默停在「生成中」。

## 2. 新功能

- **任意直链音视频**：粘贴 http(s) 直链即可解析（`DirectMediaLinkParser`，稳定 SHA-256 派生的 bvid/cid，直链缓存在进程内，重启后需重新解析）；与 B站链接并存，B站域名与 b23.tv 仍走原解析分支。
- **后台与通知**：
  - 转写/总结/解析运行在应用级任务中，前台服务实时显示阶段与进度；
  - 解析、转写、总结完成/失败发系统通知（Android 13+ 请求通知权限）；
  - 完成通知发出后 1 分钟内未回到前台（含画中画/分屏小窗）则自动结束进程；
  - 打开 App 自动续接最近一条「有转写稿但无总结」的未完成总结（一次只跑一条，失败静默）；
  - 可选 Shizuku 保活：授权后把应用加入 Doze 白名单、active standby bucket、`RUN_ANY_IN_BACKGROUND`；未安装/未授权时完全跳过。
- **悬浮磁贴与剪贴板确认**：快捷设置磁贴改为打开应用内透明 Activity 悬浮卡片（无需系统悬浮窗权限），检测到链接后用变曲率圆角弹窗确认「解析（AI）／仅转文字不解析／否」；主界面回到前台也检查剪贴板，同一链接不重复弹。
- **导出**：转写阅读页在原有 TXT(分享)/SRT/VTT 之外，新增「导出 TXT」「导出 DOCX」（SAF 自选目录；DOCX 为纯 Kotlin 手写最小 OOXML，无新依赖）。
- **下载并发上限 32**（原 1–8，设置页与引擎/校验上限一致）。
- **清空历史**：设置中一键清空转写稿（含分段）、AI 总结、对话及消息；保留视频/分P/字幕、下载任务、模型配置与密钥、偏好。
- **模型选择器**：设置页默认总结/对话模型可展开/收起选择已配置的模型。
- **打开自动续接总结**：见上。

## 3. UI/UX 重构

- 配色改为**黑白灰 + 科技蓝**，跟随系统深浅色；保留 AMOLED 纯黑；去除说明性灰字。
- 全局**变曲率圆角**（`VariableCornerShape`）：四角用三次贝塞尔平滑过渡，曲率随位置变化（非普通等曲率圆弧）；按钮、卡片、弹窗、输入框、图表容器统一使用；`BiliMindShapes` 同步。
- 13 寸平板：展开断点（≥840dp）下宽屏双栏布局，主操作按钮放大（56dp 高，触控 ≥48dp）。
- 快捷磁贴改为悬浮窗确认卡片。

## 4. 测试与构建

- GitHub Actions run `50496419549`（commit `ea3875c`）：`unit-tests` **success**，**55 个测试套件、761 个用例、0 失败**；`assemble` **success**（`assembleDebug` + `assembleRelease`，7m35s，R8 混淆与资源压缩通过）。
- 新增 JVM 单测：`SseDataAccumulatorTest`(5)、`ExtractProgressTest`(6)、`DirectMediaLinkParserTest`(11)、`TranscriptDocumentExporterTest`(6)、`CompletionExitControllerTest`(8)、`TileOverlayBridgeTest`(4)、`HistoryCleanerImplTest`(2)，共 42 例（见 `docs/07-测试报告.md` 更新）。
- 构建修复：`:core:database` 启用 Room Gradle Plugin，按 variant 输出 schema 后再串行同步，修复 debug/release KSP 并行读写同一 schema 文件导致的 `JsonDecodingException: EOF`。
- 产物：release `bilimind-release-0.2.0.apk`（2,438,147 字节，versionName 0.2.0 / versionCode 4，`apksigner verify` 通过），debug `bilimind-debug-ea3875c.apk`（24,066,817 字节），均存档于 `/sdcard/DSH/BiliMind/release/`。

## 5. 验证状态（如实说明）

**已验证**：JVM 单测与 APK 构建以 GitHub Actions 结果为准（见上）。

**未验证**：真机完整链路（B站链接下载→转写→总结、直链音视频、悬浮磁贴、Shizuku 保活、通知 1 分钟退出、后台续写）尚未逐项在手机上走查；SenseVoice 本地推理仍未打包运行时与模型。

## 6. 安装

- 产物位于 `/sdcard/DSH/BiliMind/release/`；release 包与 v0.1.0–v0.1.2 同签名，可直接覆盖安装并保留本地数据；debug 包与 release 包名不同，可并存。
