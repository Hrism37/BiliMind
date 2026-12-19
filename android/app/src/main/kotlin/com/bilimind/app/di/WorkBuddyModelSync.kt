package com.bilimind.app.di

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.core.common.repo.AiModelRepository
import com.bilimind.core.common.repo.WorkBuddyModelSyncResult
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.llm.workbuddy.WbModel
import com.bilimind.data.llm.workbuddy.WorkBuddyAuth
import com.bilimind.data.llm.workbuddy.WorkBuddyCatalog
import com.bilimind.data.llm.workbuddy.toAiProviderConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/** WorkBuddy 目录模型在模型仓库里的 provider id 前缀：id = "<前缀>:<模型 id>"。 */
internal const val WORKBUDDY_PROVIDER_ID_PREFIX = "workbuddy"

/**
 * 一次同步的写入计划。
 *
 * [toSave] 只含需要新建或更新的配置；未变化的已有配置不写入，避免无谓地刷新
 * `updatedAt` / 触发数据库 Flow 重发整个列表。
 */
internal data class WorkBuddyProviderPlan(
    val total: Int,
    val added: Int,
    val updated: Int,
    val unchanged: Int,
    val toSave: List<AiProviderConfig>,
)

/**
 * 把目录模型合并进现有配置，产出写入计划（纯函数，便于单测）。
 *
 * 合并规则（「不要销毁用户手工配置」的具体落点）：
 * 1. 只新增或更新目录里出现的 `workbuddy:<id>`；目录里消失的旧配置、用户手工建的
 *    其它配置一律不删。
 * 2. 已存在的同 id 配置保留用户的默认标记（`isDefaultForSummary/Chat`）、显示名、Base URL、
 *    温度、输出上限、超时与禁用原因；目录派生字段（modelId、上下文长度、支持能力等）按
 *    最新目录刷新。`hasKey` 不落库，比较时忽略它，避免每次同步都被判成「有变化」。
 * 3. 若同 id 已被一个非 WorkBuddy 类型的手工配置占用，跳过该模型，绝不改别人的配置。
 * 4. 仓库里原本没有任何配置时（首次使用就是 WorkBuddy），把第一个模型设为总结/对话默认，
 *    让用户连上后无需再手动选默认；已有任意配置时不擅自改默认。
 */
internal fun planWorkBuddyModelSync(
    models: List<WbModel>,
    existing: List<AiProviderConfig>,
    providerId: String = WORKBUDDY_PROVIDER_ID_PREFIX,
): WorkBuddyProviderPlan {
    val unique = models.filter { it.id.isNotBlank() }.distinctBy { it.id }
    val existingById = existing.associateBy { it.id }
    val adoptDefaults = existing.isEmpty()

    var added = 0
    var updated = 0
    var unchanged = 0
    val toSave = ArrayList<AiProviderConfig>()

    unique.forEachIndexed { index, model ->
        val fresh = model.toAiProviderConfig(
            providerId = providerId,
            hasKey = true,
            isDefaultForSummary = adoptDefaults && index == 0,
            isDefaultForChat = adoptDefaults && index == 0,
        )
        val previous = existingById[fresh.id]
        if (previous != null && previous.kind != ProviderKind.WORKBUDDY) {
            // id 撞上用户手工配置的其它类型：保留用户配置，宁可少一个可选项也不覆盖它。
            AppLogger.w(
                "WbModelSync",
                "跳过 WorkBuddy 模型 " + model.id + "：id 已被 " + previous.kind + " 配置占用",
            )
            return@forEachIndexed
        }
        if (previous == null) {
            added += 1
            toSave += fresh
        } else {
            val merged = mergeWithExisting(fresh, previous)
            // 数据库里读回的 WorkBuddy 配置 hasKey 恒为 false（凭据在 SecretStore，不在 apiKey 键下），
            // 不能拿它参与相等判断，否则每次同步都会把全部配置重写一遍。
            if (previous.copy(hasKey = merged.hasKey) == merged) {
                unchanged += 1
            } else {
                updated += 1
                toSave += merged
            }
        }
    }

    return WorkBuddyProviderPlan(
        total = unique.size,
        added = added,
        updated = updated,
        unchanged = unchanged,
        toSave = toSave,
    )
}

