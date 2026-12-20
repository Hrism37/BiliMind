package com.bilimind.data.llm

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiChatRequest
import com.bilimind.core.common.model.AiMessage
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.AiStreamEvent
import com.bilimind.core.common.model.ChatRole
import com.bilimind.core.common.model.ConnectionTestReport
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.getOrNull
import com.bilimind.core.network.HttpClientFactory
import com.bilimind.core.network.NetworkErrors
import com.bilimind.data.llm.openai.buildChatBody
import com.bilimind.data.llm.openai.buildChatCompletionsUrl
import com.bilimind.data.llm.openai.emptyResponseError
import com.bilimind.data.llm.openai.httpError
import com.bilimind.data.llm.openai.parseNonStreamResponse
import com.bilimind.data.llm.openai.parseSseData
import com.bilimind.data.llm.workbuddy.WbCredential
import com.bilimind.data.llm.workbuddy.WbModel
import com.bilimind.data.llm.workbuddy.WorkBuddyAiProvider
import com.bilimind.data.llm.workbuddy.WorkBuddyAuth
import com.bilimind.data.llm.workbuddy.WorkBuddyCatalog
import com.bilimind.data.llm.workbuddy.WorkBuddyHttp
import com.bilimind.data.llm.workbuddy.isAuthExpired
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 模型配置的**真实**连接测试器。
 *
 * 为什么不做「只发一个 ping」的假测试：用户真正会踩的坑分散在六层——地址写错、断网、
 * Key 错、模型名错、模型能连但不吐字、流式被代理截断。只测一层会让「测试通过」变成
 * 误导，等真正对话时才失败。所以这里逐项探测并逐项给出结论：
 *
 * | 项 | UI 字段 | 怎么测 |
 * | --- | --- | --- |
 * | 1 | urlOk | 纯本地校验：baseUrl 非空 + http(s) 前缀 + 可被 OkHttp 解析；modelId 非空 |
 * | 2 | networkOk | 真的发出 HTTP 请求并拿到任意响应（4xx/5xx 也算通）；IOException 才算失败 |
 * | 3 | authOk | 401/403 或 provider 的 API_KEY_INVALID；WorkBuddy 看目录接口的登录态 |
 * | 4 | modelOk | OpenAI 兼容看 `/models` 列表是否包含 modelId；列表不可用时用最小对话兜底 |
 * | 5 | textOk | 非流式最小请求，模型返回非空文本 |
 * | 6 | streamOk | `stream=true` 最小请求，真收到至少一段增量（supportsStream=false 时跳过） |
 *
 * 设计约束：
 * - **不修改配置、不落盘任何东西**；API Key 由调用方传入，测试器不读 SecretStore 里的 Key
 *   （WorkBuddy 是例外：它的登录态整份存在 SecretStore，且对话协议不使用 API Key）。
 * - **message 绝不含 API Key / Token**：所有拼接进 message 的文本最后统一过一次脱敏，
 *   即使上游错误信息把请求头回显出来也会被替换成 `***`。
 * - **不抛异常**：每一项失败都落到对应的 ok 布尔与中文原因上；只有协程取消会向上传播。
 *
 * WorkBuddy 的两点协议差异（见 [WorkBuddyAiProvider] / [WorkBuddyCatalog]）：
 * - 上游不接受 `stream=false`：`buildChatBody` 恒写 `stream: true`，所以「非流式文本」探测
 *   走 [WorkBuddyAiProvider.chat]（内部流式请求 + 聚合增量），它同时验证增量能被读到；
 * - 模型目录来自 `/v3/config`（不是 `/models`），且三个路由器别名
 *   （`fast-model` / `balanced-model` / `deep-model`）不在目录列表里但仍合法。
 */
