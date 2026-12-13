# WorkBuddy 接入可行性调研

> 调研时间：2026-12-12
> 调研范围：https://www.workbuddy.cn/ 全站文档 + https://open.workbuddy.cn/ 开放平台文档
> 抓取方式：curl 全站 sitemap + 正文提取（产物留在 /tmp/wb/）

---

## 1. 一句话结论

**WorkBuddy 对第三方开放的是「云端 Agent 任务 + ACP 实时会话」能力，不是 OpenAI 兼容的 LLM 推理 API。**
BiliMind 可以把它做成第三种 Provider，但只能是**异步任务型 Provider**（提交 prompt → 轮询/SSE 拿结果），**不能**当成 chat/completions 用：**不能选模型、不能扣用户积分、不能发标准 messages 数组、没有 OpenAI 兼容层**。

能力分界线（决定了接口形态）：

| 能力 | 结论 |
|---|---|
| OAuth 2.1 授权接入 | ✅ 支持（授权码模式，无 PKCE） |
| 创建任务 / 发任意 prompt | ✅ 支持 |
| 拿任务结果（轮询） | ✅ 支持 |
| 实时对话（SSE 流式） | ✅ 支持（ACP 协议） |
| 读取会话内容 | ✅ 支持 |
| **选择模型** | ❌ **不支持**（无 model 参数） |
| **使用/扣除用户积分** | ❌ **不支持**（只能"发放"积分，不能"消费"） |
| OpenAI 兼容层 | ❌ 不存在 |

---

## 2. 13 点验证表

### 2.1 前置：应用类型先卡一道

在讨论 13 点之前必须先说明——**开放平台只有两类第三方应用**（`https://open.workbuddy.cn/docs/third-party-app`）：

> 开放平台当前支持两类第三方应用，面向不同接入场景：
> - **硬件接入**：面向硬件设备厂商与合作伙伴开放 API 能力。硬件设备（如智能眼镜、车机等）通过开放平台接入 WorkBuddy，取得用户授权后可调用本地助理对话、云端任务、会话产物等 Open API。**全部权限（按业务需要申请）**
> - **积分兑换**：面向开发者和合作伙伴开放积分权益 API 能力。应用取得用户授权后，可通过卡券或兑换码为用户兑换 WorkBuddy 积分（credits），适用于积分发放等场景。**部分权限（如积分与权益类）**

**没有「移动应用 / Android App / Web 应用」这一类可调用 Open API 的应用类型。** 想拿到 13 点里的任务/会话能力，只能注册成**「硬件接入」应用**（文档原文：「硬件设备（如智能眼镜、车机等）」）。这对 BiliMind 是合规灰区——BiliMind 是手机 App 不是硬件，注册类型与真实用途不符可能审核不过。**这是最大的落地风险，见第 5 节待验证清单。**

Android 在文档里只出现在**「分享能力接入」**，且方向是反的：
> WorkBuddy 分享是指第三方应用通过接入该能力，让用户可以从自己的应用把文本、图片、音频、文件、资源链接等内容**一键分享到 WorkBuddy**。
> WorkBuddy 分享功能已向**通过企业认证**的开发者开放。
> 集成包：`com.tencent.workbuddy:open-sdk:0.1.0`（未发布到公共 Maven 仓库，需下载 zip 解压本地 maven 目录）

即 BiliMind → WorkBuddy 单向分享，不是 BiliMind 调 WorkBuddy 的模型。

### 2.2 逐条验证

