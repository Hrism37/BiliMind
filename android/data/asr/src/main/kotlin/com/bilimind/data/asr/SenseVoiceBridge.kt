package com.bilimind.data.asr

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs

/**
 * 本地 SenseVoice 推理的抽象。
 *
 * **为什么要有这层接口**：sherpa-onnx 的 Android 依赖是 GitHub Release 里的
 * `sherpa-onnx-2.0.4.aar`（58 MB），Maven Central / JitPack 上都没有它的 Android 坐标。
 * 如果直接 `import com.k2fsa.sherpa.onnx.*`，在没有把 AAR 放进工程时整个模块会**编译失败**，
 * 连带所有依赖 :data:asr 的模块一起挂掉。
 *
 * 所以这里只声明我们真正需要的方法，具体实现走反射（[SenseVoiceBridgeReflective]）。
 * 代价是拿不到编译期类型检查，收益是「没集成 AAR 时 App 仍然能装、能用云端 ASR」。
 */
interface SenseVoiceBridge {

    /**
     * 加载模型。
     *
     * 成功后 [isReady] 才会是 true。重复调用应当幂等（已加载直接返回 Success）。
     */
    fun load(config: AsrConfig): AppResult<Unit>

    /** 模型是否已加载完毕，可以识别。 */
    fun isReady(): Boolean

    /**
     * 识别一段 16 kHz 单声道 float PCM。
     *
     * @param samples 取值范围 [-1.0, 1.0] 的 float 样本（sherpa-onnx 的原生输入形态，
     *   不需要先写成 WAV——这一点让我们可以跳过中间文件）。
     * @param offsetMs 这段音频在原视频中的起始偏移，用于把 token 时间戳换算成全局时间。
     * @return 成功时给出合成好的句子列表；失败时给出可读错误。
     */
    fun transcribe(samples: FloatArray, offsetMs: Long): AppResult<List<SentenceSpan>>

    /** 释放原生资源。App 退到后台或切换 provider 时调用。 */
    fun release()

    /** 未集成 AAR 时给用户看的说明，[isReady] 为 false 时用于 UI 提示。 */
    fun unavailableReason(): String?
}

/**
 * 基于反射的 sherpa-onnx 实现。
 *
 * 反射要小心的三件事（都是实测踩到的）：
 * 1. `OfflineRecognizer` / `OfflineStream` / `Vad` 的 `static {}` 里调了
 *    `System.loadLibrary(...)`，所以 **AAR 缺失时 `Class.forName` 抛的是
 *    `UnsatisfiedLinkError`（Error，不是 Exception）**，catch 必须写 `Throwable`。
 * 2. `OfflineRecognizer(AssetManager, OfflineRecognizerConfig)` 的第一个参数可以传 `null`，
 *    原生侧会走 `newFromFile` 分支——所以我们**不需要 Context**，也就不会把 Context 泄漏进单例。
 * 3. 所有 config 类（`OfflineRecognizerConfig` / `OfflineModelConfig` /
 *    `OfflineSenseVoiceModelConfig` / `FeatureConfig`）都有**无参构造**，
 *    所以用 setter 逐个赋值比拼 27 个参数的长构造函数稳得多。
 */
