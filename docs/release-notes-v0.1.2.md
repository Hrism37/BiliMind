# BiliMind v0.1.2 发布说明

> 构建状态：修复与 UI 增量改动已提交，等待 GitHub Actions `assembleDebug assembleRelease` 与 `unit-tests` 结果；本文件中的构建/测试数字在 CI 完成后补录。

## 修复：「音频下载完成后无法上传云端转文字 / 生成总结」

根因有三层，本次一起处理：

1. **准备任务绑在页面 ViewModel 的生命周期上**：`PrepareViewModel.onCleared()` 会取消 `TranscribeCoordinator.prepare()`，用户从准备页切到下载页 / 首页 / 后台时，下载刚完成或正在转写的协程被取消，下载页却还留着 `COMPLETED` 的音频任务，导致「下载完成但转写 / 总结用不了」。
   - 新增应用级 `PrepareTaskManager`（与 `AppGraph` 同寿）：同一 `bvid + partId` 同时只跑一个任务，离开页面不取消，只有用户点「取消」才取消；状态是热 `StateFlow`，重新进入页面可直接看到进度/结果。
   - 每次启动/取消带 generation，旧协程迟到的回调不会覆盖新任务状态。
   - 准备页（`PrepareRoute`）改为只观察状态、不再拥有任务生命周期；失败/取消后保留可重试入口。
2. **失败/取消时误删已下载音频**：`TranscribeCoordinator` 现在只在转写成功且未开启「保留临时文件」时清理音频；转写失败后重试会复用缓存音频，不用重新下载 30 MB。
3. **DeepSeek（OpenAI 兼容）流式请求 Content-Type 错误**：流式时请求体曾被标成 `text/event-stream`，网关返回 HTTP 415，模型连接测试与流式总结失败。现在请求体恒为 `application/json`，响应流式只通过 `stream` 字段与 `Accept: text/event-stream` 协商。

配套体验修复：
- 总结页缺少转写稿时不再只说「请先完成转写」，而是给出「开始转写并总结」主操作，直接进入准备页并复用已下载音频。
- 下载页的转写音频任务行提供「去转写」入口；音频行不再暴露 `/data/user/0/...` 内部路径，改为说明缓存用途。
- 音频任务标题去掉裸 cid（`音频 BV...`）。

## UI/UX（按 android-app-design 规范增量调整）

- 一级导航自适应：手机/分屏用底部导航栏，宽度达到展开断点（≥840dp）的平板用左侧 `NavigationRail`；两套导航共用同一路由与状态恢复。
- 无障碍：顶部栏标题与分区标签补充 `heading()` 语义；最小标签字号提升到 12sp。
- 现有 Editorial Minimalism 设计系统、主题 token、组件库与页面布局沿用，不做大规模重写。

## 依赖与限制

- 不引入新依赖；仍不在本机做大型编译，由 GitHub Actions 云端编译测试。
- 新增 JVM 单测：`PrepareTaskManagerTest`（启动幂等、失败保留、取消、流异常收尾）、`AudioTaskIdTest`（下载页音频任务 id 解析）、OpenAI 兼容请求头 / 流式 Content-Type 回归测试。
