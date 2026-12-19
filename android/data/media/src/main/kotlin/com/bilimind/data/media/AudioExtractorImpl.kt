package com.bilimind.data.media

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.error.appError
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.AudioChunk
import com.bilimind.core.common.repo.AudioExtractor
import com.bilimind.core.common.result.AppResult
import com.bilimind.core.common.result.appRunCatchingAs
import com.bilimind.data.media.audio.AudioResampler
import com.bilimind.data.media.audio.DownmixMode
import com.bilimind.data.media.audio.EnergySegmenter
import com.bilimind.data.media.audio.SegmentRange
import com.bilimind.data.media.audio.WavHeader
import com.bilimind.data.media.audio.WavWriter
import com.bilimind.data.media.decode.AacDecoder
import com.bilimind.data.media.demux.Mp4Demuxer
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 音频提取与切分的默认实现。
 *
 * 全链路固定为：
 * ```
 * .m4s/.mp4 ──Mp4Demuxer──▶ AAC 裸帧 ──AacDecoder(MediaCodec)──▶ PCM(48k/2ch)
 *           ──AudioResampler──▶ 16kHz mono ──WavWriter──▶ wav
 * ```
 *
 * ## 为什么中间结果一定落成 16kHz mono WAV
 * 下游有两个消费者：本机 SenseVoice（要 16kHz float32 mono）和
 * 云端 DeepSeek ASR（要 16bit PCM WAV，≤120s、≤8MiB）。
 * WAV 是同时满足两者的最小公倍数：SenseVoice 侧 `WavWriter.readPcm` 转 float 即可，
 * 云端侧直接把文件上传，不需要任何转码。若中间存 48kHz 原样 PCM，
 * 云端上传前还得再走一遍重采样，等于把同一件事做两次。
 *
 * ## 为什么先写 `.part` 再 rename
 * 提取可能被打断（用户返回、进程被杀、磁盘满）。直接写目标文件失败时会留下
 * 一个 header 里 data 长度为 0 的残件，而下游 `durationMs()` 会读到 0 并把
 * 「0 秒音频」当成正常输入继续跑，最后表现为 ASR 输出空文本——查起来会绕很远。
 * 临时文件 + 同目录 rename（同一文件系统内的 rename 是原子的）保证
 * 目标路径要么不存在，要么就是完整文件。
 */
