# BiliMind v0.1.2 发布说明

- **发布日期**：2026-12-19
- **对应提交**：远端 `f4c9578`（本地 `a49328b`；GitHub Actions run `50460700350`，`assemble` 与 `unit-tests` 均 success；assemble 3m54s、unit-tests 1m35s）
- **应用包名**：release `com.bilimind.app` ／ debug `com.bilimind.app.debug`
- **版本**：`0.1.2` ／ `0.1.2-debug`（versionCode 3）；**minSdk 26（Android 8.0+）**，targetSdk / compileSdk 36

## 1. 修复：「音频下载完成后无法上传云端转文字 / 生成总结」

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

## 2. UI/UX（按 android-app-design 规范增量调整）

- 一级导航自适应：手机/分屏用底部导航栏，宽度达到展开断点（≥840dp）的平板用左侧 `NavigationRail`；两套导航共用同一路由与状态恢复。
- 无障碍：顶部栏标题与分区标签补充 `heading()` 语义；最小标签字号提升到 12sp。
- 现有 Editorial Minimalism 设计系统、主题 token、组件库与页面布局沿用，不做大规模重写。

## 3. 下载与校验

| 文件 | 大小 | SHA-256 | 说明 |
|---|---:|---|---|
| `bilimind-release-0.1.2.apk` | 2,405,135 字节 | `df063e1ade4cd03cece6f383f1901f22a54274aff1ba8ed2ebcbbeb0f4ef8c86` | **推荐安装**。R8 混淆 + 资源压缩，项目 release 密钥签名（APK Signature Scheme v2） |
| `bilimind-debug-f4c9578.apk` | 23,919,065 字节 | `0d8e1c1efd822b369e38f90d68de8317491f710b0211b616cbdc1dbb02f46df0` | 测试/排查用。debug 签名、未混淆、未压缩资源，**不可正式分发** |

- 签名证书：`CN=BiliMind, OU=Personal, O=BiliMind, L=Shanghai, ST=Shanghai, C=CN`；SHA-256 指纹 `D7:64:FE:ED:8B:39:AC:5F:A9:DE:8C:58:09:DE:D7:8F:C5:DC:02:1E:92:60:6E:D5:D6:C6:2E:92:69:9B:4E:9F`（与 v0.1.0 / v0.1.1 为同一把密钥）。
- 已用 `apksigner verify --verbose --print-certs` 验证：v2 签名有效、证书与项目密钥一致；`aapt dump badging` 确认 versionCode 3 / versionName 0.1.2 / minSdk 26 / targetSdk 36。
- 本地存档（本机）：`/sdcard/DSH/BiliMind/release/`；签名密钥离线备份在 `/sdcard/DSH/BiliMind/signing/`（**保密**，勿上传）。

## 4. 测试

- GitHub Actions `unit-tests`：**719 个 JVM 单测，0 失败 / 0 错误 / 0 跳过**（48 个测试套件；上一版 710 个）。
- 新增用例：`PrepareTaskManagerTest`（启动幂等、失败保留、取消、流结束无终态）、`AudioTaskIdTest`（下载页音频任务 id 解析）、OpenAI 兼容请求头 / 流式 Content-Type 回归测试。
- `assemble`：`assembleDebug assembleRelease` 成功；`bilimind-release-0.1.2.apk` 2,405,135 字节、`bilimind-debug-f4c9578.apk` 23,919,065 字节。

## 5. 验证状态（如实说明）

**已验证（有 CI 记录）**：JVM 单测 719 全绿；debug/release APK 构建成功；release APK v2 签名与版本信息正确；本地存档可读。

**未验证**：真机上用真实 DeepSeek Key 跑通「下载音频 → 云端转写 → 总结」完整链路（需要用户真机与网络）；本地 SenseVoice 推理仍未打包运行时与模型。

## 6. 安装

```bash
adb install -r bilimind-release-0.1.2.apk
```

- 从 v0.1.0 / v0.1.1 升级：同一把 release 密钥签名，**可直接覆盖安装**，本地数据保留；卸载重装会丢失本地数据与密钥。
- debug 与 release 包名不同，可并存；debug 覆盖安装同样要求同签名（debug 密钥）。
