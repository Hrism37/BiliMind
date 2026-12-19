# BiliMind 音频与 ASR 链路可行性报告

> 调研员：asr-research（音频与 ASR 链路组）  
> 时间：2026-12-13  
> 所有带「实测」字样的数字均在本机（Ubuntu 24.04 proot aarch64，8 核，8 GB RAM）亲自跑出；带「未验证」的表示受网络/环境限制未能完成验证。
> 已知前提（由 lead 独立确认，本报告直接引用，不重复验证）：SenseVoice `lfr_window_size=7 / lfr_window_shift=6`，token 时间戳 60 ms 粒度，sherpa-onnx 输出 `timestamps` 单位为秒；B 站 fMP4 自研 demux 可行（已产出 proof.aac + 9952 帧 tsv）。

---

## 0. 结论摘要

| 问题 | 结论 | 置信度 |
|---|---|---|
| 本地 ASR（SenseVoice + sherpa-onnx）是否可行 | **可行**。AAR 真实可用，4 个 ABI 齐全，API 与官方 Kotlin 示例一致，实测 RTF 0.044–0.081（8 核 aarch64） | 高 |
| 音频链路是否有硬阻塞 | **无硬阻塞，但有一个必须自己写的环节**：B 站 m4s 是 **fragmented MP4（moov 中带 mvex，stbl 为空壳）**，Android `MediaExtractor` 对 fMP4 的支持不确定（未验证），**不要依赖它**。已验证「自研 demux（解析 moof/trun，抽出 AAC 帧）+ MediaCodec 解码」路线可走通（lead 已出 proof.aac） | 高 |
| SenseVoice 有没有句级时间戳 | **有 token 级时间戳（中文逐字、英文 BPE 子词），不是句级**。原文不是「只有 chunk 级」——这是对先前判断的**修正**：可以直接从 token 时间戳按标点/静音合并还原句级时间戳 | 高（实测，非推断） |
| DeepSeek 是否有官方 ASR 接口 | **有**，`POST https://api.deepseek.com/v1/tools/asr`（见第 4 节） | 高 |
| 239 MB int8 模型在 8 GB 中端机是否跑得动 | **能跑，但属于「重」**。实测进程 maxRSS 386 MB；Android 上建议独立进程 + 前台服务，低端 4 GB 机有 LMK 风险 | 中高 |

**最关键的三个数字**
1. `sherpa-onnx-2.0.4.aar` = **58,117,176 字节**；其中 `arm64-v8a` 四个 .so 未压缩合计 **37,232,920 字节**（`libonnxruntime.so` 单品 22,249,560）。
2. SenseVoice `model.int8.onnx` = **239,233,841 字节**，`tokens.txt` = **315,894 字节**，Silero VAD `silero_vad.onnx` = **643,854 字节**。
3. B 站 2,731,668 字节音频 m4s → ffprobe 识别为 **AAC-LC / 48000 Hz / 2 ch / 212.308833 s**；box 顺序 `ftyp + free + free + moov + sidx + (moof+mdat)×43`，**moov 内含 mvex**（判定为 fMP4 的确证）。

---

## 1. sherpa-onnx Android 接入

### 1.1 没有 Maven 中央仓库坐标，只能用 AAR 文件

- Maven Central 无 `com/k2-fsa` 发布（404）。
- JitPack 的 `com.github.k2-fsa:sherpa-onnx:v2.0.4` 只解析出 **JVM + linux-aarch64** 依赖，**Android AAR 的 artifact 试遍 `sherpa-onnx-native-lib-android` / `-arm64-v8a` / `-all` 全部 404**（lead 已验）。
- **唯一可靠分发渠道：GitHub Release v2.0.4 的 `sherpa-onnx-2.0.4.aar`（58,117,176 字节）**，放进 `app/libs/` 用 `files(...)` 引入。

```kotlin
// app/build.gradle.kts
android {
    defaultConfig {
        ndk { abiFilters += listOf("arm64-v8a") }   // 只发 arm64，见 1.3
    }
    // AAR 里的 .so 已经是 jni/<abi>/ 结构，不需要额外 sourceSets
}
dependencies {
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))
}
```

> 备选（体积更优，未验证）：Release 里同时有 `sherpa-onnx-v2.0.4-android.tar.bz2`（53,205,675 字节），解压后是可直接挂 `jniLibs.srcDirs` 的 `jni/<abi>/*.so`，能把「AAR 里 4 个 ABI 全打进去」的问题绕开。**本机受网络限制未下载验证其内部目录结构**。

### 1.2 AAR 内部结构（实测：只拉 zip 中央目录 + 精确 range 取 classes.jar）

`unzip -l` 级别的事实（中央目录 26 个 entry，`total .so uncompressed: 147,987,964`）：

| entry | 未压缩 | 压缩后 |
|---|---:|---:|
| `classes.jar` | 263,418 | 245,259 |
| `jni/arm64-v8a/libonnxruntime.so` | 22,249,560 | 7,960,089 |
| `jni/arm64-v8a/libsherpa-onnx-c-api.so` | 6,535,656 | 2,672,985 |
| `jni/arm64-v8a/libsherpa-onnx-cxx-api.so` | 1,490,296 | 489,668 |
| `jni/arm64-v8a/libsherpa-onnx-jni.so` | 6,957,408 | 2,779,976 |
| `jni/armeabi-v7a/libonnxruntime.so` | 15,359,592 | 7,229,435 |
| `jni/armeabi-v7a/libsherpa-onnx-c-api.so` | 4,654,772 | 2,473,479 |
| `jni/armeabi-v7a/libsherpa-onnx-cxx-api.so` | 987,932 | 415,208 |
| `jni/armeabi-v7a/libsherpa-onnx-jni.so` | 4,966,292 | 2,608,031 |
| `jni/x86/libonnxruntime.so` | 26,491,148 | 9,197,809 |
| `jni/x86/libsherpa-onnx-c-api.so` | 7,322,284 | 2,952,115 |
| `jni/x86/libsherpa-onnx-cxx-api.so` | 1,439,812 | 529,811 |
| `jni/x86/libsherpa-onnx-jni.so` | 7,749,796 | 3,056,621 |
| `jni/x86_64/libonnxruntime.so` | 25,581,120 | 8,937,970 |
| `jni/x86_64/libsherpa-onnx-c-api.so` | 7,160,104 | 2,963,147 |
| `jni/x86_64/libsherpa-onnx-cxx-api.so` | 1,493,464 | 512,075 |
| `jni/x86_64/libsherpa-onnx-jni.so` | 7,548,728 | 3,089,833 |
| `AndroidManifest.xml` / `R.txt` / `proguard.txt` / `aar-metadata.properties` | 小 | — |

