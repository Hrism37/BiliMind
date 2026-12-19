# BiliMind v0.1.1 发布说明

- **发布日期**：2026-12-19
- **对应提交**：远端 `39e75c9`（本地 `f32c4b4`；GitHub Actions run `50430926790`，`assemble` 与 `unit-tests` 均 success；assemble 4m38s、unit-tests 2m33s）
- **应用包名**：release `com.bilimind.app` ／ debug `com.bilimind.app.debug`
- **版本**：`0.1.1` ／ `0.1.1-debug`（versionCode 2）；**minSdk 26（Android 8.0+）**，targetSdk / compileSdk 36
- **许可证**：项目自身 Apache-2.0（见 [LICENSE](../LICENSE) 与 [NOTICE](../NOTICE)）；第三方组件与模型许可见 [docs/06-许可证清单.md](06-许可证清单.md) 与 [docs/licenses/](licenses/README.md)

## 1. 本版变更（相对 v0.1.0）

- **跨进程下载续传（核心修复）**：`DownloadRepository` 新增 `loadSpec(taskId): DownloadSpec?`，从 `download_tasks` 读回入队时持久化的 `url` / 脱敏 `headers`（白名单：Referer / User-Agent / Origin / Accept / Accept-Language，Cookie / Authorization 永不落库）/ `chunkCount` / `concurrency` / 归属信息；`DownloadEngine.resume` 在内存缓存未命中时回落到该方法，按 `.part` 与进度文件断点续传。进程重启后任务重置为暂停，点「继续」即可接着下载；只有任务记录不存在或读不出描述时才会如实提示「缺少下载地址，请重新添加这个下载任务」。
- **测试**：新增 `EngineBackedDownloadRepositoryTest` 2 个用例（进程重启后读库续传成功；`loadSpec` 委托与缺失返回 `null`），并加强「无缓存且无记录时诚实失败、不推进状态机」用例；单测总数 708 → **710**（46 套件，0 失败）。
- **版本**：versionCode 1 → 2，versionName `0.1.0` → `0.1.1`（覆盖安装升级；包名与签名密钥不变）。
- 其余能力、限制与 v0.1.0 相同（见 [v0.1.0 发布说明](release-notes-v0.1.0.md)）。

## 2. 下载与校验

| 文件 | 大小 | SHA-256 | 说明 |
|---|---:|---|---|
| `bilimind-release-0.1.1.apk` | 2,388,747 字节 | `36407a36b34e08b09aa4ed8a7fb415dea6f8d2bb382571680339c568f7e726f9` | **推荐安装**。R8 混淆 + 资源压缩，项目 release 密钥签名（APK Signature Scheme v2），v1 未启用（minSdk 26 无需） |
| `bilimind-debug-39e75c9.apk` | 23,919,061 字节 | `a79c68da7821af1392cd3d1e4a0c062e98908b991eb36261a15ce12267d4c7f9` | 测试/排查用。debug 签名、未混淆、未压缩资源，**不可正式分发** |

- 签名证书：`CN=BiliMind, OU=Personal, O=BiliMind, L=Shanghai, ST=Shanghai, C=CN`；SHA-256 指纹 `D7:64:FE:ED:8B:39:AC:5F:A9:DE:8C:58:09:DE:D7:8F:C5:DC:02:1E:92:60:6E:D5:D6:C6:2E:92:69:9B:4E:9F`（与 v0.1.0 为同一把密钥）。
- 校验命令：`sha256sum bilimind-release-0.1.1.apk`；`apksigner verify --verbose --print-certs bilimind-release-0.1.1.apk`。本次发布前已用 `apksigner` 验证：v2 签名有效、证书与项目密钥库一致；`aapt dump badging` 确认 versionCode 2 / versionName 0.1.1 / minSdk 26 / targetSdk 36；debug APK 的 dex 中确认包含 `loadSpec` 实现。
- 本地存档（本机）：`/sdcard/DSH/BiliMind/release/`；签名密钥离线备份在 `/sdcard/DSH/BiliMind/signing/`（**保密**，勿上传）。

## 3. 安装

```bash
adb install -r bilimind-release-0.1.1.apk
```

- 从 v0.1.0 升级：同一把 release 密钥签名，**可直接覆盖安装**，本地数据保留；卸载重装会丢失本地数据与密钥。
- debug 与 release 包名不同，可并存；debug 覆盖安装同样要求同签名（debug 密钥）。
- 权限：`INTERNET`、`ACCESS_NETWORK_STATE`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS`、`WAKE_LOCK`；**不申请存储权限**（应用私有目录 + 系统分享导出）。

## 4. 验证状态（如实说明）

**已验证（有 CI 记录）**

- `assemble` success：debug 与 release（R8）均编译产出 APK；release 签名经 `apksigner` 校验有效且证书匹配。
- `unit-tests` success：46 个测试套件、**710 个用例、0 失败 0 错误 0 跳过**（run `50430926790`）。逐模块统计见 [docs/07-测试报告.md](07-测试报告.md) §1.2。

**尚未验证（未在真机运行）**

- 跨进程续传的真机实测（杀进程 → 重开 → 点继续 → `.part` 续写与校验）、真实 Range 服务、弱网/直链过期等；
- B 站线上接口与风控、真实 fMP4 样本 demux、设备 MediaCodec、Keystore、ASR 全链路、WorkBuddy 真实登录、通知/前台服务/磁贴/权限流程、UI 逐页走查。
- 手工验证步骤见 [docs/07-测试报告.md](docs/07-测试报告.md) 第 2 节（2.1–2.15）。

## 5. 已知限制与缺口

- **本地 SenseVoice**：仓库只含 provider/wav 工具/配置与反射桥，**不打包 sherpa-onnx 运行时与模型权重**，也不提供模型下载与管理；本地引擎缺失时若开启自动回退会改用 DeepSeek 云端 ASR（默认开启）。
- **下载页不能新建任务**：任务由转写流程创建；下载页管理已有任务（暂停/继续/重试/取消/删除）。
- **WorkBuddy**：非官方客户端协议；开放平台目前无移动应用类第三方资质（R-01），授权可能不通过；接口可能变更或触发风控，推荐优先使用 DeepSeek / OpenAI 兼容。
- **合集整体批量处理、离线视频播放、应用商店上架素材/隐私政策页**等未实现；上传/B 站账号体系不在范围内。
- **首页磁铁动画**：用户已澄清「磁铁就是磁贴」，不实施动画；Quick Settings 磁贴已实现。
- 模型生成内容可能不准确，请核对引用与原文；本项目仅供学习与个人内容整理，请只处理你有权访问的内容，不绕过登录/付费/DRM/地区限制。

## 6. 源码与反馈

- 仓库：<https://github.com/Hrism37/BiliMind>（`main` 对应 `39e75c9`）
- 文档入口：[README](../README.md)；[测试报告](07-测试报告.md)；[风险清单](02-风险清单.md)；[许可证清单](06-许可证清单.md)
- 问题反馈：GitHub Issues（请勿粘贴 Cookie、API Key、token 或含个人信息的日志）
