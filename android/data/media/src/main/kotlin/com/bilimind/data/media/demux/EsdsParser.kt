package com.bilimind.data.media.demux

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.error.appError

/**
 * AAC AudioSpecificConfig（ISO/IEC 14496-3）。
 *
 * MediaCodec 的 `csd-0` 要的就是这段字节；缺了它 configure 会直接抛
 * `OMX_ErrorBadParameter`（不是「解码失败」这种温和错误），所以必须从
 * `esds` 里精确取出，且取不出时要有一个可靠的兜底。
 */
data class AudioSpecificConfig(
    /** Audio Object Type，2 表示 AAC-LC。 */
    val objectType: Int,
    val sampleRate: Int,
    val channelCount: Int,
    val bytes: ByteArray,
) {
    val isAacLc: Boolean get() = objectType == 2

    // ByteArray 字段的默认 equals 是引用比较，见 DemuxResult 上的说明。
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioSpecificConfig) return false
        return objectType == other.objectType &&
            sampleRate == other.sampleRate &&
            channelCount == other.channelCount &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = objectType
        result = 31 * result + sampleRate
        result = 31 * result + channelCount
        result = 31 * result + bytes.contentHashCode()
        return result
    }

    override fun toString(): String =
        "ASC(aot=$objectType, ${sampleRate}Hz, ${channelCount}ch, hex=${bytes.toHex()})"
}

/** `0x11 0x90` 等的十六进制展示，日志与错误详情里用。 */
internal fun ByteArray.toHex(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
    }
    return sb.toString()
}

private const val HEX = "0123456789abcdef"

/**
 * `esds`（ES_Descriptor）与 `AudioSpecificConfig` 解析。
 *
 * 单独成一个 object 是因为这是整个 demux 里**最容易悄悄取错字节**的一段：
 * 描述符长度是 base-128 变长整数，嵌套三层。原 Python 原型用
 * `data.find(b'\x05')` 直接找 tag 0x05，在本样本上恰巧能跑通
 * （因为它找的第一个 0x05 出现在 bitrate 字节之外），但
 * `maxBitrate=0x0001_8dd2` 里就含 0x8d、`avgBitrate=0x0001_8b09` 里含 0x8b，
 * 换个码率就可能第一个 0x05 落在 bitrate 中间，于是取出一段垃圾当 ASC，
 * 表现为「解码器 configure 报参数错误」——查起来会误以为是编码格式不支持。
 * 所以这里严格按 tag + 变长长度逐层走，绝不扫字节。
 */
object EsdsParser {