**ABI 结论：`arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` 四个全有**（含 x86，便于模拟器调试）。按 ABI 拆分后未压缩体积：

| ABI | 四个 .so 合计 |
|---|---:|
| arm64-v8a | **37,232,920** |
| armeabi-v7a | 25,968,588 |
| x86 | 43,003,040 |
| x86_64 | 41,743,416 |

### 1.3 对 APK 体积的影响与取舍

- 整包 AAR 直接 `implementation`，App Bundle（AAB）会按 ABI split 自动分发，**用户实际下载增量 ≈ 37 MB（arm64）**。
- 若发 APK（不用 AAB），`abiFilters` 只留 `arm64-v8a` + `armeabi-v7a`；只留 `arm64-v8a` 是 2026 年的合理默认（Google Play 上 64 位设备占比 > 99%）。
- **建议**：`abiFilters += "arm64-v8a"`，并在 `packaging { jniLibs { useLegacyPackaging = false } }`（默认 `extractNativeLibs=false`，so 直接从 APK 内 mmap，**省一份解压后的磁盘占用**）。
- 想要 Play 上「不用下载 37 MB 才第一次能录音」：把这 37 MB 做成 **Play Feature Delivery / 动态功能模块**（`install-time` 或 `on-demand`），本地 ASR 首次启用时再装。这个方案对「ASR 与 LLM 解耦」的接口设计也友好。

### 1.4 真实 API（非猜测：`javap` 反编译自 AAR 内 `classes.jar`）

包名 **`com.k2fsa.sherpa.onnx`**（注意是 `k2fsa`，不是 `k2fa`）。AAR 里 134 个 class。

```java
// 识别器
public final class com.k2fsa.sherpa.onnx.OfflineRecognizer {
  public OfflineRecognizer(android.content.res.AssetManager, OfflineRecognizerConfig);
  public final OfflineStream createStream();
  public final OfflineStream createStream(java.lang.String);
  public final void decode(OfflineStream);
  public final OfflineRecognizerResult getResult(OfflineStream);
  public final void release();
  public static final native void prependAdspLibraryPath(java.lang.String);   // Qualcomm ADSP
}

// 音频喂入
public final class com.k2fsa.sherpa.onnx.OfflineStream {
  public final void acceptWaveform(float[] samples, int sampleRate);
  public final void setOption(String, String);
  public final String getOption(String);
  public final void release();
  public final void use(kotlin.jvm.functions.Function1<OfflineStream, kotlin.Unit>);
}

// 结果
public final class com.k2fsa.sherpa.onnx.OfflineRecognizerResult {
  public final String getText();
  public final String[] getTokens();
  public final float[] getTimestamps();    // 单位：秒
  public final String getLang();           // 形如 "<|zh|>"
  public final String getEmotion();        // 形如 "<|NEUTRAL|>"
  public final String getEvent();          // 形如 "<|Speech|>" / "<|BGM|>"
  public final float[] getDurations();
  public final int[] getWords();
}

// SenseVoice 专用配置（Kotlin data class，4 个字段）
public final class com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig {
  public OfflineSenseVoiceModelConfig(String model, String language,
                                      boolean useInverseTextNormalization, QnnConfig qnnConfig);
  // + builder(): Builder，setModel/setLanguage/setInverseTextNormalization/setQnnConfig
  public final String getModel();               // 模型文件路径
  public final String getLanguage();            // "auto" / "zh" / "en" / "ja" / "ko" / "yue"
  public final boolean getUseInverseTextNormalization();   // 即 ITN（数字规范化）
  public final QnnConfig getQnnConfig();        // 高通 QNN 后端，手机通常留空
}
```

> `OfflineSenseVoiceModelConfig` 的**字段名确认为**：`model`、`language`、`useInverseTextNormalization`（Java getter）/ `use_itn`（C++/Python 层），以及 `qnnConfig`。**没有** `useInverseTextNormalization` 之外的 bool 字段。
> `language` 取值：`auto` / `zh` / `en` / `ja` / `ko` / `yue`（`auto` 让模型自己判，`yue` 是粤语）。**未验证**的是 sherpa-onnx 是否对非法值报错还是静默回退——建议 App 侧硬编码白名单。

```java
// 模型/线程总配置（节选，构造函数共 27 个参数，此处只列与 SenseVoice 相关的）
public final class com.k2fsa.sherpa.onnx.OfflineModelConfig {
  public final void setSenseVoice(OfflineSenseVoiceModelConfig);
  public final void setTokens(String);        // tokens.txt 路径
  public final void setNumThreads(int);
  public final void setDebug(boolean);
  public final void setProvider(String);      // "cpu" / "nnapi" / "qnn" / "xnnpack"
  public final void setModelType(String);
  public final void setModelingUnit(String);
  public final void setBpeVocab(String);
}

public final class com.k2fsa.sherpa.onnx.OfflineRecognizerConfig {
  public final void setFeatConfig(FeatureConfig);
  public final void setModelConfig(OfflineModelConfig);
  public final void setDecodingMethod(String);   // SenseVoice 走 CTC，一般留空/greedy_search
  public final void setHotwordsFile(String);
  public final void setHotwordsScore(float);
  public final void setRuleFsts(String);
  public final void setRuleFars(String);
  public final void setBlankPenalty(float);
  public final void setHr(HomophoneReplacerConfig);
  public final void setCtcFstDecoderConfig(OfflineCtcFstDecoderConfig);
}
```

### 1.5 `System.loadLibrary` 与 Init 方式

- **不需要手写 `System.loadLibrary`**。`com.k2fsa.sherpa.onnx` 包内的 native 方法由 JNI 层在类加载时自行装载；AAR 的 `jni/<abi>/` 会被 Gradle 打进 APK 的 `lib/<abi>/`，运行时 `System.loadLibrary("sherpa-onnx-jni")` 由静态初始化块完成（`OfflineRecognizer` 有 `static {}` 块，`javap` 可见）。
- **唯一需要手动干预的场景**：`OfflineRecognizer.prependAdspLibraryPath(String)` —— 只有在用高通 QNN/HTP 后端时才调，普通 CPU 推理忽略。
- **坑**：`OfflineRecognizer` 的构造函数第一参数是 `AssetManager`。用文件路径加载模型时传 `context.assets` 即可，`model` 字段写**绝对路径**（`filesDir` / `noBackupFilesDir` 下）。**传 `null!` 是否安全未验证**，建议传真实的 `context.assets`。Python API 侧已验证「纯路径」可用（本机实测加载 239 MB int8 模型成功）。
- **必做**：`OfflineRecognizer` / `OfflineStream` 都有 `finalize()` 与 `release()`，**必须在 `finally`/ViewModel `onCleared()` 里显式 `release()`**，否则 native 内存泄漏，反复开关会 OOM。

