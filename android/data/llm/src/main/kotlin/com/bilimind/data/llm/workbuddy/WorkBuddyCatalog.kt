package com.bilimind.data.llm.workbuddy

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.errorOrNull
import com.bilimind.core.common.result.getOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * WorkBuddy CN 模型目录。
 *
 * 协议依据 docs/04-workbuddy-protocol.md 第 3 节（真实凭据实测），两个必须记住的坑：
 * 1. `GET /v3/config` **必须**带 [WorkBuddyWire.PRODUCT_UA]，否则 HTTP 400 / code 12403
 *    （"check ua, get coding copilot version error"）。所以请求头统一由
 *    [WorkBuddyWire.catalogHeaders] 生成——不允许各处各写一套把 UA 漏掉。
 * 2. 模型 id 不要写死：目录里有 62 个模型，但 CLI 链路只认
 *    `agents[name=="cli"].models` 给出的那批 id。写死会在上游调整目录后静默失效。
 */

private const val TAG_CATALOG = "WbCatalog"

/** 上游没给 maxOutputTokens 时的保守默认值。给太大容易触发上游截断，也浪费额度。 */
private const val DEFAULT_MAX_OUTPUT_TOKENS = 8192

/** 长总结/长对话在手机上可能跑几分钟，30s 的默认读超时不够用。 */
private const val DEFAULT_TIMEOUT_MS = 180_000L

/**
 * 路由器别名。文档 2.4：`model` 字段允许传这三个别名，上游解析成具体模型
 * （`fast-model` → fast 档，`balanced-model` → balanced 档，`deep-model` → deep 档）。
 *
 * 为什么 [selectCliModels] 默认剔除它们：它们不是真实模型——没有 contextWindow、没有
 * credits，在模型列表里和真实模型并列只会让用户困惑"为什么同一档位出现两次"；
 * 而且用户选中别名后我们无法预估上下文长度，压缩策略就无从下手。
 * 保留常量是为了将来做"按档位路由"时能显式打开。
 */
private val ROUTER_ALIAS_IDS = setOf("fast-model", "balanced-model", "deep-model")

/**
 * 容错 JSON 字段读取。catalog 与 auth 共用（都在本模块内）。
 *
 * **为什么不直接用 `@Serializable` 自动反序列化**（本文件仍保留了注解，见下）：
 * 1. `:data:llm` 的 build.gradle.kts 目前**没有**应用 org.jetbrains.kotlin.plugin.serialization
 *    编译器插件，`.serializer()` / reified `decodeFromString` 在本模块编译不过。
 *    改 build.gradle.kts 不在本任务的写盘范围（那是 wire-builder 的构建配置）。
 * 2. 即便插件到位，目录接口也是"必须尽力解析"的路径：上游同一份数据在不同账号/灰度下
 *    会缺字段、变类型（`credits` 实测是字符串 `"x0.11"`，历史版本出现过数字；
 *    `contextWindow` 可能整个缺失）。逐字段读取对缺字段天然免疫，一个坏字段不会连坐整份目录。
 *
 * 因此数据类上保留 `@Serializable` + `@SerialName`（注解本身来自 kotlinx-serialization-core，
 * 不依赖插件，可编译），runtime 走手工解析；将来插件接上后可以直接换成自动序列化。
 *
 * 安全约定：本对象只解析结构，**绝不把响应原文写进日志**——响应体可能带账号信息。
 */
internal object WbJson {

    /**
     * 宽松 Json 实例：容忍上游非标准字面量。
     * 与 [WB_JSON] 行为一致，但这里单独命名，避免调用处误以为要依赖信封层的实现细节。
     */
    val json: Json = WB_JSON

    fun parseObject(text: String?): JsonObject? {
        if (text.isNullOrBlank()) return null
        return try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (e: Throwable) {
            // 只记异常类型名：原文可能含 token / uid，绝不能进日志
            AppLogger.w(TAG_CATALOG, "JSON 解析失败：" + e::class.java.simpleName)
            null
        }
    }

    fun obj(o: JsonObject, key: String): JsonObject? = o[key] as? JsonObject

    fun arr(o: JsonObject, key: String): JsonArray? = o[key] as? JsonArray

