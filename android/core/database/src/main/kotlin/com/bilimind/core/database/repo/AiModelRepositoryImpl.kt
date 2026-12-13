package com.bilimind.core.database.repo

import androidx.room.withTransaction
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ConnectionTestReport
import com.bilimind.core.common.repo.AiModelRepository
import com.bilimind.core.common.repo.SecretKeys
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs
import com.bilimind.core.common.result.onFailure
import com.bilimind.core.database.BiliMindDatabase
import com.bilimind.core.database.mapper.DownloadAiMapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * [AiModelRepository] 的 Room 实现。
 *
 * 关键设计：**API Key 不进本表**。`saveApiKey` / `deleteApiKey` 全部委托给 [SecretStore]，
 * 数据库只存配置。`hasKey` 是查询时的派生值（现问 `SecretStore`），不是列。
 *
 * 为什么 `testConnection` 直接返回 Failure：连接测试要真的发一次请求，属于
 * `:data:ai` 的职责。契约明令「必须真实探测，禁止伪造」，本层若返回一个
 * 全 true 的假报告，是最严重的契约违背。所以这里明确报「未装配」。
 */
class AiModelRepositoryImpl(
    private val db: BiliMindDatabase,
    private val secretStore: SecretStore,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
    private val clock: () -> Long = System::currentTimeMillis,
) : AiModelRepository {

    private val dao = db.aiProviderDao()

    /**
     * 观察 provider 列表。
     *
     * `hasKey` 在这里逐条现问 [SecretStore]：`SecretStore.has` 是 suspend 的，
     * 而 Flow 的 transform 里可以调 suspend，所以没有问题。代价是每次数据库变化
     * 都会查一遍密钥存储；provider 数量是个位数，可以接受。
     *
     * 为什么不缓存 `hasKey`：用户可能在别处（设置页删除密钥）改动密钥存储，
     * 缓存会导致「明明删了还显示已配置」。以密钥存储为唯一事实来源。
     */
    override fun observeProviders(): Flow<List<AiProviderConfig>> =
        // 显式 for 循环：`secretStore.has` 是 suspend，不能放进 `Iterable.map` 的非 suspend lambda。
        dao.observeAll().map { rows ->
            val out = ArrayList<AiProviderConfig>(rows.size)
            for (entity in rows) {
                out.add(
                    DownloadAiMapper.toDomain(
                        entity = entity,
                        hasKey = secretStore.has(SecretKeys.apiKey(entity.id)),
                    ),
                )
            }
            out
        }

    override suspend fun getProvider(id: String): AiProviderConfig? = withContext(dispatchers.io) {
        val entity = dao.find(id) ?: return@withContext null
        DownloadAiMapper.toDomain(entity, hasKey = secretStore.has(SecretKeys.apiKey(id)))
    }

    /**
     * 保存配置。
     *
     * 注意 `config.hasKey` 被忽略——本方法不写密钥。想保存密钥必须显式调 [saveApiKey]，
     * 这样「配置」和「密钥」两条写入路径永远不会被混在一起，也便于审计。
     */
    override suspend fun saveProvider(config: AiProviderConfig): AppResult<Unit> =
        withContext(dispatchers.io) {
            appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "保存 AI 配置失败，请重试", retryable = true) {
                val existing = dao.find(config.id)
                dao.upsert(DownloadAiMapper.toEntity(config, existing, clock()))
                Unit
            }
        }

    /**
     * 删除配置。
     *
     * 同时删除对应密钥：留着密钥而配置没了，用户下次用同一个 id 新建配置时
     * 会「凭空」变成已配置状态，这是不可解释的行为。
     * 密钥删除失败不阻断配置删除——配置是主体，密钥是附属；失败只记日志。
     */
    override suspend fun deleteProvider(id: String): AppResult<Unit> = withContext(dispatchers.io) {
        appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "删除 AI 配置失败，请重试", retryable = true) {
            dao.delete(id)
            secretStore.remove(SecretKeys.apiKey(id))
                .onFailure { e ->
                    com.bilimind.core.common.log.AppLogger.w(
                        TAG,
                        "删除 provider 时清理密钥失败 id=$id code=${e.code}",
                    )
                }
            Unit
        }
    }

    /**
     * 设为总结默认。
     *
     * 「清空所有默认 + 设置新默认」必须在同一事务里，否则中间态会出现零个默认，
     * 而 UI 恰好在事务提交前查询就会读到这个空档。
     * 若目标 provider 不存在，`markDefault` 影响 0 行，结果是「没有任何默认」——
     * 这种静默失败必须避免，所以先查存在性。
     */
    override suspend fun setDefaultForSummary(id: String): AppResult<Unit> = withContext(dispatchers.io) {
        setDefault(id, forSummary = true)
    }

    override suspend fun setDefaultForChat(id: String): AppResult<Unit> = withContext(dispatchers.io) {
        setDefault(id, forSummary = false)
    }

    private suspend fun setDefault(id: String, forSummary: Boolean): AppResult<Unit> =
        appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "设置默认模型失败，请重试", retryable = false) {
            val now = clock()
            db.withTransaction {
                dao.find(id) ?: throw com.bilimind.core.common.error.appError(
                    code = ErrorCode.DB_WRITE_FAILED,
                    message = "该 AI 配置不存在",
                    detail = "id=$id",
                )
                if (forSummary) {
                    dao.clearDefaultForSummary(now)
                    dao.markDefaultForSummary(id, now)
                } else {
                    dao.clearDefaultForChat(now)
                    dao.markDefaultForChat(id, now)
                }
            }
            Unit
        }

    /** 不在本层实现，理由见类注释。 */
    override suspend fun testConnection(id: String): AppResult<ConnectionTestReport> =
        withContext(dispatchers.io) {
            AppResult.Failure(
                AppError(
                    code = ErrorCode.PROVIDER_UNSUPPORTED,
                    message = "连接测试需要由 :data:ai 执行，当前数据库实现不含网络能力",
                    detail = "providerId=$id",
                    retryable = false,
                ),
            )
        }

    /**
     * 保存 API Key。
     *
     * 直接写 [SecretStore]（Keystore 加密），**绝不**碰数据库。
     * 空字符串等价于删除，与 `SecretStore.put` 的契约一致。
     */
    override suspend fun saveApiKey(providerId: String, apiKey: String): AppResult<Unit> =
        withContext(dispatchers.io) {
            val key = SecretKeys.apiKey(providerId)
            if (apiKey.isEmpty()) {
                secretStore.remove(key)
            } else {
                secretStore.put(key, apiKey)
            }
        }

    override suspend fun deleteApiKey(providerId: String): AppResult<Unit> = withContext(dispatchers.io) {
        secretStore.remove(SecretKeys.apiKey(providerId))
    }

    private companion object {
        const val TAG = "AiModelRepositoryImpl"
    }
}
