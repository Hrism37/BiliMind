# 许可证原文存档（第三方，本地 ASR 相关）

> 归档日期：2026-12-19
> 用途：对应 `docs/06-许可证清单.md` 第 7 节「发布前把 LICENSE 原文拉下来存档」的要求，保存与 SenseVoice / sherpa-onnx 相关的上游许可原文，供发布前复核。**本存档不构成法律意见。**

| 文件 | 来源 | 许可 | SHA-256 |
|---|---|---|---|
| `SenseVoice-LICENSE.txt` | `github.com/FunAudioLLM/SenseVoice`（重定向至 `QwenAudio/SenseVoice`）`LICENSE` | MIT（Copyright (c) 2025 FunASR） | `4bc3bffe14ebe38cc67309991e04f92866835eac1c5e2e1abd37163f67c6de5f` |
| `FunASR-MODEL_LICENSE.txt` | `github.com/modelscope/FunASR` `MODEL_LICENSE` | FunASR Model Open Source License Agreement v1.1（中英双语） | `7dba975a2069691db4992b0592d70828b330d2f8a30a71450f4e152a554e84f8` |
| `sherpa-onnx-LICENSE.txt` | `github.com/k2-fsa/sherpa-onnx` `LICENSE` | Apache-2.0 | `cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30` |
| `Silero-VAD-LICENSE.txt` | `github.com/snakers4/silero-vad` `LICENSE` | MIT（Copyright (c) 2020-present Silero Team） | `51c19c8be941a3fb00ccf58f0bf9053de9f7237a0b37327896eabad32dffe873` |
| `ONNXRuntime-LICENSE.txt` | `github.com/microsoft/onnxruntime` `LICENSE` | MIT（Copyright (c) Microsoft Corporation） | `7a69ec43a422a470ab5505c2ad13e0574b19f0a85a5a67a3048c60b4bc2938e7` |

## 核查结论（2026-12-19）

1. **SenseVoice 源码**（`FunAudioLLM/SenseVoice`）：MIT。其 README 明确「源码 MIT；模型权重单独发布，以各模型卡标注的条款为准；第三方转换版与打包制品需分别核对条款」。
2. **官方 SenseVoiceSmall 权重**：Hugging Face 模型卡 `FunAudioLLM/SenseVoiceSmall` 的 YAML 为 `license: other` / `license_name: model-license` / `license_link: https://github.com/modelscope/FunASR/blob/main/MODEL_LICENSE`，即按 **FunASR 模型开源协议 v1.1** 执行：可自由使用、复制、修改、分享；**§2.2 要求署名来源与作者信息、保留相关模型名称**；§3 为责任与风险免责声明；§5 违反条款时许可自动终止。
3. **维护者澄清**（`QwenAudio/SenseVoice` issue #334 评论）：遵守模型协议时允许商用官方 SenseVoiceSmall 权重；§3 不构成额外的「禁止商用」限制；微调衍生权重可保持私有。**该澄清仅适用于官方权重**。
4. **ModelScope `iic/SenseVoiceSmall` 元数据不一致**：其 API `License` 字段标注 `Apache License 2.0`，与 HF 模型卡/FunASR 模型开源协议不一致。发布前以 FunASR MODEL_LICENSE（较具体、且为 HF 模型卡所指）为准，并保留两份证据；如需更稳妥，可直接联系上游确认。
5. **sherpa-onnx 转换版**（`csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17`）：仓库 `LICENSE` 仅写 `Ref to https://github.com/modelscope/FunASR?tab=readme-ov-file#license`，README 注明由 `FunAudioLLM/SenseVoice` 转换，**无独立许可文本**；属第三方转换版本，分发前需另行核对其条款。
6. **sherpa-onnx 代码**：Apache-2.0（随包分发时保留 LICENSE/NOTICE 声明）；**ONNX Runtime**：MIT（Microsoft，原文已存档；未在本仓库打包，引入时按实际版本核对）；**Silero VAD 模型**（`silero_vad.onnx`，snakers4/silero-vad）：MIT，原文已存档。
7. **当前仓库状态**：不打包模型权重、不提供模型下载、不打包 sherpa-onnx 运行时。若后续分发官方或转换权重，须完成：满足 FunASR MODEL_LICENSE §2.2 的署名/模型名称要求、复核转换版条款、在「关于/开源许可」页展示来源与许可，并在本目录补存对应版本原文与校验和。