    fun str(o: JsonObject, key: String): String? =
        (o[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    fun bool(o: JsonObject, key: String): Boolean? {
        val p = o[key] as? JsonPrimitive ?: return null
        p.booleanOrNull?.let { return it }
        return when (p.contentOrNull?.trim()?.lowercase()) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    fun int(o: JsonObject, key: String): Int? {
        val p = o[key] as? JsonPrimitive ?: return null
        p.intOrNull?.let { return it }
        // 上游偶尔把整数写成 "128000" 或 128000.0
        return p.contentOrNull?.toIntOrNull() ?: p.contentOrNull?.toDoubleOrNull()?.toInt()
    }

    fun long(o: JsonObject, key: String): Long? {
        val p = o[key] as? JsonPrimitive ?: return null
        p.longOrNull?.let { return it }
        return p.contentOrNull?.toLongOrNull() ?: p.contentOrNull?.toDoubleOrNull()?.toLong()
    }

    /** 把 JsonArray 里的字符串元素读出来，顺带丢掉空白项。 */
    fun strList(o: JsonObject, key: String): List<String> =
        arr(o, key).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }

    /** 把 JsonArray 里的数字元素读出来（`supportedLengths` 是 [300000, 600000, ...]）。 */
    fun intList(o: JsonObject, key: String): List<Int> =
        arr(o, key).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull() }
}

/**
 * 上游业务 code → 本项目 ErrorCode（文档第 6 节）。未知 code 一律 UNKNOWN，不臆造含义。
 *
 * 为什么 12151（账号资料为空）映射成 UNKNOWN：它**不是错误**，是"该走回退路径"的信号，
 * 由 [WorkBuddyAuth.completeLogin] 处理；用户不该看到报错。
 */
internal fun wbResultErrorCode(upstreamCode: Int?): ErrorCode = when (upstreamCode) {
    11101, 11128, 12403 -> ErrorCode.PROVIDER_UNSUPPORTED
    11140 -> ErrorCode.NO_PERMISSION
    12153 -> ErrorCode.API_KEY_INVALID
    12151 -> ErrorCode.UNKNOWN
    429 -> ErrorCode.RATE_LIMITED
    408 -> ErrorCode.PROVIDER_TIMEOUT
    else -> ErrorCode.UNKNOWN
}

/**
 * 构造错误的唯一入口，省掉到处写长参数。
 *
 * `detail` 只允许放 code / op / source 这类元信息，**绝不放 token 或响应原文**。
 */
internal fun wbResultError(
    code: ErrorCode,
    message: String,
    detail: String?,
    retryable: Boolean = false,
): AppError = AppError(code = code, message = message, detail = detail, retryable = retryable)

/**
 * 上游错误 → 用户可见文案。
 *
 * 复用 [wbErrorMessage]（信封层已按文档第 6 节实现 `displayMsg.zh` → `msg` → 兜底），
 * 这样目录、授权、对话三条链路的文案一定一致，不会两处各写一份中文后渐渐跑偏。
 * 传 200 是因为外层已经被 HTTP 层判成 2xx 才会走到这里（业务错误藏在 200 的 body 里）。
 */
internal fun wbResultMessage(raw: String?, fallback: String): String {
    val env = WbEnvelopeCodec.parse(raw) ?: return fallback
    val msg = wbErrorMessage(env, 200)
    // codeFallbackText 对未知 code 会给"上游返回了未知错误（code N）"，
    // 这比本地兜底更有排查价值，所以只在它也为空时才用 fallback。
    return msg.ifBlank { fallback }
}

/**
 * `contextWindow` 是嵌套对象，BiliMind 只需要一个数当上下文上限。
 * 缺失时退到 `supportedLengths` 的最小值——比当成"无限上下文"更诚实。
 */
@Serializable
data class WbContextWindow(
    @SerialName("defaultLength") val defaultLength: Int? = null,
    @SerialName("supportedLengths") val supportedLengths: List<Int> = emptyList(),
) {
    val effectiveLength: Int? get() = defaultLength ?: supportedLengths.minOrNull()
}

/**
 * 单个模型。除 [id] 外全部给默认值——目录随订阅等级/灰度变化，缺字段是常态；
 * 任何字段缺省都不该让整份目录解析失败。
 *
 * `credits` 用 [JsonElement] 而不是 String：实测是 `"x0.11"` 字符串，但出现过数字形态；
 * 声明成 String 会在数字形态上解析失败。展示统一走 [creditsText]。
 */
@Serializable
data class WbModel(
    @SerialName("id") val id: String = "",
    @SerialName("name") val name: String = "",
    @SerialName("supportsReasoning") val supportsReasoning: Boolean = false,
    @SerialName("supportsImages") val supportsImages: Boolean = false,
    @SerialName("maxOutputTokens") val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    @SerialName("contextWindow") val contextWindow: WbContextWindow? = null,
    @SerialName("credits") val credits: JsonElement? = null,
) {
    /** 上游 name 可能为空，界面至少要能显示 id，否则会出现空白选项。 */
    val displayName: String get() = name.ifBlank { id }

    val contextWindowTokens: Int? get() = contextWindow?.effectiveLength

    val creditsText: String? get() = (credits as? JsonPrimitive)?.contentOrNull

    /** 见文件顶部的 [ROUTER_ALIAS_IDS] 说明。 */
    val isRouterAlias: Boolean get() = id in ROUTER_ALIAS_IDS
}

/**
 * `agents[]`：`name == "cli"` 那项的 `models[]` 是 CLI 链路可用的**模型 id 列表**
 * （注意是字符串数组，不是对象数组，这一点最容易写错）。
 */
@Serializable
data class WbAgent(
    @SerialName("name") val name: String = "",
    @SerialName("models") val models: List<String> = emptyList(),
)

/**
 * `/v3/config` 的 `data` 段。只声明用得上的两组，`modelTiers` 等由调用方忽略。
 */
@Serializable
data class WbConfigData(
    @SerialName("models") val models: List<WbModel> = emptyList(),
    @SerialName("agents") val agents: List<WbAgent> = emptyList(),
)

/** 手工解析单个模型。id 给多套别名：降级端点历史上用过 `model` / `modelId`。 */
private fun parseModel(el: JsonElement): WbModel? {
    val o = el as? JsonObject ?: return null
    val id = WbJson.str(o, "id") ?: WbJson.str(o, "model") ?: WbJson.str(o, "modelId") ?: return null
    val cw = WbJson.obj(o, "contextWindow")
    return WbModel(
        id = id,
        name = WbJson.str(o, "name") ?: id,
        supportsReasoning = WbJson.bool(o, "supportsReasoning") ?: false,
        supportsImages = WbJson.bool(o, "supportsImages") ?: false,
        maxOutputTokens = WbJson.int(o, "maxOutputTokens") ?: DEFAULT_MAX_OUTPUT_TOKENS,
        contextWindow = cw?.let {
            WbContextWindow(
                defaultLength = WbJson.int(it, "defaultLength"),
                supportedLengths = WbJson.intList(it, "supportedLengths"),
            )
        },
        credits = o["credits"],
    )
}

private fun parseAgent(el: JsonElement): WbAgent? {
    val o = el as? JsonObject ?: return null
    return WbAgent(name = WbJson.str(o, "name") ?: "", models = WbJson.strList(o, "models"))
}

/** JsonObject(data 段) → [WbConfigData]。整个目录只走这一条路径，保证行为唯一。 */
internal fun parseConfigData(data: JsonObject): WbConfigData = WbConfigData(
    models = WbJson.arr(data, "models").orEmpty().mapNotNull { parseModel(it) },
    agents = WbJson.arr(data, "agents").orEmpty().mapNotNull { parseAgent(it) },
)

/**
 * 取出 CLI 链路的可用模型。
 *
 * 规则（严格按文档第 3 节）：
 * 1. 找 `agents[name == "cli"]`，其 `models[]` 是模型 id 列表。
 * 2. 只保留 `models[]` 里真实存在的 id。上游会列已下架的 id，不过滤的话用户会选中一个
 *    不存在的模型，请求直接 400。
 * 3. cli 项缺失或为空 → 回退到全部 models（宁可多给几个，也别让界面空着）。
 * 4. 默认剔除路由器别名，理由见 [ROUTER_ALIAS_IDS]。
 *
 * @param includeRouterAliases 只有要做"按档位路由"实验时才传 true。
 */
fun selectCliModels(data: WbConfigData, includeRouterAliases: Boolean = false): List<WbModel> {
    // associateBy 用 LinkedHashMap，保留上游顺序：界面顺序与官方一致，排查时能直接对照
    val byId = data.models.filter { it.id.isNotBlank() }.associateBy { it.id }

    val cliIds = data.agents
        .firstOrNull { it.name.equals("cli", ignoreCase = true) }
        ?.models
        .orEmpty()
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()

    val selected: List<WbModel> = if (cliIds.isEmpty()) {
        byId.values.toList()
    } else {
        val missing = cliIds.count { it !in byId }
        if (missing > 0) {
            // 不影响结果，但留痕：上游 agents 与 models 不一致时能一眼看出来
            AppLogger.d(TAG_CATALOG, "cli 列表中有 " + missing + " 个 id 不在 models[] 中，已忽略")
        }
        cliIds.mapNotNull { byId[it] }
    }

    val deduped = selected.distinctBy { it.id }
    return if (includeRouterAliases) deduped else deduped.filterNot { it.isRouterAlias }
}

/**
 * 模型目录读取器。
 *
 * 只负责"取目录"，**不做缓存与持久化**：缓存过期时间、401 后重取属于上层 repository 的
 * 职责，混在这里会让两条链路的失效策略互相牵制（例如上层想"换个账号立刻重取"就和
 * 这里的缓存打架）。
 */
class WorkBuddyCatalog(private val http: WorkBuddyHttp) {