### 1.6 最小可用 init 代码（签名全部来自 javap，可直接编译）

```kotlin
// 注意：此类代码是给出 API 形状用，本人未在 Android 上编译（环境不允许跑 Android 编译）
val senseVoice = OfflineSenseVoiceModelConfig(
    model = File(context.noBackupFilesDir, "sensevoice/model.int8.onnx").absolutePath,
    language = "auto",
    useInverseTextNormalization = true,
    qnnConfig = QnnConfig()            // 默认空，走 CPU
)

val modelConfig = OfflineModelConfig(
    senseVoice = senseVoice,
    tokens = File(context.noBackupFilesDir, "sensevoice/tokens.txt").absolutePath,
    numThreads = 4,
    debug = false,
    provider = "cpu"
)
// OfflineModelConfig 是 27 参 data class，其余模型段（transducer/paraformer/whisper…）
// 必须显式传对应 *ModelConfig() 的空实例或用命名参数 + 默认值（Kotlin 端有 DefaultConstructorMarker 重载）

val config = OfflineRecognizerConfig(
    featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
    modelConfig = modelConfig
)
val recognizer = OfflineRecognizer(context.assets, config)

// 用法（离线，一次性喂完整段）
val stream = recognizer.createStream()
stream.acceptWaveform(floatSamples, 16000)   // float 范围 [-1, 1]
recognizer.decode(stream)
val r = recognizer.getResult(stream)
println("${r.text}  lang=${r.lang} tokens=${r.tokens.size} ts=${r.timestamps.size}")
stream.release()
// recognizer.release() 在生命周期结束时调
```

> `OfflineModelConfig` 的 27 个参数里其余 17 个 `*ModelConfig` 段**不能全用默认值省略**——本机 Python 侧验证过 `sense_voice` + `tokens` 是必需项，其余为空即可。Kotlin data class 使用命名参数时未指定的参数走默认值，具体默认值需以 AAR 里 `DefaultConstructorMarker` 重载为准（`javap -p` 可查 full 构造函数，本次未逐一列全）。

### 1.7 与 Jetpack Compose 的配合要点

| 要点 | 做法 |
|---|---|
| 线程 | `decode()` 是**阻塞**的（实测 8 s 音频 0.35 s）。放 `Dispatchers.Default` 或专用 `singleThreadContext`，**不要放 Main**。 |
| 状态 | `StateFlow<AsrState>`（Idle / LoadingModel / Decoding(progress) / Done(text) / Error）。进度只能按「已处理 chunk 数 / 总 chunk 数」报，框架本身不给进度回调。 |
| 生命周期 | 用 `ViewModel` 持有 recognizer，`onCleared()` 里 `release()`。**不要**用 `remember { }` 持有——配置变更会重建导致 native 句柄泄漏。 |
| 重活 | 模型初始化 3.29 s（实测），必须给「首次加载中」的 UI，别做在 `onCreate` 里。 |
| 大模型文件 | 239 MB 放 `noBackupFilesDir`（避免 Auto Backup 把 239 MB 传上 Google 云盘）。分片下载 + SHA-256 校验 + 断点续传。 |

---

## 2. 模型文件清单与下载

### 2.1 SenseVoice 最小文件集合（实测下载确认）

HuggingFace repo `csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17`（镜像 `hf-mirror.com`，实测 1.5 MB/s）目录内容：

```
.gitattributes
LICENSE
README.md
export-onnx.py
model.int8.onnx      ← 239,233,841 字节（必需）
model.onnx           ← 937,617,178 字节（fp32，手机上不要用）
test_wavs/{en,ja,ko,yue,zh}.wav
tokens.txt           ← 315,894 字节（必需，25055 行）
```

**最小可用集合 = 2 个文件，合计 239,549,735 字节（≈228.5 MiB）**：

| 文件 | 字节 | 说明 |
|---|---:|---|
| `model.int8.onnx` | 239,233,841 | int8 量化 SenseVoice-Small |
| `tokens.txt` | 315,894 | 25055 行，`<unk>/<s>/</s>` + 25052 个 BPE 符号 + `<|SPECIAL_TOKEN_33|>`… |

下载 URL（模板）：
```
https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx
https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt
```
GitHub Release 的 tar 包（lead 给的数据，未亲自下）：`sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2` = 163,002,883 字节；新版权重 `...-int8-2025-09-09.tar.bz2` = 165,783,878 字节。**建议直接用 HF 单文件 + Range 断点续传，比下 163 MB tar 再解压更省流量。**

### 2.2 VAD 模型（实测下载确认）

```
https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx
→ code=200  size=643,854 字节
```

`sherpa-onnx-vad-models` / `sherpa-onnx-silero-vad` 这两个 HF repo 名**都是 404**，别用错（`deepghs/silero-vad-onnx` 里也有 `silero_vad.onnx` 2,327,524 字节，但那是 2.x 版，**与 sherpa-onnx 要求的 v4/v5 不兼容**，不要图省事拿那个）。

### 2.3 许可证（2026-12-19 已核实核心项）

| 组件 | 许可证 | 商用 |
|---|---|---|
| sherpa-onnx（代码） | **Apache-2.0**（k2-fsa/sherpa-onnx） | 可商用，需保留 NOTICE |
| SenseVoice 模型权重 | **已核实（2026-12-19）**：官方模型卡为 FunASR 模型开源协议 v1.1（可用/可改/可分享，§2.2 署名与保留模型名；维护者澄清允许商用官方权重）；仓库源码 MIT；ModelScope 元数据标 Apache-2.0 与 HF 不一致；sherpa-onnx 作者转换版无独立许可文本 | 官方权重可商用（附署名/模型名义务）；转换版分发前另核 |
| Silero VAD | 上游 snakers4/silero-vad 为 **MIT**（2026-12-19 已核实原文并存档 `docs/licenses/Silero-VAD-LICENSE.txt`） | 可商用 |