class ConnectionTester(
    private val secretStore: SecretStore,
    private val httpClient: OkHttpClient = HttpClientFactory.generic,
) {

    /**
     * 探测一份模型配置。
     *
     * @param apiKey 由调用方（仓储装饰器）从 SecretStore 读出的 API Key；OpenAI 兼容/DeepSeek
     *   必填（null 或空串会得到「还没有填写 API Key」的鉴权失败）；WorkBuddy 忽略此参数。
     * @return 六项结果 + 中文 message；method 本身不抛业务异常。
     */
    suspend fun test(config: AiProviderConfig, apiKey: String? = null): ConnectionTestReport =
        when (config.kind) {
            ProviderKind.WORKBUDDY -> testWorkBuddy(config)
            ProviderKind.DEEPSEEK, ProviderKind.OPENAI_COMPATIBLE -> testOpenAiCompat(config, apiKey)
        }

    // ------------------------------------------------------------------
    // OpenAI 兼容 / DeepSeek
    // ------------------------------------------------------------------

    /**
     * OpenAI 兼容协议的探测顺序：`GET /models` → `POST /chat/completions`（非流式）→
     * `POST /chat/completions`（流式）。
     *
     * 为什么先探 `/models`：它是唯一一个「无副作用、且能同时区分 401 与模型是否存在」的端点；
     * 但并非所有兼容服务都实现它（404/405 很常见），所以它失败时不判鉴权/模型失败，
     * 而是继续让真实对话探测给出结论。
     */
    private suspend fun testOpenAiCompat(config: AiProviderConfig, apiKey: String?): ConnectionTestReport {
        val draft = ProbeDraft()
        val key = apiKey?.trim().orEmpty()
        draft.hide(key)

        val urlProblem = urlProblem(config)
        if (urlProblem != null) {
            draft.urlReason = urlProblem
            return draft.toReport()
        }
        draft.urlOk = true
        val modelId = config.modelId.trim()
        val timeoutMs = timeoutOf(config)

        // ① 网络 + 鉴权 + 模型列表：一次 GET 拿三个信号。
        //    收到任何 HTTP 状态码都说明「网络通」；只有 IOException（DNS/连接/超时）才算网络失败。
        val modelsReply: HttpReply = when (
            val result = httpGet(
                url = modelsUrlFor(config.baseUrl),
                bearer = key.takeIf { it.isNotEmpty() },
                timeoutMs = timeoutMs,
            )
        ) {
            is AppResult.Failure -> {
                draft.networkReason = result.error.message.ifBlank { "无法连接模型服务" }
                return draft.toReport()
            }
            is AppResult.Success -> result.data
        }
        draft.networkOk = true

        if (key.isEmpty()) {
            // 已经确认网络通；没填 Key 直接给出可操作提示，不再浪费一次必然 401 的请求。
            draft.authReason = "还没有填写 API Key，请先到「模型」页保存密钥"
            return draft.toReport()
        }
        if (modelsReply.code == HTTP_UNAUTHORIZED || modelsReply.code == HTTP_FORBIDDEN) {
            // 401 与 403 对用户来说是同一件事：Key 不对或没权限。写明 HTTP 码方便对照服务商文档。
            draft.authReason = "API Key 无效或无权限，HTTP ${modelsReply.code}"
            return draft.toReport()
        }

        // 目录接口的三种结果：
        // - 2xx 且解析出列表：能确认鉴权与模型；列表里没有模型时仍继续文本探测，
        //   因为部分服务商的 /models 列表不完整（只列免费模型/需要额外开关），以真实对话为准。
        // - 2xx 但解析不出列表：鉴权已确认（2xx 说明请求被接受），模型交给文本探测。
        // - 非 401/403 的失败（404/405/5xx 等）：不能据此下结论，全部交给文本探测。
        var listSaysAbsent = false
        var listReason: String? = null
        var listFallback: String? = null
        if (modelsReply.code in HTTP_OK_RANGE) {
            draft.authOk = true
            when (val lookup = lookupModelInList(modelsReply.body, modelId)) {
                ModelListLookup.FOUND -> draft.modelOk = true
                ModelListLookup.ABSENT -> {
                    listSaysAbsent = true
                    listReason = "模型「$modelId」不在服务商返回的模型列表中"
                    listFallback = listReason
                }
                ModelListLookup.UNKNOWN -> listFallback = "模型列表接口返回的内容无法解析"
            }
        } else {
            listFallback = "模型列表接口返回 HTTP ${modelsReply.code}"
        }

        // ② 文本生成：非流式（stream=false）+ 极小的 max_tokens，确认真能拿到模型输出。
        val chatUrl = buildChatCompletionsUrl(config.baseUrl)
        if (chatUrl == null) {
            // urlProblem 已经校验过 baseUrl，这里只是与 provider 保持同款兜底，防止未来改动漏掉。
            draft.urlOk = false
            draft.urlReason = "接口地址无法解析为对话端点"
            return draft.toReport()
        }
        val textBody = buildChatBody(config, probeRequest(modelId, stream = false), stream = false)
        val textReply: HttpReply = when (
            val result = httpPost(
                url = chatUrl,
                bearer = key,
                body = textBody,
                mediaType = JSON_MEDIA_TYPE,
                accept = "application/json",
                timeoutMs = timeoutMs,
            )
        ) {
            is AppResult.Failure -> {
                recordTextFailure(
                    draft = draft,
                    error = result.error,
                    modelId = modelId,
                    modelKnown = draft.modelOk,
                    authKnown = draft.authOk,
                    priorFallback = listFallback,
                )
                applyListVerdict(draft, listSaysAbsent, listReason)
                return draft.toReport()
            }
            is AppResult.Success -> result.data
        }
        val textOutcome: AppResult<String> = if (textReply.code !in HTTP_OK_RANGE) {
            // 统一走 provider 的 httpError，401/404/429/5xx 的文案与真实对话完全一致。
            AppResult.Failure(httpError(config, textReply.code, textReply.body))
        } else {
            when (val parsed = parseNonStreamResponse(textReply.body)) {
                is AppResult.Success -> AppResult.Success(parsed.data.text)
                is AppResult.Failure -> parsed
            }
        }
        when (textOutcome) {
            is AppResult.Success -> {
                if (textOutcome.data.isBlank()) {
                    // parseNonStreamResponse 已把空 content 判成 Failure；这里是防御性分支。
                    recordTextFailure(
                        draft = draft,
                        error = emptyResponseError(),
                        modelId = modelId,
                        modelKnown = draft.modelOk,
                        authKnown = draft.authOk,
                        priorFallback = listFallback,
                    )
                    applyListVerdict(draft, listSaysAbsent, listReason)
                    return draft.toReport()
                }
                draft.textOk = true
                // 2xx 且模型给出了文本：鉴权与模型都被真实对话确认，目录缺失或过时不再影响结论。
                draft.authOk = true
                draft.modelOk = true
                draft.authUncertain = false
                draft.modelUncertain = false
            }
            is AppResult.Failure -> {
                recordTextFailure(
                    draft = draft,
                    error = textOutcome.error,
                    modelId = modelId,
                    modelKnown = draft.modelOk,
                    authKnown = draft.authOk,
                    priorFallback = listFallback,
                )
                applyListVerdict(draft, listSaysAbsent, listReason)
                return draft.toReport()
            }
        }

        // ③ 流式输出：配置没开启就不探测，如实标 false 并说明原因（allPassed 不包含 streamOk）。
        if (!config.supportsStream) {
            draft.streamReason = STREAM_DISABLED_REASON
            draft.streamSkipped = true
            return draft.toReport()
        }
        val streamOutcome = probeOpenAiStream(config, key, modelId, timeoutMs)
        applyStreamOutcome(draft, streamOutcome)
        return draft.toReport()
    }

    // ------------------------------------------------------------------
    // WorkBuddy
    // ------------------------------------------------------------------

    /**
     * WorkBuddy 的探测顺序：读本地凭据 → `WorkBuddyCatalog.fetch`（网络 + 鉴权 + 模型）→
     * `WorkBuddyAiProvider.chat`（文本）→ `WorkBuddyAiProvider.streamChat`（流式增量）。
     *
     * 不读 API Key：WorkBuddy 的凭据是 SecretStore 里的一整套登录态（accessToken / refreshToken /
     * domain / expiresAt），由 [WorkBuddyAuth] 管理；对话请求头里也不带 API Key。
     */
    private suspend fun testWorkBuddy(config: AiProviderConfig): ConnectionTestReport {
        val draft = ProbeDraft()

        val urlProblem = urlProblem(config)
        if (urlProblem != null) {
            draft.urlReason = urlProblem
            return draft.toReport()
        }
        draft.urlOk = true
        val modelId = config.modelId.trim()

        // 用同一个 httpClient 构造传输层，保证测试与真实对话共用请求头、超时与错误映射。
        // baseUrl 对 WorkBuddy 不生效（网关地址固定在 WorkBuddyWire.CN_CHAT_BASE）。
        val wbHttp = WorkBuddyHttp(httpClient)
        val auth = WorkBuddyAuth(wbHttp, secretStore)
        val catalog = WorkBuddyCatalog(wbHttp)
        val provider = WorkBuddyAiProvider(wbHttp, auth)

        // ① 凭据：先看本地登录态。没登录就不发请求，避免把「没登录」误报成网络失败。
        val loaded = auth.loadCredential()
        if (loaded is AppResult.Failure) {
            draft.authReason = "读取 WorkBuddy 登录凭据失败：${loaded.error.message}"
            return draft.toReport()
        }
        var credential: WbCredential = loaded.getOrNull()
            ?: run {
                draft.authReason = "尚未登录 WorkBuddy，请先完成授权"
                return draft.toReport()
            }
        draft.hide(credential.accessToken, credential.refreshToken)
        if (credential.isExpired()) {
            // 本地判断已过期（或上游没给 expiresAt）→ 先续期一次；续期失败按网络/鉴权如实归类。
            credential = refreshWorkBuddy(auth, draft) ?: return draft.toReport()
        }

        // ② 目录：同时覆盖网络、鉴权、模型三项。服务端说过期时续期重试一次
        //    （与 WorkBuddyAiProvider 的 openStreamWithAuthRetry 同款策略）。
        var models: List<WbModel>? = null
        var catalogFailure: AppError? = null
        var attempt = catalog.fetch(credential.accessToken, credential.domain)
        if (attempt is AppResult.Failure && isAuthExpired(attempt.error)) {
            credential = refreshWorkBuddy(auth, draft) ?: return draft.toReport()
            attempt = catalog.fetch(credential.accessToken, credential.domain)
        }
        when (attempt) {
            is AppResult.Success -> {
                draft.networkOk = true
                draft.authOk = true
                models = attempt.data
            }
            is AppResult.Failure -> {
                val error = attempt.error
                if (error.cause is IOException) {
                    // 连不上 / 超时：网络层没通，后续对话探测只会重复失败，直接收尾。
                    draft.networkReason = error.message.ifBlank { "无法连接 WorkBuddy" }
                    return draft.toReport()
                }
                // 拿到了 HTTP 响应（或本地凭据错误）：至少能确认网络通。
                // 本地「没有 refresh token」类错误 detail 以 op=auth/ 开头，不能算网络通。
                if (error.detail?.startsWith("op=auth/") != true) draft.networkOk = true
                when {
                    error.code == ErrorCode.API_KEY_INVALID || isAuthExpired(error) -> {
                        draft.authReason = error.message.ifBlank { "WorkBuddy 登录状态已失效，请重新登录" }
                        return draft.toReport()
                    }
                    error.code == ErrorCode.NO_PERMISSION -> {
                        draft.authReason = "账号无权限：${error.message}"
                        return draft.toReport()
                    }
                    else -> {
                        // 目录接口不是鉴权失败（404/5xx/业务错误）：不能据此判鉴权或模型失败，
                        // 继续用最小对话探测确认；原因留给 message 里的「无法确认」说明。
                        catalogFailure = error
                    }
                }
            }
        }

        val availableModels = models
        if (availableModels != null) {
            val ids = availableModels.map { normalizeModelId(it.id) }.toSet()
            val target = normalizeModelId(modelId)
            // 三个路由器别名不在 selectCliModels 的列表里（catalog 默认剔除），但文档明确
            // 允许把它们作为 model 值传上游，因此不能判成「模型不存在」。
            if (target !in ids && target !in WORKBUDDY_ROUTER_ALIASES) {
                draft.modelReason = "模型「$modelId」不在当前 WorkBuddy 账号可用的模型列表中"
                return draft.toReport()
            }
            draft.modelOk = true
        }

        val catalogFallback: String? = catalogFailure?.let { error ->
            "模型目录接口异常（${error.message.take(60)}）"
        }

        // ③ 文本生成：WorkBuddy 上游不接受 stream=false（buildChatBody 恒写 stream=true），
        //    所以这里调用 WorkBuddyAiProvider.chat：它内部以流式请求并聚合增量，
        //    是 App 里「非流式对话」的真实路径。注意它验证的是"能生成文本"，
        //    不能用来证明"服务端支持 stream=false"（这个约束在协议层就不成立）。
        val textResult = provider.chat(config, probeRequest(modelId, stream = false))
        when (textResult) {
            is AppResult.Success -> {
                if (textResult.data.text.isBlank()) {
                    recordTextFailure(
                        draft = draft,
                        error = emptyResponseError(),
                        modelId = modelId,
                        modelKnown = draft.modelOk,
                        authKnown = draft.authOk,
                        priorFallback = catalogFallback,
                    )
                    return draft.toReport()
                }
                draft.textOk = true
                // 聚合到非空文本说明凭据有效且模型可生成内容；目录接口的异常不再影响结论。
                draft.authOk = true
                draft.modelOk = true
                draft.authUncertain = false
                draft.modelUncertain = false
            }
            is AppResult.Failure -> {
                recordTextFailure(
                    draft = draft,
                    error = textResult.error,
                    modelId = modelId,
                    modelKnown = draft.modelOk,
                    authKnown = draft.authOk,
                    priorFallback = catalogFallback,
                )
                // WorkBuddy 的「文本生成」本身就是流式聚合（协议不接受 stream=false）。
                // 聚合为空时继续单独探一次流式，能如实给出「流式也没有增量」；
                // 其它错误（鉴权/模型/网络）再探只会重复失败，直接短路。
                if (!isEmptyTextError(textResult.error)) return draft.toReport()
            }
        }

        // ④ 流式输出：协议本身恒为流式，直接 collect 增量事件验证。
        //    不因 config.supportsStream=false 跳过：该字段只是界面偏好，不改变上游协议，
        //    跳过反而会把「能流式」误报成「流式不可用」。
        val streamOutcome = probeWorkBuddyStream(provider, config, modelId)
        applyStreamOutcome(draft, streamOutcome)
        return draft.toReport()
    }

    /**
     * 刷新 WorkBuddy 登录态并重新读取凭据；失败时把原因写进 [draft] 并返回 null。
     *
     * 为什么要区分刷新失败的原因：refresh 失败可能是断网（网络失败，可重试），
     * 也可能是 refreshToken 失效（鉴权失败，只能重新登录）。只有拿到服务端明确响应
     * 才算「网络通」；本地没有 refreshToken 的报错不能把网络算成通过。
     */
    private suspend fun refreshWorkBuddy(auth: WorkBuddyAuth, draft: ProbeDraft): WbCredential? {
        val refreshed = auth.refresh()
        if (refreshed is AppResult.Failure) {
            val error = refreshed.error
            if (error.cause is IOException) {
                draft.networkReason = "无法连接 WorkBuddy：${error.message}"
                return null
            }
            if (error.detail?.startsWith("op=auth/") != true) draft.networkOk = true
            draft.authReason = error.message.ifBlank { "WorkBuddy 登录状态已失效，请重新登录" }
            return null
        }
        val reloaded = auth.loadCredential()
        if (reloaded is AppResult.Failure) {
            draft.authReason = "读取 WorkBuddy 登录凭据失败：${reloaded.error.message}"
            return null
        }
        val credential = reloaded.getOrNull()
        if (credential == null) {
            draft.authReason = "WorkBuddy 登录凭据已失效，请重新登录"
            return null
        }
        draft.hide(credential.accessToken, credential.refreshToken)
        return credential
    }

    // ------------------------------------------------------------------
    // 流式探测
    // ------------------------------------------------------------------

    /**
     * OpenAI 兼容流式探测：`stream=true` 发最小请求，逐行读 SSE，收到任意非空 `delta` 即成功。
     *
     * 为什么不用 `parseNonStreamResponse` 那套 body 一次性读取：流式响应可能在拿到第一段
     * 增量后就长时间沉默（推理模型先想后答），逐行读能确保「收到增量」这一事实立刻成立；
     * 同时按项目已有的 SSE 规则忽略注释/`event:` 行，避免把 keep-alive 当数据。
     */
    private suspend fun probeOpenAiStream(
        config: AiProviderConfig,
        key: String,
        modelId: String,
        timeoutMs: Long,
    ): StreamProbeOutcome = withContext(Dispatchers.IO) {
        val url = buildChatCompletionsUrl(config.baseUrl)
        if (url == null) {
            return@withContext StreamProbeOutcome(
                text = "",
                error = AppError(
                    code = ErrorCode.PROVIDER_UNSUPPORTED,
                    message = "接口地址无效，无法发起流式请求",
                    detail = "invalid_base_url",
                ),
            )
        }
        val payload = buildChatBody(config, probeRequest(modelId, stream = true), stream = true)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $key")
            .header("Accept", "text/event-stream")
            .post(payload.toRequestBody(SSE_MEDIA_TYPE.toMediaType()))
            .build()
        val call = probeClient(timeoutMs).newCall(request)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        val deltas = StringBuilder()
        var failure: AppError? = null
        try {
            call.execute().use { response ->
                if (response.code !in HTTP_OK_RANGE) {
                    failure = httpError(config, response.code, response.body.string())
                } else {
                    val source = response.body.source()
                    while (failure == null && deltas.length <= MAX_PROBE_STREAM_CHARS) {
                        val line = source.readUtf8Line() ?: break
                        // 与 OpenAiCompatAiProvider 读取 SSE 的规则保持一致：只认 data: 行。
                        if (line.isEmpty() || line.startsWith(":") || line.startsWith("event:")) continue
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty()) continue
                        if (data == "[DONE]") break
                        val event = parseSseData(data) ?: continue
                        if (event.error != null) {
                            failure = event.error
                            break
                        }
                        val delta = event.delta
                        if (delta != null && delta.isNotEmpty()) deltas.append(delta)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (call.isCanceled() || !isActive) throw CancellationException("连接测试已取消")
            failure = NetworkErrors.fromIOException(e)
        } finally {
            cancelHandle?.dispose()
        }
        val error = failure
        StreamProbeOutcome(
            text = if (error == null) deltas.toString() else "",
            error = error,
        )
    }

    /**
     * WorkBuddy 流式探测：收集 [WorkBuddyAiProvider.streamChat] 的增量事件。
     *
     * provider 的约定是把传输/协议失败变成 [AiStreamEvent.Error] 事件；这里额外兜住
     * 协议外的意外异常，保证测试器「不向上抛业务异常」的契约不被破坏。
     */
    private suspend fun probeWorkBuddyStream(
        provider: WorkBuddyAiProvider,
        config: AiProviderConfig,
        modelId: String,
    ): StreamProbeOutcome {
        val deltas = StringBuilder()
        var failure: AppError? = null
        try {
            provider.streamChat(config, probeRequest(modelId, stream = true)).collect { event ->
                when (event) {
                    is AiStreamEvent.Delta -> {
                        if (deltas.length <= MAX_PROBE_STREAM_CHARS) deltas.append(event.text)
                    }
                    // 思考过程不算正文增量，也不影响「流式是否可用」的判定。
                    is AiStreamEvent.Reasoning -> Unit
                    is AiStreamEvent.Done -> Unit
                    is AiStreamEvent.Error -> failure = event.error
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            failure = NetworkErrors.fromIOException(e)
        } catch (e: Exception) {
            failure = AppError(
                code = ErrorCode.UNKNOWN,
                message = "流式请求失败：${e.message.orEmpty().take(120)}",
                detail = "stream_exception: ${e.javaClass.simpleName}",
                cause = e,
            )
        }
        val error = failure
        return StreamProbeOutcome(
            text = if (error == null) deltas.toString() else "",
            error = error,
        )
    }

    /** 把流式探测结果写进报告草稿。 */
    private fun applyStreamOutcome(draft: ProbeDraft, outcome: StreamProbeOutcome) {
        val error = outcome.error
        when {
            error != null -> {
                draft.streamReason = if (isEmptyTextError(error)) {
                    "流式响应没有收到任何增量内容"
                } else {
                    "流式请求失败：${error.message.ifBlank { "未知错误" }}"
                }
            }
            outcome.text.isNotBlank() -> draft.streamOk = true
            else -> draft.streamReason = "流式响应没有收到任何增量内容"
        }
    }

    // ------------------------------------------------------------------
    // 失败归类（文本探测）
    // ------------------------------------------------------------------

    /**
     * 文本探测失败后，把错误落到鉴权 / 模型 / 文本三个字段上。
     *
     * 关键判断是「这个错误到底证明了什么」：
     * - 401/403 → 证明鉴权没过，但不代表模型不存在（可能还没走到模型校验）；
     * - 「模型不存在」类业务错误 → 请求已经穿过鉴权层，所以能同时确认网络与鉴权；
     * - 空文本 → 2xx 说明鉴权与网络都没问题，但无法确认模型本身可用；
     * - 其它错误（429/5xx/超时）→ 鉴权无法确认，模型也无法确认，文案里说明原因。
     *
     * @param modelKnown 前序探测（模型列表/目录）已确认模型存在；此时文本失败不改写 modelOk
     * @param authKnown 前序探测已确认鉴权通过；此时文本失败不改写 authOk
     * @param priorFallback 前序探测没能下结论时的原因，用于解释「无法确认」
     */
    private fun recordTextFailure(
        draft: ProbeDraft,
        error: AppError,
        modelId: String,
        modelKnown: Boolean,
        authKnown: Boolean,
        priorFallback: String?,
    ) {
        when (classifyChatFailure(error)) {
            ChatFailureKind.AUTH -> {
                if (!authKnown) {
                    draft.authOk = false
                    draft.authUncertain = false
                    draft.authReason = error.message.ifBlank { "API Key 无效或无权限" }
                }
                draft.textReason = "鉴权未通过，未完成文本生成"
            }
            ChatFailureKind.PERMISSION -> {
                if (!authKnown) {
                    draft.authOk = false
                    draft.authUncertain = false
                    draft.authReason = "账号无权限：${error.message}"
                }
                draft.textReason = "无访问权限，未完成文本生成"
            }
            ChatFailureKind.MODEL_MISSING -> {
                // 能拿到「模型不存在」这类上游业务错误，说明请求已经穿过鉴权层；
                // 除非它本身就是被中断的传输错误（那什么都不算证明）。
                if (!authKnown) {
                    draft.authOk = !isTransportFailure(error)
                    draft.authUncertain = false
                }
                if (!modelKnown) {
                    draft.modelOk = false
                    draft.modelUncertain = false
                    draft.modelReason = modelMissingReason(modelId, error)
                }
                draft.textReason = "模型不可用，未完成文本生成"
            }
            ChatFailureKind.EMPTY_TEXT -> {
                // 2xx 却空内容：鉴权没问题；模型本身是否可用无法确认（可能被安全策略清空）。
                if (!authKnown) {
                    draft.authOk = true
                    draft.authUncertain = false
                }
                if (!modelKnown) {
                    draft.modelUncertain = true
                    draft.modelReason = joinReason(priorFallback, "文本探测返回空文本，无法确认模型可用")
                }
                draft.textReason = "模型返回了空文本"
            }
            ChatFailureKind.OTHER -> {
                if (!authKnown) {
                    if (isTransportFailure(error)) {
                        draft.authUncertain = true
                        draft.authReason = joinReason(priorFallback, "文本探测网络失败，无法确认")
                    } else {
                        // 收到了 HTTP 响应（429/5xx/400 等）：请求到达了服务端，鉴权层没有拒绝。
                        draft.authOk = true
                        draft.authUncertain = false
                    }
                }
                if (!modelKnown) {
                    draft.modelUncertain = true
                    draft.modelReason = joinReason(priorFallback, "文本探测失败，无法确认模型可用")
                }
                draft.textReason = error.message.ifBlank { "文本生成失败" }
            }
        }
    }

    private fun classifyChatFailure(error: AppError): ChatFailureKind = when {
        error.code == ErrorCode.API_KEY_INVALID || isAuthExpired(error) -> ChatFailureKind.AUTH
        error.code == ErrorCode.NO_PERMISSION -> ChatFailureKind.PERMISSION
        isEmptyTextError(error) -> ChatFailureKind.EMPTY_TEXT
        looksLikeModelMissing(error) -> ChatFailureKind.MODEL_MISSING
        else -> ChatFailureKind.OTHER
    }

    /**
     * 目录明确说「没有这个模型」时，即使文本探测因别的错误失败，也以目录结论为准。
     * 文本探测成功时 modelOk 已被覆盖成 true，[applyListVerdict] 不会改动它。
     */
    private fun applyListVerdict(draft: ProbeDraft, listSaysAbsent: Boolean, listReason: String?) {
        if (listSaysAbsent && !draft.modelOk && listReason != null) {
            draft.modelUncertain = false
            draft.modelReason = listReason
        }
    }

    // ------------------------------------------------------------------
    // 本地校验与小工具
    // ------------------------------------------------------------------

    /**
     * 第 1 项「接口地址与模型 ID」的本地校验。
     *
     * 文案与模型编辑页的校验保持一致（便于用户对照），额外加一层 OkHttp 解析校验：
     * 前缀对了不代表能发请求（如只有 `http://`），这类地址发请求会抛 IllegalArgumentException，
     * 必须在发请求之前拦下来。
     */
    private fun urlProblem(config: AiProviderConfig): String? {
        val baseUrl = config.baseUrl.trim()
        if (baseUrl.isEmpty()) return "接口地址不能为空"
        if (!baseUrl.startsWith("http://", ignoreCase = true) &&
            !baseUrl.startsWith("https://", ignoreCase = true)
        ) {
            return "接口地址必须以 http:// 或 https:// 开头"
        }
        if (baseUrl.toHttpUrlOrNull() == null) return "接口地址格式不正确，无法解析"
        if (config.modelId.isBlank()) return "模型 ID 不能为空"
        return null
    }

    private fun timeoutOf(config: AiProviderConfig): Long =
        config.timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)

    private fun probeRequest(modelId: String, stream: Boolean): AiChatRequest = AiChatRequest(
        messages = listOf(AiMessage(role = ChatRole.USER, content = PROBE_PROMPT)),
        modelId = modelId,
        temperature = 0.0,
        maxOutputTokens = PROBE_MAX_TOKENS,
        stream = stream,
    )

    /**
     * 与 [buildChatCompletionsUrl] 同一套版本段规则拼 `/models`：
     * `.../v1` → `.../v1/models`，`.../api/paas/v4` → `.../v4/models`，
     * 不带版本段 → `.../v1/models`（与对话端点的兜底保持一致）。
     */
    private fun modelsUrlFor(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        val root = if (trimmed.lowercase().endsWith("/chat/completions")) {
            trimmed.substring(0, trimmed.length - "/chat/completions".length).trimEnd('/')
        } else {
            trimmed
        }
        return if (VERSION_SUFFIX_REGEX.containsMatchIn(root)) "$root/models" else "$root/v1/models"
    }

    /**
     * 解析 `/models` 响应并判断是否包含目标模型。
     *
     * 兼容四种常见形态：`{"data":[{id}]}`（OpenAI/DeepSeek）、`{"models":[{id}]}`、
     * `{"data":{"models":[...]}}`、顶层数组；元素既可能是对象（取 `id`/`name`）也可能是字符串。
     * 解析不出列表时返回 [ModelListLookup.UNKNOWN]，由文本探测兜底，绝不误判模型不存在。
     */
    private fun lookupModelInList(body: String, modelId: String): ModelListLookup {
        val root = try {
            Json.parseToJsonElement(body)
        } catch (e: Exception) {
            return ModelListLookup.UNKNOWN
        }
        val array: JsonArray = when (root) {
            is JsonArray -> root
            is JsonObject -> {
                when (val data = root["data"] ?: root["models"]) {
                    is JsonArray -> data
                    is JsonObject -> {
                        (data["models"] as? JsonArray)
                            ?: (data["data"] as? JsonArray)
                            ?: return ModelListLookup.UNKNOWN
                    }
                    else -> return ModelListLookup.UNKNOWN
                }
            }
            else -> return ModelListLookup.UNKNOWN
        }
        val ids = array.mapNotNull { element ->
            when (element) {
                is JsonObject -> {
                    (element["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                        ?: (element["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                }
                is JsonPrimitive -> element.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                else -> null
            }
        }
        if (ids.isEmpty()) return ModelListLookup.UNKNOWN
        val target = normalizeModelId(modelId)
        return if (ids.any { normalizeModelId(it) == target }) ModelListLookup.FOUND else ModelListLookup.ABSENT
    }

    /** 各家模型列表的 id 形态不一：Gemini 的 `models/xxx` 与裸 `xxx` 都要能对上。 */
    private fun normalizeModelId(id: String): String = id.trim().removePrefix("models/")

    private fun isTransportFailure(error: AppError): Boolean = error.cause is IOException

    private fun isEmptyTextError(error: AppError): Boolean =
        error.detail == "empty_response" || error.detail == "empty_stream" ||
            error.message.contains("没有返回任何内容")

    private fun looksLikeModelMissing(error: AppError): Boolean {
        val haystack = (error.message + " " + error.detail.orEmpty()).lowercase()
        if (haystack.contains("model_not_found") ||
            haystack.contains("model not found") ||
            haystack.contains("model_not_exist")
        ) {
            return true
        }
        val mentionsModel = haystack.contains("model") || haystack.contains("模型")
        if (!mentionsModel) return false
        return MODEL_MISSING_HINTS.any { haystack.contains(it) }
    }

    /**
     * 「模型不存在」原因的文案。优先取上游原文（detail 形如 `HTTP 404: The model x does not exist`），
     * 因为 httpError 的通用文案在 404 时会说「接口地址不存在」，直接拼出来容易让用户以为是地址问题。
     */
    private fun modelMissingReason(modelId: String, error: AppError): String {
        val hint = error.detail
            ?.substringAfter(": ", "")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 120 }
            ?: error.message
        return "模型「$modelId」不存在或当前不可用（${hint.take(80)}）"
    }

    private fun joinReason(prior: String?, tail: String): String =
        if (prior.isNullOrBlank()) tail else "$prior；$tail"

    // ------------------------------------------------------------------
    // HTTP 执行
    // ------------------------------------------------------------------

    /** 探测用的 HTTP 客户端：在共享客户端基础上套本次超时，保留拦截器/连接池等配置。 */
    private fun probeClient(timeoutMs: Long): OkHttpClient = httpClient.newBuilder()
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    private suspend fun httpGet(url: String, bearer: String?, timeoutMs: Long): AppResult<HttpReply> {
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        if (!bearer.isNullOrEmpty()) builder.header("Authorization", "Bearer $bearer")
        return executeHttp(builder.get().build(), timeoutMs)
    }

    private suspend fun httpPost(
        url: String,
        bearer: String,
        body: String,
        mediaType: String,
        accept: String,
        timeoutMs: Long,
    ): AppResult<HttpReply> {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $bearer")
            .header("Accept", accept)
            .post(body.toRequestBody(mediaType.toMediaType()))
            .build()
        return executeHttp(request, timeoutMs)
    }

    /**
     * 执行一次 HTTP 请求并读完整响应体（只用于短 JSON 响应）。
     *
     * 在 `Dispatchers.IO` 上同步执行并挂 Job 取消回调：连接测试由用户主动触发、可能被界面取消，
     * 取消时必须真的把 OkHttp Call cancel 掉，否则协程结束了 socket 还在读。
     */
    private suspend fun executeHttp(request: Request, timeoutMs: Long): AppResult<HttpReply> =
        withContext(Dispatchers.IO) {
            val call = probeClient(timeoutMs).newCall(request)
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            val result: AppResult<HttpReply> = try {
                call.execute().use { response ->
                    AppResult.Success(HttpReply(code = response.code, body = response.body.string()))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (call.isCanceled() || !isActive) throw CancellationException("连接测试已取消")
                AppResult.Failure(NetworkErrors.fromIOException(e))
            } finally {
                cancelHandle?.dispose()
            }
            result
        }

    // ------------------------------------------------------------------
    // 内部数据
    // ------------------------------------------------------------------

    private data class HttpReply(val code: Int, val body: String)

    private data class StreamProbeOutcome(val text: String, val error: AppError?)

    private enum class ModelListLookup { FOUND, ABSENT, UNKNOWN }

    private enum class ChatFailureKind { AUTH, PERMISSION, MODEL_MISSING, EMPTY_TEXT, OTHER }

    /**
     * 报告草稿：六项 ok + 每项的中文原因，最后统一拼成 [ConnectionTestReport]。
     *
     * 为什么用可变草稿而不是到处构造完整报告：探测是分步短路/降级的，每个分支只需要
     * 改自己负责的那几项，最后收尾一次；message 的格式也只需在一处维护。
     */
    private class ProbeDraft {
        var urlOk: Boolean = false
        var networkOk: Boolean = false
        var authOk: Boolean = false
        var modelOk: Boolean = false
        var textOk: Boolean = false
        var streamOk: Boolean = false

        var urlReason: String = ConnectionTester.NOT_RUN
        var networkReason: String = ConnectionTester.NOT_RUN
        var authReason: String = ConnectionTester.NOT_RUN
        var modelReason: String = ConnectionTester.NOT_RUN
        var textReason: String = ConnectionTester.NOT_RUN
        var streamReason: String = ConnectionTester.NOT_RUN

        /** 无法确认（与「真实失败」区分）：例如模型列表不提供、文本探测被限流。 */
        var authUncertain: Boolean = false
        var modelUncertain: Boolean = false

        /**
         * 流式探测是否因「配置关闭了流式」而跳过。
         * 必须与「探测了但失败」区分：否则五项通过时会把流式失败误报成「基本通过」。
         */
        var streamSkipped: Boolean = false

        private val secrets = mutableListOf<String>()

        /** 登记需要从最终 message 里抹掉的敏感串（Key / Token），长度太短的忽略以免误伤正文。 */
        fun hide(vararg values: String?) {
            values.forEach { value ->
                if (!value.isNullOrBlank() && value.length >= MIN_SECRET_LENGTH) secrets.add(value)
            }
        }

        private fun sanitize(text: String): String {
            var out = text
            secrets.forEach { secret -> out = out.replace(secret, "***") }
            return out
        }

        private fun item(
            label: String,
            ok: Boolean,
            okWord: String,
            failWord: String,
            reason: String,
            uncertain: Boolean,
        ): String = when {
            ok -> "$label$okWord"
            reason == ConnectionTester.NOT_RUN -> "${label}未执行"
            reason == ConnectionTester.STREAM_DISABLED_REASON -> "${label}未执行（$reason）"
            uncertain -> "${label}无法确认（$reason）"
            else -> "$label$failWord（$reason）"
        }

        fun toReport(): ConnectionTestReport {
            val allOk = urlOk && networkOk && authOk && modelOk && textOk
            // 前缀必须与 ConnectionTestReport.allPassed 的定义一致（不含 streamOk，见
            // docs/01 §6.4「流式失败不影响整体通过」）：五项通过即不是「整体未通过」。
            // 但流式这一项要如实区分三种情况——探测通过 / 配置未开启（未验证）/ 探测了但失败，
            // 不能把「探测了且失败」说成「未验证」，也不能让用户以为完全没问题。
            val prefix = when {
                allOk && streamOk -> "连接测试通过："
                allOk && streamSkipped -> "连接测试基本通过（流式输出未验证）："
                allOk && !streamOk -> "连接测试基本通过（流式输出未通过）："
                else -> "连接测试未通过："
            }
            val parts = listOf(
                item("接口地址与模型 ID", urlOk, "正常", "无效", sanitize(urlReason), false),
                item("网络连接", networkOk, "正常", "失败", sanitize(networkReason), false),
                item("鉴权", authOk, "通过", "未通过", sanitize(authReason), authUncertain),
                item("模型", modelOk, "可用", "不可用", sanitize(modelReason), modelUncertain),
                item("文本生成", textOk, "正常", "失败", sanitize(textReason), false),
                item("流式输出", streamOk, "正常", "未通过", sanitize(streamReason), false),
            )
            return ConnectionTestReport(
                urlOk = urlOk,
                networkOk = networkOk,
                authOk = authOk,
                modelOk = modelOk,
                textOk = textOk,
                streamOk = streamOk,
                message = sanitize(prefix + parts.joinToString("；")),
            )
        }
    }

    private companion object {
        /** 探测提示词：越短越省 token，也让「是否真正生成文本」一目了然。 */
        const val PROBE_PROMPT = "请只回复：OK"

        /** 只要一个词；留 64 token 余量给「先想后答」的推理模型，避免空文本误判。 */
        const val PROBE_MAX_TOKENS = 64

        /** 与两个 provider 的超时钳制保持一致：过小会误判慢模型，过大让用户干等。 */
        const val MIN_TIMEOUT_MS = 1_000L
        const val MAX_TIMEOUT_MS = 300_000L

        /** 流式探测最多收集的字符数，防止模型不守提示词时把内存撑大。 */
        const val MAX_PROBE_STREAM_CHARS = 4_000

        const val HTTP_OK_RANGE_START = 200
        const val HTTP_OK_RANGE_END = 299
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403

        val HTTP_OK_RANGE = HTTP_OK_RANGE_START..HTTP_OK_RANGE_END

        /** 前置项未执行时的占位原因。 */
        const val NOT_RUN = "前置检测未执行"

        /** 流式输出被模型配置关闭时的原因（与真实失败区分文案）。 */
        const val STREAM_DISABLED_REASON = "该模型配置未开启流式输出"

        const val JSON_MEDIA_TYPE = "application/json; charset=utf-8"
        const val SSE_MEDIA_TYPE = "text/event-stream; charset=utf-8"

        /** 敏感串脱敏的最小长度：太短的串（如 "ok"）替换会误伤正常文案。 */
        const val MIN_SECRET_LENGTH = 6

        /** WorkBuddy 路由器别名：selectCliModels 默认剔除，但上游允许直接作为 model 传入。 */
        val WORKBUDDY_ROUTER_ALIASES = setOf("fast-model", "balanced-model", "deep-model")

        /** 与 buildChatCompletionsUrl 的版本段判断保持一致。 */
        val VERSION_SUFFIX_REGEX = Regex("/v\\d+[a-z0-9]*$", RegexOption.IGNORE_CASE)

        /**
         * 上游「模型不存在」类错误的文案特征。只在消息里同时出现 model/模型 时才采信，
         * 避免把 "endpoint does not exist" 这类 404 地址错误误判成模型不存在。
         */
        val MODEL_MISSING_HINTS = listOf(
            "does not exist",
            "not exist",
            "no such model",
            "unknown model",
            "invalid model",
            "unsupported model",
            "not supported",
            "not available",
            "not allowed",
            "not enabled",
            "模型不存在",
            "模型未找到",
            "模型不可用",
            "不支持的模型",
            "不支持该模型",
            "模型无权限",
        )
    }
}