    /**
     * 拉当前 token 可用的模型。主路径 `/v3/config`，失败降级
     * `/v2/enterprises/personal/models`（文档第 3 节末）。
     *
     * 返回值语义是**非空的可用模型列表**。取不到返回 Failure 而不是空列表：
     * 界面静默空白会被用户误认为"App 坏了"，也没法引导他去检查订阅状态。
     */
    suspend fun fetch(token: String, domain: String?): AppResult<List<WbModel>> {
        if (token.isBlank()) {
            return AppResult.Failure(
                wbResultError(
                    ErrorCode.API_KEY_INVALID,
                    "尚未登录 WorkBuddy，请先完成授权",
                    "op=catalog stage=token_blank",
                )
            )
        }

        val primary = fetchFromConfig(token, domain)
        val primaryModels = primary.getOrNull()
        if (primaryModels != null && primaryModels.isNotEmpty()) {
            return AppResult.Success(primaryModels)
        }

        // 降级：实测部分账号/灰度在 /v3/config 上会被灰度开关拦住，v2 端点仍可用。
        // 多一条路能显著降低"用户一个模型都看不到"的概率，代价只是失败时多一次请求。
        val fallback = fetchFromFallback(token, domain)
        val fallbackModels = fallback.getOrNull()
        if (fallbackModels != null && fallbackModels.isNotEmpty()) {
            AppLogger.i(TAG_CATALOG, "模型目录已走降级端点，模型数=" + fallbackModels.size)
            return AppResult.Success(fallbackModels)
        }

        // 主路径的错误信息量最大（例如 12403 会带 displayMsg.zh 中文文案），优先透出它
        val primaryError = primary.errorOrNull()
        if (primaryError != null) {
            AppLogger.w(TAG_CATALOG, "模型目录两条路径都失败：" + primaryError.logLine())
            return AppResult.Failure(primaryError)
        }
        val fallbackError = fallback.errorOrNull()
        if (fallbackError != null) {
            AppLogger.w(TAG_CATALOG, "主路径无模型且降级失败：" + fallbackError.logLine())
            return AppResult.Failure(fallbackError)
        }
        // 两条路径都"成功"却一个模型都没有：如实返回空列表，由上层提示"账号无可用模型"
        return AppResult.Success(emptyList<WbModel>())
    }