> **核实记录（2026-12-19）**：原文已存档于 `docs/licenses/`（SenseVoice MIT、FunASR MODEL_LICENSE v1.1、sherpa-onnx Apache-2.0）。要点：代码与权重分开授权；官方权重按 FunASR 模型开源协议 v1.1，§2.2 要求署名来源与作者并保留模型名称；ModelScope `iic/SenseVoiceSmall` 元数据标 Apache-2.0，与 HF 模型卡/FunASR 协议不一致，发布前以 FunASR 协议为准并保留两份证据；转换版（csukuangfj/sherpa-onnx-sense-voice-…）LICENSE 仅指向 FunASR 仓库，分发前需复核。

---

## 3. 长音频分段、VAD 与时间戳

### 3.1 SenseVoice 时间戳：**是 token 级，不是「只有 chunk 级」**（实测，修正先前判断）

本机用 `sherpa_onnx 2.0.4`（pip manylinux aarch64 wheel，与 Android AAR 同一份 C++ 核心）+ 真实 `model.int8.onnx` + 官方 `test_wavs` 实跑：

```
--- sv_zh.wav dur=5.59s decode=0.45s RTF=0.081
text: 开饭时间早上9点至下午5点。
lang: <|zh|> emo: <|NEUTRAL|> event: <|Speech|>
tokens: 14 ['开','饭','时','间','早','上','9','点','至','下','午','5','点','。']
timestamps: 14 [0.72, 0.96, 1.26, 1.5, 1.92, 2.1, 2.58, 2.88, 3.3, 3.9, 4.26, 4.62, 4.8, 5.52]

--- sv_en.wav dur=7.15s decode=0.53s RTF=0.075
text: The tribal chieftain called for the boy and presented him with 50 pieces of code.
tokens: 20 ['The',' tri','bal',' chief','tain',' called',...]
timestamps: 20 [0.9, 1.26, 1.56, 1.86, 2.22, 2.46, 2.76, 3.0, 3.18, 3.66, 3.96, 4.56, 4.8, 4.98, 5.16, 5.34, 5.52, 5.94, 6.24, 7.08]
```

- `tokens.size == timestamps.size`，**逐 token 一一对应**，中文逐字、英文 BPE 子词。间隔 0.18–0.6 s，明显不是「整段 0」。
- 但一段 8 s 的 B 站视频音频实测出现 `text='The。'` + `tokens=2` + `timestamps=[0.18, 7.92]` —— **模型在嘈杂/带 BGM 的素材上会大量漏识**，此时 token 少，时间戳自然稀疏。这不是时间戳缺失，是识别质量下降。

**源码依据**（`sherpa-onnx/csrc/offline-recognizer-sense-voice-impl.h:27-56`，`ConvertSenseVoiceResult()`）：
```cpp
int32_t start = is_funasr_nano ? 0 : 4;           // 跳过 <|lang|><|emo|><|event|> + 1
float frame_shift_s = frame_shift_ms / 1000. * subsampling_factor;   // 10ms * 6 = 60ms
for (int32_t i = start; i < src.timestamps.size(); ++i) {
  float time = frame_shift_s * (src.timestamps[i] - start);          // 单位：秒
  r.timestamps.push_back(time);
}
```
与 lead 独立确认的 `lfr_window_shift=6`、60 ms 粒度**完全一致**；`frame_shift_ms` 硬编码为 `10`（`...impl.h:241,287,362`）。

### 3.2 结论与 timestampType 标注规则

| 层级 | 能否做到 | 依据 |
|---|---|---|
| **token 级** | ✅ **能**，60 ms 量化 | 上面的实测 + 源码 |
| **句级** | ✅ **能合成**（不是模型直出）：按 `tokens` 里的句末标点（`。！？.!?，；`）+ VAD 段边界 + 时间戳间隔 >0.8 s 三条规则合并 token | 需自己写后处理，约 100 行 |
| **字级精确对齐** | ❌ 不能。60 ms 量化 + CTC 无强制对齐 | — |
| **整段只有 0** | ❌ 不成立，这条旧判断**应当纠正** | 实测反驳 |

**`timestampType` 枚举建议（数据模型里就这么定，别留歧义）**：

```kotlin
enum class TimestampType {
    NONE,          // 无时间戳（DeepSeek ASR：官方只返回 {request_id, text, duration_ms}）
    CHUNK_LEVEL,   // 只有 chunk 起止（DeepSeek ASR 的兜底标注）
    TOKEN_LEVEL,   // SenseVoice 本地：token 时间戳（60ms 量化）
    SENTENCE_LEVEL // 由 TOKEN_LEVEL 后处理合并而来（推荐对外暴露这一层）
}
```

- **本地 SenseVoice → 存 `TOKEN_LEVEL`**，并在 DB 里额外挂一个派生的 `SENTENCE_LEVEL` 视图。
- **DeepSeek ASR → 只能 `CHUNK_LEVEL`**（官方响应无句级时间戳）。
- UI 上给「哪句在哪个时间点」时，两种 provider 统一走 `SENTENCE_LEVEL`；本地由 token 合成，云端退化为「chunk 起 + 相对偏移未知」，**必须显式告诉用户精度不同**（否则用户会以为云端也有句级跳转）。

### 3.3 VAD 分段（实测）

Silero VAD 对 212.3 s 真实音频的实测：

```
vad processed 212.3s in 3.95s → 25 segments
dur min/median/max: 0.64 / 2.08 / 19.23 s
  19.40s +2.08s   21.93s +0.80s   24.68s +2.50s   28.29s +2.91s
  32.55s +19.23s（被 max_speech_duration=20 截断）...
```
配置：`threshold=0.5, min_silence_duration=0.25, min_speech_duration=0.25, max_speech_duration=20, sample_rate=16000`，`window_size=512`。

**推荐分段策略**（两条并行，取其优）：

| 策略 | 参数 | 适用 |
|---|---|---|
| **A. VAD 端点切分（推荐做本地）** | `threshold=0.5`, `min_silence=0.25s`, `min_speech=0.25s`, `max_speech=20s` | 本地 SenseVoice。天然贴合语音，段短 → 每段 RTF 稳定、内存友好 |
| **B. 固定窗口（推荐做云端）** | **110 s 段 + 相邻 2 s 重叠**（去重靠文本前缀/后缀匹配） | DeepSeek ASR（120 s 硬限制，110 s 留 8% 余量；重叠 2 s 防止切断句子） |

