# WorkBuddy 直连协议（实测验证）

> 本文所有结论均于 2026-12-13 用真实凭据在本机实测通过，不是推测。
> **2026-12-19 用户决策**：WorkBuddy 保持非官方接入即可（不要求官方开放平台接口）；本文所述非官方客户端协议实现与风险提示继续保留。
> 与 `docs/workbuddy-feasibility.md`（调研阶段的推测）冲突时，以本文为准。

## 0. 结论摘要

手机直连可行。Android 端不需要任何桌面端二进制、不需要设备指纹、
不需要 `turing_sdk`。三件套足够：**CN 网关 + Bearer token + 流式**。

已验证通过的调用链：

```
POST https://copilot.tencent.com/v2/plugin/auth/state?platform=workbuddy
  → 200 {"code":0,"data":{"state":"<uuid>","authUrl":"https://copilot.tencent.com/login?platform=workbuddy&state=<uuid>"}}
用户在 WebView 打开 authUrl 完成登录
GET  https://copilot.tencent.com/v2/plugin/auth/token?state=<uuid>
  → 200 {"code":0,"data":{"accessToken":"...","refreshToken":"...","domain":"...","expiresIn":...}}
GET  https://copilot.tencent.com/v3/config                (模型目录，62 个模型)
POST https://copilot.tencent.com/v2/chat/completions       (对话，必须 stream:true)
POST https://copilot.tencent.com/v2/plugin/auth/token/refresh  (刷新)
```

## 1. 网关与区域

| 常量 | 值 | 用途 |
|---|---|---|
| `CN_CHAT_BASE` | `https://copilot.tencent.com` | 对话、模型目录、OAuth、刷新 |
| `CN_BILLING_BASE` | `https://www.codebuddy.cn` | 计费/签到，BiliMind 不需要 |
| 国际版 | `https://www.workbuddy.ai` / `codebuddy.ai` | BiliMind 只做 CN |

**区域判定看凭据的 `domain` 字段**。CN token 只被 `copilot.tencent.com` 接受；
国际 token 在这里一律 401。BiliMind 第一版只支持 CN。

## 2. 对话端点（最容易搞错的一条）

**真实端点是 `/v2/chat/completions`，不是 `/v1/chat/completions`。**
`/v1/*` 是 DSH 插件本地 shim 的入口，不是上游。

实测：`/v1/chat/completions` → `404 Route Not Found`。

### 2.1 必须流式

```
POST /v2/chat/completions
```
body 里 `"stream": false` → **HTTP 400 / code 11101**
`Non-stream chat request is currently not supported`

所以 `AiChatRequest.stream=false` 在 WorkBuddy 上无法实现，
provider 层要把非流式请求**内部转成流式再聚合**，不能直接透传。

### 2.2 请求头（实测过的最小集合）

```
Authorization: Bearer <accessToken>
Content-Type: application/json
Accept: text/event-stream          ← 流式必须
X-User-Id: <account.uid>
X-Domain: <credential.domain>       ← 例如 www.codebuddy.cn
X-No-Enterprise-Id: 1               ← 没有 enterpriseId 时发这个
X-CodeBuddy-Request: 1
```

可选：`X-Device-Token`（分钟级过期，取不到就**不发**，绝不伪造）。

`X-User-Id` 缺失也能过鉴权，但部分账号会走降级路径，建议始终带上。
`X-Domain` 缺失时 CN 账号仍可用，但国际账号会被拒。

### 2.3 响应格式

标准 OpenAI SSE：

```
data: {"id":"...","model":"hy4-flash-free","object":"chat.completion.chunk",
       "choices":[{"index":0,"delta":{"role":"assistant","content":"",
       "reasoning_content":"...","tool_calls":[]},"finish_reason":""}],"usage":null}
```

- 正文在 `choices[0].delta.content`
- **思维链在 `choices[0].delta.reasoning_content`**，与正文分开。
  BiliMind 要把这两者区分开，不能把思维链混进总结正文。
- `finish_reason` 为空串表示还在生成；`"stop"` 表示结束。
- 结尾通常是 `data: [DONE]`，但**不要依赖它**——上游也可能直接关连接，
  必须把"流正常 EOF"也当作结束。

### 2.4 模型 ID 不要写死

`model` 字段支持 `fast-model` / `balanced-model` / `deep-model` 这类
**路由器别名**，上游会解析成具体模型（实测 `default` 会被解析成 `hy4-flash-free`）。
BiliMind 应优先使用目录里 `agents[name=="cli"].models` 给出的 20 个 id。

