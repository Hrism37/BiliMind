package com.bilimind.feature.summary

import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.repo.SummaryEvent
import com.bilimind.core.common.repo.SummaryRepository
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.repo.VideoRepository
import com.bilimind.core.common.repo.VideoSummarizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「打开 App 自动续接未完成总结」。
 *
 * 判定：最近视频里存在「已保存转写稿、但没有任何已保存总结」的视频，取第一条。
 * 续接：用与 SummaryViewModel 相同的 summarizer 事件流生成并落库；
 * 进度/结束事件走 [SummaryTaskHooks]，由 `:app` 安装的监听器转成前台服务通知与完成通知。
 *
 * 设计取舍：
 * - 这里不碰 UI / NavController：纯逻辑，可在 Application 启动时后台调用；
 * - 同一进程内一次只跑一条（[inFlight]），重复触发（onResume 多次）不会重复扣费；
 * - 没有可用模型、模型被禁用、流失败都静默结束（返回 false），不弹错误、不打断用户；
 * - `findPending()` 单独公开，主 Agent 需要做 UI 入口（例如提示「有未完成总结」）时可直接复用。
 */
class UnfinishedSummaryResumer(
    private val videoRepository: VideoRepository,
    private val transcriptRepository: TranscriptRepository,
    private val summaryRepository: SummaryRepository,
    private val summaryProvider: suspend () -> AiProviderConfig?,
    private val summarizer: VideoSummarizer,
) {
    data class PendingSummary(
        val video: VideoInfo,
        val partId: Long,
        val transcript: Transcript,
    )

    private val inFlight = AtomicBoolean(false)

    /** 找到一条未完成总结；没有时返回 null。 */
    suspend fun findPending(): PendingSummary? {
        val videos = runCatching { videoRepository.observeRecent(limit = 50).first() }.getOrNull() ?: return null
        for (video in videos) {
            if (summaryRepository.getSummary(video.bvid) != null) continue
            for (part in video.parts) {
                val transcript = transcriptRepository.getTranscript(video.bvid, part.cid) ?: continue
                return PendingSummary(video = video, partId = part.cid, transcript = transcript)
            }
        }
        return null
    }

    /** 在给定 scope 里尝试续接一次；已有续接在跑时直接忽略。 */
    fun resumeInBackground(scope: CoroutineScope) {
        if (!inFlight.compareAndSet(false, true)) return
        scope.launch {
            try {
                resumePendingOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e(TAG, "自动续接未完成总结失败 kind=${e.javaClass.simpleName}", e)
            } finally {
                inFlight.set(false)
            }
        }
    }

    /**
     * 找到并跑完一条未完成总结。
     * @return 成功拿到 Done 并尝试落库（流内 Done 事件）返回 true；没有待续接 / 没模型 / 失败返回 false。
     */
    suspend fun resumePendingOnce(): Boolean {
        val pending = findPending() ?: return false
        val config = try {
            summaryProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.e(TAG, "读取总结模型配置失败 kind=${e.javaClass.simpleName}", e)
            return false
        } ?: return false
        if (config.disabledReason != null) return false

        val bvid = pending.video.bvid
        val title = pending.video.title
        var terminal = false
        var succeeded = false

        fun finish(success: Boolean, message: String) {
            if (terminal) return
            terminal = true
            succeeded = success
            SummaryTaskHooks.finished(bvid, title, success, message)
        }

        SummaryTaskHooks.progress(bvid, title, "准备总结", 0f)
        try {
            summarizer
                .summarize(pending.video, listOf(pending.partId), pending.transcript, config)
                .collect { event ->
                    when (event) {
                        is SummaryEvent.Stage -> SummaryTaskHooks.progress(
                            bvid,
                            title,
                            summaryStageLabel(event.stage),
                            event.fraction.coerceIn(0f, 1f),
                        )
                        is SummaryEvent.Delta -> SummaryTaskHooks.progress(bvid, title, "生成正文", null)
                        is SummaryEvent.Reasoning -> SummaryTaskHooks.progress(bvid, title, "正在思考", null)
                        is SummaryEvent.Done -> {
                            val saveResult = runCatching { summaryRepository.saveSummary(event.doc) }.getOrNull()
                            if (saveResult is AppResult.Success) {
                                finish(true, "总结已完成")
                            } else {
                                finish(false, "总结保存失败，请重试")
                            }
                        }
                        is SummaryEvent.Failed -> finish(false, event.error.message)
                    }
                }
        } catch (e: CancellationException) {
            // 取消不是失败：静默结束前台服务，不发失败通知。
            if (!terminal) {
                terminal = true
                SummaryTaskHooks.cancelled(bvid, title)
            }
            throw e
        } catch (e: AppException) {
            finish(false, e.error.message)
        } catch (e: Throwable) {
            AppLogger.e(TAG, "总结续接失败 kind=${e.javaClass.simpleName}", e)
            finish(false, "总结生成出错，请重试")
        }
        if (!terminal) finish(false, "stream_ended_without_terminal_event")
        return succeeded
    }

    private companion object {
        const val TAG = "UnfinishedSummaryResumer"
    }
}
