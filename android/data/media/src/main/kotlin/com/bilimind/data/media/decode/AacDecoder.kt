package com.bilimind.data.media.decode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.error.appError
import com.bilimind.core.common.log.AppLogger
import com.bilimind.data.media.demux.DemuxResult
import com.bilimind.data.media.demux.FileByteSource
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * 用系统 [MediaCodec] 把 AAC 裸帧解成 16bit PCM。
 *
 * ## 为什么不用 MediaExtractor，而是自己喂帧
 * 解复用已经由 [com.bilimind.data.media.demux.Mp4Demuxer] 完成，手上已经有
 * 每帧的 `(offset, size, pts)`。走 `MediaExtractor` 等于把「fMP4 能否被系统解复用」
 * 这个高风险假设又请回来一次——而这正是本模块存在的理由。
 * 自己喂帧还有两个副作用好处：可以精确控制喂多少、可以按 `pts` 打真实时间戳、
 * 中途取消时能干净地停。
 *
 * ## 为什么用异步回调（setCallback）而不是轮询 dequeue
 * 轮询版本要在同一个线程里同时做「等输入缓冲空位」和「等输出数据」，
 * 一旦顺序写错就会互相等待（典型症状：解码到某个长度后永久卡住，日志停在某帧）。
 * 回调版本把「有输入空位」和「有输出数据」变成两个独立事件，天然不会互锁；
 * 代价是必须自己处理线程（见下）。
 *
 * ## 线程模型（这里有个容易踩的坑）
 * `setCallback(cb)` 单参版本会把回调派发到**当前线程的 Looper，没有 Looper 就用主线程**。
 * 解码是在 `Dispatchers.IO` 的线程池线程上发起的，那些线程没有 Looper，
 * 于是回调会全部落到主线程 —— 读文件 + 阻塞排队就发生在 UI 线程上，
 * 表现为解码时界面掉帧甚至 ANR。所以这里显式 `setCallback(cb, handler)`
 * 并自建 [HandlerThread]。
 *
 * 数据通路：codec 线程负责读文件喂帧、把 PCM 塞进有界队列（满了就等，形成背压），
 * 调用方协程从队列取 PCM。两条线程各自阻塞，不会互相等死。
 */
