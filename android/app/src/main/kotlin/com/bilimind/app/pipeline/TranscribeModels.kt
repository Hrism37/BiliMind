package com.bilimind.app.pipeline

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.model.Transcript

/**
 * 转写管线的阶段。
 *
 * 它与 `SummaryStage` 一样是「给界面看的真实进度来源」：UI 只能根据 [TranscribeEvent.Stage]
 * 渲染进度条，不允许用定时器自己往前推。阶段只会按 EXTRACTING_AUDIO → SPLITTING_AUDIO
 * → TRANSCRIBING → SAVING 的先后顺序出现，不会回退。
 */
enum class TranscribeStage {
    /** 从视频里提取 16kHz 单声道 WAV。 */
    EXTRACTING_AUDIO,

    /** 把提取出的音频切成一或多块待识别片段（`AudioExtractor.split`）。 */
    SPLITTING_AUDIO,

    /** 逐块调用 ASR 并组装 `TranscriptSegment`。 */
    TRANSCRIBING,

    /** 把组装好的 `Transcript` 落库（`TranscriptRepository.saveTranscript`）。 */
    SAVING,
}

/**
 * 转写管线的输出事件。
 *
 * 失败统一用 [Failed] 结束流，不向上抛裸异常（协程取消除外，取消异常会原样透传）；
 * 成功以 [Done] 结束，二者互斥且最多出现一次。
 */
sealed interface TranscribeEvent {
    /**
     * 进度事件。
     *
     * [fraction] 是**全局**进度（0f..1f），跨阶段单调不减：`EXTRACTING_AUDIO` 从 0 起，
     * `SPLITTING_AUDIO` 占用一小段，`TRANSCRIBING` 占大头（每完成一块推进一次，
     * 非 Detailed provider 还会把块内 `AsrEvent.Progress` 映射进这一段），`SAVING` 收尾。
     * 调用方可以直接把它交给进度条，不需要再按阶段换算。
     */
    data class Stage(val stage: TranscribeStage, val fraction: Float) : TranscribeEvent

    /** 转写完成且已成功落库；[transcript] 就是写入仓库的那一份对象。 */
    data class Done(val transcript: Transcript) : TranscribeEvent

    /** 任一步失败；[error] 是可直接交给 UI 的 AppError（含用户可读中文 message）。 */
    data class Failed(val error: AppError) : TranscribeEvent
}

/**
 * 一次转写请求。
 *
 * @param bvid 视频 BV 号，同时写入每个 `TranscriptSegment.videoId` 与 `segmentId` 前缀。
 * @param partId 分 P 的 cid（`Transcript.partId` 即 cid）。
 * @param videoPath 已下载到本地的视频/音频文件路径（交给 `AudioExtractor.extract`）。
 * @param outDir 音频提取、切块与临时文件的输出目录。
 * @param asrProviderId 选中的 ASR provider id（如 `sensevoice_local` / `deepseek`）。
 *   [TranscribePipeline] 每次转写现调 `asrProviderFactory` 建 provider，并校验返回的 `id` 与这里一致；
 *   工厂抛异常或 id 不一致都会直接失败，不白跑提取。
 * @param chunkTargetMs 分块目标时长（毫秒）。默认 120_000 是 task-16 契约值；实际装配时
 *   请按 provider 调整：DeepSeek 云端建议 110_000 / overlap 2_000，本地 SenseVoice 单块上限 30s 建议 30_000 / overlap 0。
 * @param overlapMs 相邻块重叠时长（毫秒）。> 0 时重叠区里的短段在组装阶段按规则去重
 *   （见 [TranscribePipeline] 类注释）。
 * @param language 转写语言标签，原样写进 `Transcript.language`（可为 null，不做猜测）。
 */
data class TranscribeRequest(
    val bvid: String,
    val partId: Long,
    val videoPath: String,
    val outDir: String,
    val asrProviderId: String,
    val chunkTargetMs: Long = 120_000L,
    val overlapMs: Long = 0L,
    val language: String? = null,
)
