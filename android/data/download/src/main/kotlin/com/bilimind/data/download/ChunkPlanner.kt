package com.bilimind.data.download

/**
 * 一个分块在目标文件里的字节区间。
 *
 * 端点语义是**闭区间**（[endInclusive] 含），与 `DownloadChunkEntity.startByte/endByte`
 * 以及 `Range: bytes=start-end` 完全一致。整条链路只有这一种语义，
 * 否则续传时必然差一个字节，最终表现是「文件大小比预期少 N 字节但没人报错」。
 */
data class ChunkRange(
    val index: Int,
    val start: Long,
    val endInclusive: Long,
) {
    /** 该块的总字节数。总长度小于块数时会出现 0 长度的空块（见 [ChunkPlanner.split]）。 */
    val length: Long get() = endInclusive - start + 1L

    /** 空块：没有任何字节要下，必须直接标记完成，否则会向服务器发 `bytes=0--1` 这种非法请求。 */
    val isEmpty: Boolean get() = length <= 0L
}

/**
 * 分块规划。
 *
 * ## 与持久层必须逐字一致（改这里之前先看另一边）
 *
 * [split] 复刻的是 `android/core/database/src/main/kotlin/com/bilimind/core/database/repo/DownloadRepositoryImpl.kt`
 * 里的 `private fun buildChunks(spec, now)`：
 *
 * ```
 * base  = total / count
 * start = base * i
 * end   = if (i == count - 1) total - 1 else base * (i + 1) - 1
 * ```
 *
 * **两边的公式必须逐字相同**。断点续传能成立的唯一前提是「块边界跨进程重启不变」：
 * 数据库里的 `DownloadChunkEntity.startByte/endByte` 是入队时按上面公式写下的，
 * 引擎重启后按本文件的公式重新算边界。只要有一边改了（比如把 `total / count` 换成
 * 向上取整，或者把末块的特判去掉），同一个块编号就会对应到不同的字节区间，
 * 已下载的 `.part` 内容与新边界错位，文件看起来「下完了」但内容是花的。
 *
 * 因此：**要改块公式，必须两边同时改，并且所有已存在的下载任务都会因边界漂移而失效**
 * （需要清空 `.part` 与块表重新下载）。这是刻意不做自动兼容的取舍——静默错位比要求重下更糟。
 *
 * 注意 [split] 本身**不做任何夹取/修正**：块数直接来自 `DownloadSpec.chunkCount`，
 * 入队时 `buildChunks` 已经用它建好了块行。引擎若擅自改写块数，就会与数据库对不上。
 * 「块数怎么选」属于入队前的问题，由 [suggestChunkCount] 回答。
 */
object ChunkPlanner {

    /** 块大小下限：1 MiB。再小的话每个块的 HTTP 头开销（≈300B）占比过高，并发不升反降。 */
    const val MIN_CHUNK_BYTES: Long = 1L * 1024L * 1024L

    /** 期望的块大小：4 MiB。B站音频通常 5~60 MiB，按这个粒度能切出 2~15 块，起手就有并行度。 */
    const val TARGET_CHUNK_BYTES: Long = 4L * 1024L * 1024L

    /** 块数上限相对并发数的倍数。留 4 倍余量，让慢块不至于成为尾部长尾（last-block straggler）。 */
    const val MAX_CHUNKS_PER_CONCURRENCY: Int = 4

    /**
     * 按 [totalBytes] 与 [chunkCount] 切块。
     *
     * @param totalBytes 文件总长度，必须 > 0。
     * @param chunkCount 块数，必须 > 0；**必须直接传 `DownloadSpec.chunkCount`**，不要夹取。
     *
     * 边界特例：当 `totalBytes < chunkCount` 时 `base` 为 0，前 `chunkCount - 1` 块是空块
     * （`start=0, end=-1`），最后一块覆盖整个文件。调用方必须跳过空块（见 [ChunkRange.isEmpty]）。
     */
    fun split(totalBytes: Long, chunkCount: Int): List<ChunkRange> {
        require(totalBytes > 0L) { "总长度必须大于 0，实际为 $totalBytes" }
        require(chunkCount > 0) { "块数必须大于 0，实际为 $chunkCount" }
        val base = totalBytes / chunkCount
        return (0 until chunkCount).map { i ->
            val start = base * i.toLong()
            val end = if (i == chunkCount - 1) totalBytes - 1L else base * (i + 1).toLong() - 1L
            ChunkRange(index = i, start = start, endInclusive = end)
        }
    }

    /**
     * 建议块数。**在 `enqueue()` 之前调用**，结果写进 `DownloadSpec.chunkCount`。
     *
     * 规则（与 `docs/01-技术实施方案.md` 3.2 一致）：
     * `N = clamp(ceil(total / 4MiB), 1, concurrency * 4)`；
     * 若 `total / N < 1MiB` 则退回 `N = ceil(total / 1MiB)`（至少 1 块）。
     *
     * 为什么要有下限兜底：一个 1.2 MiB 的文件按 4 MiB 粒度算出 1 块，没问题；
     * 但若用户在设置里把并发调到 8，`concurrency * 4 = 32` 块的上限对一个 3 MiB 文件
     * 会切出 3 个 1 MiB 块——正好卡在下限上，可以接受。真正要防的是「100 KiB 文件切 4 块」，
     * 每块 25 KiB，光请求头就占了传输量的一半。
     */
    fun suggestChunkCount(totalBytes: Long, concurrency: Int): Int {
        if (totalBytes <= 0L) return 1
        val safeConcurrency = concurrency.coerceAtLeast(1)
        var count = ceilingDiv(totalBytes, TARGET_CHUNK_BYTES)
            .coerceAtMost(safeConcurrency.toLong() * MAX_CHUNKS_PER_CONCURRENCY)
            .coerceAtLeast(1L)
            .toInt()
        if (totalBytes / count < MIN_CHUNK_BYTES) {
            count = ceilingDiv(totalBytes, MIN_CHUNK_BYTES).coerceAtLeast(1L).toInt()
        }
        return count
    }

    private fun ceilingDiv(a: Long, b: Long): Long = (a + b - 1L) / b
}