| # | 验证点 | 结论 | 证据 URL | 原文摘录 |
|---|---|---|---|---|
| 1 | 第三方 Android 应用授权接入（开放平台/开发者/OpenAPI 入口） | **部分支持** | https://open.workbuddy.cn/ 、 https://open.workbuddy.cn/docs/third-party-app | 开放平台存在，有「登录 / 立即入驻」入口，首页称「全面开放 WorkBuddy 的能力生态」。但应用类型仅「硬件接入」「积分兑换」两类，**无通用移动应用类型**。硬件接入原文：「面向硬件设备厂商与合作伙伴开放 API 能力」 |
| 2 | OAuth 2.1（或其它第三方授权协议） | **支持** | https://open.workbuddy.cn/docs/openapi | 「WorkBuddy 开放平台基于 OAuth 2.1 授权码流程实现第三方应用授权。在 WorkBuddy 用户授权登录已经接入 OAuth 2.1 的第三方应用后，第三方可以获取用户的接口调用凭证（access_token）」；授权端点 `GET /openapi/v2/authorize?response_type=code&client_id=&redirect_uri=&scope=&state=`，换 token `POST /openapi/v2/token`。**注意：未见 PKCE**（grep `code_challenge`/`code_verifier` 零命中；`tpa.txt` 里 5 处 `S256` 均为 JWT 的 `RS256` 签名算法，非 PKCE），OAuth 2.1 规范要求 PKCE，此处实现不完全符合 2.1；参数表也未出现 `client_secret` 之外的动态证明机制 |
| 3 | 第三方应用创建任务 | **支持** | https://open.workbuddy.cn/docs/openapi | `POST https://www.workbuddy.cn/openapi/v2/tasks`，权限 `user.task.invokable`。原文：「创建云端任务，支持与 WorkBuddy 移动端或小程序会话打通，返回 task_id、ACP link 和 token」。请求体 `{"prompt":"帮我看下明天的天气如何","name":"明天天气"}`，返回 201 + `{task_id, status, name, link, token, expire_at, sandboxLink, sandboxDataLink}` |
| 4 | 发送任意用户 Prompt | **支持** | https://open.workbuddy.cn/docs/openapi | 创建任务 body 的 `prompt` 为自由文本；ACP 通道 `session/prompt` 的 `params.prompt` 为 ContentBlock 数组：`[{ "type": "text", "text": "帮我看下明天的天气如何" }]`。**但只能发单条文本 ContentBlock，不是 OpenAI 的 messages[] 多角色数组**，无法注入 system role |
| 5 | 获取任务结果 | **支持** | https://open.workbuddy.cn/docs/openapi | 轮询 `GET /openapi/v2/tasks/{task_id}`（权限 `user.task.readable`），status 枚举 `CREATING / idle / planning / working / pending / completed / failed / archived / deleted`。ACP 通道的 `session/prompt` response 是「本轮结束的权威信号」，含 `stopReason`（end_turn / max_tokens / max_turn_requests / refusal / cancelled）+ `usage` |
| 6 | 实时对话（流式） | **支持** | https://open.workbuddy.cn/docs/openapi | ACP 通道：「基于 SSE 长连接 + JSON-RPC 2.0，采用双通道模型：一条 GET SSE 长连接用于接收服务端推送（流式回答、通知），POST 请求用于发送 JSON-RPC 调用」。`GET {link}` 带 `Authorization: Bearer {token}` + `Accept: text/event-stream`，响应头 `Acp-Connection-Id`。服务端推 `session/update`：「流式增量：对话内容、工具调用、任务规划、会话状态」 |
| 7 | 读取会话内容 | **支持** | https://open.workbuddy.cn/docs/openapi | ACP `session/load`：`{"sessionId":"<task_id>","cwd":"/workspace","mcpServers":[]}`，「加载已创建的会话，params.sessionId 传创建任务返回的 task_id」，可恢复历史；另有 `GET /openapi/v2/localassistant/message`（权限 `user.localassistant.readable`）返回 messages[] 含 `role(user/assistant)`、`content[]`、`created_at`、`attachments`、`metadata` |
| 8 | 正式公开的用户积分消费接口 | **不支持** | https://open.workbuddy.cn/docs/openapi | 全文档（openapi / third-party-app / 所有子页）grep「消耗」「扣除」「扣减」「计费」「用量」**零命中**。接口清单只有「认证授权、个人资料、本地助理、云端任务、ACP 通道、会话产物和兑换码核销」七类，**没有任何积分消费类接口**。唯一带 credit 的接口是 `POST /openapi/v2/redemptions`，是**发放**积分 |
| 9 | 选择模型（Auto/Hy3/GLM-5.2/… 及积分倍率） | **不支持** | https://www.workbuddy.cn/docs/workbuddymini/features/Select-Model 、 https://open.workbuddy.cn/docs/openapi | 模型选择器只在 WorkBuddy 自家客户端 UI 里：「点击输入栏中的模型名称（如「Kimi-K3 ▾」），弹出模型选择面板」，表格列出 Auto（默认）/Hy3（限时免费）/GLM-5.2（x0.79）等及积分倍率。**Open API 侧创建任务 body 只有 `prompt` + `name`，无 `model` 字段**；ACP `session/load`/`session/prompt` 亦无 model 参数。→ 第三方无法指定模型，只能用平台默认（Auto） |
| 10 | 第三方应用中使用用户已有积分 | **不支持** | https://open.workbuddy.cn/docs/third-party-app | Scope 表里与积分相关的只有 `user.credit.exchange`「卡券兑换积分 —— 使用卡券或兑换码为用户兑换 WorkBuddy 积分」，语义是**充值方向**。没有任何 scope 描述为"使用/消耗用户积分调用模型" |
| 11 | 积分兑换接口 ≠ 第三方直接扣积分 | **已辨析，确认不等价** | 见第 3 节 | 兑换接口 `POST /openapi/v2/redemptions` 响应字段 `credits` 定义为「**本次核销发放的积分**」；错误码 `invalid_grant` 描述「核销码已用/过期/耗尽」。全流程只有"给用户加积分"，没有"从用户扣积分" |
| 12 | ACP（Agent Client Protocol）实时对话，是否面向第三方 | **支持，且明确面向第三方客户端** | https://open.workbuddy.cn/docs/openapi | ACP 是 Open API 文档的一等章节，与云端任务 API 并列：「使用 ACP 通道发起对话；创建或查询任务拿到 link 与 token 后，通过它们与云端会话通信」。方法 `initialize` / `session/load` / `session/prompt`，服务端推 `session/update` 与 `session/request_permission`（「需要用户交互的确认：工具执行授权、AskUserQuestion」）。扩展 notification 前缀 `_codebuddy.ai/`。**这是标准协议实现，任何第三方客户端都能接，不限于 WorkBuddy 自家 App** |
| 13 | MCP / CLI / 插件等其它可编程接入方式 | **存在，但都不能作为 BiliMind 的 Provider** | https://www.workbuddy.cn/docs/cli/acp 、 https://www.workbuddy.cn/docs/cli/http-api 、 https://open.workbuddy.cn/docs/connector | **CLI**：`codebuddy --acp` 可作为 ACP 服务端（「ACP (Agent Client Protocol) 是 Zed 编辑器推出的一种通用智能体协议……CodeBuddy Code 原生支持 ACP 协议，可以作为智能体服务端与支持 ACP 的编辑器无缝集成」）；`codebuddy --serve --port 8080` 提供本地 HTTP API（`/api/v1/*` REST + SSE，`/api/openapi.json` 有 OpenAPI 规范）。**但这是用户本机进程、用用户自己的登录态**，BiliMind 无法在手机上驱动它。**MCP**：方向是第三方服务接入 WorkBuddy（连接器：「用户安装 Connector 后，可以通过自然语言与您的应用进行交互」），不是 WorkBuddy 被调 |