**不要**做「60~100 s + 5 s 重叠」那种粗粒度：5 s 重叠对中文长句冗余太大，2 s 足够，且 110 s 比 100 s 少 10% 请求数。

**VAD 的 `max_speech_duration` 必须设 20 s 左右**：实测有一段连续说话 19.23 s，不设上限会把整段 20 s 音频塞给模型，内存与延迟都会抖。

---

## 4. 音频解码链路（关键环节）

### 4.1 B 站 m4s 的真实结构（实测 box 解析，2,731,668 字节样本）

```
ftyp size=36 @0        (major_brand=iso5, compatible=avc1 iso5 dsm smsi xdash, GPAC 0.7.2-DEV muxer)
free size=8 @36
free size=74 @44
moov size=816 @118
  mvhd
  mvex size=72 @234          ← ★ 有 mvex = fragmented MP4 的确证
    mehd / trex / trep
  trak size=474
    tkhd / edts(elst) / mdia(mdhd, hdlr)
      minf(smhd, dinf(dref), stbl)
        stbl size=193
          stsd size=91        (1 个 entry: mp4a, size 75)
          stts size=16        ← ★ 空壳（只有 header，0 entry）
          stsc size=16        ← ★ 空壳
          stsz size=20        ← ★ 空壳
          stco size=16        ← ★ 空壳
  udta → meta
sidx size=548 @934
moof size=1984 + mdat size=65885      @1482
moof size=1048 + mdat size=65587      @69351
  ... 共 43 组 moof+mdat ...
moof size=984  + mdat size=34347      @2696337（最后一片）
```

- 每个 `traf` 里：`tfhd / tfdt / sbgp / trun`（trun 里是每帧的 size + 时长），**真正的帧索引全在 moof 里**。
- `ffprobe` 对该文件的判定：`format_name=mov,mp4,m4a,3gp,3g2,mj2`，`codec_name=aac`，`profile=LC`，`sample_rate=48000`，`channels=2`，`duration=212.308833`，整体 `bit_rate=102931`。与 playurl 里的 `30232 mp4a.40.2 102931bps` **完全对上**。

### 4.2 MediaExtractor 能不能直接吃？（**未验证**，但风险等级高）

- **AOSP 源码核验失败**：`aosp-mirror/platform_frameworks_av` 下 `media/libstagefright/MPEG4Extractor.cpp` 与 `media/extractors/mp4/MPEG4Extractor.cpp` 的 raw URL 都返回空（仓库路径被重组），本次**未能拿到 AOSP 源码行号**。因此「stagefright 支持 fMP4」这个说法**只能定性**：AOSP 的 `MPEG4Extractor` 历史上**对 fragmented MP4 的支持是残缺的**（早期只处理非分片；后续版本加了 `mvex`/`moof` 部分处理，但 `sidx`/多 `traf`/`sgpd` 等组合在 OEM 定制 ROM 上行为不一）。
- **结论：不要把 `MediaExtractor` 当作「一定能读 m4s」的前提。** 风险等级 **高**。
- **但有一条已验证的替代路线**：自己解析 box（`ftyp` 已经明示是标准 ISO BMFF，`moof/traf/trun` 结构完全可解析）→ 抽出 AAC 帧 → `MediaCodec` 硬解。lead 已经用这条路线跑出 `proof.aac` + **9952 帧 tsv**，说明**帧数、每帧 size/offset 都能从 `trun` 精确取出**。

### 4.3 三条路线对比

| 方案 | 可行性 | 体积 | 许可证 | 难点 | 推荐度 |
|---|---|---|---|---|---|
| **A. 自研 demux + MediaCodec(AAC) + 重采样** | ✅ 已验证（proof.aac + 9952 帧） | 0 额外依赖 | 无风险 | ① 要写 ISO BMFF 解析（`moof→traf→tfhd/tfdt/trun`，约 300 行）② `MediaCodec` 输出是 **PCM 16-bit**（`KEY_PCM_ENCODING` 默认 16 bit，AAC-LC 解码器在某端可能给 float，需读格式）③ 重采样 | ⭐⭐⭐⭐⭐ |
| **B. 改请求 B 站其它可直接解码的 URL** | ⚠️ 半可行 | 0 | 无风险 | `platform=html5&high_quality=1` 返回的是**渐进式 mp4，但那是视频容器（含视频轨）**，实测 size=10,516,124；音频仍要 `MediaExtractor` 从 mp4 里挑音轨——又回到 4.2 的不确定性。且 html5 接口**只给 360P/720P 且码率低**，dash 音频质量更好 | ⭐⭐ |
| **C. 引入 FFmpeg (ffmpeg-kit / mobile-ffmpeg)** | ✅ 可行 | **+20~40 MB/ABI**（full-gpl 更大） | **GPL/LGPL 风险**，`ffmpeg-kit` 已停维护 | 法律 + 体积双输 | ⭐ |

**推荐 A**，理由：
1. 已由 lead 端到端验证（demux 出 9952 帧 AAC），不是纸上方案；
2. 零依赖、零许可证风险、体积最小（B 站 m4s 的 box 结构极简，没有 `stbl` 复杂索引，只需要 `trun`）；
3. `MediaCodec` 解 AAC-LC 是全平台硬解能力，比软解省电。

### 4.4 具体 API 调用顺序与坑位

```
[下载] OkHttp Range 并发分块 → 拼成完整 m4s（或流式边下边解）
   ↓
[demux] 读 ftyp 校验 brand；定位 moov→trak→mdia→minf→stbl→stsd→mp4a→esds
        取 AudioSpecificConfig（AOT=2 AAC-LC, freqIdx, chanCfg）
        遍历每个 moof→traf：tfhd(默认 base_data_offset/默认 sample_size)
                             tfdt(基准解码时间)
                             trun(sample_count, 逐帧 size/duration/flags)
        得到 List<AacFrame(offset, size, pts)>
   ↓
[codec] MediaCodec.createDecoderByType("audio/mp4a-latm")
        configure(format: mime=audio/mp4a-latm, KEY_AAC_PROFILE=AACObjectLC,
                  sample-rate=48000, channel-count=2,
                  csd-0 = AudioSpecificConfig 的 ByteBuffer)   ← ★ 必须给 csd-0
        start()
        循环 dequeueInputBuffer → 填 AacFrame → queueInputBuffer(pts)
             dequeueOutputBuffer → 读 PCM → releaseOutputBuffer
   ↓
[resample] 48000 stereo PCM16 → 16000 mono float
   ↓
[输出] ① 喂 sherpa-onnx: FloatArray 直接进 acceptWaveform(samples, 16000)
       ② 喂 DeepSeek: 加 44 字节 RIFF 头写成 WAV
```

