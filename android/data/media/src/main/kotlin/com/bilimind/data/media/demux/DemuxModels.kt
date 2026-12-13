package com.bilimind.data.media.demux

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * 一个 AAC 裸帧在源文件中的位置与时长。
 *
 * 为什么要把 `offset/size` 和 `durationTs/ptsTs` 分开记：
 * - `offset/size` 是「去文件里读哪几个字节」——给解码器喂数据用；
 * - `durationTs/ptsTs` 是「这一帧在时间轴上占哪一段」——按 [DemuxResult.timescale]
 *   换算成毫秒后即得到绝对时间，用于对齐切段边界与外部工具的计算结果。
 *
 * 单位统一是「timescale tick」，不是毫秒，也不是微秒。B 站音频轨
 * timescale == 采样率（48000），所以 1024 tick 就是一帧 AAC 的时长。
 */
data class AacFrame(
    val offset: Long,
    val size: Int,
    val durationTs: Long,
    val ptsTs: Long,
)

/**
 * demux 结果。[asc] 是 AAC 的 AudioSpecificConfig（2~5 字节），
 * 直接作为 MediaCodec 的 `csd-0`。
 *
 * [timescale] 没有出现在最初的接口草案里，但解码器把手上的 tick 换算成
 * MediaCodec 需要的微秒 presentationTimeUs 必须用到它，所以留在这里而不是
 * 让调用方另外再解析一遍 mdhd。
 */
data class DemuxResult(
    val asc: ByteArray,
    val sampleRate: Int,
    val channelCount: Int,
    val frames: List<AacFrame>,
    val durationMs: Long,
    val timescale: Int,
) {
    /**
     * 手写 equals：data class 默认对 ByteArray 字段做**引用**比较，
     * 单测里 `assertEquals(expected, actual)` 会因为两个内容相同的数组判不等，
     * 这种假失败非常难查。
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DemuxResult) return false
        return asc.contentEquals(other.asc) &&
            sampleRate == other.sampleRate &&
            channelCount == other.channelCount &&
            frames == other.frames &&
            durationMs == other.durationMs &&
            timescale == other.timescale
    }

    override fun hashCode(): Int {
        var result = asc.contentHashCode()
        result = 31 * result + sampleRate
        result = 31 * result + channelCount
        result = 31 * result + frames.hashCode()
        result = 31 * result + durationMs.hashCode()
        result = 31 * result + timescale
        return result
    }

    override fun toString(): String =
        "DemuxResult(asc=${asc.size}B, sampleRate=$sampleRate, channels=$channelCount, " +
            "frames=${frames.size}, durationMs=$durationMs, timescale=$timescale)"
}

/**
 * 可随机读取的字节源。
 *
 * 为什么抽出这层接口，而不是让 [Mp4Demuxer] 直接拿 `RandomAccessFile`：
 * box 解析是纯字节算术，把它和文件 IO 解耦后，单测可以喂一个手写的
 * `ByteArraySource`（见 Mp4DemuxerTest 里的合成 fMP4），
 * 不需要真机、不需要样本文件、也不需要 Robolectric。
 *
 * 实现**不要求**线程安全：一个实例只在一个线程里用。
 */
interface ByteSource {
    /** 源的总字节数。 */
    val size: Long

    /**
     * 从 [offset] 起读 [length] 字节。越界时返回**较短的数组**（可能是空数组），
     * 而不是抛异常——box 解析遇到文件截断属于预期内的坏输入，由调用方判定。
     */
    fun readAt(offset: Long, length: Int): ByteArray
}

/** 文件字节源。用 `RandomAccessFile` 而非 `Files.readAllBytes`：音频动辄几百 MB。 */
class FileByteSource(file: File) : ByteSource, Closeable {

    private val raf = RandomAccessFile(file, "r")

    override val size: Long = raf.length()

    override fun readAt(offset: Long, length: Int): ByteArray {
        if (length <= 0 || offset < 0L || offset >= size) return ByteArray(0)
        val want = minOf(length.toLong(), size - offset).toInt()
        val buffer = ByteArray(want)
        raf.seek(offset)
        var read = 0
        while (read < want) {
            // RandomAccessFile.read 可能短读（NFS / 分块存储上确实遇到过），
            // 所以循环到读满或 EOF，不能一次 read 就当成功。
            val n = raf.read(buffer, read, want - read)
            if (n <= 0) break
            read += n
        }
        return if (read == want) buffer else buffer.copyOf(read)
    }

    override fun close() {
        raf.close()
    }
}

/** 内存字节源。单测与「已经把整个 moof 读进内存」的场景用。 */
class ByteArraySource(private val bytes: ByteArray) : ByteSource {

    override val size: Long get() = bytes.size.toLong()

    override fun readAt(offset: Long, length: Int): ByteArray {
        if (length <= 0 || offset < 0L || offset >= bytes.size) return ByteArray(0)
        val start = offset.toInt()
        val end = minOf(start + length, bytes.size)
        return bytes.copyOfRange(start, end)
    }
}