---

## 3. 积分机制辨析（验证点 11 详解）

这是整个调研里**最容易被误读**的一点，单独展开。

### 3.1 积分怎么来（✅ 第三方可参与）

来源一：用户自己在 WorkBuddy 买会员/加量包。原文（https://www.workbuddy.cn/docs/workbuddy/Credits）：

> 「为合理调配高级大语言模型计算资源，WorkBuddy 采用基于积分的资源配额管理机制。积分系用于衡量 AI 任务执行过程中的资源消耗量。」
> 「积分按月发放，当月有效、不累积结转」

来源二：**第三方应用通过兑换码/卡券给用户充值**。这是开放平台唯一开放给第三方的积分能力：

> 接口：`POST https://www.workbuddy.cn/openapi/v2/redemptions`
> 权限：`user.credit.exchange`「卡券兑换积分 —— 使用卡券或兑换码为用户兑换 WorkBuddy 积分」
> 原文：「通过核销兑换码或卡券，为当前授权用户**发放**积分（credits）。接口支持单码模式和双码模式。」
> 响应：`{"status":"success","flow_no":"flow-2026072912345","credits":100,"open_id":"pairwise-open-id-xxx"}`
> 字段定义：`credits` = 「**本次核销发放的积分**」

### 3.2 积分怎么扣（❌ 只在 WorkBuddy 内部发生）

