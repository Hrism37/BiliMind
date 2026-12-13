package com.bilimind.data.download

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.ChunkState
import com.bilimind.core.common.model.DownloadSpec
import com.bilimind.core.common.repo.DownloadRepository
import com.bilimind.core.common.result.AppResult
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** 分块临时文件后缀。合并（改名）之后这个文件就不存在了。 */
internal const val PART_SUFFIX = ".part"

/**
 * 逐块断点续传记录的伴生文件后缀。
 *
 * 与 [PART_SUFFIX] 放在同一目录：两者生命周期完全一致（下完一起删、取消一起删），
 * 分开目录会制造「.part 还在但进度记录丢了」这种半残状态。
 */
internal const val CHUNK_PROGRESS_SUFFIX = ".part.chunks"

/**
 * 一次下载的最终结局。
 *
 * 刻意**不**复用 `DownloadState`：`DownloadState` 描述的是「库里的任务处于什么状态」，
 * 而这里的 [ABORTED] 表示「任务行已经被删了，引擎静默收工」，它在 `DownloadState` 里
 * 没有对应值（真实枚举只有 WAITING/DOWNLOADING/PAUSED/MERGING/COMPLETED/FAILED），
 * 硬塞进去会逼着持久层接受一个不存在的状态。
 */
enum class DownloadOutcome {
    COMPLETED,
    PAUSED,

    /** 任务已从库里消失（被用户删除/取消，取消的实现是删行）。不回写任何状态，直接停。 */
    ABORTED,
}

/**
 * 暂停 / 中止信号。
 *
 * 为什么用「共享标志 + 每个读循环自己检查」而不是纯协程取消：
 *
 * - 纯 `Job.cancel()` 对**阻塞中的 `InputStream.read()`** 不生效，协程要等读到下一个字节
 *   或等满 60 秒读超时才响应。用户点「暂停」后要等半分钟才停，体感是卡死。
 * - 反过来只靠标志也不行：引擎关闭 / 用户删除任务时协程必须真的退出。
 *
 * 所以两者都留：标志负责「优雅暂停」（读完当前缓冲区就停，已写字节全部保留），
 * 协程取消负责「立刻收工」。读循环每 64 KiB 检查一次，暂停延迟上限就是一次缓冲区读取。
 */
class PauseToken {

    @Volatile
    private var pauseRequested: Boolean = false

    @Volatile
    private var abortRequested: Boolean = false

    fun pause() {
        pauseRequested = true
    }

    /** 中止：不再往下写任何字节，且**不记录进度**（任务都没了）。 */
    fun abort() {
        abortRequested = true
    }

    val isPaused: Boolean get() = pauseRequested

    val isAborted: Boolean get() = abortRequested

    val shouldStop: Boolean get() = pauseRequested || abortRequested
}

/**
 * 分块并发下载器。
 *
 * ## 文件布局：单 `.part` + 绝对偏移并发写
 *
 * 所有块写**同一个** `<targetPath>.part`，各自用
 * `FileChannel.write(buffer, absolutePosition)` 按绝对偏移落盘。
 *
 * 为什么不用「每块一个临时文件 + 最后拼接」：
 * - 拼接要再读一遍、写一遍，一个 60 MiB 的音频等于多花 60 MiB 的 IO 和一份临时空间；
 * - 拼接阶段进程被杀，磁盘上是一堆半截块文件加一个半截成品，恢复逻辑要处理两种残缺；
 * - `FileChannel` 的位置写**不改变 channel 的 position**，多个线程写互不重叠的区间是
 *   官方保证安全的（`FileChannel.write(ByteBuffer, long)` 的 Javadoc 明确写了这一点）。
 *   所以「不冲突」不是靠加锁，而是靠**块边界本身不重叠**——这正是
 *   [ChunkPlanner.split] 必须与持久层逐字一致的原因。
 *
 * 预分配用 `RandomAccessFile.setLength(totalBytes)`：先占位再写，避免写到一半空间不足。
 * 在 ext4/f2fs 上这是稀疏文件，不会真的先把 60 MiB 写一遍。
 *
 * ## 断点续传
 *
 * 逐块已写字节来自 [ChunkProgressStore]（伴生文件），**不是**数据库：
 * `DownloadRepository` 只有写通道（`updateProgress` / `updateChunkProgress` / …），
 * 没有「读回某个任务的分块进度」的方法，而 `DownloadTaskView` 只给聚合进度。
 * 单 `.part` 方案里聚合进度**推不出**逐块进度（块是乱序完成的），所以逐块进度必须自己记。
 *
 * ## 并发
 *
 * 每块一个子协程，由一个全局 [Semaphore] 限制真正在跑的数量。块数通常大于并发数
 * （见 `ChunkPlanner.suggestChunkCount` 的 4 倍余量），排队中的块不占连接。
 */