class AudioExtractorImpl(
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
    private val decoder: AacDecoder = AacDecoder(dispatchers),
) : ProgressAudioExtractor {

    /**
     * 把视频/音频容器里的音轨提取成 16kHz 单声道 WAV。
     *
     * @param videoPath 源文件路径。可以是 B 站 `.m4s`（fragmented MP4），
     *   也可以是普通 `.mp4`；只要里面有一条 AAC 音轨就能处理。
     * @param outDir 输出目录，不存在会自动创建。
     * @return 生成的 WAV 绝对路径。
     */
    override suspend fun extract(videoPath: String, outDir: String): AppResult<String> =
        extractWithProgress(videoPath, outDir, onProgress = {})

    override suspend fun extractWithProgress(
        videoPath: String,
        outDir: String,
        onProgress: (Int) -> Unit,
        timeoutMs: Long,
    ): AppResult<String> = withContext(dispatchers.io) {
        appRunCatchingAs(
            code = ErrorCode.AUDIO_EXTRACT_FAILED,
            userMessage = "音频提取失败",
            retryable = false,
        ) {
            // 超时与外部取消都在这里生效：超时抛可读中文 AppError，
            // 取消以 CancellationException 透传（appRunCatchingAs 不吞取消）。
            withExtractionTimeout(timeoutMs) {
                extractInternal(videoPath, outDir, onProgress)
            }
        }
    }

    private suspend fun extractInternal(
        videoPath: String,
        outDir: String,
        onProgress: (Int) -> Unit,
    ): String {
                runCatching { onProgress(0) }
                val source = File(videoPath)
                if (!source.isFile || source.length() <= 0L) {
                    throw appError(
                        ErrorCode.AUDIO_EXTRACT_FAILED,
                        "音频源文件不存在或为空",
                        "path=${source.name} exists=${source.exists()}",
                    )
                }
                val directory = File(outDir)
                if (!directory.exists() && !directory.mkdirs()) {
                    throw appError(
                        ErrorCode.AUDIO_EXTRACT_FAILED,
                        "无法创建输出目录",
                        "dir=${directory.name}",
                    )
                }

                // 目标名固定为 audio_16k.wav：同一个 outDir 重复提取会覆盖，
                // 不会因为重跑一次就在缓存目录里堆积一堆时间戳文件。
                val target = File(directory, OUTPUT_FILE_NAME)
                val temp = File(directory, "$OUTPUT_FILE_NAME.part")
                if (temp.exists() && !temp.delete()) {
                    throw appError(
                        ErrorCode.AUDIO_EXTRACT_FAILED,
                        "无法清理上次的临时文件",
                        "temp=${temp.name}",
                    )
                }

                try {
                    extractMp4Aac(source, temp, onProgress)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // 内置 demux 只支持 MP4/fMP4 + AAC。直链输入还可能是 MP3、WebM、MKV、
                    // FLAC、WAV 等，回退到系统 MediaExtractor/MediaCodec 通用解码。
                    AppLogger.w(TAG, "内置 MP4/AAC 提取失败，改用系统媒体解码 kind=${e.javaClass.simpleName}")
                    temp.delete()
                    PlatformAudioExtractor.extractToWav(source, temp, onProgress)
                }

                // 空产物是「成功了但什么也没有」，必须当失败报出去，
                // 否则上层会拿一个 0 秒 WAV 去跑 ASR，得到空文本却不知道该怪哪一步。
                if (temp.length() <= WavWriter.HEADER_SIZE) {
                    temp.delete()
                    throw appError(
                        ErrorCode.AUDIO_EXTRACT_FAILED,
                        "没有解出任何音频数据",
                        "wav=${temp.length()}B",
                    )
                }
                if (target.exists() && !target.delete()) {
                    throw appError(
                        ErrorCode.AUDIO_EXTRACT_FAILED,
                        "无法覆盖已有的音频文件",
                        "target=${target.name}",
                    )
                }
                if (!temp.renameTo(target)) {
                    throw appError(
                        ErrorCode.AUDIO_EXTRACT_FAILED,
                        "音频文件落盘失败",
                        "temp=${temp.name} target=${target.name}",
                    )
                }
                runCatching { onProgress(100) }
                return target.absolutePath
    }

    /** 原 B站 / MP4 路径：Mp4Demuxer → AacDecoder → 重采样 → WAV。 */
    private suspend fun extractMp4Aac(
        source: File,
        temp: File,
        onProgress: (Int) -> Unit,
    ) {
        val demux = Mp4Demuxer.demux(source)
        AppLogger.i(
            TAG,
            "源音轨 ${demux.sampleRate}Hz/${demux.channelCount}ch，" +
                "${demux.frames.size} 帧 / ${demux.durationMs}ms",
        )

        WavWriter.open(
            file = temp,
            sampleRate = AudioResampler.TARGET_SAMPLE_RATE,
            channelCount = 1,
        ).use { sink ->
            // 重采样器跨 chunk 复用：解码器按任意大小吐块，
            // 每块独立重采样会在块边界产生不连续（听感上是规律的「咔哒」）。
            var resampler = AudioResampler.StreamingResampler(
                inputRate = demux.sampleRate,
                outputRate = AudioResampler.TARGET_SAMPLE_RATE,
            )
            var resamplerRate = demux.sampleRate
            var decodedBlocks = 0

            decoder.decode(
                file = source,
                demux = demux,
                onProgress = { fed, total ->
                    runCatching { onProgress(extractionPercent(fed, total)) }
                },
            ) { chunk ->
                // MediaCodec 的输出采样率可能与 ASC 声明不同（SBR 会翻倍），
                // 以回调给的为准；采样率变化时重建重采样器，否则整段音高会跑偏。
                if (chunk.sampleRate != resamplerRate) {
                    if (decodedBlocks == 0 && chunk.sampleRate != demux.sampleRate) {
                        AppLogger.w(
                            TAG,
                            "解码器输出 ${chunk.sampleRate}Hz 与 ASC ${demux.sampleRate}Hz 不一致，按输出为准",
                        )
                    }
                    val tail = resampler.finish()
                    if (tail.isNotEmpty()) sink.append(AudioResampler.pcm16(tail))
                    resampler = AudioResampler.StreamingResampler(
                        inputRate = chunk.sampleRate,
                        outputRate = AudioResampler.TARGET_SAMPLE_RATE,
                    )
                    resamplerRate = chunk.sampleRate
                }
                val mono = AudioResampler.downmixToMono(
                    chunk.samples,
                    chunk.channelCount,
                    DOWNMIX_MODE,
                )
                val resampled = resampler.feed(mono)
                if (resampled.isNotEmpty()) {
                    sink.append(AudioResampler.pcm16(resampled))
                }
                decodedBlocks += 1
                // 长音频提取可能几十秒，这里给取消一个明确的响应点。
                currentCoroutineContext().ensureActive()
            }
            // 收尾：滤波器有半宽群延迟，不冲刷会丢掉最后半毫秒。
            val tail = resampler.finish()
            if (tail.isNotEmpty()) {
                sink.append(AudioResampler.pcm16(tail))
            }
            AppLogger.i(
                TAG,
                "提取完成：$decodedBlocks 块 / ${sink.durationMs}ms / ${sink.bytesWritten}B",
            )
        }
    }

    /**
     * 把一条音频按能量门限切成若干段，每段写一个独立 WAV。
     *
     * **时间戳纪律**：本实现只用能量门限，因此切出的段只对应
     * `TimestampType.CHUNK_LEVEL`。段边界不代表句子边界，上层不得提升为句级。
     *
     * 重叠由 [overlapMs] 控制（云端 ASR 用 2000ms），**重叠部分的文本去重由上层做**，
     * 本函数只保证相邻段的音频真的重叠，并把真实的 `startMs/endMs` 报上去。
     */
    override suspend fun split(
        audioPath: String,
        outDir: String,
        chunkTargetMs: Long,
        overlapMs: Long,
    ): AppResult<List<AudioChunk>> = withContext(dispatchers.io) {
        appRunCatchingAs(
            code = ErrorCode.AUDIO_EXTRACT_FAILED,
            userMessage = "音频切分失败",
            retryable = false,
        ) {
            val source = File(audioPath)
            if (!source.isFile || source.length() <= 0L) {
                throw appError(
                    ErrorCode.AUDIO_EXTRACT_FAILED,
                    "待切分的音频不存在或为空",
                    "path=${source.name}",
                )
            }
            require(chunkTargetMs > 0L) { "chunkTargetMs 必须为正，实为 $chunkTargetMs" }

            val header = WavWriter.readHeader(source)
            if (header.channelCount != 1) {
                // 我们自己的产物恒为单声道；若传进来的不是，说明调用方搞错了文件。
                // 这里不自动降混，静默改语义比报错更糟。
                throw appError(
                    ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    "切分只支持单声道 WAV",
                    "channels=${header.channelCount}",
                )
            }
            val sampleRate = header.sampleRate
            val frameSamples = EnergySegmenter.frameSamples(sampleRate)
            val frameMs = frameSamples * 1000L / sampleRate
            val totalFrames = header.dataBytes / (header.channelCount * 2L)
            val totalMs = if (sampleRate > 0) totalFrames * 1000L / sampleRate else 0L
            if (totalMs <= 0L) {
                throw appError(
                    ErrorCode.AUDIO_EXTRACT_FAILED,
                    "音频时长为 0，无法切分",
                    "frames=$totalFrames rate=$sampleRate",
                )
            }

            // 第一遍：流式扫一遍只算每格能量，不保留 PCM。
            val energies = ArrayList<Double>((totalMs / frameMs).toInt() + 1)
            WavWriter.forEachPcmBlock(source, header, blockFrames = frameSamples * 8) { samples, _ ->
                var offset = 0
                while (offset < samples.size) {
                    val end = minOf(offset + frameSamples, samples.size)
                    energies.add(EnergySegmenter.dbfs(samples, offset, end))
                    offset = end
                }
            }

            val ranges = EnergySegmenter.segmentFromEnergies(
                energies = energies.toDoubleArray(),
                frameMs = frameMs,
                totalMs = totalMs,
                chunkTargetMs = chunkTargetMs,
                overlapMs = overlapMs,
            )
            if (ranges.isEmpty()) {
                throw appError(
                    ErrorCode.AUDIO_EXTRACT_FAILED,
                    "切分未产生任何音频段",
                    "totalMs=$totalMs frames=${energies.size}",
                )
            }

            val directory = File(outDir)
            if (!directory.exists() && !directory.mkdirs()) {
                throw appError(
                    ErrorCode.AUDIO_EXTRACT_FAILED,
                    "无法创建切分段输出目录",
                    "dir=${directory.name}",
                )
            }

            val chunks = ArrayList<AudioChunk>(ranges.size)
            for ((index, range) in ranges.withIndex()) {
                currentCoroutineContext().ensureActive()
                val chunk = writeSegment(
                    source = source,
                    header = header,
                    range = range,
                    directory = directory,
                    index = index,
                    sampleRate = sampleRate,
                )
                chunks.add(chunk)
            }
            AppLogger.i(
                TAG,
                "切分完成：${chunks.size} 段 / 总 ${totalMs}ms / 目标 ${chunkTargetMs}ms / 重叠 ${overlapMs}ms",
            )
            // 返回不可变列表：调用方可能跨协程持有，给 MutableList 容易埋下并发修改的坑。
            chunks.toList()
        }
    }

    /**
     * 读时长（毫秒）。按扩展名分流：
     * - WAV → 自己解析 header（不用 `MediaMetadataRetriever`：它对纯 WAV
     *   反而依赖 ROM 实现，实测有设备直接返回 -1）；
     * - 其它（`.m4s` / `.mp4` / `.m4a`）→ 走 demuxer 的帧表算，
     *   因为 fMP4 的 `mdhd` duration 常为 0，只有帧表是准的。
     */
    override suspend fun durationMs(path: String): AppResult<Long> =
        withContext(dispatchers.io) {
            appRunCatchingAs(
                code = ErrorCode.AUDIO_EXTRACT_FAILED,
                userMessage = "读取音频时长失败",
                retryable = false,
            ) {
                val file = File(path)
                if (!file.isFile || file.length() <= 0L) {
                    throw appError(
                        ErrorCode.AUDIO_EXTRACT_FAILED,
                        "文件不存在或为空",
                        "path=${file.name}",
                    )
                }
                if (looksLikeWav(file)) {
                    WavWriter.readHeader(file).durationMs
                } else {
                    Mp4Demuxer.demux(file).durationMs
                }
            }
        }

    // ------------------------------------------------------------------ 内部

    /**
     * 按 [range] 从源 WAV 复制出一段并写盘。
     *
     * 用「按段读 + 直接写」而不是「读全量再 slice」：切段通常在提取之后立刻发生，
     * 此时源文件是 16kHz mono（1 分钟 ≈ 1.9MB），单段读取的内存占用跟段长成正比，
     * 与整条音频的长度无关。
     */
    private fun writeSegment(
        source: File,
        header: WavHeader,
        range: SegmentRange,
        directory: File,
        index: Int,
        sampleRate: Int,
    ): AudioChunk {
        val startFrame = range.startMs * sampleRate / 1000L
        val endFrame = range.endMs * sampleRate / 1000L
        val frameCount = (endFrame - startFrame).coerceAtLeast(0L)
        if (frameCount <= 0L) {
            throw appError(
                ErrorCode.AUDIO_EXTRACT_FAILED,
                "切分段长度非法",
                "start=${range.startMs} end=${range.endMs}",
            )
        }
        val pcm = WavWriter.readRange(source, header, startFrame, frameCount.toInt())
        if (pcm.isEmpty()) {
            throw appError(
                ErrorCode.AUDIO_EXTRACT_FAILED,
                "切分段读取为空",
                "index=$index start=${range.startMs}",
            )
        }
        val name = segmentFileName(index)
        val target = File(directory, name)
        val temp = File(directory, "$name.part")
        WavWriter.write(temp, pcm, sampleRate, header.channelCount)
        if (target.exists() && !target.delete()) {
            throw appError(
                ErrorCode.AUDIO_EXTRACT_FAILED,
                "无法覆盖已有的切分段文件",
                "target=$name",
            )
        }
        if (!temp.renameTo(target)) {
            throw appError(
                ErrorCode.AUDIO_EXTRACT_FAILED,
                "切分段落盘失败",
                "temp=${temp.name} target=$name",
            )
        }
        return AudioChunk(
            chunkId = "seg_%03d".format(index),
            filePath = target.absolutePath,
            // 报告**真实**边界，而不是「第几段 × 目标时长」。
            // 能量切点会让每段实际长度偏离目标，用理论值会让下游字幕时间轴整体漂移。
            startMs = startFrame * 1000L / sampleRate,
            endMs = (startFrame + frameCount) * 1000L / sampleRate,
            orderIndex = index,
            sampleRate = sampleRate,
        )
    }

    /** `segment_000.wav`。位宽 3 位是按「120s 一段、40 分钟音频」估的（20 段），留足余量。 */
    private fun segmentFileName(index: Int): String = "segment_%03d.wav".format(index)

    /**
     * 按魔数判断是不是 WAV，而不是只看扩展名。
     *
     * 实测坑：从别的工具导出的音频常常扩展名是 `.wav` 但内容是 m4a
     * （或者反过来 `.m4a` 里塞 WAV），只看扩展名会走错解析路径，
     * 报出来的错是「不是有效的 WAV」，而问题其实在文件名上。
     */
    private fun looksLikeWav(file: File): Boolean {
        if (file.length() < 12L) return false
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(12)
                raf.readFully(head)
                String(head, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                    String(head, 8, 4, Charsets.US_ASCII) == "WAVE"
            }
        } catch (e: java.io.IOException) {
            AppLogger.w(TAG, "读取文件头失败，按容器处理：" + e::class.java.simpleName)
            false
        }
    }

    private companion object {
        const val TAG = "AudioExtractor"

        /** 提取产物文件名。与 docs 的目录约定（`filesDir/audio/<videoId>/<partId>/`）配合。 */
        const val OUTPUT_FILE_NAME = "audio_16k.wav"

        /**
         * 默认降混策略。理由见 [DownmixMode] 的 KDoc：
         * 取平均能保住中置人声且不丢右声道独有内容，两侧相关时与取左声道几乎等价。
         */
        val DOWNMIX_MODE: DownmixMode = DownmixMode.AVERAGE
    }
}

/** 保留给上层做「目标段长」推导：云端 120s 硬限下留 8% 余量取 110s。 */
object AudioChunkDefaults {
    /** 云端 DeepSeek ASR 单次上限 120s，取 110s 留安全边界。 */
    const val CLOUD_CHUNK_TARGET_MS: Long = 110_000L

    /** 云端建议的段间重叠，用于兜住被切在词中间的句子。 */
    const val CLOUD_CHUNK_OVERLAP_MS: Long = 2_000L

    /** 16kHz mono 16bit 下 110s ≈ 3.52MB，低于云端 8MiB 上限。 */
    const val CLOUD_MAX_BYTES: Long = 8L * 1024L * 1024L
}