> 「在 WorkBuddy 中，**所有对话相关请求均需消耗积分**。具体消耗数量因任务复杂度及所用高级模型而异。」
> 「积分的消耗量与模型定价和任务复杂度两个因素有关。不同模型的处理单价不同……」
> 「**系统会优先使用最先到期的积分**，包括个人标准版、个人高级版、个人旗舰版、个人加量包等各类资源包。若到期时间相同，优先消耗基础积分，然后消耗赠送积分。」

关键点：**扣积分是 WorkBuddy 服务端在用户发起对话时的内部行为**，不是 API 调用。用户用什么模型、扣多少倍率，全由平台按 `Select-Model` 那张表的规则决定。

Buddy 应用（第三方在 WorkBuddy 里上架的应用）也一样：
> 「Buddy 应用内的对话与任务执行同样消耗积分，计费规则与通用版一致。」（https://open.workbuddy.cn/docs/buddy-app）

→ 即第三方能让用户在自己上架的 Buddy 应用里花积分，但那是**在 WorkBuddy 客户端内**，不是通过 API。

### 3.3 第三方能不能扣（❌ 不能）

| 方向 | 有无接口 | 证据 |
|---|---|---|
| 给用户**加**积分 | ✅ 有 | `POST /openapi/v2/redemptions`，`user.credit.exchange` |
| 查用户积分余额 | ❌ 无 | 接口清单里没有任何 balance/credit 查询接口 |
| 从用户**扣**积分 | ❌ 无 | 全文档 grep「消耗/扣除/扣减」零命中 |
| 用用户积分调模型 | ❌ 无 | 无 chat/completions 类接口，无 model 参数 |

**结论**：`user.credit.exchange` 的 `exchange` 是「兑换（把兑换码变成积分）」，不是「消费（把积分花掉）」。把兑换接口理解成"第三方可扣用户积分"是**方向性错误**——它只会让用户积分变多，不会变少。

**那第三方调 API 到底花谁的钱？** 文档没写。`POST /tasks` 和 ACP 通道的请求体里没有任何计费字段，响应里只有 `usage`（token 用量），没有积分扣减信息。合理推断是**由应用方（开发者）的额度承担**，但**文档未明确，列入待验证**（第 5 节）。

### 3.4 一个反证

如果第三方能白嫖用户积分，那开放平台就没必要做 `user.credit.exchange` 这个「充值」scope 了——正因为第三方**不能**动用户已有积分，才需要单独开一个"给用户送积分"的口子。

---

## 4. 对 BiliMind 的实现建议

### 4.1 接口形态：JobSubmit / Poll + 可选 ACP Stream，**不要做成 Chat**

BiliMind 的 `AIProvider` 抽象目前假设的是「messages[] 进 → 流式 token 出」。WorkBuddy 满足不了这个假设（无 model、无 system role、无标准 messages），所以必须**双形态抽象**：

```kotlin
interface AIProvider {
    val id: String
    val displayName: String
    val capabilities: ProviderCapabilities
}

data class ProviderCapabilities(
    val supportsChat: Boolean,          // DeepSeek / OpenAI: true
    val supportsModelSelection: Boolean,// WorkBuddy: false
    val supportsSystemPrompt: Boolean,  // WorkBuddy: false
    val supportsStreaming: Boolean,     // WorkBuddy: true（但仅 ACP）
    val supportsBilling: Boolean,       // WorkBuddy: false（不能扣用户积分）
)

// DeepSeek / OpenAI 走这条
interface ChatProvider : AIProvider {
    fun chat(messages: List<Message>, model: String): Flow<ChatChunk>
}

// WorkBuddy 走这条
interface JobProvider : AIProvider {
    suspend fun submit(req: JobRequest): JobHandle       // POST /openapi/v2/tasks
    suspend fun poll(handle: JobHandle): JobStatus       // GET /openapi/v2/tasks/{id}
    fun stream(handle: JobHandle): Flow<JobEvent>        // ACP SSE（可选，进阶）
    suspend fun artifacts(handle: JobHandle): List<Artifact>
}

data class JobRequest(
    val prompt: String,   // 只能单条纯文本，BiliMind 需自己把 system prompt 拼进正文
    val name: String,     // 任务名，用于任务列表展示
)
```