internal class ChunkedDownloader(
    private val source: HttpRangeSource,
    private val repository: DownloadRepository,
    private val dispatchers: CoroutineDispatcher,
    /** 退避等待。抽成函数是为了单测能直接记录「等了几毫秒」，不必真的睡 7 秒。 */
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    private val maxRetries: Int = MAX_RETRIES,
    private val bufferSize: Int = BUFFER_SIZE,
) {

    /**
     * 执行一次下载。
     *
     * @param rangeSupported [RangeProbe] 的探测结论。false 时走单连接顺序下载，
     *   **不支持续传**（服务端不认区间，续传只能整段重来），这条路径会先把 `.part` 截断
     *   并把所有块行重置为 0，避免 UI 显示一个永远到不了 100% 的假进度。
     * @param pauseToken 暂停/中止信号。
     */
    suspend fun download(
        spec: DownloadSpec,
        rangeSupported: Boolean,
        pauseToken: PauseToken,
    ): AppResult<DownloadOutcome> = withContext(dispatchers) {
        if (spec.totalBytes <= 0L) {
            return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.DOWNLOAD_INCOMPLETE,
                    message = "无法下载：没有拿到文件大小",
                    detail = "taskId=${spec.taskId} totalBytes=${spec.totalBytes}",
                    retryable = true,
                )
            )
        }
        val chunkCount = spec.chunkCount.coerceAtLeast(1)
        val ranges = ChunkPlanner.split(spec.totalBytes, chunkCount)
        val session = Session(spec, ranges, pauseToken)
        session.run(rangeSupported)
    }

    // ---------------------------------------------------------------------
    // 一次下载的会话。所有可变状态都在这里，ChunkedDownloader 自身无状态，
    // 因此同一个实例可以被多个任务的并发下载共享。
    // ---------------------------------------------------------------------

    private inner class Session(
        private val spec: DownloadSpec,
        private val ranges: List<ChunkRange>,
        private val pauseToken: PauseToken,
    ) {

        private val totalBytes: Long = spec.totalBytes
        private val written = AtomicLongArray(ranges.size)

        /** 上次已写回库的字节数，用来跳过「没有任何变化」的块，减少 DB 写入。 */
        private val lastFlushed = AtomicLongArray(ranges.size)

        private val partFile = File(spec.targetPath + PART_SUFFIX)
        private val progressStore = ChunkProgressStore(File(spec.targetPath + CHUNK_PROGRESS_SUFFIX))

        /** 整体进度节流：每 200ms 或每 1%。 */
        private val progressThrottle = ProgressThrottle(totalBytes, clock = clock)

        /**
         * 逐块进度写库的节流，比整体进度更宽（1 秒）。
         *
         * 为什么分开：整体进度是 UI 每帧都在看的东西，200ms 一次正好；
         * 而逐块进度只在**续传**时才有意义，1 秒一次的粒度已经能让「进程被杀」损失
         * 不超过 1 秒的下载量，没必要占更多 DB 写入。
         */
        private val chunkFlushGate = TimeGate(CHUNK_FLUSH_INTERVAL_MILLIS, clock)

        suspend fun run(rangeSupported: Boolean): AppResult<DownloadOutcome> {
            val parent = partFile.absoluteFile.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return AppResult.Failure(storageError("无法创建下载目录：${parent.absolutePath}"))
            }
            val raf = try {
                RandomAccessFile(partFile, "rw")
            } catch (e: IOException) {
                return AppResult.Failure(storageError("无法创建下载临时文件", e))
            }
            return try {
                val channel = raf.channel
                val outcome = if (rangeSupported) {
                    runChunked(channel)
                } else {
                    runSequential(channel)
                }
                finishFiles(outcome)
                AppResult.Success(outcome)
            } finally {
                // raf.close() 会连带关掉 channel；这里不吞异常也不掩盖上面的返回值。
                closeQuietly(raf)
            }
        }

        // ---------------- 分块并发路径 ----------------

        private suspend fun runChunked(channel: FileChannel): DownloadOutcome {
            // 先按数据库/伴生记录恢复每块的已写字节。
            prepareForResume(channel)
            val semaphore = Semaphore(spec.concurrency.coerceAtLeast(1))
            var failure: AppError? = null
            try {
                coroutineScope {
                    for (range in ranges) {
                        launch {
                            // 抢到许可才真正发请求：块数可能是并发的 4 倍，
                            // 全发出去只会让所有块一起变慢，还会被 CDN 当成并发滥用。
                            semaphore.withPermit {
                                if (range.isEmpty) {
                                    markChunkCompleted(range.index)
                                    return@withPermit
                                }
                                downloadOneChunk(channel, range)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                // 引擎主动取消（用户删任务 / 引擎关闭）：如实往外抛，不包装成失败。
                throw e
            } catch (e: ChunkFailure) {
                failure = e.error
            } catch (e: IOException) {
                failure = AppError(
                    code = ErrorCode.CHUNK_FAILED,
                    message = "写入下载文件失败",
                    detail = e.message,
                    retryable = true,
                    cause = e,
                )
            }

            failure?.let { return reportFailure(it) }
            return when {
                pauseToken.isAborted -> DownloadOutcome.ABORTED
                // 只要不是全部写完，就一定是被暂停了（失败已经在上面 return）。
                isAllComplete() -> DownloadOutcome.COMPLETED
                else -> DownloadOutcome.PAUSED
            }
        }

        /**
         * 恢复上次的进度。
         *
         * 有一条硬性安全检查：`.part` 文件的长度必须等于 [totalBytes]。
         * 不相等说明文件不是本引擎按当前 `totalBytes` 预分配的（例如任务被重新入队时
         * 服务器换了文件），此时**丢弃所有续传进度从头下**——宁可多花流量，
         * 也不要把旧数据按新边界拼进去，那种文件能「下载成功」但内容是坏的。
         */
        private fun prepareForResume(channel: FileChannel) {
            val existingLength = partFile.length()
            val resumed = progressStore.load()
            if (existingLength != totalBytes) {
                if (existingLength > 0L || resumed.isNotEmpty()) {
                    AppLogger.w(
                        TAG,
                        "临时文件长度与任务记录不一致（${existingLength} != $totalBytes），丢弃续传进度",
                    )
                }
                channel.truncate(0L)
                // 预分配：先占位再写，避免下到 90% 才发现空间不足。
                channel.truncate(totalBytes)
                progressStore.clear()
                return
            }
            for (range in ranges) {
                val bytes = (resumed[range.index] ?: 0L).coerceIn(0L, range.length.coerceAtLeast(0L))
                // 唯一的读源是伴生文件；数据库里的块行只是给 UI 看的镜像。
                written.set(range.index, bytes)
                lastFlushed.set(range.index, bytes)
            }
            if (written.toList().any { it > 0L }) {
                AppLogger.i(TAG, "断点续传：已恢复 ${written.toList().sum()} 字节，任务 ${spec.taskId}")
            }
        }

        private suspend fun CoroutineScope.downloadOneChunk(channel: FileChannel, range: ChunkRange) {
            var attempt = 0
            while (true) {
                // 已下完（可能是续传前就满了）直接收工。
                if (written.get(range.index) >= range.length) {
                    markChunkCompleted(range.index)
                    return
                }
                if (!isActive) {
                    throw CancellationException("下载协程被取消")
                }
                val error = try {
                    transferRangeOnce(channel, range)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    AppError(
                        code = ErrorCode.CHUNK_FAILED,
                        message = "分块下载失败（第 ${range.index} 块）",
                        detail = e.message,
                        retryable = true,
                        cause = e,
                    )
                }

                if (error == null) {
                    if (written.get(range.index) >= range.length) {
                        markChunkCompleted(range.index)
                        return
                    }
                    if (pauseToken.shouldStop) {
                        // 暂停落到块中间：已写字节留着，下次从这里续。
                        persistChunk(range.index, written.get(range.index), ChunkState.PAUSED)
                        return
                    }
                    // read 返回 -1 但还没收满：服务器提前掐了连接，按可重试失败处理。
                    val short = AppError(
                        code = ErrorCode.CHUNK_FAILED,
                        message = "分块下载中断（第 ${range.index} 块）",
                        detail = "已收 ${written.get(range.index)} / ${range.length} 字节",
                        retryable = true,
                    )
                    if (!retryable(short, attempt)) throw ChunkFailure(short)
                    attempt++
                    sleeper(backoffMillis(attempt))
                    continue
                }

                if (!error.retryable || attempt >= maxRetries) {
                    persistChunk(range.index, written.get(range.index), ChunkState.FAILED)
                    throw ChunkFailure(error)
                }
                attempt++
                AppLogger.w(
                    TAG,
                    "第 ${range.index} 块第 $attempt 次重试：${error.logLine()}",
                )
                sleeper(backoffMillis(attempt))
            }
        }

        private fun retryable(error: AppError, attempt: Int): Boolean =
            error.retryable && attempt < maxRetries

        /**
         * 单次传输尝试。返回 null 表示「这次没出错」（可能成功收满，也可能被暂停打断）。
         */
        private suspend fun transferRangeOnce(
            channel: FileChannel,
            range: ChunkRange,
        ): AppError? {
            val already = written.get(range.index)
            val requestStart = range.start + already
            val requestEnd = range.endInclusive
            if (requestStart > requestEnd) return null

            val openResult = source.openRange(requestStart, requestEnd)
            val stream = when (openResult) {
                is AppResult.Failure -> return openResult.error
                is AppResult.Success -> openResult.data
            }
            try {
                if (stream.code == HTTP_OK) {
                    // 探测阶段说是支持 206，这里却回了 200：服务器忽略了 Range。
                    // 绝不能把整体内容写到某个块的偏移上——那会把其它块的数据覆盖掉。
                    return AppError(
                        code = ErrorCode.RANGE_UNSUPPORTED,
                        message = "服务器忽略了分块请求，无法并发下载",
                        detail = "http_200_on_range taskId=${spec.taskId}",
                        retryable = false,
                    )
                }
                // Content-Range 的起点必须与请求一致。不一致说明 CDN 给了另一段内容，
                // 硬写会让文件错位；此时把该块已写字节清零，从头重下这一块。
                val bodyStart = parseContentRangeStart(stream.contentRange)
                if (bodyStart != null && bodyStart != requestStart) {
                    written.set(range.index, 0L)
                    return AppError(
                        code = ErrorCode.CHUNK_FAILED,
                        message = "服务器返回的区间起点与请求不符",
                        detail = "expect=$requestStart actual=$bodyStart",
                        retryable = true,
                    )
                }
                val input = stream.stream ?: return AppError(
                    code = ErrorCode.NETWORK,
                    message = "下载响应没有内容",
                    detail = "empty_body taskId=${spec.taskId}",
                    retryable = true,
                )
                return pump(input, channel, range) { persistChunkThrottled() }
            } finally {
                // 必须关：不关的话连接留在池子里，后续块请求会排队，看起来像「卡住」。
                closeQuietly(stream)
            }
        }

        // ---------------- 不支持 Range 的顺序路径 ----------------

        /**
         * 单连接顺序下载。
         *
         * 服务端不认 Range，所以**续传不可能**：开始的第 0 步就是把 `.part` 截断、
         * 把所有块行重置为 0。同时块行仍然要推进——UI 用「已完成块数 / 总块数」画进度条，
         * 若这里不推进，用户会看到「总进度 100% 但已完成 0/4 块」这种自相矛盾的界面。
         * 做法是按写入偏移算它“落在哪一块”，顺序填满每块。
         */
        private suspend fun runSequential(channel: FileChannel): DownloadOutcome {
            channel.truncate(0L)
            channel.truncate(totalBytes)
            progressStore.clear()
            for (i in ranges.indices) {
                written.set(i, 0L)
                lastFlushed.set(i, 0L)
                persistChunk(i, 0L, if (ranges[i].isEmpty) ChunkState.COMPLETED else ChunkState.WAITING)
            }

            var attempt = 0
            while (true) {
                val error = try {
                    transferWholeOnce(channel)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    AppError(
                        code = ErrorCode.CHUNK_FAILED,
                        message = "下载失败",
                        detail = e.message,
                        retryable = true,
                        cause = e,
                    )
                }
                if (error == null) break
                if (!error.retryable || attempt >= maxRetries) return reportFailure(error)
                attempt++
                AppLogger.w(TAG, "顺序下载第 $attempt 次重试：${error.logLine()}")
                sleeper(backoffMillis(attempt))
                // 重试必须从 0 重来（服务端不支持区间），先把已写状态清掉再下。
                channel.truncate(0L)
                channel.truncate(totalBytes)
                for (i in ranges.indices) written.set(i, 0L)
            }

            return when {
                pauseToken.isAborted -> DownloadOutcome.ABORTED
                isAllComplete() -> DownloadOutcome.COMPLETED
                else -> DownloadOutcome.PAUSED
            }
        }

        private suspend fun transferWholeOnce(channel: FileChannel): AppError? {
            val openResult = source.openRange(0L, totalBytes - 1L)
            val stream = when (openResult) {
                is AppResult.Failure -> return openResult.error
                is AppResult.Success -> openResult.data
            }
            try {
                val input = stream.stream ?: return AppError(
                    code = ErrorCode.NETWORK,
                    message = "下载响应没有内容",
                    detail = "empty_body taskId=${spec.taskId}",
                    retryable = true,
                )
                return pump(input, channel, wholeFileRange()) { persistChunkThrottled() }
            } finally {
                closeQuietly(stream)
            }
        }

        /** 把整个文件当成一个「虚拟块」，只为复用 [pump] 的读写循环。 */
        private fun wholeFileRange(): ChunkRange = ChunkRange(index = 0, start = 0L, endInclusive = totalBytes - 1L)

        // ---------------- 读写循环（两条路径共用） ----------------

        /**
         * 从 [input] 读到 [channel] 的 [range] 区间。
         *
         * 返回 null 表示「循环自然结束」，调用方再判断是「收满」还是「被打断」。
         * 返回的 [AppError] 只用于「响应头层面已经不对」的错误（见 [transferRangeOnce]）。
         */
        private suspend fun pump(
            input: InputStream,
            channel: FileChannel,
            range: ChunkRange,
            onBytes: suspend () -> Unit,
        ): AppError? {
            val buffer = ByteArray(bufferSize)
            while (true) {
                if (pauseToken.shouldStop) return null
                val already = written.get(range.index)
                if (range.index >= 0 && already >= range.length && isSequential(range)) return null

                val read = input.read(buffer)
                if (read < 0) return null
                if (read == 0) continue

                val offset = if (isSequential(range)) {
                    // 顺序路径：range.start 恒为 0，写指针就是「已写总字节」。
                    written.get(range.index)
                } else {
                    range.start + already
                }
                writeAt(channel, buffer, read, offset)
                advance(range, read)
                onBytes()
            }
        }

        /** 顺序路径用 index==0 且 start==0 的虚拟块；分块路径的第 0 块也是 index==0/start==0。 */
        private fun isSequential(range: ChunkRange): Boolean = range.start == 0L && range.endInclusive == totalBytes - 1L

        private fun writeAt(channel: FileChannel, buffer: ByteArray, length: Int, position: Long) {
            val bb = ByteBuffer.wrap(buffer, 0, length)
            while (bb.hasRemaining()) {
                // 位置写不改变 channel 的 position，也不与其他块的区间重叠，天然无竞争。
                val wrote = channel.write(bb, position + bb.position())
                if (wrote <= 0) throw IOException("写入分块文件没有进展，position=$position")
            }
        }

        /** 推进「已写」计数。分块路径只记当前块；顺序路径要按偏移摊到各块上。 */
        private fun advance(range: ChunkRange, read: Int) {
            if (!isSequential(range)) {
                written.addAndGet(range.index, read.toLong())
                return
            }
            val from = written.get(range.index)
            val to = from + read - 1L
            for (i in ranges.indices) {
                val r = ranges[i]
                if (r.isEmpty) continue
                val overlapStart = maxOf(from, r.start)
                val overlapEnd = minOf(to, r.endInclusive)
                if (overlapEnd >= overlapStart) {
                    written.addAndGet(i, overlapEnd - overlapStart + 1L)
                }
            }
            // 顺序路径的「当前写指针」单独记在 index 0 之外的槽位不合适，
            // 所以这里用整体和重算：写指针 = 所有块已写字节之和。
            written.set(range.index, from + read)
        }

        // ---------------- 进度回报 ----------------

        private fun sumWritten(): Long {
            var sum = 0L
            for (i in ranges.indices) sum += written.get(i)
            return sum
        }

        private fun isAllComplete(): Boolean {
            for (i in ranges.indices) {
                if (written.get(i) < ranges[i].length) return false
            }
            return true
        }

        /** 整体进度写库（节流）。任务已被删除时直接中止。 */
        private suspend fun persistChunkThrottled() {
            val downloaded = sumWritten()
            if (!progressThrottle.shouldEmit(downloaded)) return
            val result = repository.updateProgress(spec.taskId, downloaded)
            if (result is AppResult.Failure) {
                // 任务行没了（被删除/取消）：继续写盘只会留下孤儿文件。
                AppLogger.w(TAG, "进度写回失败，停止任务 ${spec.taskId}：${result.error.logLine()}")
                pauseToken.abort()
                return
            }
            flushChunks()
        }

        /** 逐块进度写库，1 秒一次。 */
        private suspend fun flushChunks() {
            if (!chunkFlushGate.allow()) return
            for (i in ranges.indices) {
                val bytes = written.get(i)
                if (bytes == lastFlushed.get(i)) continue
                lastFlushed.set(i, bytes)
                val state = if (bytes >= ranges[i].length) ChunkState.COMPLETED else ChunkState.DOWNLOADING
                val result = repository.updateChunkProgress("${spec.taskId}#$i", bytes, state)
                if (result is AppResult.Failure) {
                    AppLogger.w(TAG, "分块进度写回失败（第 $i 块）：${result.error.logLine()}")
                }
            }
        }

        private suspend fun markChunkCompleted(index: Int) {
            val length = ranges[index].length.coerceAtLeast(0L)
            written.set(index, length)
            lastFlushed.set(index, length)
            persistChunk(index, length, ChunkState.COMPLETED)
            // 完成一块就把整体进度推一次，避免最后一块下完时 UI 还停在 97%。
            val result = repository.updateProgress(spec.taskId, sumWritten())
            if (result is AppResult.Failure) {
                pauseToken.abort()
            }
        }

        /** 无条件写一次某块状态（状态跃迁用，不节流：次数等同块数，量很小）。 */
        private suspend fun persistChunk(index: Int, bytes: Long, state: ChunkState) {
            val result = repository.updateChunkProgress("${spec.taskId}#$index", bytes, state)
            if (result is AppResult.Failure) {
                AppLogger.w(TAG, "分块状态写回失败（第 $index 块 / $state）：${result.error.logLine()}")
            }
        }

        // ---------------- 收尾 ----------------

        /**
         * 失败时先落一次逐块进度再返回。
         *
         * 失败不等于「下次必须重下全部」：已经写进 `.part` 的字节是好的，
         * 保存进度能让用户点「重试」时只补失败的那几块。
         */
        private fun reportFailure(error: AppError): DownloadOutcome {
            progressStore.save(snapshotWritten())
            AppLogger.e(TAG, "任务 ${spec.taskId} 下载失败：${error.logLine()}")
            return DownloadOutcome.PAUSED
        }

        private fun snapshotWritten(): Map<Int, Long> {
            val map = LinkedHashMap<Int, Long>()
            for (i in ranges.indices) {
                val bytes = written.get(i)
                if (bytes > 0L) map[i] = bytes
            }
            return map
        }

        private fun finishFiles(outcome: DownloadOutcome) {
            when (outcome) {
                // 完成时进度文件没有意义了；`.part` 由引擎改名成一个正式文件。
                DownloadOutcome.COMPLETED -> progressStore.clear()
                // 暂停/失败都保留，供下次续传。
                DownloadOutcome.PAUSED -> progressStore.save(snapshotWritten())
                // 任务没了：两个临时文件都要删，否则用户点了取消磁盘上还留着一堆垃圾。
                DownloadOutcome.ABORTED -> {
                    progressStore.clear()
                    if (partFile.exists() && !partFile.delete()) {
                        AppLogger.w(TAG, "删除临时文件失败：${partFile.absolutePath}")
                    }
                }
            }
        }

        private fun closeQuietly(closeable: java.io.Closeable) {
            try {
                closeable.close()
            } catch (e: IOException) {
                AppLogger.w(TAG, "关闭资源失败：${e.message}")
            }
        }

        private fun storageError(message: String, cause: Throwable? = null): AppError = AppError(
            code = ErrorCode.STORAGE_FULL,
            message = message,
            detail = cause?.message,
            retryable = true,
            cause = cause,
        )
    }

    /** 单块最终失败时用它打断整个 `coroutineScope`（兄弟块会被一起取消）。 */
    private class ChunkFailure(val error: AppError) : Exception(error.message)

    /**
     * 第 [attempt] 次重试前的等待毫秒数：1s / 2s / 4s，再叠加 0~250ms 抖动。
     *
     * 抖动的作用：多个块同时失败时会让它们在同一毫秒一起重连，
     * 在服务端看来就是一次小型的 DDoS。加随机量把它们错开。
     */
    private fun backoffMillis(attempt: Int): Long {
        val base = BACKOFF_BASE_MILLIS shl (attempt - 1)
        val jitter = if (JITTER_MILLIS <= 0L) 0L else random.nextLong(0L, JITTER_MILLIS + 1L)
        return base + jitter
    }

    internal companion object {
        private const val TAG = "DlChunked"

        /** 64 KiB：B站音频流实测下这是「吞吐」与「暂停响应速度」的平衡点。 */
        const val BUFFER_SIZE: Int = 64 * 1024

        /** 单块最多重试 3 次（对应 1s / 2s / 4s 三档退避），加上首次共 4 次请求。 */
        const val MAX_RETRIES: Int = 3

        const val BACKOFF_BASE_MILLIS: Long = 1000L

        const val JITTER_MILLIS: Long = 250L

        const val CHUNK_FLUSH_INTERVAL_MILLIS: Long = 1000L
    }
}

/**
 * 从 `Content-Range: bytes 100-199/1000` 里取出**起点**（这里是 100）。
 *
 * 与 `parseContentRangeTotal` 分开是因为两者用途不同：总长度用来切块，
 * 起点用来校验「服务器给的这段内容到底是不是我要的那段」。校验错了的后果是
 * 文件被写成一段错位的数据，比下载失败严重得多。
 */
internal fun parseContentRangeStart(contentRange: String?): Long? {
    if (contentRange.isNullOrBlank()) return null
    val normalized = contentRange.trim()
    val spaceIndex = normalized.indexOf(' ')
    if (spaceIndex < 0 || spaceIndex == normalized.length - 1) return null
    val rangePart = normalized.substring(spaceIndex + 1).substringBefore('/')
    val dashIndex = rangePart.indexOf('-')
    if (dashIndex <= 0) return null
    return rangePart.substring(0, dashIndex).trim().toLongOrNull()
}
