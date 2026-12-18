package com.bilimind.data.asr

import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.repo.AsrProvider
import com.bilimind.core.common.result.AppResult

/**
 * 带时间信息的一条识别结果。
 *
 * 时间字段是**可空**的，这是有意设计：`UNKNOWN` 语义下不能给出任何时间，
 * 必须老老实实给 `null`，而不是填 0 或拿 chunk 边界冒充句级时间。
 *
 * @param text 这一段的文本。
 * @param startMs 绝对起始毫秒；[TimestampType.UNKNOWN] 时为 null。
 * @param endMs 绝对结束毫秒；[TimestampType.UNKNOWN] 时为 null。
 * @param timestampType 该段时间的可信度标签（见 [TranscriptSegment][com.bilimind.core.common.model.TranscriptSegment]）。
 */
data class AsrTimedSegment(
    val text: String,
    val startMs: Long?,
    val endMs: Long?,
    val timestampType: TimestampType,
)

/**
 * 一次分块识别的完整结果。
 *
 * @param text 整段文本（本地为句子以 `\n` 拼接，云端为服务端原文 trim 后结果）。
 * @param timestampType 整段结果的时间语义标签。
 * @param segments 带时间/语义标签的分段；[TimestampType.UNKNOWN] 时为空。
 * @param requestId 云端返回的 request_id（仅排查用，不含密钥）。
 * @param durationMs 云端返回的音频时长（服务端计费口径）。
 */
data class AsrTranscription(
    val text: String,
    val timestampType: TimestampType,
    val segments: List<AsrTimedSegment>,
    val requestId: String? = null,
    val durationMs: Long? = null,
)

/**
 * 能返回**分段级**结果的 ASR provider。
 *
 * 为什么需要这层扩展：`:core:common` 的 `AsrProvider.transcribe` 只能吐
 * `AsrEvent.Text(text, timestampType)`，事件里没有起止时间，也没有分段列表。
 * 但「仅转文字」要落成 `TranscriptSegment`（含 startTime/endTime/timestampType），
 * 并且本地 SenseVoice 还要保留句子级边界。所以 provider 额外暴露 [recognize]，
 * 在不改 `:core:common` 契约的前提下把分段数据交给 `:app` 装配层。
 *
 * `transcribe` 仍然是标准 `AsrProvider` 事件流：`Progress → Text/Error`。
 * 装配层若要写句级转写，应优先 `as? DetailedAsrProvider` 后调用 [recognize]，
 * 按 [AsrTimedSegment] 的 `timestampType` 原样写入 `TranscriptSegment`，
 * **不要**用 chunk 边界给 `SENTENCE_LEVEL` 的句子补时间。
 */
interface DetailedAsrProvider : AsrProvider {
    /**
     * 识别一个音频分块。
     *
     * 失败一律以 `AppResult.Failure` 返回，不向上抛裸异常；协程取消正常透传。
     */
    suspend fun recognize(chunk: AudioChunk): AppResult<AsrTranscription>
}