    private suspend fun fetchFromConfig(token: String, domain: String?): AppResult<List<WbModel>> =
        fetchAndParse(
            url = WorkBuddyWire.url(WorkBuddyWire.PATH_CONFIG),
            // 必须用 catalogHeaders：UA 是硬性要求，缺了直接 400 / code 12403
            headers = WorkBuddyWire.catalogHeaders(token, domain),
            source = "v3/config",
        )

    private suspend fun fetchFromFallback(token: String, domain: String?): AppResult<List<WbModel>> =
        fetchAndParse(
            url = WorkBuddyWire.url(WorkBuddyWire.PATH_MODELS_FALLBACK),
            // 降级端点同样在 copilot.tencent.com 上，UA 校验一致，所以复用同一套头
            headers = WorkBuddyWire.catalogHeaders(token, domain),
            source = "v2/personal/models",
        )

    /**
     * 两条路径的共同实现。抽出来是因为它们除了 URL 与日志标签之外完全一致，
     * 复制一份必然会在某次改动里只改一处。
     */
    private suspend fun fetchAndParse(
        url: String,
        headers: Map<String, String>,
        source: String,
    ): AppResult<List<WbModel>> {
        val raw = http.getJson(url, headers)
        val err = raw.errorOrNull()
        if (err != null) {
            // 401/12153 会被传输层标成 auth_expired，上层要据此触发 WorkBuddyAuth.refresh()
            AppLogger.w(TAG_CATALOG, "取目录失败($source)：" + err.logLine())
            return AppResult.Failure(err)
        }
        val body = raw.getOrNull()
            ?: return AppResult.Failure(
                wbResultError(
                    ErrorCode.UNKNOWN,
                    "WorkBuddy 返回空内容，请稍后重试",
                    "op=catalog source=$source stage=empty_body",
                    retryable = true,
                )
            )
        return parseCatalog(body, source)
    }

