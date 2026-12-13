package com.bilimind.data.media.audio

/**
 * WAV 头里真正会被用到的字段。
 *
 * ## 为什么不用「固定 44 字节头」这个假设
 * 标准 PCM WAV 是 12 字节 RIFF 头 + 24 字节 fmt 块 + 8 字节 data 头 = 44 字节，
 * 但**这不是规范保证的**。录音笔、格式转换工具、部分剪辑软件会在 `fmt ` 和 `data`
 * 之间插入 `LIST`（元数据）、`fact`（采样数）、`JUNK`（对齐填充）等块，
 * 于是 PCM 数据的起点可能是 60、78、102……任意值。
 * 若代码写死「从 44 字节开始读」，这些文件会被读成一串错位的字节：
 * 表现是「能读出声但全是噪声」或者「整段偏移了若干采样」，很难判断到头部长度上。
 * 所以 [dataOffset] 必须是**真解析出来的**偏移，而不能由常量推。
 *
 * 各字段在文件里的位置（均相对 data 块之前的 `fmt ` 块体）：
 * ```
 * fmt 块体偏移 0  (u16) audioFormat   → 只认 1(PCM) / 0xFFFE(EXTENSIBLE)，本工程只支持 16bit
 * fmt 块体偏移 2  (u16) numChannels   → [channelCount]
 * fmt 块体偏移 4  (u32) sampleRate    → [sampleRate]
 * fmt 块体偏移 8  (u32) byteRate      → 派生值，不单独存
 * fmt 块体偏移 12 (u16) blockAlign    → 派生值 = channelCount × bitsPerSample/8
 * fmt 块体偏移 14 (u16) bitsPerSample → [bitsPerSample]
 * ```
 * `data` 块体起点即 [dataOffset]，块头里声明的长度即 [dataBytes]。
 */
data class WavHeader(
    /** 采样率（Hz），来自 `fmt ` 块体偏移 4。 */
    val sampleRate: Int,
    /** 声道数，来自 `fmt ` 块体偏移 2。本工程产物恒为 1。 */
    val channelCount: Int,
    /** 位深，来自 `fmt ` 块体偏移 14。本工程只产出与接受 16。 */
    val bitsPerSample: Int,
    /** PCM 数据在文件里的**绝对字节偏移**（`data` 块体起点，不是 44）。 */
    val dataOffset: Long,
    /** PCM 数据的字节数。取「块头声明值」与「文件剩余长度」中较小者。 */
    val dataBytes: Long,
) {
    /** 一帧（同一时刻的所有声道样本）占多少字节。 */
    val blockAlign: Int get() = channelCount * (bitsPerSample / 8)

    /** 总采样帧数（每声道）。 */
    val frameCount: Long
        get() = if (blockAlign <= 0) 0L else dataBytes / blockAlign

    /**
     * 时长（毫秒）。
     *
     * 用整数除法而不是浮点：毫秒级精度已经远超需求，而浮点在长音频上
     * 转 Long 时的舍入方向不一致会让「段边界累加」和「总时长」对不上，
     * 表现为最后一段的 endMs 比总时长多 1ms。
     */
    val durationMs: Long
        get() {
            if (sampleRate <= 0) return 0L
            return frameCount * 1000L / sampleRate
        }

    override fun toString(): String =
        "WavHeader(${sampleRate}Hz, ${channelCount}ch, ${bitsPerSample}bit, " +
            "data@$dataOffset+$dataBytes, ${durationMs}ms)"
}
