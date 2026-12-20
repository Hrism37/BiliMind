# BiliMind v0.2.3 发布说明

- **发布日期**：2026-12-20
- **版本**：`0.2.3` ／ `0.2.3-debug`（versionCode 7）；**minSdk 26（Android 8.0+）**，targetSdk / compileSdk 36
- **构建**：GitHub Actions `build` 工作流（推送 main 自动触发）

## 1. 变更概览

- **修复「仅转文字」AI 总结页找不到导出入口**：`SummaryScreen` 此前只在总结完成态（`DoneContent`）渲染转写稿操作卡片，遇到「还没有总结 / 生成总结」空态（仅转写完成、尚未生成 AI 总结）时没有任何导出入口。现在只要该视频存在转写稿，空态、生成中、流式输出与失败态都会显示「转写稿」卡片，包含「查看全文」「导出 TXT」「导出 DOCX」；总结完成态保持原入口。
- **导出位置说明**：AI 总结页 → 正文下方 / 空态下方「转写稿」卡片 → 「导出 TXT」或「导出 DOCX」；转写阅读页 → 顶栏「导出」按钮，或顶栏「更多」菜单中的 TXT / DOCX / SRT / VTT。

## 2. 测试与构建

- GitHub Actions run `50573677763`（推送提交 `6df768d`，本地 `633c07a`）：`assemble` **success**、`unit-tests` **success**；**55 个测试套件，756 个用例，0 失败 0 错误 0 跳过**。
- 产物：
  - `bilimind-release-0.2.3.apk`：**2,636,059 字节**，versionName `0.2.3` / versionCode 7，SHA-256 `0be58f3bd43f9cc123bb3c6679e1ac5174a52e8b0cd330593fdeb8ab6ac9dfbf`，`apksigner verify` 通过（项目 release 证书 `d764feed8b39ac5fa9de8c5809ded78fc5dc021e92606ed5d6c62e92699b4e9f`）。
  - `bilimind-debug-6df768d.apk`：**24,331,732 字节**，versionName `0.2.3-debug` / versionCode 7，SHA-256 `a331207d2e7b1bf50f28f20b4448d149161d8906b6b3903c78f863e9f9b5a680`。
  - 均存档于 `/sdcard/DSH/BiliMind/release/`。

## 3. 验证状态

- 本轮改动由 CI 编译与单测验证，未在真机逐页走查。