class AacDecoder(
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
) {

    /**
     * 解码整条音轨，每解出一块 PCM 就回调一次 [onPcm]。
     *
     * 采用「回调」而不是 `Flow`：调用方（[com.bilimind.data.media.extract.AudioExtractorImpl]）
     * 要把它「边解边重采样边写文件」，用回调最直白；用 Flow 也拿不到额外好处，
     * 反而要多包一层 `flowOn`。
     *
     * 协程取消时：立即停止喂帧、释放 codec、退出 HandlerThread，
     * 不会留下一直阻塞在队列上的后台线程。
     */
    suspend fun decode(
        file: File,
        demux: DemuxResult,
        onProgress: (fedFrames: Int, totalFrames: Int) -> Unit = { _, _ -> },
        onPcm: suspend (PcmChunk) -> Unit,
    ) = withContext(dispatchers.io) {
        if (demux.frames.isEmpty()) {
            throw appError(
                ErrorCode.AUDIO_EXTRACT_FAILED,
                "没有可解码的音频帧",
                "frames=0",
            )
        }

        val queue = LinkedBlockingQueue<PcmSinkEvent>(QUEUE_CAPACITY)
        val source = FileByteSource(file)
        val workerThread = HandlerThread("bilimind-aac-decode").apply { start() }
        val handler = Handler(workerThread.looper)
        // abort 是给 codec 线程的逃生阀：调用方异常退出时把队列丢给一个没人消费的状态，
        // 若没有这个标志，codec 线程会永久阻塞在 queue.put 上，HandlerThread 永远不退出。
        val aborted = java.util.concurrent.atomic.AtomicBoolean(false)

        var codec: MediaCodec? = null
        try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                demux.sampleRate,
                demux.channelCount,
            ).apply {
                // AAC-LC 之外（HE-AAC / HE-AACv2）本工程不做支持：B 站音频流是
                // mp4a.40.2 = AAC-LC。显式指定 profile 是为了避免某些 OEM 解码器
                // 按 ASC 自动推断失败时退回「猜」。
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                )
                // csd-0 缺了 configure 会直接抛参数错误，它的权威来源是 demux 出的 ASC。
                setByteBuffer(CSD_0, ByteBuffer.wrap(demux.asc))
            }

            val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec = created
            val callback = DecoderCallback(
                codec = created,
                file = source,
                demux = demux,
                queue = queue,
                aborted = aborted,
                onProgress = onProgress,
            )
            // 必须先 setCallback 再 configure（异步模式的硬性要求），顺序反了会退化成同步模式。
            created.setCallback(callback, handler)
            created.configure(format, null, /* crypto = */ null, /* flags = */ 0)
            created.start()

            while (true) {
                val event = poll(queue, aborted)
                when (event) {
                    is PcmSinkEvent.Pcm -> onPcm(event.chunk)
                    is PcmSinkEvent.Failed -> throw appError(
                        ErrorCode.AUDIO_EXTRACT_FAILED,
                        "音频解码失败",
                        event.detail ?: event.message,
                    )
                    is PcmSinkEvent.Finished -> break
                    null -> break
                }
            }
        } catch (e: java.nio.BufferOverflowException) {
            // 极个别设备给回来的输入缓冲比声明的小；明确报错而不是让索引错位。
            throw appError(
                ErrorCode.AUDIO_EXTRACT_FAILED,
                "音频解码失败：设备解码器缓冲异常",
                e.message,
                retryable = false,
                cause = e,
            )
        } finally {
            aborted.set(true)
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            workerThread.quitSafely()
            runCatching { source.close() }
            queue.clear()
        }
    }

    /**
     * 取下一个事件，带取消感知。
     *
     * 用 `poll(timeout)` 循环而不是 `take()`：`take()` 不可中断，
     * 协程被取消时如果队列里再没有任何事件，就会一直等到解码器结束才响应取消
     * ——用户点了「取消」却要等几十秒，这是很典型的取消失效 bug。
     */
    private suspend fun poll(
        queue: LinkedBlockingQueue<PcmSinkEvent>,
        aborted: java.util.concurrent.atomic.AtomicBoolean,
    ): PcmSinkEvent? {
        val context = currentCoroutineContext()
        var lastEventAtNanos = System.nanoTime()
        while (true) {
            if (!context.isActive) return null
            val event = queue.poll(POLL_SLICE_MS, TimeUnit.MILLISECONDS)
            if (event != null) return event
            if (aborted.get()) return null
            val waitedMs = (System.nanoTime() - lastEventAtNanos) / 1_000_000L
            if (waitedMs >= STALL_TIMEOUT_MS) {
                // 解码器不再吐任何 PCM/结束/错误事件，也没有被取消：
                // 与其无限等待，不如以可读中文错误返回，上层可重试或提示用户。
                throw appError(
                    ErrorCode.AUDIO_EXTRACT_FAILED,
                    "音频解码超时，请稍后重试",
                    "stalled=${waitedMs}ms",
                )
            }
        }
    }

    /**
     * codec 异步回调。
     *
     * 所有方法都在 [workerThread] 的 Looper 上被调用，因此内部状态
     * （[frameIndex] / [feedEos]）不需要加锁。
     */
    private class DecoderCallback(
        private val codec: MediaCodec,
        private val file: FileByteSource,
        private val demux: DemuxResult,
        private val queue: LinkedBlockingQueue<PcmSinkEvent>,
        private val aborted: java.util.concurrent.atomic.AtomicBoolean,
        private val onProgress: (fedFrames: Int, totalFrames: Int) -> Unit,
    ) : MediaCodec.Callback() {

        private var frameIndex = 0
        private var feedEos = false
        private var finished = false

        /** 输出格式可能在流中途变化（SBR 会翻倍采样率），所以跟着回调更新而不是写死。 */
        private var outputSampleRate = demux.sampleRate
        private var outputChannels = demux.channelCount

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            if (finished || aborted.get()) return
            try {
                val buffer = codec.getInputBuffer(index) ?: return
                if (feedEos || frameIndex >= demux.frames.size) {
                    // 最后一帧之后必须先送一个空 buffer + EOS 标志，解码器才会吐出
                    // 尾部还压在内部缓冲里的 PCM，并回一个 EOS 输出。
                    buffer.clear()
                    codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    feedEos = false
                    finished = true
                    return
                }
                val frame = demux.frames[frameIndex]
                val data = file.readAt(frame.offset, frame.size)
                if (data.isEmpty()) {
                    // 文件被截断：宁可当作结束，也不要让解码器读到垃圾数据后吐噪声。
                    AppLogger.w(TAG, "第 $frameIndex 帧读取为空（offset=${frame.offset}）")
                    buffer.clear()
                    codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    finished = true
                    return
                }
                buffer.clear()
                buffer.put(data)
                codec.queueInputBuffer(
                    index,
                    0,
                    data.size,
                    toMicros(frame.ptsTs, demux.timescale),
                    0,
                )
                frameIndex += 1
                // 进度在 codec 线程回调；订阅方（管线）只做线程安全的 trySend。
                runCatching { onProgress(frameIndex, demux.frames.size) }
                if (frameIndex >= demux.frames.size) feedEos = true
            } catch (e: IllegalStateException) {
                post(PcmSinkEvent.Failed("输入缓冲入队失败", e.message))
            } catch (e: IllegalArgumentException) {
                post(PcmSinkEvent.Failed("输入缓冲参数非法", e.message))
            }
        }

        override fun onOutputBufferAvailable(
            codec: MediaCodec,
            index: Int,
            info: MediaCodec.BufferInfo,
        ) {
            try {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    // getOutputBuffer 返回的 buffer 虽已按 info 设过 position/limit，
                    // 但个别厂商实现只设 position 不设 limit，显式设一遍最稳。
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val shorts = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                    // size 可能是奇数（理论上不该有，但没有规范的实现不能假设），
                    // 截掉末尾半字节，否则 asShortBuffer.get 会抛 BufferUnderflow。
                    val sampleCount = shorts.remaining()
                    if (sampleCount > 0) {
                        val samples = ShortArray(sampleCount)
                        shorts.get(samples)
                        post(
                            PcmSinkEvent.Pcm(
                                PcmChunk(
                                    samples = samples,
                                    sampleRate = outputSampleRate,
                                    channelCount = outputChannels,
                                ),
                            ),
                        )
                    }
                }
                codec.releaseOutputBuffer(index, /* render = */ false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    post(PcmSinkEvent.Finished)
                }
            } catch (e: IllegalStateException) {
                post(PcmSinkEvent.Failed("输出缓冲读取失败", e.message))
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            // 真实输出格式与输入不一定相同：HE-AAC 的 SBR 会让采样率翻倍，
            // 少数解码器也会把单声道报成双声道。以回调为准，别用配置值硬算。
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                if (rate > 0) outputSampleRate = rate
            }
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (channels > 0) outputChannels = channels
            }
            AppLogger.i(TAG, "解码器输出格式：${outputSampleRate}Hz / ${outputChannels}ch")
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            post(PcmSinkEvent.Failed("解码器内部错误", e.diagnosticInfo ?: e.message))
        }

        /**
         * 非阻塞入队 + 超时轮询。
         *
         * 不用 `queue.put()`：一旦调用方已经放弃消费（异常、取消），
         * put 会永久阻塞 codec 线程，HandlerThread 再也退不出去，
         * 而 `codec.release()` 又可能等这个 Looper，最后卡死在 finally 里。
         */
        private fun post(event: PcmSinkEvent) {
            while (!aborted.get()) {
                if (queue.offer(event, POST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return
            }
        }

        private fun toMicros(ticks: Long, timescale: Int): Long =
            if (timescale <= 0) 0L else ticks * 1_000_000L / timescale
    }

    private companion object {
        const val TAG = "AacDecoder"

        /** MediaFormat 里 AAC 解码配置的键名。 */
        const val CSD_0 = "csd-0"

        /**
         * 队列容量。按一块 PCM 约 4~16KB 计，64 块 ≈ 1MB 以内，
         * 足够吸收「解码比写盘快」的瞬时抖动，又不会把内存顶起来。
         */
        const val QUEUE_CAPACITY = 64

        /** 取事件时单次等待上限，决定取消响应的最大延迟。 */
        const val POLL_SLICE_MS = 50L

        /** codec 线程入队单次等待上限，同样只为让 abort 能及时生效。 */
        const val POST_TIMEOUT_MS = 100L

        /** 解码器无任何事件输出的最大容忍时间，超过即判定为卡死。 */
        const val STALL_TIMEOUT_MS = 120_000L
    }
}

/** 解码线程 → 调用方协程的事件。 */
internal sealed interface PcmSinkEvent {
    data class Pcm(val chunk: PcmChunk) : PcmSinkEvent
    data class Failed(val message: String, val detail: String?) : PcmSinkEvent
    data object Finished : PcmSinkEvent
}
