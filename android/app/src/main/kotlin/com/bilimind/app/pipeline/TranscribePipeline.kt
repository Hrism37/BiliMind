package com.bilimind.app.pipeline

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.model.AsrEvent
import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.model.TimestampType
import com.bilimind.core.common.model.Transcript
import com.bilimind.core.common.model.TranscriptSegment
import com.bilimind.core.common.model.TranscriptSource
import com.bilimind.core.common.repo.AsrProvider
import com.bilimind.core.common.repo.AudioExtractor
import com.bilimind.core.common.repo.TranscriptRepository
import com.bilimind.core.common.result.AppResult
import com.bilimind.data.asr.AsrTimedSegment
import com.bilimind.data.asr.DetailedAsrProvider
import com.bilimind.data.media.ProgressAudioExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.takeWhile

/**
 * 转写管线：音频提取 → 分块 → 逐块 ASR → 组装 `Transcript` → 落库。
 *
 * 为什么放在 `:app` 而不是某个 data 模块：这条链路要同时用到 `AudioExtractor`（:data:media）
 * 和 `DetailedAsrProvider`（:data:asr），把两者拼起来的只能是组合根所在层；管线本身只依赖
 * core:common 的接口与 data:asr 的 `AsrTimedSegment`/`DetailedAsrProvider` 数据契约，
 * 不引用任何具体实现，方便单测用 fake 替换。
 *
 * ### 时间戳口径（防幻觉红线）
 * - `UNKNOWN` 段：`startTime`/`endTime` 强制为 null，哪怕上游误填了数字也不采信。
 * - `SENTENCE_LEVEL` 段：只有拿到真实的块内起止时间才保留句级标签。两个现有 provider 的
 *   `recognize()` 都已经把 chunk 偏移加进了 `AsrTimedSegment`（SenseVoice 传 `offsetMs=chunk.startMs`，
 *   DeepSeek 直接给 chunk 边界），所以这里用 [toGlobalTimeRange] 先判断一段的起止时间是「已是全局绝对」
 *   还是「块内相对」，是相对才加 `chunk.startMs`，避免重复叠加；判断不了/越界的一律降级，
 *   绝不拿块边界冒充句级。
 * - `CHUNK_LEVEL` 段：只有块边界可信，允许用 `chunk.startMs..chunk.endMs`；边界本身非法时为 UNKNOWN/null。
 * - 非 [DetailedAsrProvider] 的回退路径：`AsrEvent.Text` 不带起止时间，所以整块文本合并成**单段**，
 *   统一标 `CHUNK_LEVEL` + chunk 边界（边界非法则 UNKNOWN/null），绝不标句级。
 *
 * ### 重叠去重
 * `overlapMs > 0` 时，相邻块重叠区里的文本会被两边各识别一次。规则：某段已经换算到全局时间后，
 * 若 `startTime < 上一块的 endMs` 且 `duration <= overlapMs`，说明它整段落在重叠区里、属于上一块
 * 已经覆盖的内容，丢弃；`startTime >= 上一块的 endMs` 或 `duration > overlapMs`（跨出了重叠区）
 * 或没有时间（UNKNOWN，无法判定位置）的段一律保留——宁可保留重复，也不误删用户内容。
 *
 * ### 进度与失败
 * [TranscribeEvent.Stage] 的 fraction 是全局 0..1 且单调不减（见 [TranscribeProgress]）。
 * 任何失败（提取/切分/识别/保存/未预期异常）都以 [TranscribeEvent.Failed] 结束流；
 * 只有协程取消（`CancellationException`）会原样透传，不会被吞成 Failed。
 *
 * @param extractor 音频提取与切分实现（`:app` 注入 `AudioExtractorImpl`）。
 * @param asrProviderFactory 按 provider id 现建 ASR provider。为什么不是 `Map<String, AsrProvider>`：
 *   DeepSeek Key 在构造 `AsrConfig` 时被静态捕获，缓存 provider 会一直用旧 Key，所以每次转写现调一次
 *   工厂（由 `AppGraph.createAsrProvider` 现读密钥现建）。工厂抛非取消异常会转成 Failed，不裸抛。
 * @param transcriptRepository 转写落库仓库；只在全部块识别完成且至少有一段有效文本时调用一次
 *   `saveTranscript`（幂等覆盖），成功后才发 [TranscribeEvent.Done]。
 */
