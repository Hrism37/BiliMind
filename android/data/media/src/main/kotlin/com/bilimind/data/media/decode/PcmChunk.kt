package com.bilimind.data.media.decode

/**
 * 一段解码出来的 PCM。[samples] 是**交错**排列（L,R,L,R…），
 * 长度 = 帧数 × [channelCount]。
 *
 * 为什么把采样率/声道数放进每一块而不是由调用方记住一次：
 * `AAC` 的 `INFO_OUTPUT_FORMAT_CHANGED` 允许解码器在流中途改变输出格式
 * （HE-AAC 的 SBR 会让输出采样率翻倍），把格式跟着数据走，
 * 下游就不会用旧格式去解读新数据——那种错误听起来是「速度不对」，极难怀疑到格式上。
 */
data class PcmChunk(
    val samples: ShortArray,
    val sampleRate: Int,
    val channelCount: Int,
) {
    /** ShortArray 的默认 equals 是引用比较，会导致单测假失败，所以显式按内容比。 */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PcmChunk) return false
        return sampleRate == other.sampleRate &&
            channelCount == other.channelCount &&
            samples.contentEquals(other.samples)
    }

    override fun hashCode(): Int {
        var result = samples.contentHashCode()
        result = 31 * result + sampleRate
        result = 31 * result + channelCount
        return result
    }

    override fun toString(): String =
        "PcmChunk(${samples.size} samples, ${sampleRate}Hz, ${channelCount}ch)"

    companion object {
        val EMPTY = PcmChunk(ShortArray(0), 0, 0)
    }
}