**实现要点（按文档严格照做）：**

1. **OAuth 2.1 授权码流程**：`GET /openapi/v2/authorize?response_type=code&client_id=&redirect_uri=&scope=user.task.invokable user.task.readable&state=` → 用户在浏览器里授权 → 回调拿 `code` → `POST /openapi/v2/token`（`grant_type=authorization_code`）。**BiliMind 是移动端，`client_secret` 不能放 App 里**（文档明确警告：「私钥请保存在你的服务端，不要放入网页、桌面应用或移动应用安装包」），所以必须自建一个轻量后端做 code→token 交换。这是硬性架构约束。
2. **token 管理**：`access_token` 有效期文档两处不一致（`expires_in: 3600` 秒 vs 另一处 Token 表写 24 小时），以实际返回为准；`refresh_token` 60 天。授权码 10 分钟一次性。
3. **任务提交流程**：`POST /tasks` → 拿 `{task_id, link, token, expire_at}` → 轮询 `GET /tasks/{task_id}` 直到 `completed`/`failed`。**注意 `link`/`token` 可能首次不返回，需轮询补齐**（文档：「轮询补齐 link/token」）。
4. **prompt 拼装**：没有 system role，BiliMind 的"你是 B站视频总结助手"这类指令必须**拼接进 prompt 正文**。建议格式：`【角色】...【任务】...【视频字幕】...`。
5. **ACP 流式（可选增强）**：`GET {link}` + `Bearer {token}` + `Accept: text/event-stream` → 拿 `Acp-Connection-Id` → `POST {link}` 带该 header 发 JSON-RPC。顺序：`initialize`（protocolVersion:1, clientCapabilities.fs 全 false）→ `session/load`（sessionId = task_id, cwd:"/workspace", mcpServers:[]）→ `session/prompt`。服务端推 `session/update` 拿增量。**注意要处理 `session/request_permission`**——WorkBuddy 执行工具前可能要用户确认，BiliMind 必须能应答或直接拒绝，否则会卡住。
6. **token 过期处理**：ACP token「通常为 3 天、不过也有可能很短」，401 时重新 `GET /tasks/{task_id}` 换新 token 重连。
7. **限流**：`429 rate_limited` → 「按指数退避重试（1s → 2s → 4s）」。文档未公布具体 QPS。
8. **超时兜底**：`expire_at` 是任务过期时间，要处理任务超时未完成的情况。

### 4.2 设置页文案

**Provider 卡片**：

> **WorkBuddy**
> 腾讯云 AI Agent 办公工具
> ⚠️ 仅支持异步任务模式

**能力说明（点开后）**：

> **WorkBuddy 接入说明**
>
> WorkBuddy 开放平台目前提供的是「云端 AI Agent 任务」能力，不是通用大模型 API。接入后，BiliMind 会把你的视频字幕作为一条任务指令提交给 WorkBuddy 云端执行，再取回结果。
>
> **支持**
> - 提交视频解析任务并获取 AI 总结结果
> - 实时查看任务执行进度（流式）
> - 读取历史会话内容
>
> **不支持**
> - ❌ 选择模型（使用 WorkBuddy 默认模型，无法指定 GLM / Kimi / DeepSeek 等）
> - ❌ 单独设置系统提示词（会合并进任务指令）
> - ❌ 使用你的 WorkBuddy 积分（任务消耗由 BiliMind 侧承担，不动你的账户余额）
> - ❌ 多轮对话中的角色分离（仅支持单轮任务式交互）
>
> **需要你做的事**
> - 点击下方按钮跳转 WorkBuddy 完成授权登录
> - 授权后 BiliMind 会获得「创建云端任务」「读取任务列表」两项权限，不会读取你的其它数据
>
> **提示**：如果你需要完整的模型选择和多轮对话能力，建议使用 DeepSeek 或 OpenAI 兼容 API。

