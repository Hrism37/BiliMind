package com.bilimind.core.common.history

import com.bilimind.core.common.result.AppResult

/**
 * 清空本机历史内容：转写稿（含片段）、AI 总结、聊天会话与消息。
 *
 * 保留视频元数据/分 P/字幕、下载记录与文件、AI 供应商与模型配置、Cookie。
 * 实现方负责切到 IO 线程并在单个事务内完成。
 */
interface HistoryCleaner {
    suspend fun clearHistory(): AppResult<Unit>
}
