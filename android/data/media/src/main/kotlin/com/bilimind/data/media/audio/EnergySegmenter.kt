package com.bilimind.data.media.audio

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * 一段音频的切分边界（毫秒）。
 *
 * 注意语义：这是**切段边界**，不是句级时间戳。
 * 用能量门限切出来的段只能支撑 `TimestampType.CHUNK_LEVEL`，
 * 上层不得把它当成「这句话从这里说到那里」——段内可能横跨多个完整句子。
 */
data class SegmentRange(val startMs: Long, val endMs: Long) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/**
 * 基于短时能量的切段器。
 *
 * ## 为什么不用 Silero VAD
 * docs 4.2 把 VAD 列为本地 SenseVoice 的首选策略，但 Silero 是 onnx 模型，
 * 需要 onnxruntime 依赖（本模块当前**零第三方依赖**，任务要求保持这样，
 * 而且 VAD 的阈值/窗口参数在 docs 里只是「建议值」，本地 ASR 侧才会真正用到）。
 * 更关键的是：**云端链路的硬约束不是「语义完整的句子」，而是 ≤120s / ≤8MiB**。
 * 对这条链路，能量门限已经够用——它只要在安静处切开、别把一句话切两半，
 * 而 2s 重叠已经兜住了切错的代价（去重由上层做）。
 * 需要真正的 VAD 时由 `:data:asr` 用 SenseVoice 自带的能力做，不在 media 层。
 *
 * ## 算法
 * 1. 按 [FRAME_MS] 切帧算 RMS（dBFS），得到能量曲线；
 * 2. 从当前起点开始，在 `[起点 + target×[MIN_FILL_RATIO], 起点 + target]` 区间里
 *    挑**能量最低**的一帧，切在它的右边界；
 * 3. 找不到安静点（全程连读）就直接切在 target 上——宁可切在词中间，
 *    也不能让一段超过云端 120s 上限（超了整段被拒，代价大得多）；
 * 4. 下一段起点回退 [overlapMs] 形成重叠；
 * 5. 最后一段短于 [MIN_TAIL_MS] 时并入前一段，避免生成碎段
 *    （一个 300ms 的段会白白多发一次 ASR 请求）。
 *
 * 所有边界都对齐到分析帧边界，于是每段样本数固定，段与段之间不会半帧错位。
 */
object EnergySegmenter {

    /** 能量分析帧长。20ms 是语音处理常规值：短到不漏停顿，长到 RMS 稳定。 */
    const val FRAME_MS = 20L

    /** 「这里可以下刀」的相对门限：低于全段最大能量 -[SILENCE_DROP_DB] 就算安静。 */
    const val SILENCE_DROP_DB = 18.0

    /** 切点搜索下限：一段至少填到目标时长的这个比例，才允许提前切在安静处。 */
    const val MIN_FILL_RATIO = 0.75

    /** 尾段短于这个时长就并进前一段。 */
    const val MIN_TAIL_MS = 1_500L

    /** 一格分析帧包含多少样本。 */
    fun frameSamples(sampleRate: Int): Int =
        (sampleRate * FRAME_MS / 1000L).toInt().coerceAtLeast(1)

    /**
     * 计算 `pcm[from until to]` 这一段的 RMS 电平（dBFS）。
     *
     * 底噪取 -100dB 而不是 log(0)：真静音（全 0）必须有个可比较的下限，
     * 否则 `-Infinity` 参与 max 运算后会把整个门限拖到无效。
     */
    fun dbfs(pcm: ShortArray, from: Int, until: Int): Double {
        val start = from.coerceIn(0, pcm.size)
        val end = until.coerceIn(start, pcm.size)
        val count = end - start
        if (count <= 0) return -100.0
        var sum = 0.0
        for (i in start until end) {
            val v = pcm[i] / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / count)
        return if (rms <= 1e-10) -100.0 else 20.0 * log10(rms)
    }