## 3. 模型目录

```
GET /v3/config
Authorization: Bearer <token>
Accept: application/json
User-Agent: WorkBuddy/5.8.3 WorkBuddy/5.8.3 CLI/2.161.0   ← 缺了就 400
Origin: https://www.codebuddy.cn
Referer: https://www.codebuddy.cn/
```

**`User-Agent` 是硬性要求**：不带或带错 → `HTTP 400 / code 12403
"check ua, get coding copilot version error"`。

响应 `data` 关键字段：

| 字段 | 说明 |
|---|---|
| `models[]` | 62 个模型，每个含 `id`/`name`/`contextWindow`/`maxOutputTokens`/`supportsReasoning`/`supportsImages`/`credits` |
| `agents[]` | 找 `name=="cli"` 的那项，其 `models[]` 是 20 个可用 id |
| `modelTiers[]` | 订阅分级，BiliMind 只用于显示提醒 |

单个模型结构示例：

```json
{"id":"deepseek-v4.1-flash","name":"DeepSeek-V4.1-Flash",
 "contextWindow":{"defaultLength":300000,"supportedLengths":[300000,600000,1000000]},
 "maxOutputTokens":128000,"supportsReasoning":true,"supportsImages":true,
 "onlyReasoning":true,"credits":"x0.11",
 "reasoning":{"canDisableThinking":true,"defaultEffort":"high",
              "supportedEfforts":["low","high","max"]}}
```

降级路径：`/v3/config` 失败时回退 `GET /v2/enterprises/personal/models`。

## 4. OAuth 三步

1. `POST /v2/plugin/auth/state?platform=workbuddy`，body `{}`
   → `data.state`、`data.authUrl`。state 有效期 600 秒。
2. 用户在 WebView 打开 `authUrl` 登录。
3. `GET /v2/plugin/auth/token?state=<state>` 轮询
   → `data.accessToken` / `refreshToken` / `domain` / `expiresIn`。
   - `code != 0 && code != 200` → 还没好，继续轮询
   - `data.accessToken` 为空 → 还没好，继续轮询
   - 两者都满足才结束
4. 拿到 token 后 `GET /v2/plugin/account`（带 `X-Domain`）取 `uid`/`nickname`；
   该端点可能回 `12151` 空数据，此时回退 `/v2/plugin/login/account`，
   再不行就解 JWT 的 `sub`（**只用于显示，不做鉴权判断**）。

轮询间隔建议 2s，超时同 state 有效期。

## 5. 刷新

```
POST /v2/plugin/auth/token/refresh
Authorization: Bearer <accessToken>
X-Refresh-Token: <refreshToken>
X-Auth-Refresh-Source: workbuddy
Content-Type: application/json
```
→ `data.accessToken`（必有）、`data.refreshToken`（可能更新）、`data.expiresIn`。

**触发刷新的条件**（三者任一）：
- HTTP 401
- 响应体含 `Offline user session not found`
- 响应体含 `12153`

刷新后重试**一次**，仍失败则判定需要重新登录。

## 6. 错误码对照

| code | 含义 | BiliMind ErrorCode |
|---|---|---|
| 11101 | 非流式不支持 | `PROVIDER_UNSUPPORTED` |
| 11128 | 缺少会话标识 | `PROVIDER_UNSUPPORTED` |
| 11140 | 账号被限权 | `NO_PERMISSION` |
| 12151 | 账号资料为空 | 非错误，走回退 |
| 12153 | 会话失效 | 先刷新，`API_KEY_INVALID` |
| 12403 | UA 校验失败 | `PROVIDER_UNSUPPORTED` |

上游错误响应还可能带 `displayMsg.zh`（可直接展示给用户的中文文案）
和 `retry_policy`。**优先用 `displayMsg.zh` 作为用户可见文案**，
它比任何自造文案都准确。

## 7. BiliMind 侧的实现边界

- 只做 `region = cn`。
- token 存 `core:security` 的 Keystore 加密存储，绝不进 Room、不进日志。
- `AiProviderConfig.hasKey` 表示"有可用 token"，不表示明文。
- `supportsStream = true` 恒成立；`stream=false` 的请求在 provider 内部聚合。
- 思维链单独字段返回，不并入正文。
- 目录缓存到本地，过期或 401 时重取。
