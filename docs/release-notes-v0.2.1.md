# BiliMind v0.2.1 发布说明

- **发布日期**：2026-12-20
- **版本**：`0.2.1` ／ `0.2.1-debug`（versionCode 5）；**minSdk 26（Android 8.0+）**，targetSdk / compileSdk 36
- **构建**：GitHub Actions `build` 工作流（推送 main 自动触发）

## 1. 变更概览

- **应用图标**：换为新设计（浅蓝底 + 声波与文档图形），Adaptive Icon 使用透明底前景 PNG（mdpi–xxxhdpi 五档密度），背景色 `#D6E6FF`。
- **UI/UX 继续打磨**：
  - 设置页在窗口宽度 ≥840dp 时改为「左侧分区栏 + 右侧内容」双栏（侧栏 220–300dp，右侧正文限宽 760dp）；紧凑宽度仍为单列。
  - 首页、解析、资料库、下载、转写、模型等页面统一 `LocalAdaptiveSizes` 尺寸（大屏按钮 ≥56dp、触控 ≥48dp、图标/顶栏字号随窗口 Class 放大）。
  - 设置页移除重复说明文字与未渲染的副标题，恢复「阅读偏好当前值 / 模型管理状态 / 分块大小」等状态副标题显示。
- **移除本地 ASR**：删除 SenseVoice 反射桥接、本地 provider、时间戳合并、`autoFallbackToAsr` 设置项与回退逻辑；设置页 ASR 区只展示「DeepSeek 云端（唯一可用引擎）」。
- **WorkBuddy 模型自动同步**：登录/刷新成功后自动拉取模型目录并写入 `ai_providers`（保留用户已修改字段、自动为首个模型设默认；401 自动刷新 token 重试）；设置页 WorkBuddy 分区显示同步状态并可手动重新同步。
- **对话 Markdown 渲染**：新增纯 Kotlin `MarkdownParser` + Compose `MarkdownText`（标题、粗斜体、行内代码、代码块、列表、引用、链接、分隔线、段落），流式输出半截 Markdown 容错。
- **「继续对话」改为页内展开**：总结页点击「继续对话」不再跳转到独立对话页，而是在摘要下方展开聊天面板（默认收起、自动加载历史、可发送/停止/重新生成），保持上下文连续。
- **剪贴板 / 磁贴确认弹窗改版**：左侧「否」、右侧「是」横排按钮，下方小字「仅转文本」；「是」进入 AI 智能解析，「仅转文本」不调用大模型。
- **修复**：静态审查发现的 `WavPcm` 误删、WorkBuddy 同步测试缺参数、设置页副标题不显示等编译/界面问题。

## 2. 测试与构建

- 待本次 CI 完成后补充：run id、commit、测试套件/用例数、APK 大小与 SHA-256。
- 产物存档路径：`/sdcard/DSH/BiliMind/release/`。

## 3. 验证状态（如实说明）

- 本轮所有改动仅通过静态审查与 JVM 单测（新增 `MarkdownParserTest` 20 例、`WorkBuddyModelSyncTest` 等），**未在真机走查**；安装后请重点验证设置页双栏、新图标、WorkBuddy 模型同步、总结页内嵌聊天、剪贴板/磁贴弹窗。