class SenseVoiceBridgeReflective(
    private val tag: String = "SenseVoiceBridge",
) : SenseVoiceBridge {

    @Volatile
    private var recognizer: Any? = null

    @Volatile
    private var ready: Boolean = false

    @Volatile
    private var failureReason: String? = null

    override fun isReady(): Boolean = ready && recognizer != null

    override fun unavailableReason(): String? = failureReason

    override fun load(config: AsrConfig): AppResult<Unit> {
        if (isReady()) return AppResult.Success(Unit)

        val missing = config.requiredLocalFiles().filterNot { fileExists(it) }
        if (missing.isNotEmpty()) {
            val reason = "本地模型文件缺失：" + missing.joinToString("、")
            failureReason = reason
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.ASR_MODEL_MISSING,
                    message = "本地语音模型尚未下载，请先在设置页下载模型",
                    detail = reason,
                    retryable = false,
                )
            )
        }

        return appRunCatchingAs(
            code = ErrorCode.ASR_MODEL_LOAD_FAILED,
            userMessage = "本地语音模型加载失败",
            retryable = true,
        ) {
            val recognizerClass = loadClass(CLASS_OFFLINE_RECOGNIZER)
            val configObject = buildRecognizerConfig(config)
            val instance = recognizerClass
                .getConstructor(android.content.res.AssetManager::class.java, configObject.javaClass)
                .newInstance(null, configObject)
            recognizer = instance
            ready = true
            failureReason = null
            AppLogger.i(tag, "SenseVoice 模型加载完成，threads=${config.numThreads}")
            Unit
        }.also { result ->
            if (result is AppResult.Failure) {
                ready = false
                recognizer = null
                failureReason = describeFailure(result.error)
                AppLogger.w(tag, "SenseVoice 加载失败：" + result.error.logLine())
            }
        }
    }

    override fun transcribe(samples: FloatArray, offsetMs: Long): AppResult<List<SentenceSpan>> {
        val instance = recognizer
        if (!ready || instance == null) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.ASR_MODEL_LOAD_FAILED,
                    message = "本地语音模型尚未就绪",
                    detail = failureReason,
                    retryable = true,
                )
            )
        }
        if (samples.isEmpty()) {
            // 空音频不是错误，返回空结果，让上层继续处理下一块。
            return AppResult.Success(emptyList())
        }

        return appRunCatchingAs(
            code = ErrorCode.ASR_MODEL_LOAD_FAILED,
            userMessage = "本地语音识别失败",
            retryable = true,
        ) {
            val stream = instance.javaClass.getMethod("createStream").invoke(instance)
                ?: throw IllegalStateException("createStream returned null")
            try {
                // acceptWaveform(float[], int) —— 第二个参数是采样率。
                stream.javaClass
                    .getMethod("acceptWaveform", FloatArray::class.java, Int::class.javaPrimitiveType)
                    .invoke(stream, samples, AsrConfig.SAMPLE_RATE)
                instance.javaClass
                    .getMethod("decode", stream.javaClass)
                    .invoke(instance, stream)
                val result = instance.javaClass
                    .getMethod("getResult", stream.javaClass)
                    .invoke(instance, stream)
                    ?: throw IllegalStateException("getResult returned null")

                val tokens = result.javaClass.getMethod("getTokens").invoke(result) as? Array<*>
                val timestamps = result.javaClass.getMethod("getTimestamps").invoke(result) as? FloatArray
                if (tokens == null) return@appRunCatchingAs emptyList()

                val tokenTexts = Array(tokens.size) { index -> tokens[index]?.toString() ?: "" }
                val timed = senseVoiceTokensToTimedTokens(
                    tokens = tokenTexts,
                    timestamps = timestamps ?: FloatArray(0),
                    offsetMs = offsetMs,
                    stripControlTokens = true,
                )
                mergeTokensToSentences(timed)
            } finally {
                // stream 是原生对象，必须显式释放，否则长时间批量识别会稳定泄漏。
                runCatching { stream.javaClass.getMethod("release").invoke(stream) }
            }
        }
    }

    override fun release() {
        val instance = recognizer
        recognizer = null
        ready = false
        if (instance != null) {
            // 释放失败不影响正确性，但要在日志里留痕。
            runCatching { instance.javaClass.getMethod("release").invoke(instance) }
                .onFailure { AppLogger.w(tag, "release 失败：" + (it.message ?: "")) }
        }
    }

    /**
     * 逐层构造 sherpa-onnx 的配置对象。
     *
     * 字段名全部来自对 AAR 里 classes.jar 的 javap 输出，不是猜的：
     * - `OfflineSenseVoiceModelConfig.setModel(String)` / `setLanguage(String)` /
     *   `setUseInverseTextNormalization(Boolean)`
     * - `OfflineModelConfig.setSenseVoice(...)` / `setTokens(String)` / `setNumThreads(Int)` / `setDebug(Boolean)`
     * - `OfflineRecognizerConfig.setFeatConfig(FeatureConfig)` / `setModelConfig(OfflineModelConfig)`
     * - `FeatureConfig.setSampleRate(Int)` / `setFeatureDim(Int)`
     */
    private fun buildRecognizerConfig(config: AsrConfig): Any {
        val senseVoiceConfig = newInstance(CLASS_SENSE_VOICE_MODEL_CONFIG)
        setProperty(senseVoiceConfig, "setModel", config.modelFilePath())
        setProperty(senseVoiceConfig, "setLanguage", config.language)
        setProperty(senseVoiceConfig, "setUseInverseTextNormalization", true)

        val modelConfig = newInstance(CLASS_MODEL_CONFIG)
        setProperty(modelConfig, "setSenseVoice", senseVoiceConfig)
        setProperty(modelConfig, "setTokens", config.tokensFilePath())
        setProperty(modelConfig, "setNumThreads", config.numThreads)
        setProperty(modelConfig, "setDebug", false)
        // 空串表示 CPU 推理；显式设置避免某些版本默认值不一致。
        setProperty(modelConfig, "setProvider", "cpu")

        val featureConfig = newInstance(CLASS_FEATURE_CONFIG)
        setProperty(featureConfig, "setSampleRate", AsrConfig.SAMPLE_RATE)
        setProperty(featureConfig, "setFeatureDim", FEATURE_DIM)

        val recognizerConfig = newInstance(CLASS_RECOGNIZER_CONFIG)
        setProperty(recognizerConfig, "setFeatConfig", featureConfig)
        setProperty(recognizerConfig, "setModelConfig", modelConfig)
        return recognizerConfig
    }

    private fun newInstance(className: String): Any =
        loadClass(className).getDeclaredConstructor().newInstance()

    private fun setProperty(target: Any, setterName: String, value: Any) {
        val method = target.javaClass.methods.firstOrNull {
            it.name == setterName && it.parameterCount == 1
        } ?: throw NoSuchMethodException("${target.javaClass.name}.$setterName")
        method.invoke(target, value)
    }

    private fun loadClass(className: String): Class<*> = Class.forName(className)

    private fun fileExists(path: String): Boolean =
        path.isNotBlank() && runCatching { java.io.File(path).isFile }.getOrDefault(false)

    /**
     * 取最能说明问题的一句话给上层。
     *
     * 用局部 val 而不是直接 `when (error.detail != null) -> error.detail`：
     * `AppError.detail` 是**跨模块**的公开 val，Kotlin 不对跨模块属性做智能转换，
     * 直接那样写会报「expected String, actual String?」。
     */
    private fun describeFailure(error: AppError): String {
        val detail: String? = error.detail
        return detail ?: error.message
    }

    companion object {
        private const val CLASS_OFFLINE_RECOGNIZER = "com.k2fsa.sherpa.onnx.OfflineRecognizer"
        private const val CLASS_RECOGNIZER_CONFIG = "com.k2fsa.sherpa.onnx.OfflineRecognizerConfig"
        private const val CLASS_MODEL_CONFIG = "com.k2fsa.sherpa.onnx.OfflineModelConfig"
        private const val CLASS_SENSE_VOICE_MODEL_CONFIG =
            "com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig"
        private const val CLASS_FEATURE_CONFIG = "com.k2fsa.sherpa.onnx.FeatureConfig"

        /** SenseVoice 的声学特征维度固定 80（kaldi fbank）。 */
        private const val FEATURE_DIM = 80

        /** 便于测试与 :app 装配时判断 AAR 是否存在。 */
        fun isSherpaOnnxAvailable(): Boolean = try {
            Class.forName(CLASS_OFFLINE_RECOGNIZER)
            true
        } catch (t: Throwable) {
            // 注意：这里必须 catch Throwable。AAR 缺失时 Class.forName 抛的是
            // UnsatisfiedLinkError（native 库加载失败），不是 ClassNotFoundException。
            false
        }
    }
}
