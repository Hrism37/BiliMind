# BiliMind v0.2.2 发布说明

- **发布日期**：2026-12-20
- **版本**：`0.2.2` ／ `0.2.2-debug`（versionCode 6）；**minSdk 26（Android 8.0+）**，targetSdk / compileSdk 36
- **构建**：GitHub Actions `build` 工作流（推送 main 自动触发）

## 1. 变更概览

- **Apple 风格 UI 换新**：围绕黑白灰 + 科技蓝的克制调色板、更大的页面大标题、分组圆角卡片、更清楚的间距与字号层级，重做首页、解析、资料库、下载、设置、模型管理、模型编辑、总结、转写等页面；设置页与模型页在宽屏下采用左侧列表 + 右侧详情的双栏布局；模型编辑页新增可展开/收起的「选择模型」列表（内置常见模型 ID + 当前已保存 ID，可点选填入，手动输入仍可用）；保留 `LocalAdaptiveSizes` 窗口宽度自适应与变曲率圆角。
- **修复流式输出（DeepSeek 思考模式）**：OpenAI 兼容 SSE 解析新增 `delta.reasoning_content` / `delta.reasoning`（及 `message.*` 兜底），思考过程以独立 `Reasoning` 事件流式发出、不混入正文；总结/对话/WorkBuddy/连接测试全链路转发；总结页与对话页新增可折叠的「思考过程」实时显示；模型只返回思考没有最终回答时给出明确错误提示，不再静默空白。
- **总结页补齐导出入口**：「继续对话」展开的总结页中新增「查看转写稿」与「导出 TXT / 导出 DOCX」（SAF 创建文档，复用 `TranscriptDocumentExporter`）；仅转文字 / AI 总结完成后都能从总结页直接拿到可编辑转写稿；转写阅读页顶栏同时提供「导出」入口。
- **模型/设置修复**：模型选择器可展开/收起，列出已配置模型；`继续对话` 继续在总结页内展开聊天面板（Markdown 正文 + 思考过程）；剪贴板/悬浮窗链接确认弹窗统一为左侧「否」、右侧「是」、底部小字「仅转文本」。
- **代码清理**：删除 3 个未使用的旧首页/占位页面文件（`app/ui/home/HomeScreen.kt`、`LinkInputDialog.kt`、`placeholder/PendingScreen.kt`），首页统一使用 `feature:home`；本地 SenseVoice ASR 仍保持移除状态。

## 2. 测试与构建

- GitHub Actions run `50572123744`（commit `a9bd069`）：`assemble` **success**、`unit-tests` **success**；**55 个测试套件，756 个用例，0 失败 0 错误 0 跳过**。
- 首次推送 run `50571675367`（commit `207b16d`）因 `DownloadListScreen.kt` 的 `downloadSummary` 可为空导致编译失败，修复后通过；新增 JVM 单测覆盖 OpenAI 兼容 SSE 思考内容提取、思考与正文交错流式、仅思考报错，总结/对话引擎转发 `Reasoning`，以及 `MarkdownParserTest` 20 例。
- 产物：
  - `bilimind-release-0.2.2.apk`：**2,636,055 字节**，versionName `0.2.2` / versionCode 6，SHA-256 `11ad92ffa4bb003f365ddbf7916211e7a8e636a6bec743b48042e2f2350be992`，`apksigner verify` 通过（项目 release 证书 `d764feed8b39ac5fa9de8c5809ded78fc5dc021e92606ed5d6c62e92699b4e9f`）。
  - `bilimind-debug-a9bd069.apk`：**24,331,728 字节**，versionName `0.2.2-debug` / versionCode 6，SHA-256 `b16c125c021746bdf9ccc8fc1ba0236d59755af7bdeedee8da8ba94c53ed964d`。
  - 均存档于 `/sdcard/DSH/BiliMind/release/`。

## 3. 验证状态（如实说明）

- 本轮改动经静态审查（只读，未运行本地 Gradle）与 CI 编译/单测；**未在真机逐页走查**。安装后建议重点验证：首页/设置/模型在 13 寸平板上的 Apple 风格与双栏布局、DeepSeek 思考模型流式输出（思考过程 + 正文）、总结页查看转写稿与导出 TXT/DOCX、剪贴板/磁贴确认弹窗按钮位置。