    /** 目录响应 → 模型列表：先剥信封并按业务 code 判错，再逐字段解析。 */
    private fun parseCatalog(raw: String, source: String): AppResult<List<WbModel>> {
        val root = WbJson.parseObject(raw)
            ?: return AppResult.Failure(
                wbResultError(
                    ErrorCode.UNKNOWN,
                    "WorkBuddy 返回内容无法解析，请稍后重试",
                    "op=catalog source=$source stage=parse",
                    retryable = true,
                )
            )

        // 无信封时 code 是 null（不是 0），必须与 code=0 同等视为成功：
        // 否则降级端点若直接返回裸对象，会被误判成错误。
        // 反过来，只要上游**明确**给了非 0/200 的 code（含 -1）就按失败处理——
        // 那是上游真实表态，不能靠"后面解析不出数据"兜底。
        val code = WbJson.int(root, "code")
        if (code != null && code != 0 && code != 200) {
            // 12403 = UA 校验失败，是我们客户端发错了信号，文案要说清并允许升级后重试
            val isUaError = code == WorkBuddyWire.WB_CODE_UA_REJECTED
            return AppResult.Failure(
                wbResultError(
                    code = wbResultErrorCode(code),
                    message = wbResultMessage(
                        raw,
                        if (isUaError) "客户端版本校验失败，请升级应用后重试" else "获取模型目录失败（code=$code）",
                    ),
                    detail = "op=catalog source=$source code=$code",
                    retryable = isUaError,
                )
            )
        }

        val data: JsonObject = when (val d = root["data"]) {
            is JsonObject -> d
            // 有些端点把数组直接放在 data 下
            is JsonArray -> JsonObject(mapOf("models" to d as JsonElement))
            else -> if (root["models"] is JsonArray) root else JsonObject(emptyMap())
        }
        if (data.isEmpty()) {
            return AppResult.Failure(
                wbResultError(
                    ErrorCode.UNKNOWN,
                    "WorkBuddy 未返回模型数据，请稍后重试",
                    "op=catalog source=$source stage=no_data",
                    retryable = true,
                )
            )
        }

        val config = parseConfigData(data)
        val models = selectCliModels(config)
        AppLogger.i(
            TAG_CATALOG,
            "模型目录($source)：全量 " + config.models.size + " 个，cli 可用 " + models.size + " 个",
        )
        if (models.isEmpty()) {
            return AppResult.Failure(
                wbResultError(
                    ErrorCode.PROVIDER_UNSUPPORTED,
                    "当前账号没有可用的模型，请确认 WorkBuddy 订阅状态",
                    "op=catalog source=$source models=" + config.models.size,
                )
            )
        }
        return AppResult.Success(models)
    }
}

/**
 * WbModel → [AiProviderConfig]。
 *
 * 为什么 id 要拼上模型 id（`workbuddy:<modelId>`）：用户可以给同一个 provider 存多条模型
 * 配置，只用 "workbuddy" 当 id 会让不同模型的配置互相覆盖。
 *
 * @param maxOutputTokensCap 界面/省钱模式给的上限，null 表示不额外限制。
 *   取它与模型自身上限的**较小值**：用户设了省钱上限就尊重它，但模型也撑不到更大。
 * @param hasKey 只表示"已有 token"，装的是 WorkBuddy 凭据而不是 API Key。
 */
fun WbModel.toAiProviderConfig(
    providerId: String = "workbuddy",
    baseUrl: String = WorkBuddyWire.CN_CHAT_BASE,
    hasKey: Boolean = true,
    temperature: Double = 0.3,
    maxOutputTokensCap: Int? = null,
    timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    isDefaultForSummary: Boolean = false,
    isDefaultForChat: Boolean = false,
    disabledReason: String? = null,
): AiProviderConfig {
    val cappedOutput = maxOutputTokensCap
        ?.takeIf { it > 0 }
        ?.let { cap -> minOf(maxOutputTokens, cap) }
        ?: maxOutputTokens
    return AiProviderConfig(
        id = providerId + ":" + id,
        kind = ProviderKind.WORKBUDDY,
        displayName = displayName,
        baseUrl = baseUrl,
        modelId = id,
        hasKey = hasKey,
        // WorkBuddy 只支持流式（stream=false → HTTP 400 / code 11101），恒为 true
        supportsStream = true,
        supportsMultiTurn = true,
        maxContextTokens = contextWindowTokens,
        temperature = temperature,
        maxOutputTokens = cappedOutput,
        timeoutMs = timeoutMs,
        isDefaultForSummary = isDefaultForSummary,
        isDefaultForChat = isDefaultForChat,
        disabledReason = disabledReason,
    )
}