class TranscribePipeline(
    private val extractor: AudioExtractor,
    private val asrProviderFactory: suspend (String) -> AsrProvider,
    private val transcriptRepository: TranscriptRepository,
) {

    /**
     * 启动一次转写。冷流：每次 collect 都重新跑完整条链路（重新提取/识别/落库），
     * 进度与结果只属于本次 collect。
     */
    fun transcribe(request: TranscribeRequest): Flow<TranscribeEvent> = channelFlow {
        val progress = TranscribeProgress(this)
        try {
            runTranscription(collector = this, request = request, progress = progress)
        } catch (e: CancellationException) {
            // 取消是正常控制流（用户离开页面/切走视频），必须原样抛给上游取消协程。
            throw e
        } catch (e: Throwable) {
            // 数据层承诺只返回 AppResult，但 fake/未来 provider 或工厂仍可能抛裸异常；
            // 管线是 UI 的边界，兜底转成 Failed，避免整个协程树因未捕获异常崩掉。
            trySend(TranscribeEvent.Failed(unexpectedError(e)))
        }
    }

    private suspend fun runTranscription(
        collector: SendChannel<TranscribeEvent>,
        request: TranscribeRequest,
        progress: TranscribeProgress,
    ) {
        progress.stage(TranscribeStage.EXTRACTING_AUDIO, FRACTION_EXTRACT_START)

        // 先建 provider 再做重活：provider id 选错/密钥读不到时尽早失败，不白跑提取与切分。
        val provider = createProvider(collector, request) ?: return

        // 1. 提取音频
        // 提取阶段把 0..100 的细粒度进度映射到全局 0..0.05；
        // 老实现（或测试 fake）没有进度接口时退回单次 extract，事件与以前完全一致。
        val extracted = if (extractor is ProgressAudioExtractor) {
            extractor.extractWithProgress(
                videoPath = request.videoPath,
                outDir = request.outDir,
                onProgress = { percent ->
                    progress.stage(TranscribeStage.EXTRACTING_AUDIO, extractionFraction(percent))
                },
            )
        } else {
            extractor.extract(request.videoPath, request.outDir)
        }
        val audioPath = when (extracted) {
            is AppResult.Success -> extracted.data
            is AppResult.Failure -> {
                collector.send(TranscribeEvent.Failed(extracted.error))
                return
            }
        }

        // 2. 切分音频
        progress.stage(TranscribeStage.SPLITTING_AUDIO, FRACTION_SPLIT_START)
        val chunks = when (
            val split = extractor.split(audioPath, request.outDir, request.chunkTargetMs, request.overlapMs)
        ) {
            is AppResult.Success -> split.data
            is AppResult.Failure -> {
                collector.send(TranscribeEvent.Failed(split.error))
                return
            }
        }
        if (chunks.isEmpty()) {
            // 空块列表不能当成功：Done 空转写会覆盖掉用户已有的有效转写，必须明确失败。
            collector.send(TranscribeEvent.Failed(noChunksError(request)))
            return
        }
        // 以 orderIndex 为准排序：切分器正常按顺序返回，但排序后即使 fake/未来实现乱序，
        // orderIndex / segmentId / 重叠判定也保持稳定。
        val orderedChunks = chunks.sortedBy { it.orderIndex }

        // 3. 逐块识别并组装
        progress.stage(TranscribeStage.TRANSCRIBING, FRACTION_TRANSCRIBE_START)
        val segments = ArrayList<TranscriptSegment>()
        var previousChunkEndMs: Long? = null
        for ((chunkIndex, chunk) in orderedChunks.withIndex()) {
            val rawSegments = when (
                val outcome = recognizeChunk(
                    provider = provider,
                    chunk = chunk,
                    chunkIndex = chunkIndex,
                    chunkCount = orderedChunks.size,
                    progress = progress,
                )
            ) {
                is ChunkOutcome.Failure -> {
                    collector.send(TranscribeEvent.Failed(outcome.error))
                    return
                }
                is ChunkOutcome.Success -> outcome.segments
            }

            for (raw in rawSegments) {
                // 空文本段丢弃：ASR 偶发返回空白/纯空白，落库只会产生无信息量的空段。
                val text = raw.text.trim()
                if (text.isEmpty()) continue

                val timing = resolveSegmentTiming(raw, chunk)
                if (
                    shouldDropAsOverlap(
                        startTimeMs = timing.startTime,
                        endTimeMs = timing.endTime,
                        previousChunkEndMs = previousChunkEndMs,
                        overlapMs = request.overlapMs,
                    )
                ) {
                    continue
                }

                val orderIndex = segments.size
                segments.add(
                    TranscriptSegment(
                        segmentId = buildSegmentId(request.bvid, request.partId, orderIndex),
                        videoId = request.bvid,
                        partId = request.partId,
                        orderIndex = orderIndex,
                        startTime = timing.startTime,
                        endTime = timing.endTime,
                        text = text,
                        provider = provider.id,
                        model = defaultModelLabelFor(provider.id),
                        timestampType = timing.timestampType,
                    )
                )
            }

            // 每完成一块推进一次：这是 Detailed 路径唯一的块级进度来源。
            progress.stage(
                TranscribeStage.TRANSCRIBING,
                transcribingFraction(chunkIndex = chunkIndex, chunkCount = orderedChunks.size),
            )
            previousChunkEndMs = chunk.endMs
        }

        if (segments.isEmpty()) {
            // 有音频块但没识别出任何有效文本（静音/全空白）：不调用 saveTranscript。
            // 仓库对空 segments 会以 DB_WRITE_FAILED +「转写内容为空」拒绝，语义不清；
            // 这里直接给出「没有识别到有效语音内容」的失败，也不发 SAVING 进度。
            collector.send(TranscribeEvent.Failed(noSpeechError(request, orderedChunks.size)))
            return
        }

        // 4. 落库
        progress.stage(TranscribeStage.SAVING, FRACTION_SAVING)
        val transcript = Transcript(
            videoId = request.bvid,
            partId = request.partId,
            source = transcriptSourceFor(provider.id),
            segments = segments,
            language = request.language,
            createdAt = System.currentTimeMillis(),
        )
        when (val saved = transcriptRepository.saveTranscript(transcript)) {
            is AppResult.Success -> collector.send(TranscribeEvent.Done(transcript))
            is AppResult.Failure -> collector.send(TranscribeEvent.Failed(saved.error))
        }
    }

    /**
     * 建 provider 并校验返回的 id 与请求一致。
     *
     * 为什么不只信工厂：`AppGraph.createAsrProvider` 把非 `deepseek` 的 id 都当成本地引擎
     * （`AsrProviderFactory.createForProviderId`），用户选了不存在的 provider 时会悄悄跑 SenseVoice。
     * 这里校验 `provider.id == request.asrProviderId`，不一致就报 PROVIDER_UNSUPPORTED，
     * 不把 A 引擎的结果写在 B 引擎名下。
     */
    private suspend fun createProvider(
        collector: SendChannel<TranscribeEvent>,
        request: TranscribeRequest,
    ): AsrProvider? {
        val provider: AsrProvider = try {
            asrProviderFactory(request.asrProviderId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            collector.send(TranscribeEvent.Failed(providerCreationError(request.asrProviderId, e)))
            return null
        }
        if (provider.id != request.asrProviderId) {
            collector.send(TranscribeEvent.Failed(providerMismatchError(request.asrProviderId, provider.id)))
            return null
        }
        return provider
    }

    /**
     * 识别一块音频，返回原始分段（尚未换算全局时间/去重）。
     *
     * `DetailedAsrProvider` 优先走 `recognize()` 拿真实分段；其余 provider 退化为单段
     * `CHUNK_LEVEL`（见 [collectPlainProvider]）。
     */
    private suspend fun recognizeChunk(
        provider: AsrProvider,
        chunk: AudioChunk,
        chunkIndex: Int,
        chunkCount: Int,
        progress: TranscribeProgress,
    ): ChunkOutcome {
        val detailed = provider as? DetailedAsrProvider
        if (detailed == null) {
            return collectPlainProvider(provider, chunk, chunkIndex, chunkCount, progress)
        }
        return when (val recognized = detailed.recognize(chunk)) {
            is AppResult.Failure -> ChunkOutcome.Failure(recognized.error)
            is AppResult.Success -> {
                val transcription = recognized.data
                val rawSegments: List<AsrTimedSegment> = when {
                    transcription.segments.isNotEmpty() -> transcription.segments
                    // 极少数实现只回全文不回分段：文本非空时按「无起止时间」补一段，
                    // 由 resolveSegmentTiming 按它自己的 timestampType 如实降级（不会冒出句级时间）。
                    transcription.text.isNotBlank() -> listOf(
                        AsrTimedSegment(
                            text = transcription.text,
                            startMs = null,
                            endMs = null,
                            timestampType = transcription.timestampType,
                        )
                    )
                    else -> emptyList()
                }
                ChunkOutcome.Success(rawSegments)
            }
        }
    }

    /**
     * 非 [DetailedAsrProvider] 的回退：消费标准 `transcribe(chunk)` 事件流。
     *
     * - `Progress`：块内进度映射到全局 TRANSCRIBING 区间（`fraction = 0.10 + 0.80 * (块序号 + 块内进度) / 块数`）。
     * - `Text`：收集非空文本，最后合并成**单段**；`AsrEvent.Text` 不携带起止时间，所以不能照抄
     *   它的 SENTENCE_LEVEL（那会变成没有时间的句级标签），而整块文本唯一真实的时间是 chunk 边界 →
     *   统一写 `CHUNK_LEVEL` + `chunk.startMs/endMs`（边界非法时由 [resolveSegmentTiming] 降为 UNKNOWN/null）。
     * - `Error`：立即失败并停止收集，用 `takeWhile` 中断上游流，不继续识别后续块。
     */
    private suspend fun collectPlainProvider(
        provider: AsrProvider,
        chunk: AudioChunk,
        chunkIndex: Int,
        chunkCount: Int,
        progress: TranscribeProgress,
    ): ChunkOutcome {
        val textParts = ArrayList<String>()
        var failure: AppError? = null
        provider.transcribe(chunk)
            .takeWhile { event ->
                if (event is AsrEvent.Error) {
                    failure = event.error
                    false
                } else {
                    true
                }
            }
            .collect { event ->
                when (event) {
                    is AsrEvent.Progress -> {
                        val inChunk = if (event.fraction.isNaN()) 0f else event.fraction.coerceIn(0f, 1f)
                        progress.stage(
                            TranscribeStage.TRANSCRIBING,
                            transcribingFraction(chunkIndex = chunkIndex, chunkCount = chunkCount, inChunkFraction = inChunk),
                        )
                    }
                    is AsrEvent.Text -> {
                        val cleaned = event.text.trim()
                        if (cleaned.isNotEmpty()) textParts.add(cleaned)
                    }
                    // takeWhile 已在收到 Error 时中断流，这里不会走到，列出来保持 when 穷尽。
                    is AsrEvent.Error -> Unit
                }
            }
        val error = failure
        if (error != null) return ChunkOutcome.Failure(error)
        if (textParts.isEmpty()) return ChunkOutcome.Success(emptyList())
        return ChunkOutcome.Success(
            listOf(
                AsrTimedSegment(
                    text = textParts.joinToString("\n"),
                    startMs = null,
                    endMs = null,
                    timestampType = TimestampType.CHUNK_LEVEL,
                )
            )
        )
    }

    private fun providerMismatchError(requestedId: String, actualId: String): AppError = AppError(
        code = ErrorCode.PROVIDER_UNSUPPORTED,
        message = "语音识别服务「$requestedId」不可用，请在设置中重新选择识别方式",
        detail = "requested=$requestedId actual=$actualId",
        retryable = false,
    )

    private fun providerCreationError(providerId: String, cause: Throwable): AppError = AppError(
        // 现有 ErrorCode 没有「ASR provider 创建失败」专用码，不新增 core 枚举：用 UNKNOWN + 明确文案。
        code = ErrorCode.UNKNOWN,
        message = "无法创建语音识别服务，请检查识别设置后重试",
        detail = "createProvider failed asrProviderId=$providerId throwable=" +
            cause::class.java.simpleName + ": " + (cause.message ?: ""),
        retryable = true,
        cause = cause,
    )

    private fun noChunksError(request: TranscribeRequest): AppError = AppError(
        code = ErrorCode.AUDIO_EXTRACT_FAILED,
        message = "没有切出任何可识别的音频片段，请检查音频源后重试",
        detail = "chunks=0 bvid=${request.bvid} partId=${request.partId} " +
            "chunkTargetMs=${request.chunkTargetMs} overlapMs=${request.overlapMs}",
        retryable = false,
    )

    private fun noSpeechError(request: TranscribeRequest, chunkCount: Int): AppError = AppError(
        // 现有 ErrorCode 没有「ASR 未识别出文本」专用码，不新增 core 枚举：用 UNKNOWN + 明确文案。
        code = ErrorCode.UNKNOWN,
        message = "没有识别到有效语音内容，未生成转写",
        detail = "segments=0 chunks=$chunkCount provider=${request.asrProviderId} " +
            "bvid=${request.bvid} partId=${request.partId}",
        retryable = false,
    )

    private fun unexpectedError(cause: Throwable): AppError = AppError(
        code = ErrorCode.UNKNOWN,
        message = "转写过程发生未预期的错误，请重试",
        detail = "unexpected throwable=" + cause::class.java.simpleName + ": " + (cause.message ?: ""),
        retryable = true,
        cause = cause,
    )

    companion object {
        /** 本地 SenseVoice 的 provider id，与 `data:asr` 的 `SenseVoiceProvider.PROVIDER_ID` 保持一致。 */
        const val PROVIDER_ID_SENSEVOICE_LOCAL: String = "sensevoice_local"

        /** 云端 DeepSeek ASR 的 provider id，与 `data:asr` 的 `DeepSeekAsrProvider.PROVIDER_ID` 保持一致。 */
        const val PROVIDER_ID_DEEPSEEK: String = "deepseek"

        /**
         * 写进 `TranscriptSegment.model` 的模型标签。
         *
         * 现有 ASR 调用不按这个字段路由（provider 自己决定模型/权重文件），它只是落库展示用的稳定标签；
         * 未登记的 provider 在 [defaultModelLabelFor] 里退回 providerId 本身。
         */
        const val MODEL_LABEL_SENSEVOICE: String = "sensevoice-small"

        /** 云端 DeepSeek ASR 的模型标签（同上，仅展示/落库用）。 */
        const val MODEL_LABEL_DEEPSEEK: String = "deepseek-asr"
    }
}

// ---------------------------------------------------------------------------
// 进度：全局分数区间（私有常量，避免魔法数字散落在流程里）
// ---------------------------------------------------------------------------

/** 提取音频起点。 */
private const val FRACTION_EXTRACT_START = 0f

/** 切分音频起点（占 0.05）。 */
private const val FRACTION_SPLIT_START = 0.05f

/** 识别起点；识别区间占 0.10..0.90（跨度 0.80），块级/块内进度都映射到这里。 */
private const val FRACTION_TRANSCRIBE_START = 0.10f
private const val FRACTION_TRANSCRIBE_SPAN = 0.80f

/** 落库起点（占 0.95，随后 Done）。 */
private const val FRACTION_SAVING = 0.95f

/** 提取进度区间占全局 0..0.05。 */
private const val FRACTION_EXTRACT_SPAN = FRACTION_SPLIT_START - FRACTION_EXTRACT_START

/** 提取阶段的 0..100 映射到全局 0..0.05。 */
internal fun extractionFraction(percent: Int): Float =
    FRACTION_EXTRACT_START + FRACTION_EXTRACT_SPAN * (percent.coerceIn(0, 100) / 100f)

/**
 * 全局进度发射器。
 *
 * 为什么要单独一个类而不是在流程里直接 `emit(Stage(...))`：
 * 进度必须全局单调不减（块内 0..1 映射到全局区间时，浮点误差或上游乱序的 Progress
 * 都可能让它回退），并且相同的 (stage, fraction) 不必重复发。这里统一钳制到 [0,1]、
 * 取 `max(上次, 本次)`、去重后再发，调用方无需各自处理。
 */
private class TranscribeProgress(private val collector: SendChannel<TranscribeEvent>) {
    private var lastStage: TranscribeStage? = null
    private var lastFraction: Float = 0f
    private val lock = Any()

    /**
     * 非挂起：解码线程上的进度回调也会调用这里，不能抛异常也不能阻塞；
     * channelFlow 的容器无界（UNLIMITED），trySend 在不取消时一定成功。
     */
    fun stage(stage: TranscribeStage, fraction: Float) {
        val event = synchronized(lock) {
            val safe = if (fraction.isNaN()) lastFraction else fraction.coerceIn(0f, 1f)
            val next = maxOf(lastFraction, safe)
            if (stage == lastStage && next == lastFraction) return
            lastStage = stage
            lastFraction = next
            TranscribeEvent.Stage(stage, next)
        }
        collector.trySend(event)
    }
}

/** 单块识别的结果：原始分段或错误（错误用数据承载，不在协程里抛）。 */
private sealed interface ChunkOutcome {
    data class Success(val segments: List<AsrTimedSegment>) : ChunkOutcome
    data class Failure(val error: AppError) : ChunkOutcome
}

/**
 * 把第 [chunkIndex] 块（0 基）的完成进度映射到全局 TRANSCRIBING 区间。
 *
 * [inChunkFraction] 是该块内部的 0..1 进度（Detailed provider 没有块内进度，按 1 表示整块完成）。
 */
private fun transcribingFraction(
    chunkIndex: Int,
    chunkCount: Int,
    inChunkFraction: Float = 1f,
): Float {
    if (chunkCount <= 0) return FRACTION_TRANSCRIBE_START
    val safeInChunk = if (inChunkFraction.isNaN()) 0f else inChunkFraction.coerceIn(0f, 1f)
    val done = (chunkIndex.toFloat() + safeInChunk) / chunkCount.toFloat()
    return FRACTION_TRANSCRIBE_START + FRACTION_TRANSCRIBE_SPAN * done
}

// ---------------------------------------------------------------------------
// 纯函数：组装 TranscriptSegment 时的 id / 标签 / 时间换算 / 去重
// 单独拆成 internal 顶层函数，方便单测直接覆盖边界（见 TranscribeMappingTest）。
// ---------------------------------------------------------------------------

/** 段 id 规则：`"$bvid-$partId-$orderIndex"`，orderIndex 连续递增时全局唯一且稳定。 */
internal fun buildSegmentId(bvid: String, partId: Long, orderIndex: Int): String = "$bvid-$partId-$orderIndex"

/**
 * provider id → 写进 `TranscriptSegment.model` 的模型标签。
 *
 * 未登记的 provider 退回 providerId 本身：不知道真实模型名时，不编一个看起来像模型名的假名字。
 */
internal fun defaultModelLabelFor(providerId: String): String = when (providerId) {
    TranscribePipeline.PROVIDER_ID_SENSEVOICE_LOCAL -> TranscribePipeline.MODEL_LABEL_SENSEVOICE
    TranscribePipeline.PROVIDER_ID_DEEPSEEK -> TranscribePipeline.MODEL_LABEL_DEEPSEEK
    else -> providerId
}

/**
 * provider id → `Transcript.source`。
 *
 * `TranscriptSource` 只有 BILIBILI_SUBTITLE / LOCAL_ASR / CLOUD_ASR 三项（不新增枚举）：
 * 本地 SenseVoice 记 LOCAL_ASR，DeepSeek 记 CLOUD_ASR。未登记的 provider 按 id 里是否含 `local`
 * 兜底判断；未来新增本地 provider 如果 id 不含 local，需要在这里显式登记。
 */
internal fun transcriptSourceFor(providerId: String): TranscriptSource = when (providerId) {
    TranscribePipeline.PROVIDER_ID_SENSEVOICE_LOCAL -> TranscriptSource.LOCAL_ASR
    TranscribePipeline.PROVIDER_ID_DEEPSEEK -> TranscriptSource.CLOUD_ASR
    else -> if (providerId.contains("local", ignoreCase = true)) {
        TranscriptSource.LOCAL_ASR
    } else {
        TranscriptSource.CLOUD_ASR
    }
}

/**
 * token 尾部溢出容差。
 *
 * SenseVoice 的 token 结束时间是 `start + 60ms`，块末尾的 token 可能比 chunk.endMs 多出几十毫秒；
 * 块时长按帧数取整也会有 <1ms 的误差。给 1s 容差既能接住这种溢出（避免把合法的句级段降成 UNKNOWN），
 * 又不会大到把块内相对时间误判成全局绝对时间（见 [toGlobalTimeRange] 的判定顺序）。
 */
private const val TIMESTAMP_OVERSHOOT_TOLERANCE_MS = 1_000L

/**
 * 把一段原始起止时间换算到音频全局时间轴。返回 `(startMs, endMs)`，无法可靠换算时返回 null。
 *
 * 两个现有 provider 的 `AsrTimedSegment` 都是**全局绝对时间**（SenseVoice 由 bridge 加 `offsetMs`，
 * DeepSeek 直接用 chunk 边界），但接口 KDoc 与任务描述里也允许未来 provider 给「块内相对时间（0..块时长）」。
 * 为了两种口径都不重复叠加、也不漏加，用**整段**（start 与 end 一起）判定，而不是逐点判定：
 * 1. start 落在 `[chunk.startMs, chunk.endMs]` 且 end 落在 `[chunk.startMs, chunk.endMs + 容差]`
 *    → 视为已是全局时间（end 越界部分钳到 chunk.endMs，不把时间带到块外）。
 * 2. 否则 start 在 `[0, 块时长]` 且 end 在 `[0, 块时长 + 容差]` → 视为块内相对时间，加 `chunk.startMs` 后钳到 `chunk.endMs`。
 * 3. 其余（负值、end < start、块边界本身非法、跨度离谱）→ null，由调用方降级为 UNKNOWN，绝不猜。
 *
 * 首块 `startMs = 0` 时两种口径数值相同；歧义只出现在「块时长 >= 块起点」的极端情况下，
 * 此时优先按绝对口径（与现有两个 provider 的实际行为一致）。
 */
internal fun toGlobalTimeRange(
    rawStartMs: Long,
    rawEndMs: Long,
    chunk: AudioChunk,
): Pair<Long, Long>? {
    if (rawStartMs < 0L || rawEndMs < rawStartMs) return null
    if (chunk.startMs < 0L || chunk.endMs < chunk.startMs) return null

    val absStartOk = rawStartMs >= chunk.startMs && rawStartMs <= chunk.endMs
    val absEndOk = rawEndMs >= chunk.startMs && rawEndMs <= chunk.endMs + TIMESTAMP_OVERSHOOT_TOLERANCE_MS
    if (absStartOk && absEndOk) {
        return rawStartMs to rawEndMs.coerceAtMost(chunk.endMs)
    }

    val chunkDuration = chunk.durationMs
    val relStartOk = rawStartMs <= chunkDuration
    val relEndOk = rawEndMs <= chunkDuration + TIMESTAMP_OVERSHOOT_TOLERANCE_MS
    if (relStartOk && relEndOk) {
        val start = (chunk.startMs + rawStartMs).coerceAtMost(chunk.endMs)
        val end = (chunk.startMs + rawEndMs).coerceAtMost(chunk.endMs)
        if (end < start) return null
        return start to end
    }
    return null
}

/** 一条段最终落到 `TranscriptSegment` 的全局时间与可信度标签。 */
internal data class ResolvedTiming(
    val startTime: Long?,
    val endTime: Long?,
    val timestampType: TimestampType,
)

/**
 * 把 `AsrTimedSegment` 的原始时间/标签解析成落库用的全局时间与可信度标签。
 *
 * 规则（顺序即优先级）：
 * - `UNKNOWN`：一律 `null/null/UNKNOWN`——上游就算填了数字也不采信（防幻觉第一道闸）。
 * - `CHUNK_LEVEL`：有起止时间就按 [toGlobalTimeRange] 换算，换算不了退回 chunk 边界（块级时间本来就只承诺块边界）；
 *   连 chunk 边界都非法（负起点 / end < start）才降为 `UNKNOWN/null`。
 * - `SENTENCE_LEVEL`：
 *   - 没有起止时间（null）：服务声称句级却没给时间，不能标句级；整段文本只有块边界真实可用 → 按 chunk 边界
 *     标成 `CHUNK_LEVEL`（边界非法则 `UNKNOWN/null`）。
 *   - 有起止时间：换算成功才保留 `SENTENCE_LEVEL`；负值/越界/end<start 等无法可靠换算 → `UNKNOWN/null`，
 *     绝不拿块边界顶替成句级。
 */
internal fun resolveSegmentTiming(segment: AsrTimedSegment, chunk: AudioChunk): ResolvedTiming {
    return when (segment.timestampType) {
        TimestampType.UNKNOWN -> ResolvedTiming(
            startTime = null,
            endTime = null,
            timestampType = TimestampType.UNKNOWN,
        )

        TimestampType.CHUNK_LEVEL -> {
            val rawStart = segment.startMs
            val rawEnd = segment.endMs
            if (rawStart == null || rawEnd == null) {
                chunkBoundaryTiming(chunk)
            } else {
                val range = toGlobalTimeRange(rawStart, rawEnd, chunk)
                if (range == null) {
                    chunkBoundaryTiming(chunk)
                } else {
                    ResolvedTiming(startTime = range.first, endTime = range.second, timestampType = TimestampType.CHUNK_LEVEL)
                }
            }
        }

        TimestampType.SENTENCE_LEVEL -> {
            val rawStart = segment.startMs
            val rawEnd = segment.endMs
            if (rawStart == null || rawEnd == null) {
                // 服务没给句级时间：不伪造句级，按整块文本的块边界降级（CHUNK_LEVEL 或 UNKNOWN）。
                chunkBoundaryTiming(chunk)
            } else {
                val range = toGlobalTimeRange(rawStart, rawEnd, chunk)
                if (range == null) {
                    ResolvedTiming(startTime = null, endTime = null, timestampType = TimestampType.UNKNOWN)
                } else {
                    ResolvedTiming(startTime = range.first, endTime = range.second, timestampType = TimestampType.SENTENCE_LEVEL)
                }
            }
        }
    }
}

/** 只信 chunk 边界：边界合法 → `CHUNK_LEVEL` + 边界；非法 → `UNKNOWN/null`。 */
private fun chunkBoundaryTiming(chunk: AudioChunk): ResolvedTiming {
    val valid = chunk.startMs >= 0L && chunk.endMs >= chunk.startMs
    return if (valid) {
        ResolvedTiming(startTime = chunk.startMs, endTime = chunk.endMs, timestampType = TimestampType.CHUNK_LEVEL)
    } else {
        ResolvedTiming(startTime = null, endTime = null, timestampType = TimestampType.UNKNOWN)
    }
}

/**
 * 重叠去重：判断一段是否应丢弃。
 *
 * 规则：`overlapMs > 0`，段有全局起止时间，`start < previousChunkEndMs`（落在上一块已覆盖的区域），
 * 且 `duration <= overlapMs`（整段都在重叠区里）→ 丢弃。
 * 任何条件不满足都保留：特别是 UNKNOWN 段（没有时间，无法判定位置）不丢，跨出重叠区的长段不丢。
 * 只保留「相邻块重叠区」的重复文本；跨多块的重复或同一块内重复不在本规则范围内。
 */
internal fun shouldDropAsOverlap(
    startTimeMs: Long?,
    endTimeMs: Long?,
    previousChunkEndMs: Long?,
    overlapMs: Long,
): Boolean {
    if (overlapMs <= 0L) return false
    if (previousChunkEndMs == null) return false
    if (startTimeMs == null || endTimeMs == null) return false
    if (startTimeMs >= previousChunkEndMs) return false
    val duration = (endTimeMs - startTimeMs).coerceAtLeast(0L)
    return duration <= overlapMs
}
