package com.bilimind.data.media.audio

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.error.appError
import java.io.File
import java.io.RandomAccessFile

/**
 * 16bit PCM 的 WAV 读写。
 *
 * ## 为什么自己写 header 而不是用 `AudioTrack` / `MediaMuxer`
 * 目标产物要交给两个消费者：本机 SenseVoice（直接吃 float[]，不读 WAV）
 * 和云端 DeepSeek ASR（**只接受 16bit PCM WAV 或 Ogg Opus**，8MiB / 120s 限制）。
 * WAV 是这两个里唯一既标准又不引入编码器的选择，而它的头只有 44 字节，
 * 自己写比引库可控得多——尤其是必须支持「流式写、最后回填大小」。
 *
 * ## 为什么不把 PCM 全攒在内存里再写
 * 一段 40 分钟的音频在 16kHz mono 16bit 下是 **76.8 MB**。攒在 byte[] 里
 * 在 8GB 中端机上就是一次可感知的 GC 压力，且中途 OOM 会丢掉已解出的全部数据。
 * 所以先写占位头，边解边 [append]，最后 [finish] 回填两个长度字段。
 */
object WavWriter {

    /** 标准 44 字节头：RIFF(12) + fmt(24) + data(8)。 */
    const val HEADER_SIZE = 44L

    private const val BITS_PER_SAMPLE = 16
    private const val PCM_FORMAT = 1
    private const val FMT_CHUNK_SIZE = 16

    /**
     * 创建 WAV 文件并写入占位头。
     *
     * 返回的 [WavSink] 必须调用 [WavSink.finish]（`use{}` 里由 [WavSink.close] 兜底），
     * 否则头里的 data 长度是 0，多数播放器会认为文件空。
     */
    fun open(file: File, sampleRate: Int, channelCount: Int): WavSink {
        require(sampleRate > 0) { "sampleRate 必须为正，实为 $sampleRate" }
        require(channelCount > 0) { "channelCount 必须为正，实为 $channelCount" }
        file.parentFile?.mkdirs()
        val raf = RandomAccessFile(file, "rw")
        raf.setLength(0L)
        // 先写一个 data 长度为 0 的头占位。用 0 而不是先算预估值：
        // 预估值若偏大（解码出的样本比预期少），文件尾会多出一段无意义的静音，
        // 而多出的静音会被 ASR 当成「说话人停顿」，比长度字段不准更容易误导。
        raf.write(buildHeader(sampleRate, channelCount, dataBytes = 0L))
        return WavSink(raf, sampleRate, channelCount)
    }

    /** 一次性写整个 WAV（单测与短片段用）。 */
    fun write(file: File, pcm: ShortArray, sampleRate: Int, channelCount: Int) {
        open(file, sampleRate, channelCount).use { sink ->
            sink.append(pcm)
        }
    }

    /** 构造 44 字节标准头。分包大小、字节率都按 [pcm] 的实际形态算。 */
    internal fun buildHeader(sampleRate: Int, channelCount: Int, dataBytes: Long): ByteArray {
        val blockAlign = channelCount * (BITS_PER_SAMPLE / 8)
        val byteRate = sampleRate * blockAlign
        // RIFF 的 size 是「文件总长 - 8」，且它自己是 u32：超过 4GiB 会溢出。
        // 本工程的产物上限（40 分钟 16k mono = 76.8MB）离这个界限很远，
        // 但显式截断到 u32 边界，避免真遇到超长输入时写出负数长度。
        val riffSize = (HEADER_SIZE - 8L + dataBytes).coerceIn(0L, 0xFFFFFFFFL)
        val dataSize = dataBytes.coerceIn(0L, 0xFFFFFFFFL)

        val out = ByteArray(HEADER_SIZE.toInt())
        var p = 0

        fun ascii(s: String) {
            for (c in s) out[p++] = c.code.toByte()
        }
        // RIFF/WAV 规范：头部所有整数字段一律**小端**（与 PCM 采样字节序一致）。
        // 曾误写成大端：读写自洽但外部（云端 ASR、标准播放器、`:data:asr` 的
        // WavPcm 解析）会读出颠倒的 sampleRate/chunkSize 而直接拒绝。
        fun u32(v: Long) {
            out[p++] = (v and 0xFF).toByte()
            out[p++] = ((v ushr 8) and 0xFF).toByte()
            out[p++] = ((v ushr 16) and 0xFF).toByte()
            out[p++] = ((v ushr 24) and 0xFF).toByte()
        }
        fun u16(v: Int) {
            out[p++] = (v and 0xFF).toByte()
            out[p++] = ((v ushr 8) and 0xFF).toByte()
        }

        ascii("RIFF")
        u32(riffSize)
        ascii("WAVE")
        ascii("fmt ")
        u32(FMT_CHUNK_SIZE.toLong())   // PCM 的 fmt 块固定 16 字节
        u16(PCM_FORMAT)                // 1 = 无压缩 PCM
        u16(channelCount)
        u32(sampleRate.toLong())
        u32(byteRate.toLong())         // 每秒字节数 = 采样率 × 块对齐
        u16(blockAlign)                // 每帧字节数
        u16(BITS_PER_SAMPLE)
        ascii("data")
        u32(dataSize)
        return out
    }