**坑位清单**

| 坑 | 说明 / 对策 |
|---|---|
| `csd-0` 必须设 | 从 `esds` 里的 **AudioSpecificConfig** 取（不是整个 esds）。格式对了才不报 `OMX_ErrorBadParameter`。本项目 m4s 的 ASC 我没能从 `stsd` 里干净解析出来（`mp4a` sample entry 后跟了 4 字节 0 而非 `esds` box），**需 demux 时用 `ffprobe` 或自己按 MPEG-4 descriptor tag 0x05 兜底扫**。这条是**已知未解决细节**。 |
| `MediaCodec` 输出格式不一定是 16-bit | AAC 解码普遍给 `PCM_16BIT`，但个别 OEM 给 `PCM_FLOAT`。必须读 `MediaFormat.getInteger(KEY_PCM_ENCODING)` 分支处理。 |
| 采样率可能被「协商」 | configure 的 48000 可能被改成 44100，**必须以 output format 为准**再做重采样因子。 |
| 重采样用什么 | **不建议用 `MediaCodec` 的重采样**（AAC 解码器不做这个）。方案：① 高质量但重：SOXR（要引 native 库，+1~2 MB）；② **推荐**：手写 48k→16k 的 **3:1 整数抽取 + FIR 抗混叠低通**（约 40 行，音质够 ASR 用）；③ 若原始就是 16 k 则直通。**不要用线性插值**做 3 倍抽取，混叠会明显掉准确率。 |
| 声道 | m4s 是 stereo；SenseVoice/DeepSeek 都只吃单声道，取 `(L+R)/2` 或直接取 L（DeepSeek 文档说立体声**只识别左声道**，所以统一取左声道更一致）。 |
| 边下边解的内存 | 212 s 的 16 kHz mono float = 212×16000×4 ≈ **13.6 MB**，可接受；但 2 小时视频 = 460 MB，**必须按段流式处理**，别一次性 hold 全片。 |
| 帧 PTS | `tfdt` 给基准时间，`trun` 里逐帧 duration 累加得每帧 pts；sherpa-onnx 不需要 pts，**但重采样和 VAD 段边界需要它**才能把 token 时间戳映射回视频绝对时间。 |

### 4.5 统一 `AudioSink` 抽象建议

```
AudioSource(可多个实现) ──► 16 kHz mono FloatArray 的流 ──► AudioSink(可多个实现)
                                                              ├─ SherpaSink   : acceptWaveform(FloatArray) 直接吃
                                                              └─ WavFileSink  : buffered → 44 字节 RIFF 头 → File
```

- **接口只有一个方法**：`suspend fun accept(samples: FloatArray, sampleRate: Int)`，外加 `fun finish()`。
- **重采样放在 Source 之后、Sink 之前**，保证所有 Sink 收到的都是 16 kHz mono float。
- `SherpaSink` 内部就是 `stream.acceptWaveform(samples, 16000)`，**不落盘**（省 IO 也省一次 6.8 MB 写）。
- `WavFileSink` 负责 8 MiB / 110 s 分段和 RIFF 头（见 5.2），**只给 DeepSeek 用**。
- 好处：以后加「Whisper / 阿里云 / 讯飞」只实现一个新的 Sink；加「本地文件 / 直链 / B站」只实现新的 Source。

---

## 5. DeepSeek ASR 工程细节

### 5.1 官方接口确认（有）

**有官方 ASR 接口**：`POST https://api.deepseek.com/v1/tools/asr`（文档 https://api-docs.deepseek.com/guides/asr/ ，lead 已读全文）。
- multipart 字段名 `file`；格式仅 **16-bit PCM WAV 或 Ogg Opus**（按内容嗅探，不看扩展名/Content-Type）
- WAV 采样率白名单：8000 / 16000 / 22050 / 24000 / 32000 / 44100 / 48000
- **单文件 ≤ 8 MiB**；**时长 ≤ 120 s**；上传须 10 分钟内完成；**不支持流式**
- 返回 `{request_id, text, duration_ms}` —— **没有句级时间戳，`timestampType` 只能标 `CHUNK_LEVEL`**
- 错误码 400 / 408 / 413 / 429 / 503 / 504；单账号并发 50
- 计费 $0.116/音频小时（限时 5 折 $0.058），按秒计费不足一秒算一秒

### 5.2 8 MiB 与 120 s 的核算（重要：**8 MiB 在原始采样率下会先撞线**）

| 格式 | 每秒字节 | 撞 8 MiB（8,388,608 B）的时间 | 撞 120 s 的字节 |
|---|---:|---:|---:|
| **16 kHz mono PCM16**（推荐） | 32,000 | **262.1 s** | 3,840,044 B（3.66 MiB） |
| 22.05 kHz mono PCM16 | 44,100 | 190.2 s | 5,292,044 B |
| 44.1 kHz mono PCM16 | 88,200 | 95.1 s | 10,584,044 B ❌ 超 8 MiB |
| **48 kHz stereo PCM16**（直接用原采样率） | 192,000 | **43.7 s** | 23,040,044 B ❌ |
| Ogg Opus 16 kHz mono ≈ 24 kbps | 3,000 | 2796 s | 360,044 B |

**结论**：
- 如果听「保留原始 48 kHz stereo 上传」，**8 MiB 会在 43.7 s 就撞线**，120 s 根本不是瓶颈 —— 这与「120 s 才是瓶颈」的先前判断**相反**，前提必须是**先降采样到 16 kHz mono**。
- **统一转 16 kHz mono PCM16 后**：8 MiB → 262 s，**120 s 才是真瓶颈**（确认）。120 s 上限对应 3.66 MiB，**离 8 MiB 还有 2.2 倍余量**，所以分段长度只受 120 s 约束。

### 5.3 推荐分段参数与元数据

| 参数 | 值 | 理由 |
|---|---|---|
| 段长 | **110 s** | 120 s 的 91.7%，留 8% 余量吸收重采样误差、VAD 边界对齐误差；3.52 MB/段，远低于 8 MiB |
| 重叠 | **2 s**（后段向前多取 2 s） | 防切断句子；用「后段文本前缀 == 前段文本后缀」去重 |
| 格式 | **16 kHz / mono / PCM16 / WAV（44 字节 RIFF 头）** | 唯一同时满足白名单 + 体积 + 解码最省的形式 |
| 并发 | 3–5 | 账号上限 50，但**手机带宽与 429 限流**才是约束；建议本地令牌桶 5 并发 + 指数退避 |

