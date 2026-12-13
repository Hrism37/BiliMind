package com.bilimind.core.database.repo

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.SummaryDoc
import com.bilimind.core.common.repo.SummaryRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs
import com.bilimind.core.database.BiliMindDatabase
import com.bilimind.core.database.mapper.SummaryChatMapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * [SummaryRepository] 的 Room 实现。
 *
 * 一个视频一份总结，`saveSummary` 是覆盖语义（`REPLACE`）。理由见
 * `SummaryEntity` 的注释：契约只给了 `observeSummary(bvid)` 一个入口，
 * 多版本表会让 UI 侧多一层「选哪版」的决策，而用户并没有这个需求。
 */
class RoomSummaryRepository(
    private val db: BiliMindDatabase,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
) : SummaryRepository {

    private val dao = db.summaryDao()

    override fun observeSummary(bvid: String): Flow<SummaryDoc?> =
        dao.observeRows(bvid).map { rows -> rows.firstOrNull()?.let(SummaryChatMapper::toDomain) }

    override suspend fun getSummary(bvid: String): SummaryDoc? = withContext(dispatchers.io) {
        dao.find(bvid)?.let(SummaryChatMapper::toDomain)
    }

    override suspend fun saveSummary(doc: SummaryDoc): AppResult<Unit> = withContext(dispatchers.io) {
        // 空正文不落库：AI 返回空串通常是流被中断，覆盖掉用户已有的总结是数据事故。
        // 与 saveTranscript 保持同一套「宁可报错也不静默清空」的策略。
        if (doc.content.isBlank()) {
            return@withContext AppResult.Failure(
                com.bilimind.core.common.error.AppError(
                    code = ErrorCode.DB_WRITE_FAILED,
                    message = "总结内容为空，已保留原有数据",
                    detail = "videoId=${doc.videoId} modelLabel=${doc.modelLabel} content.length=0",
                    retryable = false,
                ),
            )
        }
        appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "保存总结失败，请重试", retryable = true) {
            dao.upsert(SummaryChatMapper.toEntity(doc))
            Unit
        }
    }

    override suspend fun deleteSummary(bvid: String): AppResult<Unit> = withContext(dispatchers.io) {
        appRunCatchingAs(ErrorCode.DB_WRITE_FAILED, "删除总结失败，请重试", retryable = true) {
            dao.delete(bvid)
            Unit
        }
    }
}
