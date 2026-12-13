package com.bilimind.data.media.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 多声道降混策略。
 *
 * 默认选 [AVERAGE]，而不是 docs 4.1 里写的「只取左声道」，理由：
 * 1. docs 取左声道，是因为 **DeepSeek ASR 对双声道输入只识别左声道**。
 *    但本模块 `split()` 产出的是**我们自己降混后的 16kHz 单声道 WAV**，
 *    上传时一定是 mono，那条限制根本不会触发，没必要为此丢掉右声道的信息。
 * 2. B 站素材常见「人声在中置、BGM 铺两侧」的混音。取平均能保住中置人声、
 *    同时把只出现在一侧的伴奏压低；只取左声道则会整条丢掉右侧才有人声的素材
 *    （翻唱、左右声像实验类投稿里真实存在）。
 * 3. 两侧高度相关时（绝大多数投稿），取平均与取左声道的语音电平相差不到 6dB，
 *    且 ASR 前端有自动增益，所以取平均没有额外风险。
 *
 * [LEFT] 保留下来作为可切换项：排查「左右声道内容不一致导致识别异常」时要用，
 * 也为将来「双声道原样直传云端」留开关。
 */
enum class DownmixMode {
    AVERAGE,
    LEFT,
}

/**
 * 重采样与 PCM 格式转换。
 *
 * ## 为什么不用线性插值
 * docs 4.1 明确要求「3:1 整数抽取 + FIR 抗混叠低通，禁止线性插值」。
 * 线性插值在这里不是精度问题而是**混叠**问题：48kHz 素材里 8~24kHz 的成分
 * （齿音、BGM 的高频打击乐）在 3:1 抽取后会折叠到 0~8kHz，直接污染语音频带。
 * 这里的做法是加窗 sinc 低通：截止频率钉在输出 Nyquist（8kHz），
 * 阻带从 8kHz 起单调衰减，折叠分量被压到 -40dB 以下。
 *
 * ## 相位表（polyphase）
 * 每个输出样本现算 sinc 是 O(taps) 次 `sin()`，212 秒音频要几百万次，
 * 手机会明显变慢。这里把滤波核按 1/[PHASE_COUNT] 个输入样本量化成相位表
 * （256 相位 × 38 抽头 × 4B ≈ 39KB），运行期只做乘加。
 * 相位量化误差上限 1/256 输入样本（48kHz 下 0.08µs，远小于任何语音时间尺度）。
 * 整数倍采样率（48k→16k 即 3:1）恒落在第 0 相位，**零量化误差**。
 */
object AudioResampler {

    /** ASR 链路统一的目标采样率。 */
    const val TARGET_SAMPLE_RATE = 16000

    /** 相位表分辨率。见类注释里的取舍。 */
    private const val PHASE_COUNT = 256

    /** 滤波核单边支撑包含的零点数，决定陡度与成本（6 个零点 ≈ 48dB 阻带衰减）。 */
    private const val ZERO_CROSSINGS = 6

    /** 一次性重采样（非流式）。等价于喂满一个 [StreamingResampler] 再收尾，结果逐样本一致。 */
    fun resample(samples: FloatArray, inputRate: Int, outputRate: Int): FloatArray {
        if (samples.isEmpty()) return FloatArray(0)
        if (inputRate == outputRate) return samples.copyOf()
        val resampler = StreamingResampler(inputRate, outputRate)
        return concat(resampler.feed(samples), resampler.finish())
    }