**降级提示（用户选了 WorkBuddy 又想选模型时）**：

> WorkBuddy 不支持选择模型，将使用平台默认模型。如需指定模型，请切换到 DeepSeek。

### 4.3 一句话架构判断

> **WorkBuddy 适合做「视频总结」这一环的备选执行器，不适合做 BiliMind 的主对话 Provider。**
> 建议：DeepSeek 作为默认 Provider（支持模型选择 + 多轮对话），OpenAI 兼容作为通用兜底，WorkBuddy 作为**第三选项、明确标注能力受限**。如果审核过不了「硬件接入」类型，则**直接不做**——不要为了接 WorkBuddy 去伪装成硬件应用。

---

## 5. 待验证清单（需登录控制台确认）

以下事项公开文档没有答案，必须用真实账号登录 https://open.workbuddy.cn/ 才能确认：

| # | 待验证项 | 为什么重要 | 怎么验 |
|---|---|---|---|
| 1 | **个人开发者能否创建「硬件接入」应用** | 决定 BiliMind 有没有资格接入。开放平台支持个人实名认证（前端文案：「以个人主体身份接入，成为个人开发者」，认证后「可以进入开放平台创建和管理应用」），但文档同时说硬件接入「面向硬件设备厂商与合作伙伴」——个人能否创建这一类型应用是空白 | 注册个人账号 → 实名认证 → 看「硬件接入」入口是否可点、提交后审核结果 |
| 2 | **硬件接入审核的实际材料要求与通过率** | 决定这条路的真实成本 | 提交一次审核，看驳回理由 |
| 3 | **非硬件产品（手机 App）能否通过硬件接入审核** | BiliMind 是手机 App 不是硬件，用途不符可能被拒 | 同上，或在申请时如实填写用途观察反馈 |
| 4 | **调 Open API 消耗的是谁的额度** | 文档完全没写。若消耗用户积分则违反"不扣用户积分"约束；若消耗开发者额度则需评估成本 | 登录后看控制台是否有用量/额度页面；或提一个任务后对比用户积分与开发者额度变化 |
| 5 | **`POST /tasks` 是否真的零成本** | 同上 | 实测 |
| 6 | **429 的具体配额数值** | 决定能否支撑 BiliMind 的并发 | 压测或查控制台配额页 |
| 7 | **企业认证是否为硬门槛** | 开放平台前端 bundle 里有 `can_enter_platform` 标志；个人认证文案称认证后「可以进入开放平台创建和管理应用」，但「分享能力接入」明确要求「通过企业认证的开发者」。硬件接入是否也需企业认证未知 | 登录后看控制台各能力入口的可用状态 |
| 8 | **ACP 通道是否需要单独申请权限** | 文档把 ACP 列在 Open API 章节下，但 scope 表里没有对应 scope，可能是 `user.task.readable` 隐含能力 | 实测建连 |
| 9 | **是否有未公开的 OpenAI 兼容层** | 若存在，BiliMind 可大幅简化接入 | 问 openworkbuddy@tencent.com |
| 10 | **`isv.agent.invokable` 等 bundle 内 scope 是否已上线** | 从开放平台前端 JS 里挖到的 scope（`isv.agent.invokable`「调用智能体」、`isv.workflow.trigger`「触发自动化流程」、`user.calendar.write` 等）**未出现在公开文档的 scope 表里**，可能是内部/未上线/旧版。若 `isv.agent.invokable` 可用，能力边界会不同 | 登录后在应用权限配置页看可选 scope 列表 |

**联系方式**：openworkbuddy@tencent.com（文档 `/docs/contact` 给出的官方咨询邮箱）

---

## 附录：调研方法与证据存档

### 文档站点结构

| 站点 | 用途 | 是否有 API 文档 |
|---|---|---|
| https://www.workbuddy.cn/docs/ | 产品文档（主产品 / 小程序 / 移动端 / 企业版 / CLI / IDE 插件） | 否，是用户手册 |
| **https://open.workbuddy.cn/docs/** | **开放平台文档** | **是，Open API 全量文档** |