/** 目录派生字段取新值，用户可改字段取已有配置的合法值。 */
private fun mergeWithExisting(
    fresh: AiProviderConfig,
    previous: AiProviderConfig,
): AiProviderConfig = fresh.copy(
    displayName = previous.displayName.takeIf { it.isNotBlank() } ?: fresh.displayName,
    baseUrl = previous.baseUrl.takeIf { it.isNotBlank() } ?: fresh.baseUrl,
    temperature = previous.temperature,
    maxOutputTokens = previous.maxOutputTokens.takeIf { it > 0 } ?: fresh.maxOutputTokens,
    timeoutMs = previous.timeoutMs.takeIf { it > 0L } ?: fresh.timeoutMs,
    isDefaultForSummary = previous.isDefaultForSummary,
    isDefaultForChat = previous.isDefaultForChat,
    disabledReason = previous.disabledReason,
)

/**
 * WorkBuddy 模型目录同步器：位于组合根，串起 `:data:llm`（凭据 / 目录）与模型仓库。
 *
 * 流程：
 * 1. 读凭据；未登录（或 token 空白）返回 `API_KEY_INVALID`，界面提示先授权。
 * 2. `WorkBuddyCatalog.fetch` 拉目录；若返回 401/12153（映射为 `API_KEY_INVALID`），
 *    调一次 `WorkBuddyAuth.refresh()` 后重读凭据再取一次——刷新只在目录请求失败时触发，
 *    避免每次进入设置页都白发一次刷新请求。
 * 3. 读现有配置 → [planWorkBuddyModelSync] 生成计划 → 逐个 `saveProvider`。
 *
 * 不缓存目录：设置页每次进入/手动点刷新都能看到最新可用模型，且失败时不覆盖已有配置。
 */
class WorkBuddyModelSyncer(
    private val auth: WorkBuddyAuth,
    private val catalog: WorkBuddyCatalog,
    private val repository: AiModelRepository,
) {

    suspend fun sync(): AppResult<WorkBuddyModelSyncResult> {
        val loaded = when (val result = auth.loadCredential()) {
            is AppResult.Failure -> return result
            is AppResult.Success -> result.data
        }
        if (loaded == null || loaded.accessToken.isBlank()) return notLoggedIn()

        var fetched = catalog.fetch(loaded.accessToken, loaded.domain)
        if (fetched is AppResult.Failure && fetched.error.code == ErrorCode.API_KEY_INVALID) {
            // 登录过期是最常见的失败：先尝试用 refreshToken 续期，再重取一次目录。
            when (val refreshed = auth.refresh()) {
                is AppResult.Failure -> return refreshed
                is AppResult.Success -> Unit
            }
            val reloaded = when (val result = auth.loadCredential()) {
                is AppResult.Failure -> return result
                is AppResult.Success -> result.data
            }
            if (reloaded == null || reloaded.accessToken.isBlank()) return notLoggedIn()
            fetched = catalog.fetch(reloaded.accessToken, reloaded.domain)
        }

        val models = when (fetched) {
            is AppResult.Failure -> return fetched
            is AppResult.Success -> fetched.data
        }

        val existing = try {
            repository.observeProviders().first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "读取现有模型配置失败：" + (e.message ?: e.javaClass.simpleName),
                    retryable = true,
                ),
            )
        }

        val plan = planWorkBuddyModelSync(models = models, existing = existing)
        for (config in plan.toSave) {
            when (val saved = repository.saveProvider(config)) {
                is AppResult.Failure -> return saved
                is AppResult.Success -> Unit
            }
        }
        return AppResult.Success(
            WorkBuddyModelSyncResult(
                total = plan.total,
                added = plan.added,
                updated = plan.updated,
                unchanged = plan.unchanged,
            ),
        )
    }

    private fun notLoggedIn(): AppResult.Failure = AppResult.Failure(
        AppError(
            code = ErrorCode.API_KEY_INVALID,
            message = "尚未登录 WorkBuddy，请先完成授权",
            detail = "op=model_sync stage=no_credential",
            retryable = false,
        ),
    )
}