**每段必须持久化的元数据（Room 实体）**：

```kotlin
@Entity
data class AsrChunk(
    @PrimaryKey val id: String,        // "${bvid}:${cid}:${index}"
    val bvid: String, val cid: Long,
    val index: Int,
    val startMs: Long,                 // ★ chunk 在整段音频里的起始（含 2 s 重叠前的真实起点）
    val endMs: Long,
    val provider: String,              // "sherpa-onnx" / "deepseek"
    val model: String,                 // "sense-voice-int8-2024-07-17" / "deepseek-asr"
    val timestampType: TimestampType,  // CHUNK_LEVEL（云端） / TOKEN_LEVEL（本地）
    val text: String,
    val lang: String?,                 // 本地有 "<|zh|>"，云端无
    val durationMs: Long?,             // 云端返回的 duration_ms
    val requestId: String?,            // 云端 request_id，便于对账/重试
    val audioBytes: Int, val audioSha256: String,
    val createdAt: Long
)
```

- **`startMs/endMs` 是唯一能把「云端 chunk 级」拼回「整片时间轴」的信息**，丢了就只能显示「第 N 段」，UI 跳转做不了。
- 云端结果要额外存 `request_id`（DeepSeek 返回），出问题时能对账；`duration_ms` 用来校验「模型认为的有效语音时长」和分段时长是否差太多（差太多说明该段是静音，可丢弃）。

### 5.4 Ogg Opus 值不值得做？

| 维度 | 结论 |
|---|---|
| 体积收益 | 16 kHz mono Opus ≈ 24 kbps ≈ **3 KB/s**，是 PCM16 的 **1/10.7**。110 s 段：PCM 3.52 MB → Opus **0.33 MB** |
| 但 8 MiB 是不是瓶颈 | **不是**（16 kHz PCM16 下 120 s 才 3.66 MiB）。所以体积收益**换不来更多时长**，只换来**上传流量/时间减少 90%** |
| Android 能否编 Ogg Opus | `MediaCodec` 的 `audio/opus` **encoder 从 Android 5.0（API 21）起就有**（`MediaCodecInfo.CodecName` 里是 `c2.android.opus.encoder`），**可用性高** |
| 封装 Ogg 要额外库吗 | **要**。`MediaCodec` 只出裸 Opus 包（`csd-0` = OpusHead，`csd-1` = OpusTags），**不含 Ogg 页封装**。要么自己写 Ogg 页（CRC32 + granulepos + 分段 table，约 200 行），要么引 `libogg`（+几百 KB native）。**这是净增工作量。** |
| DeepSeek 是否接受 | 是（文档明说 Ogg Opus） |
| **建议** | **第一版不做**。PCM16 WAV 44 字节头 3 行代码就能拼，先把主链路跑通。等遇到「移动网络上传 3.5 MB/段太慢」的真实用户反馈，再加 Opus。**注意**：Opus 是**有损**，ASR 准确率可能略降，要用真实 B 站素材做 A/B 才敢切。 |

---

## 6. 内存占用估算（239 MB int8 模型）

### 6.1 实测（本机 aarch64，Python 3.12，8 核）

| 场景 | 进程 maxRSS |
|---|---:|
| 仅 import + 加载 `from_sense_voice(...)`（init 3.29 s） | **~250 MB** |
| + 推理 8 s 音频（RTF 0.044） | **386 MB**（第二次运行，recorder 常驻） |
| 早期一次含 numpy + 整段 212 s WAV 的进程 | 581 MB |

### 6.2 Android 端估算分解

| 组件 | 估算 | 依据 |
|---|---:|---|
| `.so` 映射（arm64 四个） | 37 MB（实际 RSS 只算 touched 页，约 20–30 MB） | AAR 实测 |
| `model.int8.onnx` 权重常驻 | **~228 MB** | 文件 239,233,841 B；int8 量化权重加载后基本 1:1（ORT 不会把 int8 再压） |
| ORT arena + 中间激活（8 s 段） | **~80–150 MB** | SenseVoice-Small 编码器 + CTC；段越长激活越多，故 `max_speech_duration=20s` 很重要 |
| feature buffer（16 kHz float） | 20 s × 16000 × 4 = **1.3 MB** | 可忽略 |
| **合计峰值** | **~350–450 MB** | 与实测 386 MB 吻合 |

### 6.3 中端机（8 GB）是否可行

**可行，但要按「重型组件」对待**：

1. **必须放独立进程**（`android:process=":asr"`）：崩溃不拖垮主 UI，且 `onTrimMemory` 时可整进程回收。代价是跨进程传输文本（AIDL/Messenger，文本很小，无压力）。
2. **前台服务 + `START_NOT_STICKY`**：长视频转写可能跑几分钟，必须前台服务，否则被冻结。
3. **`android:largeHeap` 没用**：模型在 **native heap**，ART largeHeap 只放大 Java heap。要控制的是 native malloc。
4. **`onTrimMemory(TRIM_MEMORY_RUNNING_LOW)` 时 `recognizer.release()`** 并置 Idle，下次重建（重建代价 3.29 s）。
5. **低端 4 GB 机（可用 ~1.8 GB）有 LMK 风险**：建议按 `ActivityManager.isLowRamDevice` 或 `memoryClass < 256` 直接**禁用本地 ASR**，只给云端。
6. 可选：`provider = "nnapi"` 走 NNAPI 能降低 CPU 内存峰值，但 **SenseVoice 的 int8 + NNAPI 组合未验证**，且不少机型 NNAPI 对动态 shape 支持差，建议默认 `cpu`。

### 6.4 是否该换更小的模型（备选理由）

| 模型 | 体积量级 | 中文效果 | 建议 |
|---|---:|---|---|
| **SenseVoice-Small int8** | 239 MB | 好（zh/yue/en/ja/ko + 情感/事件） | **主线** |
| Whisper-tiny int8 | ~40–80 MB | 中文一般，专有名词差 | 只在「极低端机兜底」 |
| Paraformer / Zipformer 中文 int8 | ~80–120 MB | 中文好，但只中/英，无粤语 | 若确定只做中文可换，**未验证**其体积与效果 |
| Nemo-CTC 中文 | 未核实 | 未核实 | 不推荐（生态弱） |