    /**
     * 直接从 PCM 算切段（单测与短音频用）。长音频请走 [segmentFromEnergies]，
     * 因为把整条 40 分钟 PCM 读进内存要 76MB。
     */
    fun segment(
        pcm: ShortArray,
        sampleRate: Int,
        chunkTargetMs: Long,
        overlapMs: Long,
    ): List<SegmentRange> {
        if (pcm.isEmpty() || sampleRate <= 0) return emptyList()
        val frameSamples = frameSamples(sampleRate)
        val frameMs = frameSamples * 1000L / sampleRate
        val frameCount = (pcm.size + frameSamples - 1) / frameSamples
        val energies = DoubleArray(frameCount)
        for (f in 0 until frameCount) {
            val from = f * frameSamples
            energies[f] = dbfs(pcm, from, minOf(from + frameSamples, pcm.size))
        }
        val totalMs = pcm.size * 1000L / sampleRate
        return segmentFromEnergies(energies, frameMs, totalMs, chunkTargetMs, overlapMs)
    }

    /**
     * 用预计算好的能量曲线切段。
     *
     * @param energies 每格 [frameMs] 的 dBFS 值，下标 i 覆盖 `[i*frameMs, (i+1)*frameMs)`
     * @param frameMs 一格分析的毫秒数
     * @param totalMs 音频总时长
     */
    fun segmentFromEnergies(
        energies: DoubleArray,
        frameMs: Long,
        totalMs: Long,
        chunkTargetMs: Long,
        overlapMs: Long,
    ): List<SegmentRange> {
        require(chunkTargetMs > 0) { "chunkTargetMs 必须为正，实为 $chunkTargetMs" }
        if (energies.isEmpty() || totalMs <= 0L || frameMs <= 0L) return emptyList()
        // 重叠上限取目标段长的一半：再大就不是「重叠」而是「每段都包含前一段的主体」，
        // 段数会失控（重叠 ≥ 段长时切线甚至不前进）。
        val overlap = overlapMs.coerceIn(0L, chunkTargetMs / 2)

        val maxEnergy = energies.maxOrNull() ?: return emptyList()
        val silenceThreshold = maxEnergy - SILENCE_DROP_DB

        val result = ArrayList<SegmentRange>()
        var startMs = 0L
        // 防御：即使参数退化，循环次数也不能无限增长。
        var guard = 0
        while (startMs < totalMs && guard < MAX_SEGMENTS) {
            guard += 1
            val remainingMs = totalMs - startMs
            if (remainingMs <= chunkTargetMs) {
                result.add(SegmentRange(startMs, totalMs))
                break
            }
            val idealEnd = startMs + chunkTargetMs
            val earliestEnd = startMs + (chunkTargetMs.toDouble() * MIN_FILL_RATIO).toLong()
            val cutMs = findQuietCut(energies, earliestEnd, idealEnd, frameMs, silenceThreshold)
                ?: idealEnd
            // 进度保护：切点必须严格前进，否则死循环。
            val safeCut = if (cutMs <= startMs) startMs + frameMs else minOf(cutMs, totalMs)
            result.add(SegmentRange(startMs, safeCut))
            if (safeCut >= totalMs) break
            startMs = (safeCut - overlap).coerceAtLeast(0L)
        }
        return mergeShortTail(result)
    }

    /**
     * 在 `[fromMs, toMs]` 里找最安静的一帧，返回其右边界；没有低于门限的帧则 null。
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

    /** 尾段过短时并入前一段（前一段的 endMs 拉长到尾段末尾）。 */
    private fun mergeShortTail(ranges: MutableList<SegmentRange>): List<SegmentRange> {
        if (ranges.size < 2) return ranges
        val last = ranges.last()
        if (last.durationMs >= MIN_TAIL_MS) return ranges
        ranges.removeAt(ranges.size - 1)
        val previous = ranges.last()
        ranges[ranges.size - 1] = SegmentRange(previous.startMs, last.endMs)
        return ranges
    }

    /**
     * 段数上限。按 120s 硬限算，40 分钟音频最多 20 段；留 16 倍余量。
     * 这个值只在参数异常（如 frameMs=0）时才会触发，作用是保证不会死循环。
     */
    private const val MAX_SEGMENTS = 320
}
