package com.bilimind.core.database.repo

import androidx.room.withTransaction
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.ConnectionTestReport
import com.bilimind.core.common.model.DownloadSpec
import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.common.model.DownloadTaskView
import com.bilimind.core.common.repo.AiModelRepository
import com.bilimind.core.common.repo.DownloadRepository
import com.bilimind.core.common.repo.SecretKeys
import com.bilimind.core.common.repo.SecretStore
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs
import com.bilimind.core.database.BiliMindDatabase
import com.bilimind.core.database.entity.DownloadChunkEntity
import com.bilimind.core.database.entity.DownloadTaskEntity
import com.bilimind.core.database.mapper.DownloadAiMapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * [DownloadRepository] 的 Room 实现。
 *
 * **本类不是下载引擎**。契约里 `DownloadRepository.enqueue/pause/resume/cancel` 的语义是
 * 「把任务状态落到库里」，真正的分块下载、合并、重试由 `:data:download` 的引擎执行。
 * 因此这里所有方法只做持久化，不发起任何网络请求——这也是本模块只依赖 `core:common` 的原因。
 *
 * 状态机：WAITING → DOWNLOADING → (PAUSED ↔ DOWNLOADING) → MERGING → COMPLETED / FAILED。
 * 非法跃迁（例如 COMPLETED → DOWNLOADING）一律拒绝并返回 Failure，而不是静默改状态。
 */
