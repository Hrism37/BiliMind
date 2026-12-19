# BiliMind v0.1.0 发布说明

- **发布日期**：2026-12-19
- **对应提交**：远端 `6e477d7`（本地 `d03e5f2`；GitHub Actions run `50428368689`，`assemble` 与 `unit-tests` 均 success，耗时 5m42s）
- **应用包名**：release `com.bilimind.app` ／ debug `com.bilimind.app.debug`
- **版本**：`0.1.0` ／ `0.1.0-debug`；**minSdk 26（Android 8.0+）**，targetSdk / compileSdk 36
- **许可证**：项目自身 Apache-2.0（见 [LICENSE](../LICENSE) 与 [NOTICE](../NOTICE)）；第三方组件与模型许可见 [docs/06-许可证清单.md](06-许可证清单.md) 与 [docs/licenses/](licenses/README.md)

## 1. 下载与校验

| 文件 | 大小 | SHA-256 | 说明 |
|---|---:|---|---|
| `bilimind-release-0.1.0.apk` | 2,388,747 字节 | `fd05e91f16270551852bdd2f4a6548c0ec692ef5101ddda34e31aad0e10e268c` | **推荐安装**。R8 混淆 + 资源压缩，项目 release 密钥签名（APK Signature Scheme v2），v1 未启用（minSdk 26 无需） |
| `bilimind-debug-6e477d7.apk` | 23,902,677 字节 | `f665e91946672ad1c0ff42ea469c45d7210f7d598e118477ff86b760ab9079e3` | 测试/排查用。debug 签名、未混淆、未压缩资源，**不可正式分发** |

- 签名证书：`CN=BiliMind, OU=Personal, O=BiliMind, L=Shanghai, ST=Shanghai, C=CN`；SHA-256 指纹 `D7:64:FE:ED:8B:39:AC:5F:A9:DE:8C:58:09:DE:D7:8F:C5:DC:02:1E:92:60:6E:D5:D6:C6:2E:92:69:9B:4E:9F`。
- 校验命令：`sha256sum bilimind-release-0.1.0.apk`；`apksigner verify --verbose --print-certs bilimind-release-0.1.0.apk`。本次发布前已用 `apksigner` 验证：v2 签名有效、证书与项目密钥库一致。
- 本地存档（本机）：`/sdcard/DSH/BiliMind/release/`；签名密钥离线备份在 `/sdcard/DSH/BiliMind/signing/`（**保密**，勿上传）。

## 2. 安装

```bash
adb install -r bilimind-release-0.1.0.apk
```

- 升级覆盖安装必须使用**同一把 release 密钥**签名的 APK；卸载重装会丢失本地数据与密钥。
- debug 与 release 包名不同，可并存；同一设备上的 release 旧包与本包签名一致。
- 权限：`INTERNET`、`ACCESS_NETWORK_STATE`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`POST_NOTIFICATIONS`、`WAKE_LOCK`；**不申请存储权限**（应用私有目录 + 系统分享导出）。

## 3. 本版能力

- **解析**：BV / AV / b23.tv 短链 / 多 P；WBI 签名；`view` / `playurl` / 字幕轨道；「设置 → B 站 Cookie」经 Keystore 加密保存（匿名请求时字幕常不可用，会回退 ASR）。
- **音频与转写**：自研 fMP4 demux（MediaExtractor 不适配 moov/mvex 空 stbl）、MediaCodec AAC 解码、16 kHz 单声道重采样、能量切段；字幕优先；ASR 引擎：DeepSeek 云端（默认可用）、SenseVoice 本地 provider（**无运行时/权重，见限制**）；自动回退 ASR。
- **AI**：DeepSeek / OpenAI 兼容 / WorkBuddy 三种 provider；总结（Map-Reduce 分段、章节、引用、可重新生成）；带引用 RAG 对话（BM25 检索 + 引用 chip 可点击定位时间戳）；阅读页（搜索高亮、字号/行距、位置记忆、TXT/SRT/VTT 导出）。
- **数据与下载**：资料库；Range 探测 + 分块并发 + 断点续传的下载引擎（转写音频下载接入下载页）；Room 12 实体 + DataStore 偏好。
- **模型与账号**：模型增删改、默认模型、连接测试（URL/网络/鉴权/模型/文本/流式 6 项真实探测）；WorkBuddy OAuth 授权（非官方协议，谨慎使用）。
- **界面**：Editorial Minimalism 设计系统、深浅色 + AMOLED 纯黑、Quick Settings 磁贴、系统分享、平板/横竖屏适配。
- **工程**：GitHub Actions 云编译（`assembleDebug assembleRelease` + `testDebugUnitTest`）、708 个 JVM 单测（46 套件，0 失败）、R8 release 构建、`docs/01–07` 文档与许可证清单。

## 4. 验证状态（如实说明）

**已验证（有 CI 记录）**

- `assemble` success：debug 与 release（R8）均编译产出 APK；release 签名经 `apksigner` 校验有效且证书匹配。
- `unit-tests` success：46 个测试套件、708 个用例、0 失败 0 错误 0 跳过（run `50428368689`）。覆盖解析/签名、编解码/导出格式、分块规划、协议序列化、提示词、状态推导、连接测试、RAG 等纯逻辑，详见 [docs/07-测试报告.md](07-测试报告.md) §1.2。

**尚未验证（未在真机运行）**

- B 站线上接口与风控、真实 fMP4 样本 demux、设备 MediaCodec/AudioTrack、Android Keystore 真机行为、ASR 全链路、WorkBuddy 真实登录与对话、通知/前台服务/磁贴/权限流程、UI 逐页走查。
- 手工验证步骤见 [docs/07-测试报告.md](07-测试报告.md) 第 2 节（2.1–2.15）。

## 5. 已知限制与缺口

- **本地 SenseVoice**：仓库只含 provider/wav 工具/配置与反射桥，**不打包 sherpa-onnx 运行时与模型权重**，也不提供模型下载与管理；本地引擎缺失时若开启自动回退会改用 DeepSeek 云端 ASR（默认开启）。详见 README §12.1 与 `docs/asr-feasibility.md`。
- **WorkBuddy**：非官方客户端协议；开放平台目前无移动应用类第三方资质（R-01），授权可能不通过；接口可能变更或触发风控，推荐优先使用 DeepSeek / OpenAI 兼容。
- **合集整体批量处理、离线视频播放、应用商店上架素材/隐私政策页**等未实现；上传/B 站账号体系不在范围内。
- **首页磁铁动画**：用户已澄清「磁铁就是磁贴」，不实施动画；Quick Settings 磁贴已实现。
- 模型生成内容可能不准确，请核对引用与原文；本项目仅供学习与个人内容整理，请只处理你有权访问的内容，不绕过登录/付费/DRM/地区限制。

## 6. 源码与反馈

- 仓库：<https://github.com/Hrism37/BiliMind>（`main` 对应 `6e477d7`）
- 文档入口：[README](../README.md)；[测试报告](07-测试报告.md)；[风险清单](02-风险清单.md)；[许可证清单](06-许可证清单.md)
- 问题反馈：GitHub Issues（请勿粘贴 Cookie、API Key、token 或含个人信息的日志）
