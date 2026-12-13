package com.bilimind.data.media.audio

import kotlin.math.sqrt

/**
 * 一段音频的起止（毫秒，含头不含尾的右开区间在切片时体现）。
 *
 * 注意语义：这是**切段边界**，不是句级时间戳。
 * 用能量门限切出来的段只能支撑 `TimestampType.CHUNK_LEVEL`，
 * 上层不得把它当成「这句话从这里说到那里」——中间可能横跨多个完整句子。
 */
data class SegmentRange(val startMs: Long, val endMs: Long) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/**
 * 基于短时能量的切段器（纯函数，可 JVM 单测）。
 *
 * ## 为什么不用 Silero VAD
 * docs 4.2 把 VAD 列为本地 SenseVoice 的首选策略，但 Silero 是 onnx 模型，
 * 需要 onnxruntime 依赖（本模块当前**零第三方依赖**，且任务明确要求保持这样）。
 * 更关键的是：**云端的硬约束不是「语义完整的句子」，而是 ≤120s / ≤8MiB**。
 * 对云端这条链路，能量门限已经足够——它只要在安静处切开、别把一句话切两半，
 * 而 2s 重叠已经兜住了切错的代价（去重由上层做）。
 * 需要真正的 VAD 时由 `:data:asr` 用 SenseVoice 自带的能力做，不在 media 层。
 *
 * ## 算法
 * 1. 按 [FRAME_MS] 切帧算 RMS（dBFS），得到能量曲线；
 * 2. 从 0 开始，目标切点在 `[target × MIN_FILL_RATIO, target]` 区间里挑**能量最低**的一帧；
 *    找不到安静点（全程连读）就直接硬切在 target 上——宁可切在词中间，
 *    也不能让一段超过云端 120s 上限（超了整段被拒，代价大得多）；
 * 3. 下一段起点回退 [overlapMs]，形成重叠；
 * 4. 最后一段太短（< [MIN_TAIL_MS]）时并入前一段，避免生成一个 200ms 的碎段
 *    ——那会白白多发一次 ASR 请求。
 *
 * 边界全部对齐到帧边界（[FRAME_MS] 的整数倍），这样每段 WAV 的样本数是
 * 固定帧长的整数倍，段与段之间不会因为半帧而错位。
 */
object EnergySegmenter {

    /** 能量分析帧长。20ms 是语音处理里的常规选择：足够短到不漏掉停顿，又足够长到 RMS 稳定。 */
    const val FRAME_MS = 20L

    /** 认为「这里可以下刀」的相对门限：低于全段最大能量 -[SILENCE_DROP_DB] 就算安静。 */
    const val SILENCE_DROP_DB = 18.0

    /** 切点搜索下限：一段至少填到目标时长的这个比例，才允许提前切在安静处。 */
    const val MIN_FILL_RATIO = 0.75

    /** 尾段短于这个时长就并进前一段，避免碎段。 */
    const val MIN_TAIL_MS = 1_500L

    /**
     * 计算切段。
     *
     * @param pcm 单声道 16bit PCM（16kHz 下使用；其它采样率按 [sampleRate] 换算）
     * @param chunkTargetMs 目标段长（云端建议 110_000，留 8% 余量到 120s 硬限）
     * @param overlapMs 相邻段重叠（云端建议 2_000）
     */
    fun segment(
        pcm: ShortArray,
        sampleRate: Int,
        chunkTargetMs: Long,
        overlapMs: Long,
    ): List<SegmentRange> {
        if (pcm.isEmpty() || sampleRate <= 0) return emptyList()
        require(chunkTargetMs > 0) { "chunkTargetMs 必须为正，实为 $chunkTargetMs" }
        val overlap = overlapMs.coerceIn(0L, chunkTargetMs / 2)

        val totalMs = pcm.size * 1000L / sampleRate
        val frameSamples = (sampleRate * FRAME_MS / 1000L).toInt().coerceAtLeast(1)
        val frameCount = (pcm.size + frameSamples - 1) / frameSamples
        if (frameCount <= 0) return emptyList()

        val energies = DoubleArray(frameCount)
        for (f in 0 until frameCount) {
            val from = f * frameSamples
            val to = minOf(from + frameSamples, pcm.size)
            var sum = 0.0
            for (i in from until to) {
                val v = pcm[i] / 32768.0
                sum += v * v
            }
            val count = (to - from).coerceAtLeast(1)
            val rms = sqrt(sum / count)
            // dBFS，静音底噪取 -100dB 而不是 log(0)。
            energies[f] = if (rms <= 1e-10) -100.0 else 20.0 * kotlin.math.log10(rms)
        }
        val maxEnergy = energies.maxOrNull() ?: return emptyList()
        val silenceThreshold = maxEnergy - SILENCE_DROP_DB

        val frameMs = frameSamples * 1000L / sampleRate
        val result = ArrayList<SegmentRange>()
        var startMs = 0L

        while (startMs < totalMs) {
            val remainingMs = totalMs - startMs
            if (remainingMs <= chunkTargetMs) {
                result.add(SegmentRange(startMs, totalMs))
                break
            }
            val idealEnd = startMs + chunkTargetMs
            val earliestEnd = startMs + (chunkTargetMs.toDouble() * MIN_FILL_RATIO).toLong()
            val cutMs = findQuietCut(
                energies = energies,
                fromMs = earliestEnd,
                toMs = idealEnd,
                frameMs = frameMs,
                silenceThreshold = silenceThreshold,
            ) ?: idealEnd

            // 进度保护：切点必须严格前进，否则会死循环（参数退化时可能发生）。
            val safeCut = if (cutMs <= startMs) startMs + frameMs else cutMs
            result.add(SegmentRange(startMs, minOf(safeCut, totalMs)))
            if (safeCut >= totalMs) break
            startMs = if (overlap > 0L) safeCut - overlap else safeCut
            if (startMs < 0L) startMs = 0L
        }

        return mergeShortTail(result)
    }

    /**
     * 在 `[fromMs, toMs]` 里找最安静的一帧返回其右侧边界；找不到低于门限的帧则返回 null。
     *
     * 取「最安静」而不是「第一个够安静」：一段口播里字间停顿很多，
     * 取第一个会让所有段都往前挤，最后一段被留得特别长。
     */
    private fun findQuietCut(
        energies: DoubleArray,
        fromMs: Long,
        toMs: Long,
        frameMs: Long,
        silenceThreshold: Double,
    ): Long? {
        var bestIndex = -1
        var bestEnergy = Double.MAX_VALUE
        for (i in energies.indices) {
            val endMs = (i + 1) * frameMs
            if (endMs < fromMs) continue
            if (endMs > toMs) break
            if (energies[i] > silenceThreshold) continue
            if (energies[i] < bestEnergy) {
                bestEnergy = energies[i]
                bestIndex = i
            }
        }
        return if (bestIndex < 0) null else (bestIndex + 1) * frameMs
    }

    /** 尾段过短时并入前一段（前段的 endMs 拉长到原尾段末尾）。 */
    private fun mergeShortTail(ranges: MutableList<SegmentRange>): List<SegmentRange> {
        if (ranges.size < 2) return ranges
        val last = ranges.last()
        if (last.durationMs >= MIN_TAIL_MS) return ranges
        ranges.removeAt(ranges.size - 1)
        val previous = ranges.last()
        ranges[ranges.size - 1] = SegmentRange(previous.startMs, last.endMs)
        return ranges
    }
}