class RoomDownloadRepository(
    private val db: BiliMindDatabase,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
    private val clock: () -> Long = System::currentTimeMillis,
) : DownloadRepository {

    private val dao = db.downloadDao()

    /**
     * 观察全部任务。
     *
     * 每个任务要带 `chunkCompleted` / `chunkTotal`，所以这里对每个任务各查一次块表。
     * 任务数通常个位数，N+1 的代价远小于在 Flow 里拼 `@Relation` 的复杂度
     * （Room 的 `@Relation` Flow 需要 `@Transaction`，且不支持按任务分页）。
     */
    override fun observeTasks(): Flow<List<DownloadTaskView>> =
        dao.observeTasks().map { tasks ->
            tasks.map { task ->
                val chunks = dao.chunksOf(task.taskId)
                DownloadAiMapper.toView(task, chunks)
            }
        }

    override fun observeTask(taskId: String): Flow<DownloadTaskView?> =
        dao.observeTaskRows(taskId).map { rows ->
            val task = rows.firstOrNull() ?: return@map null
            DownloadAiMapper.toView(task, dao.chunksOf(task.taskId))
        }

    /**
     * 入队。
     *
     * 一次性完成三件事，且必须原子：
     * 1. 写任务行（状态 WAITING）；
     * 2. 按 `spec.chunkCount` 切出块行（字节区间按总长均分，最后一块吃余数）；
     * 3. 返回 taskId。
     *
     * 为什么块区间在入队时就算好而不是下载时算：续传要求「重启后块边界完全一致」，
     * 若每次启动重新均分，一旦总字节数因服务器变动而不同，已下载的块就全部对不上。
     * 落库的边界是唯一可信来源。
     *
     * `totalBytes <= 0` 直接拒绝：未知总长的任务无法切块，也无法算进度；
     * 契约要求 `DownloadTaskView.progress` 在 `totalBytes <= 0` 时返回 0，
     * 但让这种任务进入队列只会得到一条永远 0% 的记录。
     */
    override suspend fun enqueue(spec: DownloadSpec): AppResult<String> = withContext(dispatchers.io) {
        if (spec.totalBytes <= 0L) {
            return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.DOWNLOAD_INCOMPLETE,
                    message = "无法开始下载：未获取到文件大小",
                    detail = "taskId=${spec.taskId} totalBytes=${spec.totalBytes}",
                    retryable = true,
                ),
            )
        }
        if (spec.chunkCount <= 0 || spec.concurrency <= 0) {
            return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.CHUNK_FAILED,
                    message = "无法开始下载：分块参数无效",
                    detail = "taskId=${spec.taskId} chunkCount=${spec.chunkCount} concurrency=${spec.concurrency}",
                    retryable = false,
                ),
            )
        }
        appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "创建下载任务失败，请重试", retryable = true) {
            val now = clock()
            db.withTransaction {
                val existing = dao.findTask(spec.taskId)
                // 同一 taskId 重复入队时保留已下载进度，而不是把块全部重置回 0 字节：
                // 用户点两次「下载」不该让已下载的 800MB 白费。
                val task = DownloadTaskEntity(
                    taskId = spec.taskId,
                    bvid = spec.bvid,
                    cid = spec.cid,
                    title = spec.title,
                    url = spec.url,
                    targetPath = spec.targetPath,
                    totalBytes = spec.totalBytes,
                    downloadedBytes = existing?.downloadedBytes ?: 0L,
                    chunkCount = spec.chunkCount,
                    concurrency = spec.concurrency,
                    // Range 能力必须由引擎探测后回写，入队时一律 false，不预先乐观置真。
                    rangeSupported = existing?.rangeSupported ?: false,
                    status = DownloadState.WAITING,
                    errorText = null,
                    headers = DownloadAiMapper.sanitizeHeaders(spec.headers),
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now,
                    completedAt = null,
                )
                dao.upsertTask(task)
                // 只有新任务才建块；重复入队保留原有块及其进度。
                if (existing == null) {
                    dao.upsertChunks(buildChunks(spec, now))
                }
            }
            spec.taskId
        }
    }

    /**
     * 按总长均分块边界。
     *
     * 最后一块的 `endByte` 直接取 `totalBytes - 1`，吃掉整除余数——
     * 否则 `chunkCount` 块拼起来会少几个字节，合并出的文件与服务器校验和对不上。
     * 块区间是**闭区间** `[startByte, endByte]`，长度 = end - start + 1。
     */
    private fun buildChunks(spec: DownloadSpec, now: Long): List<DownloadChunkEntity> {
        val total = spec.totalBytes
        val count = spec.chunkCount
        val base = total / count
        return (0 until count).map { i ->
            val start = base * i
            val end = if (i == count - 1) total - 1 else base * (i + 1) - 1
            DownloadChunkEntity(
                chunkId = "${spec.taskId}#$i",
                taskId = spec.taskId,
                chunkIndex = i,
                startByte = start,
                endByte = end,
                downloadedBytes = 0L,
                status = ChunkState.WAITING,
                retryCount = 0,
                // 临时文件按块编号命名，放在目标文件同目录下：合并时同一文件系统内可 rename，
                // 跨分区 rename 会退化成「复制 + 删除」，大文件要多花一倍时间和空间。
                tempFilePath = "${spec.targetPath}.part$i",
            )
        }
    }

    override suspend fun pause(taskId: String): AppResult<Unit> = withContext(dispatchers.io) {
        transition(
            taskId = taskId,
            allowedFrom = setOf(DownloadState.WAITING, DownloadState.DOWNLOADING),
            to = DownloadState.PAUSED,
            failMessage = "当前状态无法暂停",
        )
    }

    /**
     * 恢复。
     *
     * 允许从 PAUSED 与 FAILED 恢复：失败任务需要用户能重试，而重试的入口就是 resume。
     * 从 FAILED 恢复时会清空 `errorText`，否则 UI 上「已恢复」的任务还挂着旧错误。
     */
    override suspend fun resume(taskId: String): AppResult<Unit> = withContext(dispatchers.io) {
        transition(
            taskId = taskId,
            allowedFrom = setOf(DownloadState.PAUSED, DownloadState.FAILED, DownloadState.WAITING),
            to = DownloadState.DOWNLOADING,
            failMessage = "当前状态无法继续下载",
            clearError = true,
        )
    }

    /**
     * 取消。
     *
     * 语义是「用户不要了」：任务行与块行一起删除，临时文件路径由调用方（引擎/应用层）
     * 负责清理——数据库删不掉文件。返回的 Failure 只覆盖「库里没有这个任务」。
     */
    override suspend fun cancel(taskId: String): AppResult<Unit> = withContext(dispatchers.io) {
        appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "取消下载失败，请重试", retryable = true) {
            db.withTransaction {
                dao.deleteChunksOf(taskId)
                dao.deleteTask(taskId)
            }
            Unit
        }
    }

    /**
     * 启动时恢复。
     *
     * 只把「上次活着时正在下载」的任务退回 PAUSED，返回受影响条数。
     * 为什么不直接置回 DOWNLOADING：应用刚启动时下载引擎可能还没就绪，
     * 库里显示「下载中」而实际没有任何协程在跑，用户会以为卡死。
     * 退回 PAUSED 让状态与事实一致，由用户或引擎启动流程再触发 resume。
     *
     * 为什么 MERGING 也退回 PAUSED：合并阶段被打断意味着临时块文件可能已被部分删除，
     * 必须重新走一遍「检查块完整性 → 合并」流程，不能假装还在合并。
     */
    override suspend fun restorePending(): AppResult<Int> = withContext(dispatchers.io) {
        appRunCatchingAs(
            ErrorCode.WORK_RESTORE_FAILED,
            "恢复未完成的下载任务失败",
            retryable = true,
        ) {
            val now = clock()
            var affected = 0
            db.withTransaction {
                for (task in dao.pendingTasks()) {
                    when (task.status) {
                        DownloadState.DOWNLOADING, DownloadState.MERGING -> {
                            dao.updateStatus(task.taskId, DownloadState.PAUSED, now)
                            affected++
                        }
                        // WAITING / PAUSED 本来就是等待态，无需改动。
                        else -> Unit
                    }
                }
            }
            affected
        }
    }

    /**
     * 状态跃迁的公共实现。
     *
     * 为什么不在 SQL 里用 `WHERE status IN (...)` 一条语句搞定：
     * 那样无法区分「任务不存在」和「状态不允许」两种失败，用户看到的错误文案就会含混。
     * 先读后判再写，虽然多一次查询，但错误可归因，而下载任务的数量级只有个位数。
     */
    private suspend fun transition(
        taskId: String,
        allowedFrom: Set<DownloadState>,
        to: DownloadState,
        failMessage: String,
        clearError: Boolean = false,
    ): AppResult<Unit> = appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, failMessage, retryable = false) {
        val now = clock()
        db.withTransaction {
            val task = dao.findTask(taskId)
                ?: throw com.bilimind.core.common.error.appError(
                    code = ErrorCode.DB_WRITE_FAILED,
                    message = "下载任务不存在",
                    detail = "taskId=$taskId",
                )
            if (task.status !in allowedFrom) {
                throw com.bilimind.core.common.error.appError(
                    code = ErrorCode.DB_WRITE_FAILED,
                    message = failMessage,
                    detail = "taskId=$taskId 当前=${task.status} 允许=${allowedFrom.joinToString()}",
                )
            }
            if (clearError) {
                dao.updateStatusWithError(taskId, to, null, now)
            } else {
                dao.updateStatus(taskId, to, now)
            }
        }
        Unit
    }
}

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
class RoomAiModelRepository(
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
        dao.observeAll().map { rows ->
            rows.map { entity ->
                DownloadAiMapper.toDomain(entity, hasKey = secretStore.has(SecretKeys.apiKey(entity.id)))
            }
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
        const val TAG = "RoomAiModelRepository"
    }
}