    /**
     * 解析 WAV 头。
     *
     * 不用 `AudioSystem` / `MediaMetadataRetriever`：前者是 desktop JVM 的，
     * 后者对纯 WAV 反而依赖 ROM 实现（有 ROM 直接返回 -1）。
     * 这里真按 RIFF 块遍历——不是所有 WAV 都是 44 字节头，
     * 带 `LIST`/`fact`/`JUNK` 块的文件很常见（尤其从别的工具转出来的）。
     */
    fun readHeader(file: File): WavHeader {
        if (file.length() < 12L) {
            throw appError(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, "文件过小，不是有效的 WAV", "len=${file.length()}")
        }
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(minOf(12L, raf.length()).toInt())
            raf.readFully(head)
            if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(head, 8, 4, Charsets.US_ASCII) != "WAVE"
            ) {
                throw appError(
                    ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    "文件不是 WAV 格式",
                    "magic=${String(head, 0, 4, Charsets.US_ASCII)}",
                )
            }
            var sampleRate = 0
            var channels = 0
            var bits = 0
            var dataOffset = -1L
            var dataBytes = 0L
            var cursor = 12L
            val fileLength = raf.length()
            while (cursor + 8 <= fileLength) {
                raf.seek(cursor)
                val chunkHead = ByteArray(8)
                raf.readFully(chunkHead)
                val id = String(chunkHead, 0, 4, Charsets.US_ASCII)
                val chunkSize = readU32(chunkHead, 4)
                val bodyStart = cursor + 8
                when (id) {
                    "fmt " -> {
                        val body = ByteArray(minOf(chunkSize, 64L).toInt())
                        raf.seek(bodyStart)
                        raf.readFully(body)
                        // fmt 块最小 16 字节；WAVE_FORMAT_EXTENSIBLE(0xFFFE) 会到 40 字节，
                        // 但前 16 字节的布局完全一致，所以只读前 16 字节是安全的。
                        channels = readU16(body, 2)
                        sampleRate = readU32(body, 4).toInt()
                        bits = readU16(body, 14)
                    }
                    "data" -> {
                        dataOffset = bodyStart
                        // chunkSize 声明可能大于实际（文件被截断/边写边读），
                        // 取「声明值」和「文件剩余」中较小者，否则算出的时长会偏大。
                        dataBytes = minOf(chunkSize, fileLength - bodyStart).coerceAtLeast(0L)
                    }
                }
                // chunk 是偶数字节对齐：奇数长度后面有 1 个填充字节。
                cursor = bodyStart + chunkSize + (chunkSize and 1L)
            }
            if (dataOffset < 0L) {
                throw appError(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, "WAV 缺少 data 块", "file=${file.name}")
            }
            if (sampleRate <= 0 || channels <= 0 || bits <= 0) {
                throw appError(
                    ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    "WAV 的 fmt 块损坏",
                    "rate=$sampleRate ch=$channels bits=$bits",
                )
            }
            return WavHeader(
                sampleRate = sampleRate,
                channelCount = channels,
                bitsPerSample = bits,
                dataOffset = dataOffset,
                dataBytes = dataBytes,
            )
        }
    }

    /**
     * 分块读 WAV 的 PCM 数据，每块回调一次。
     *
     * 为什么必须分块：`split()` 要处理的是我们**自己刚写出来的** 16kHz mono WAV，
     * 40 分钟 = 76.8MB。整读进 `ShortArray` 在 8GB 中端机上是明显的 GC 压力，
     * 而切段只需要一遍顺序扫描 + 一遍按段复制，天然适合流式。
     *
     * @param blockFrames 每块多少**采样帧**（不是样本；单声道下两者相同）
     */
    fun forEachPcmBlock(
        file: File,
        header: WavHeader,
        blockFrames: Int,
        onBlock: (ShortArray, Int) -> Unit,
    ) {
        require(blockFrames > 0) { "blockFrames 必须为正，实为 $blockFrames" }
        val bytesPerFrame = header.channelCount * (header.bitsPerSample / 8)
        if (bytesPerFrame <= 0) return
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(header.dataOffset)
            val buffer = ByteArray(maxOf(bytesPerFrame, blockFrames * bytesPerFrame))
            var remaining = header.dataBytes
            while (remaining >= bytesPerFrame) {
                val want = minOf(remaining, buffer.size.toLong()).toInt()
                // 必须按「整帧」对齐读，否则块边界会切在半个样本中间，左右声道互换。
                val alignedWant = (want / bytesPerFrame) * bytesPerFrame
                if (alignedWant <= 0) break
                val read = raf.read(buffer, 0, alignedWant)
                if (read <= 0) break
                val alignedRead = (read / bytesPerFrame) * bytesPerFrame
                val sampleCount = alignedRead / 2
                val samples = ShortArray(sampleCount)
                var s = 0
                var b = 0
                while (s < sampleCount && b + 1 < read) {
                    // WAV 是小端 16bit：低字节在前。
                    samples[s] = ((buffer[b].toInt() and 0xFF) or (buffer[b + 1].toInt() shl 8)).toShort()
                    s += 1
                    b += 2
                }
                onBlock(samples, sampleCount / header.channelCount)
                remaining -= alignedRead
                if (alignedRead < alignedWant) break
            }
        }
    }

    /** 从 WAV 里按段复制出一段单声道/多声道 PCM（切段写文件用）。 */
    fun readRange(file: File, header: WavHeader, startFrame: Long, frameCount: Int): ShortArray {
        if (frameCount <= 0) return ShortArray(0)
        val bytesPerFrame = header.channelCount * (header.bitsPerSample / 8)
        if (bytesPerFrame <= 0) return ShortArray(0)
        val byteOffset = header.dataOffset + startFrame * bytesPerFrame
        val byteCount = minOf(frameCount.toLong() * bytesPerFrame, header.dataOffset + header.dataBytes - byteOffset)
        if (byteCount <= 0L) return ShortArray(0)
        val sampleCount = (byteCount / 2).toInt()
        val out = ShortArray(sampleCount)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(byteOffset)
            val buffer = ByteArray(byteCount.toInt())
            var read = 0
            while (read < buffer.size) {
                val n = raf.read(buffer, read, buffer.size - read)
                if (n <= 0) break
                read += n
            }
            var s = 0
            var b = 0
            while (s < sampleCount && b + 1 < read) {
                out[s] = ((buffer[b].toInt() and 0xFF) or (buffer[b + 1].toInt() shl 8)).toShort()
                s += 1
                b += 2
            }
            return if (s == sampleCount) out else out.copyOf(s)
        }
    }

    /** 读整个 WAV 的 PCM 数据（16bit）。短音频与单测用；长音频请用 [forEachPcmBlock]。 */
    fun readPcm(file: File): Pair<WavHeader, ShortArray> {
        val header = readHeader(file)
        if (header.bitsPerSample != BITS_PER_SAMPLE) {
            throw appError(
                ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                "只支持 16bit PCM 的 WAV",
                "bits=${header.bitsPerSample}",
            )
        }
        val frames = (header.dataBytes / (header.channelCount * 2)).toInt()
        val samples = ShortArray(frames * header.channelCount)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(header.dataOffset)
            val buffer = ByteArray(BUFFER_BYTES)
            var written = 0
            var remaining = header.dataBytes
            while (remaining > 0) {
                val want = minOf(remaining, buffer.size.toLong()).toInt()
                val read = raf.read(buffer, 0, want)
                if (read <= 0) break
                var i = 0
                while (i + 1 < read && written < samples.size) {
                    // WAV 是小端 16bit：低字节在前。
                    samples[written] = ((buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)).toShort()
                    written += 1
                    i += 2
                }
                remaining -= read
            }
            if (written < samples.size) return header to samples.copyOf(written)
        }
        return header to samples
    }

    private const val BUFFER_BYTES = 64 * 1024

    private fun readU16(b: ByteArray, pos: Int): Int =
        (b[pos].toInt() and 0xFF) or ((b[pos + 1].toInt() and 0xFF) shl 8)

    private fun readU32(b: ByteArray, pos: Int): Long =
        (b[pos].toLong() and 0xFF) or
            ((b[pos + 1].toLong() and 0xFF) shl 8) or
            ((b[pos + 2].toLong() and 0xFF) shl 16) or
            ((b[pos + 3].toLong() and 0xFF) shl 24)

    /** 流式写入器。线程不安全：一个实例只在一个协程里用。 */
    class WavSink internal constructor(
        private val raf: RandomAccessFile,
        private val sampleRate: Int,
        private val channelCount: Int,
    ) : AutoCloseable {

        private var dataBytes = 0L
        private var closed = false

        val bytesWritten: Long get() = dataBytes

        /** 已写入的毫秒数，用于切段时判断是否到了目标时长。 */
        val durationMs: Long
            get() {
                val bytesPerSecond = sampleRate.toLong() * channelCount * 2
                return if (bytesPerSecond <= 0L) 0L else dataBytes * 1000L / bytesPerSecond
            }

        /** 追加交错 16bit PCM。小端输出。 */
        fun append(pcm: ShortArray) {
            check(!closed) { "WavSink 已关闭，不能再写" }
            if (pcm.isEmpty()) return
            val bytes = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                val v = pcm[i].toInt()
                bytes[i * 2] = (v and 0xFF).toByte()
                bytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            raf.write(bytes)
            dataBytes += bytes.size
        }

        /**
         * 回填 header 里的两个长度字段并关闭。
         * 幂等：重复调用不重复回填（`use{}` 与显式调用可能同时出现）。
         */
        fun finish() {
            if (closed) return
            closed = true
            raf.seek(0L)
            raf.write(buildHeader(sampleRate, channelCount, dataBytes))
            raf.seek(HEADER_SIZE + dataBytes) // 把写指针挪到数据末尾，截断时才是正确长度
            raf.setLength(HEADER_SIZE + dataBytes)
            raf.close()
        }

        override fun close() {
            finish()
        }
    }
}