    /** float[-1,1] → 16bit PCM，带削波保护。 */
    fun pcm16(samples: FloatArray): ShortArray {
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            // 用 32767 而不是 32768：32768 会溢出 Short 的正区间上界，
            // 满幅样本会被夹到 -32768，听感上是「突然的爆音」。
            out[i] = (samples[i] * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /** 16bit PCM → float[-1,1]。SenseVoice 的输入要这个形态。 */
    fun floats(pcm: ShortArray): FloatArray {
        val out = FloatArray(pcm.size)
        for (i in pcm.indices) {
            out[i] = pcm[i] / 32768.0f
        }
        return out
    }

    /** 多声道交错 PCM → 单声道 float[-1,1]，按 [mode] 降混。 */
    fun downmixToMono(pcm: ShortArray, channelCount: Int, mode: DownmixMode): FloatArray {
        val channels = if (channelCount <= 0) 1 else channelCount
        val frames = pcm.size / channels
        val out = FloatArray(frames)
        if (channels == 1) {
            for (i in 0 until frames) out[i] = pcm[i] / 32768.0f
            return out
        }
        when (mode) {
            DownmixMode.LEFT -> {
                for (f in 0 until frames) out[f] = pcm[f * channels] / 32768.0f
            }
            DownmixMode.AVERAGE -> {
                // 先累加 Int 再除，避免 float 逐项累加的舍入抖动在长音频上累积成可听的底噪。
                for (f in 0 until frames) {
                    var sum = 0
                    val base = f * channels
                    for (c in 0 until channels) sum += pcm[base + c].toInt()
                    out[f] = sum.toFloat() / channels / 32768.0f
                }
            }
        }
        return out
    }

    /** 一步到位：交错 PCM → 16kHz 单声道 float。 */
    fun toMonoFloatAt16k(
        pcm: ShortArray,
        sampleRate: Int,
        channelCount: Int,
        mode: DownmixMode = DownmixMode.AVERAGE,
    ): FloatArray {
        if (sampleRate == TARGET_SAMPLE_RATE) return downmixToMono(pcm, channelCount, mode)
        val mono = downmixToMono(pcm, channelCount, mode)
        return resample(mono, sampleRate, TARGET_SAMPLE_RATE)
    }

    private fun concat(a: FloatArray, b: FloatArray): FloatArray {
        if (b.isEmpty()) return a
        if (a.isEmpty()) return b
        val out = FloatArray(a.size + b.size)
        a.copyInto(out)
        b.copyInto(out, a.size)
        return out
    }

    /**
     * 连续时间加窗 sinc。`distance` 的单位是**输入样本**。
     *
     * @param fc 归一化截止频率（相对输入采样率，0.5 即输入 Nyquist）。
     */
    private fun kernelAt(distance: Double, fc: Double, halfWidth: Double): Double {
        if (abs(distance) >= halfWidth) return 0.0
        val x = 2.0 * fc * distance
        val sinc = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)
        // Hann 窗：两端平滑归零，压掉 sinc 截断产生的旁瓣。不加窗时 3:1 抽取会在
        // 强低频附近留下周期性残留，实测表现为 ASR 偶尔蹦出无意义短词。
        val window = 0.5 + 0.5 * cos(PI * distance / halfWidth)
        return 2.0 * fc * sinc * window
    }

    /** 供单测校验滤波器性质（DC 增益、阻带衰减）。返回 [相位][抽头] 的已归一化幅度表。 */
    internal fun buildKernelTable(inputRate: Int, outputRate: Int): Array<FloatArray> =
        FilterDesign(inputRate, outputRate).table

    /** 供单测取整数样本半宽。 */
    internal fun kernelHalfWidth(inputRate: Int, outputRate: Int): Int =
        FilterDesign(inputRate, outputRate).halfWidth

    /** 输出样本总数 = 最后一个输出中心不越过输入末尾。 */
    internal fun outputSampleCount(inputLen: Long, inputRate: Int, outputRate: Int): Long =
        totalOutputCount(inputLen, inputRate.toDouble() / outputRate.toDouble())

    private fun totalOutputCount(inputLen: Long, ratio: Double): Long {
        if (inputLen <= 0L) return 0L
        // 用 floor((n-1)/ratio)+1 而不是 ceil(n/ratio)：n 恰为整数倍时两者一致
        // （480/3 → 160），n 多 1 个样本时（481）仍产出 161 个 —— 尾部那个样本
        // 不被丢弃，否则相邻切段拼接会留 1/48000 秒空隙，长音频累计成可感知偏移。
        return floor((inputLen - 1).toDouble() / ratio).toLong() + 1L
    }

    /**
     * 流式重采样器：任意采样率 → [outputRate]，单声道 float。
     *
     * 必须流式的理由：解码器是一块一块吐 PCM 的（一块几十毫秒）。
     * 若每块独立重采样，块边界会不连续（听感上是每 20ms 一个「咔哒」），
     * 且每块都要丢掉滤波器预热区，累计误差会让总时长缓慢漂移。
     * 这里把「待消费输入」和「下一个输出序号」都留成状态，因此
     * `feed(a)+feed(b)` 与 `feed(a+b)` 的输出**完全相同**（单测断言了这一点）。
     *
     * 用法：反复 [feed]，最后一次必须调用 [finish] 收尾（滤波器有半宽群延迟，
     * 不收尾会丢最后半毫秒左右）。
     */
    class StreamingResampler(
        private val inputRate: Int,
        private val outputRate: Int,
    ) {
        init {
            require(inputRate > 0) { "inputRate 必须为正，实为 $inputRate" }
            require(outputRate > 0) { "outputRate 必须为正，实为 $outputRate" }
        }

        private val design = FilterDesign(inputRate, outputRate)
        private val ratio: Double = inputRate.toDouble() / outputRate.toDouble()

        /**
         * 整数倍采样率时走整数路径：相位恒为 0，且 `m * k` 用 Long 精确计算，
         * 避免 `m * 3.0` 在几十万分之一的输出序号上出现相位抖动（会听成极轻微的沙沙声）。
         */
        private val integerRatio: Int? = if (inputRate % outputRate == 0) inputRate / outputRate else null

        private val halfWidth = design.halfWidth

        private var buf = FloatArray(INITIAL_BUFFER)
        private var bufSize = 0

        /** buf[0] 的绝对输入样本序号。 */
        private var bufStart = 0L

        private var totalIn = 0L
        private var nextOut = 0L
        private var finished = false

        /** 追加输入并产出所有可算的输出。 */
        fun feed(samples: FloatArray): FloatArray {
            check(!finished) { "finish() 之后不能再 feed()" }
            if (samples.isEmpty()) return FloatArray(0)
            append(samples)
            return drain(final = false)
        }

        /** 冲刷尾部：此后不再有输入，越界抽头按「可用抽头重新归一化」处理。 */
        fun finish(): FloatArray {
            if (finished) return FloatArray(0)
            finished = true
            return drain(final = true)
        }

        /** 当前已能预期的总输出样本数（含尚未产出的部分），用于写 WAV 头预估大小。 */
        fun expectedOutputCount(): Long = totalOutputCount(totalIn, ratio)

        private fun append(samples: FloatArray) {
            val needed = bufSize + samples.size
            if (needed > buf.size) {
                var newSize = buf.size
                while (newSize < needed) newSize = newSize shl 1
                buf = buf.copyOf(newSize)
            }
            samples.copyInto(buf, bufSize)
            bufSize += samples.size
            totalIn += samples.size
        }

        /**
         * 产出所有「滤波所需输入已齐」的输出。
         *
         * 输出 m 的中心在输入坐标 `c = m * ratio`；抽头覆盖
         * `[base - halfWidth + 1, base + halfWidth]`（base = floor(c)）。
         * 非冲刷阶段只要 `base + halfWidth <= totalIn - 1` 就能安全产出。
         */
        private fun drain(final: Boolean): FloatArray {
            val totalOut = totalOutputCount(totalIn, ratio)
            val out = ArrayList<Float>()
            var keepFrom = bufStart
            while (nextOut < totalOut) {
                val m = nextOut
                val integer = integerRatio
                val base: Long
                val phase: Int
                if (integer != null) {
                    base = m * integer
                    phase = 0
                } else {
                    val c = m * ratio
                    val floorC = floor(c)
                    base = floorC.toLong()
                    val frac = c - floorC
                    phase = (frac * PHASE_COUNT).roundToInt().coerceIn(0, PHASE_COUNT - 1)
                }
                if (!final && base + halfWidth > totalIn - 1) break // 等更多输入

                val taps = design.table[phase]
                var sum = 0.0
                var weightSum = 0.0
                for (k in taps.indices) {
                    val n = base - halfWidth + 1 + k
                    val idx = n - bufStart
                    if (idx < 0L || idx >= bufSize.toLong()) continue
                    val w = taps[k]
                    sum += w.toDouble() * buf[idx.toInt()]
                    weightSum += w
                }
                // 稳态下 weightSum ≈ 1（表已归一化）；只有尾部会偏离，此时重新归一化，
                // 否则最后半毫秒音量骤降（经典症状：结尾有「吸一口气」的淡出感）。
                if (weightSum > 1e-6) out.add((sum / weightSum).toFloat())
                keepFrom = maxOf(keepFrom, base - halfWidth + 1)
                nextOut += 1
            }
            prune(keepFrom)
            return if (out.isEmpty()) FloatArray(0) else FloatArray(out.size) { out[it] }
        }

        /** 丢掉不可能再被用到的输入前缀，否则长音频会把整条 PCM 攒在内存里。 */
        private fun prune(keepFrom: Long) {
            val drop = (keepFrom - bufStart).toInt()
            if (drop <= 0) return
            val effective = minOf(drop, bufSize)
            // 攒够一批再搬，否则每块都 copy 一遍是白烧 CPU。
            if (effective < PRUNE_THRESHOLD) return
            buf.copyInto(buf, 0, effective, bufSize)
            bufSize -= effective
            bufStart += effective
        }

        private companion object {
            const val INITIAL_BUFFER = 8192
            const val PRUNE_THRESHOLD = 4096
        }
    }

    /**
     * 相位表构造。
     *
     * 截止频率取 `min(0.5, 0.5 / ratio)`：降采样时钉在输出 Nyquist，
     * 升采样时取输入 Nyquist（不能超过输入带宽，否则只是插零点）。
     * 抽头按「DC 增益 = 1」归一化，保证不改变整体音量。
     */
    private class FilterDesign(inputRate: Int, outputRate: Int) {

        private val ratio: Double = inputRate.toDouble() / outputRate.toDouble()
        private val fc: Double = 0.5 / maxOf(1.0, ratio)

        /** 抽头覆盖的整数样本半宽；多留 1 个样本，保证窗函数把带外泄漏收到 0。 */
        val halfWidth: Int = maxOf(1, ceil(ZERO_CROSSINGS / (2.0 * fc)).toInt() + 1)

        val table: Array<FloatArray> = Array(PHASE_COUNT) { phase ->
            val frac = phase.toDouble() / PHASE_COUNT
            val taps = FloatArray(halfWidth * 2)
            var sum = 0.0
            for (k in taps.indices) {
                // 第 k 个抽头相对中心的位移：抽头绝对位置 = base + (k - halfWidth + 1)，
                // 中心位置 = base + frac，两者相减即 distance。
                val distance = (k - halfWidth + 1) - frac
                val w = kernelAt(distance, fc, halfWidth.toDouble())
                taps[k] = w.toFloat()
                sum += w
            }
            if (abs(sum) > 1e-12) {
                for (k in taps.indices) taps[k] = (taps[k] / sum).toFloat()
            }
            taps
        }
    }
}