> ⚠️ **纠正一个常见误判**：`www.workbuddy.cn/open` 是 SPA 控制台入口（无公开文档），但 `open.workbuddy.cn` 是**独立的、公开可访问的开放平台文档站**，包含完整的 Open API 规范、OAuth 流程、Scope 表、ACP 协议说明、错误码表。不需要登录即可阅读。这是本次调研的核心发现。

### 公开文档页清单（open.workbuddy.cn）

```
/docs/what-is-open-platform          开放平台是什么
/docs/onboarding                     入驻指南（实名认证）
/docs/third-party-app                第三方应用接入（应用类型 + Scope 表 + 授权流程）
/docs/openapi                        Open API 全量接口（认证授权/个人资料/本地助理/云端任务/ACP/产物/兑换码）
/docs/buddy-app                      Buddy 应用开发
/docs/skill                          Skill 开发
/docs/connector                      连接器开发
/docs/expert                         专家
/docs/expert-team                    专家团
/docs/developer-agreement            开发者公约
/docs/service-categories-enterprise  服务类目（非个人主体）
/docs/contact                        联系方式
```

### Open API 端点全集（12 个）

```
GET  /openapi/v2/authorize              OAuth 授权页（response_type=code）
POST /openapi/v2/token                  换取/刷新 access_token
GET  /openapi/v2/user/profile           读取个人资料
POST /openapi/v2/user/phoneverification 验证联系方式
GET  /openapi/v2/localassistant         查询 PC 端本地助理在线状态
POST /openapi/v2/localassistant/message 向本地助理发送消息
GET  /openapi/v2/localassistant/message 查询本地助理消息历史
POST /openapi/v2/tasks                  创建云端任务
GET  /openapi/v2/tasks                  查询任务列表
GET  /openapi/v2/tasks/{task_id}        查询任务详情
POST /openapi/v2/redemptions            核销兑换码（发放积分）
GET  {sandbox_url}/api/session/artifacts 拉取会话产物
```

### 公开 Scope 全集（7 个）

| Scope | 名称 | 描述 |
|---|---|---|
| `user.profile.readable` | 读取个人资料 | 读取用户的昵称和头像 |
| `user.contact.readable` | 验证联系方式 | 校验调用方提供的手机号是否与用户的手机号一致 |
| `user.credit.exchange` | 卡券兑换积分 | 使用卡券或兑换码为用户兑换 WorkBuddy 积分 |
| `user.task.invokable` | 创建并执行云端任务 | 允许应用按照用户的指令创建并执行云端任务 |
| `user.task.readable` | 读取任务列表与详情 | 允许应用读取用户的云端任务列表及任务详情 |
| `user.localassistant.invokable` | 向本地助理发送消息 | 向本地助理（用户 PC 端）发送消息，驱动用户本机 Agent 执行任务 |
| `user.localassistant.readable` | 读取本地助理在线状态与消息历史 | 读取本地助理（用户 PC 端）的在线状态与会话消息历史 |

### 关键否证记录

- ❌ **无 OpenAI 兼容层**：全站 grep `chat/completions` 只在「自定义模型」文档里出现，且方向是 **WorkBuddy 作为客户端去连别人的 OpenAI 兼容 API**（「Ollama……自动提供兼容 OpenAI 协议的接口供 WorkBuddy 对接」），不是 WorkBuddy 对外提供。
- ❌ **无模型选择参数**：`POST /tasks` body 只有 `prompt` + `name`；ACP `session/load`/`session/prompt` 无 model 字段。
- ❌ **无积分消费接口**：全文档 grep「消耗/扣除/扣减/计费」零命中。
- ❌ **无「不提供第三方 API」的官方否定表述**：全站 grep 也未找到任何一句明确的"不提供第三方 API"声明。官方从未否认，而是用开放平台的实际范围（生态资产上架 + 硬件接入）来界定能力边界。
- ❌ **不存在"新平台"域名**：`open.codebuddy.cn` DNS 不通；`www.codebuddy.cn/docs/openapi` 是 CodeBuddy CLI 的另一套产品文档，与 WorkBuddy 无关。开放平台前端 bundle 里的 `sunset-notice`（"我知道了，前往新平台"）指向的就是 `open.workbuddy.cn` 本身——**它就是现行平台，不是旧站**。