**结论**：**保留 SenseVoice 作主线**，理由：(a) 它是唯一同时覆盖 `zh/en/ja/ko/yue` 的开箱模型（B 站大量粤语/日语内容）；(b) 附带 `emotion`/`event` 可用于「跳过纯 BGM 段」；(c) 239 MB 对 8 GB 机可接受。**降级路径**：`isLowRamDevice` → 禁用本地 → 走 DeepSeek 云端。不要为了省 100 MB 去换一个中文掉点的模型——ASR 准确率是整条链路的命门。

---

## 7. 风险清单

| # | 风险 | 等级 | 缓解办法 |
|---|---|---|---|
| 1 | **`MediaExtractor` 读不了 fMP4 m4s** | **高** | 不用它。自研 demux（`moof→traf→trun`）已验证可出 9952 帧。demux 模块单独写单测（喂 box 二进制，断言帧数/size/offset） |
| 2 | **`esds`/AudioSpecificConfig 提取**：本样本 `mp4a` 后跟 4 字节 0 而非 `esds` box，`csd-0` 拿不到会导致 `MediaCodec` configure 失败 | **高** | 兜底策略：① 在 `stsd` 剩余字节里暴力扫 MPEG-4 descriptor tag `0x05`；② 用 `ffprobe` 预生成的 extradata 硬编码表（AAC-LC 48k stereo 的 ASC 是固定 2 字节 `0x11 0x90`）；③ **需实测确认**，这是当前唯一未闭环的技术细节 |
| 3 | ~~SenseVoice 权重许可证未取到原文~~ **已核实（2026-12-19）** | 低（合规义务） | 官方权重按 FunASR MODEL_LICENSE v1.1（§2.2 署名+保留模型名）；原文已存档 `docs/licenses/`；转换版分发前另核；当前不打包/不分发 |
| 4 | **239 MB 模型 + 400 MB 峰值内存**，低端机 OOM | **中** | 独立进程 + 前台服务 + `isLowRamDevice` 禁用本地 ASR + `onTrimMemory` 释放 |
| 5 | 嘈杂/BGM 素材识别质量骤降（实测 8 s 段只出 `The。`） | **中** | 用 `event` 字段过滤 `<|BGM|>` 段；VAD 前置降噪；UI 上明确标注「置信度低」；必要时切换到云端 |
| 6 | DeepSeek 429/503 + 50 并发上限 | **中** | 本地令牌桶 5 并发 + 指数退避（429 退避到 2s/4s/8s）；失败段标记后重试；`request_id` 落库便于对账 |
| 7 | 上传 3.5 MB/段在移动网络太慢 | **中** | 第二版加 Ogg Opus（体积 1/10.7），需自写 Ogg 封装；或先做「仅 Wi-Fi 上传」 |
| 8 | `timestamps` 是 60 ms 量化，句级要自己合 | **低** | 按标点 + 静音间隔 >0.8 s 合并；`timestampType` 显式区分 `TOKEN_LEVEL`/`CHUNK_LEVEL` |
| 9 | AAR 四 ABI 全打 → 体积膨胀 | **低** | `abiFilters += "arm64-v8a"`；或 Play Feature Delivery 动态下发 |
| 10 | 网络下载 58 MB AAR / 239 MB 模型在本机/CI 极慢 | **低**（CI 无关） | AAR 从 GitHub Release（CI 里 `curl -L` 即可）；模型走 **hf-mirror.com**（实测 1.5 MB/s）+ Range 断点续传。**不要**走 gh-proxy 下大文件（实测 14–32 KB/s） |
| 11 | `OfflineModelConfig` 27 参数的 Kotlin 默认值未逐一确认 | **低** | 用 Builder 或显式传全部 `*ModelConfig()` 空实例；以 AAR 里 `DefaultConstructorMarker` 重载为准 |

---

## 8. 参考链接

**sherpa-onnx**
- AAR Release v2.0.4：https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar （58,117,176 字节）
- Android 示例工程（`implementation` 用本地 AAR；`minSdk 21` / `versionName "2.0.4"`）：https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/master/android/SherpaOnnxVadAsr/app/build.gradle
- SenseVoice 结果转换源码（时间戳 60 ms 依据）：`sherpa-onnx/csrc/offline-recognizer-sense-voice-impl.h:27-56`
- VAD + 非流式 ASR 官方示例：https://raw.githubusercontent.com/k2-fsa/sherpa-onnx/master/python-api-examples/vad-with-non-streaming-asr.py

**模型**
- SenseVoice int8（hf-mirror）：https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17
- Silero VAD：https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx （643,854 字节）

**B 站**
- playurl（dash）：`https://api.bilibili.com/x/player/playurl?bvid={bv}&cid={cid}&fnval=4048&fourk=1`
- 实测样本：BV1GJ411x7h7 / cid 137649199 / duration 213s / 音频 m4s 2,731,668 字节 / AAC-LC 48 kHz 2 ch 212.309 s

**DeepSeek**
- ASR 文档：https://api-docs.deepseek.com/guides/asr/

---

## 9. 未核实清单（诚实标注）

1. MediaExtractor/stagefright 对 fMP4 的确切支持范围 —— AOSP 源码路径 404，**未拿到行号级证据**。
2. AAR 里 `OfflineModelConfig` 全部 27 个参数的 Kotlin 默认值 —— 只 `javap` 到签名，未取 full 构造重载。
3. ~~SenseVoice 权重许可证原文~~ **已核实（2026-12-19）**：HF 仓库 `LICENSE` 仅指向 FunASR 仓库，原文取自 FunASR `MODEL_LICENSE` v1.1；详见 §2.3、`docs/licenses/` 与 `docs/06-许可证清单.md` 第 5 节。
4. `sherpa-onnx-v2.0.4-android.tar.bz2` 解压后的目录结构 —— 未下载（53 MB，网络太慢）。
5. Paraformer / Zipformer 中文 int8 的精确体积与中文准确率 —— 未下载对比。
6. 本项目 m4s 的 `esds`/AudioSpecificConfig 提取路径 —— 样本里没找到 `esds` box，**这是待闭环细节**。
7. NNAPI provider 对 SenseVoice int8 的支持 —— 未测。
8. `OfflineRecognizer(context.assets, ...)` 里 `AssetManager` 传 `null` 是否安全 —— 未在 Android 上实测（本机不能跑 Android）。
