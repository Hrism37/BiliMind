# BiliMind v0.3.0 发布说明

- **发布日期**：2026-12-25
- **版本**：`0.3.0` ／ `0.3.0-debug`（versionCode 8）；**minSdk 26（Android 8.0+）**，targetSdk / compileSdk 36
- **构建**：GitHub Actions `build` 工作流 run `51806209774`（远端提交 `94cb4d5`），`unit-tests` 与 `assemble` 均 **success**。

## 1. 变更概览

### 设计系统与导航
- 重写 `:core:ui` 0.3 设计系统：黑白灰 + 科技蓝调色板、跟随系统亮暗/AMOLED、变曲率圆角（`VariableCornerShape`，非普通圆角）、窗口大小类自适应（compact / medium / expanded / large / xlarge）、14sp 以下不出现正文、按钮与可点区域最小 48dp。
- 新增 `CoreComponents`：`BiliTopBar`、`LargeTitleHeader`、`GroupedSurface`、`GroupedRow`、`PrimaryButton`、`SecondaryButton`、`TextAction`、`IconActionButton`、`BiliTextField`、`BiliAlertDialog`（无阴影纯色）、`SegmentedControl`、`Badge`、`PageContent` 等；`TopBar` 委托 `BiliTopBar`。
- 导航收敛为「解析」「资料库」两个一级页面，移除独立下载页；**下载并入资料库「下载」分段**；宽屏使用左侧导航栏，紧凑屏底部导航自绘、无 Material3 默认阴影。
- 各页面 UI 换新：首页（大标题 + 上传 MP3 入口 + 最近处理）、解析详情、准备进度、资料库（资料/下载合并、搜索/筛选/排序、删除确认无阴影弹窗）、转写阅读（导出 TXT/DOCX/SRT/VTT 全状态可用）、AI 总结（内嵌对话、流式思考/正文、转写稿导出卡片）、独立对话页（新版 `BiliTopBar`、无阴影 `BiliAlertDialog`、`BiliTextField`、`PrimaryButton`、Markdown 渲染与思考折叠保留）、设置（分组卡片、模型默认选择器可展开收起、WorkBuddy、Cookie、清空历史）、模型管理/模型编辑/连接测试（新组件无阴影风格）。
- 去除说明性灰字长句；保留必要的一行提示。深色/浅色均使用主题 Token，无硬编码黑白。
- 剪贴板链接确认弹窗与悬浮窗确认弹窗保持：左「否」右「是」，底部小字「仅转文本」；按钮无默认阴影。

### 功能与修复（自 v0.2.3 起）
- **本地音频文件上传解析/转写**：`LocalMediaImporter`（`:core:common` 契约 + `:data:media` 实现）把用户选择的 MP3/音频复制到私有目录并生成稳定的 `local_` 前缀 bvid；`HomeViewModel` 提供导入入口，`TranscribeCoordinator.prepare` 对 `local_` 分支跳过字幕抓取与下载，直接走 `TranscribePipeline`（支持 MP3 → 16kHz WAV 回退路径）；首页默认选中「解析」模式（导入后转写 + AI 总结），「仅转文字」只出转写稿可导出。新增 JVM 单测覆盖映射/哈希/不支持格式等。
- **流式输出与 DeepSeek 思考**：分离 `reasoning_content` 与 `content` SSE 事件，`Reasoning` 增量进入 Summary/Chat 状态并在 UI 折叠展示，正文增量流式渲染；非 SSE JSON 回退、错误帧/取消/超时处理、连接测试增量判定；新增 SSE 单测。
- **保留能力**：音频分块并发下载与断点续传（默认并发 32）、音频提取进度/超时（修复 35% 卡死）、后台前台服务与实时通知、Shizuku 保活、完成后通知与 1 分钟内未回前台（含小窗）自动结束进程、完成自动续接总结、清空历史（转写稿/总结/对话）、仅转文字完成可导出 TXT/DOCX、直链音视频解析、B站 Cookie/WorkBuddy 账号与模型同步、对话 Markdown、总结页内联续聊（不跳新界面）、快捷磁贴悬浮窗。

## 2. 测试与构建
- GitHub Actions run `51806209774`：`unit-tests` **success**（56 个测试套件，760 个用例，0 失败 0 错误 0 跳过）；`assemble` **success**（`assembleDebug assembleRelease`）。
- 产物（已归档 `/sdcard/DSH/BiliMind/release/`）：
  - `bilimind-release-0.3.0.apk`：**2,616,291 字节**，versionName `0.3.0` / versionCode 8，SHA-256 `f6f95cf855728f139dfaef9eab770fe0a18d2a21dd862e02d3c75c7aacffea14`，`apksigner verify` 通过（证书 SHA-256 `d764feed8b39ac5fa9de8c5809ded78fc5dc021e92606ed5d6c62e92699b4e9f`）。
  - `bilimind-debug-94cb4d5.apk`：**24,397,268 字节**，versionName `0.3.0-debug` / versionCode 8，SHA-256 `771bb52817795cac45100b4fdb5df60cbc7abfc01f18a8b320b32ae94843e689`。
- 上一基线：v0.2.3（run 50573677763，55 套件 756 用例通过）。
- 本轮修复过的编译问题：SummaryScreen 补齐 `ChatPanel/ChatViewModel` 与布局扩展导入、修正 `widthIn`；BiliMindRoot 补齐 `Box`、`currentRoute: String?`、`primaryContainer` 选中底色。

## 3. 验证状态
- 本轮改动由 CI 编译与 JVM 单测验证；真机逐页走查（荣耀平板 GT Pro 13 寸横竖屏/分屏、手机、200% 字体、亮/暗/AMOLED、MP3 导入端到端、流式输出、后台/通知/导出）待完成，不在本文档中声称已验证。