    /** AAC 采样率表，下标即 ASC 里的 samplingFrequencyIndex（值 15 表示显式 24 位频率）。 */
    private val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
        16000, 12000, 11025, 8000, 7350,
    )

    private const val TAG_ES_DESCRIPTOR = 0x03
    private const val TAG_DECODER_CONFIG = 0x04
    private const val TAG_DECODER_SPECIFIC_INFO = 0x05

    /**
     * 解析 `esds` box 的 **payload**（已去掉 box 头）。
     *
     * @throws com.bilimind.core.common.error.AppException 当结构缺失或 ASC 非法时。
     */
    fun parseEsds(payload: ByteArray): AudioSpecificConfig {
        // full box：version(1) + flags(3) 之后才是 ES_Descriptor
        if (payload.size < 5) {
            throw appError(
                ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                "音频轨道缺少解码配置（esds 过短）",
                "esds payload ${payload.size}B",
            )
        }
        val ascBytes = walkForAsc(payload, 4)
        return parseAsc(ascBytes)
    }

    /**
     * 在描述符树里找 DecoderSpecificInfo。
     *
     * 只走 ES_Descriptor → DecoderConfigDescriptor → DecoderSpecificInfo 这条标准路径，
     * 但因为 SLConfigDescriptor 等兄弟节点是可选的，找不到时退化为「在这一层挨个 tag 试」，
     * 保证遇到少见封装（例如带 URN 标志的 ES_Descriptor）也能取到 ASC。
     */
    private fun walkForAsc(payload: ByteArray, from: Int): ByteArray {
        val esStart = from
        if (esStart >= payload.size) {
            throw missingAsc("esds 里没有 ES_Descriptor")
        }
        val es = readDescriptor(payload, esStart)
            ?: throw missingAsc("esds 描述符结构损坏")

        // ES_Descriptor 的 body 前段：ES_ID(2) + 标志字节(1)，随后按标志位
        // 可能有 dependsOn_ES_ID(2) / URL(变长) / OCR_ES_ID(2)。这里全部跳干净，
        // 否则带 URL 标志的流会把紧接着的 DecoderConfigDescriptor 当垃圾跳过。
        if (es.bodyStart + 3 > payload.size) {
            throw missingAsc("ES_Descriptor 过短")
        }
        var p = es.bodyStart
        p += 2 // ES_ID
        val flagsByte = BoxReader.u8(payload, p)
        p += 1
        if (flagsByte and 0x80 != 0) p += 2 // streamDependenceFlag
        if (flagsByte and 0x40 != 0) {       // URL_Flag：1 字节长度 + urlLength 字节
            if (p >= payload.size) throw missingAsc("ES_Descriptor URL 标志损坏")
            p += 1 + BoxReader.u8(payload, p)
        }
        if (flagsByte and 0x20 != 0) p += 2 // OCRstreamFlag

        // 从当前位置起顺序找 DecoderConfigDescriptor，跳过中间的填充/可选描述符。
        var cursor = p
        while (cursor < es.bodyEnd) {
            val descriptor = readDescriptor(payload, cursor) ?: break
            if (descriptor.tag == TAG_DECODER_CONFIG) {
                return extractAscFromDecoderConfig(payload, descriptor)
            }
            if (descriptor.bodyEnd <= cursor) break
            cursor = descriptor.bodyEnd
        }
        throw missingAsc("esds 里没有 DecoderConfigDescriptor")
    }

    private fun extractAscFromDecoderConfig(payload: ByteArray, descriptor: Descriptor): ByteArray {
        // DecoderConfigDescriptor：objectTypeIndication(1) + streamType(1)
        //   + bufferSizeDB(3) + maxBitrate(4) + avgBitrate(4) = 13 字节
        val childrenStart = descriptor.bodyStart + 13
        if (childrenStart > payload.size) {
            throw missingAsc("DecoderConfigDescriptor 过短")
        }
        var cursor = childrenStart
        while (cursor < descriptor.bodyEnd) {
            val child = readDescriptor(payload, cursor) ?: break
            if (child.tag == TAG_DECODER_SPECIFIC_INFO) {
                if (child.bodyEnd <= child.bodyStart) {
                    throw missingAsc("DecoderSpecificInfo 长度为 0")
                }
                return payload.copyOfRange(child.bodyStart, child.bodyEnd)
            }
            if (child.bodyEnd <= cursor) break
            cursor = child.bodyEnd
        }
        throw missingAsc("esds 里没有 DecoderSpecificInfo（拿不到 csd-0）")
    }

    /**
     * 解析 ASConfig 本体。
     *
     * 位布局（前 2 字节即可覆盖 AAC-LC）：
     * ```
     * byte0: [5 位 audioObjectType][3 位采样率索引高位]
     * byte1: [1 位采样率索引低位][4 位 channelConfiguration][3 位剩余]
     * ```
     * 注意 objectType 为 31（逃逸值）时还要再读 6 位，这里显式处理，
     * 免得把 HE-AAC 的 ASC 当成 AAC-LC 去配解码器。
     */
    fun parseAsc(bytes: ByteArray): AudioSpecificConfig {
        if (bytes.isEmpty()) throw missingAsc("ASC 为空")
        val bitReader = BitCursor(bytes)
        var objectType = bitReader.read(5)
        if (objectType == 31) {
            objectType = 32 + bitReader.read(6)
        }
        val freqIndex = bitReader.read(4)
        val sampleRate = if (freqIndex == 0x0F) {
            bitReader.read(24)
        } else {
            SAMPLE_RATES.getOrNull(freqIndex) ?: 0
        }
        val channelConfig = bitReader.read(4)
        if (sampleRate <= 0) {
            throw appError(
                ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                "音频采样率非法（ASC 解析结果 ${sampleRate}Hz）",
                "asc=${bytes.toHex()} freqIndex=$freqIndex",
            )
        }
        return AudioSpecificConfig(
            objectType = objectType,
            sampleRate = sampleRate,
            // channelConfiguration 0 表示「由 Program Config Element 定义」，本工程不做 PCE 解析，
            // 先按 2 声道兜底；真正声道数以解码器输出格式为准（见 AacDecoder）。
            channelCount = if (channelConfig == 0) 2 else channelConfig,
            bytes = bytes,
        )
    }

    private class Descriptor(val tag: Int, val bodyStart: Int, val bodyEnd: Int)

    /** 读一个描述符头（tag + base-128 变长长度），长度越界时返回 null 由调用方停止。 */
    private fun readDescriptor(payload: ByteArray, at: Int): Descriptor? {
        if (at + 2 > payload.size) return null
        val tag = BoxReader.u8(payload, at)
        var cursor = at + 1
        var length = 0
        var guard = 0
        while (cursor < payload.size) {
            val b = BoxReader.u8(payload, cursor)
            cursor += 1
            length = (length shl 7) or (b and 0x7F)
            if (b and 0x80 == 0) break
            guard += 1
            // base-128 变长最多 4 字节；再多说明这不是描述符，是解码错了位置。
            if (guard > 3) return null
        }
        if (length <= 0) return null
        val bodyStart = cursor
        val bodyEnd = bodyStart + length
        if (bodyEnd > payload.size) return null
        return Descriptor(tag, bodyStart, bodyEnd)
    }

    /** 极简高位优先位读取器，只服务 ASC 开头这几个字段。 */
    private class BitCursor(private val bytes: ByteArray) {
        private var bitPos = 0

        fun read(bits: Int): Int {
            var value = 0
            for (i in 0 until bits) {
                val byteIndex = bitPos ushr 3
                if (byteIndex >= bytes.size) return value
                val bit = (BoxReader.u8(bytes, byteIndex) ushr (7 - (bitPos and 7))) and 1
                value = (value shl 1) or bit
                bitPos += 1
            }
            return value
        }
    }

    private fun missingAsc(detail: String) = appError(
        ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
        "音频格式不受支持：无法读取 AAC 解码配置",
        detail,
    )
}
