package com.bilimind.data.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ChunkPlanner] 的纯 JVM 单测。
 *
 * 切块公式必须与 `DownloadRepositoryImpl.buildChunks` 逐字一致：断点续传能成立的唯一前提是
 * 「块边界跨进程重启不变」。所以这里把整除 / 非整除 / 总长小于块数（空块）/ 总长等于 1 /
 * 大文件等边界逐条钉死；任何一条变了都意味着已存在的 `.part` 会与新边界错位。
 *
 * 另外钉死 [ChunkPlanner.suggestChunkCount] 的真实行为（含并发数钳制与 4 倍上限）。
 * 注意 KDoc 里「3 MiB + 并发 8 会切 3 块」的例子与现行公式不符，实际返回 1 块——
 * 见 `suggestChunkCount 三 MiB 文件在并发 8 下仍只建议一块`，以源码真实语义为准。
 */
class ChunkPlannerTest {

    // ---------- split：边界与块数 ----------

    @Test
    fun `split 非整除时余数全部落在最后一块`() {
        val chunks = ChunkPlanner.split(100L, 3)
        assertEquals(3, chunks.size)
        assertEquals(ChunkRange(index = 0, start = 0L, endInclusive = 32L), chunks[0])
        assertEquals(ChunkRange(index = 1, start = 33L, endInclusive = 65L), chunks[1])
        assertEquals(ChunkRange(index = 2, start = 66L, endInclusive = 99L), chunks[2])
        assertEquals(listOf(33L, 33L, 34L), chunks.map { it.length })
        assertEquals(100L, chunks.sumOf { it.length })
    }

    @Test
    fun `split 正好整除时每块等长且首尾相接`() {
        val chunks = ChunkPlanner.split(100L, 4)
        assertEquals(4, chunks.size)
        assertEquals(ChunkRange(index = 0, start = 0L, endInclusive = 24L), chunks[0])
        assertEquals(ChunkRange(index = 1, start = 25L, endInclusive = 49L), chunks[1])
        assertEquals(ChunkRange(index = 2, start = 50L, endInclusive = 74L), chunks[2])
        assertEquals(ChunkRange(index = 3, start = 75L, endInclusive = 99L), chunks[3])
        assertEquals(listOf(25L, 25L, 25L, 25L), chunks.map { it.length })
        assertFalse(chunks.any { it.isEmpty })
    }

    @Test
    fun `split 小于块下限的文件按单块处理`() {
        // 100 字节远小于 MIN_CHUNK_BYTES，split 不做任何钳制，单块就是 0-99。
        val chunks = ChunkPlanner.split(100L, 1)
        assertEquals(listOf(ChunkRange(index = 0, start = 0L, endInclusive = 99L)), chunks)
        assertEquals(100L, chunks[0].length)
    }

    @Test
    fun `split 单块时区间为 0 到总长减一`() {
        val chunks = ChunkPlanner.split(10L, 1)
        assertEquals(1, chunks.size)
        assertEquals(ChunkRange(index = 0, start = 0L, endInclusive = 9L), chunks[0])
        assertEquals(10L, chunks[0].length)
        assertFalse(chunks[0].isEmpty)
    }

    @Test
    fun `split 总长为 1 时唯一一块为 0 到 0`() {
        val chunks = ChunkPlanner.split(1L, 1)
        assertEquals(1, chunks.size)
        assertEquals(ChunkRange(index = 0, start = 0L, endInclusive = 0L), chunks[0])
        assertEquals(1L, chunks[0].length)
        assertFalse(chunks[0].isEmpty)
    }

    @Test
    fun `split 总长小于块数时只有最后一块有数据`() {
        // base = 3 / 5 = 0：前 4 块 start=0, end=-1（length=0, isEmpty），末块覆盖整个文件。
        val chunks = ChunkPlanner.split(3L, 5)
        assertEquals(5, chunks.size)
        chunks.take(4).forEachIndexed { i, chunk ->
            assertEquals(ChunkRange(index = i, start = 0L, endInclusive = -1L), chunk)
            assertEquals(0L, chunk.length)
            assertTrue(chunk.isEmpty)
        }
        assertEquals(ChunkRange(index = 4, start = 0L, endInclusive = 2L), chunks[4])
        assertEquals(3L, chunks[4].length)
        assertFalse(chunks[4].isEmpty)
    }

    @Test
    fun `split 块数比总字节多 1 时末块覆盖整个文件`() {
        val chunks = ChunkPlanner.split(100L, 101)
        assertEquals(101, chunks.size)
        assertTrue(chunks.dropLast(1).all { it.isEmpty })
        assertEquals(ChunkRange(index = 100, start = 0L, endInclusive = 99L), chunks.last())
        assertEquals(100L, chunks.last().length)
    }

    @Test
    fun `split 总长与块数相等时每块正好一个字节`() {
        val chunks = ChunkPlanner.split(100L, 100)
        assertEquals(100, chunks.size)
        chunks.forEachIndexed { i, chunk ->
            assertEquals(ChunkRange(index = i, start = i.toLong(), endInclusive = i.toLong()), chunk)
            assertEquals(1L, chunk.length)
            assertFalse(chunk.isEmpty)
        }
    }

    @Test
    fun `split 大文件不溢出且末块 end 为总长减一`() {
        val total = 6_000_000_000L
        val chunks = ChunkPlanner.split(total, 4)
        assertEquals(4, chunks.size)
        val perChunk = 1_500_000_000L
        chunks.forEachIndexed { i, chunk ->
            assertEquals(i, chunk.index)
            assertEquals(perChunk * i, chunk.start)
            assertEquals(perChunk * (i + 1) - 1L, chunk.endInclusive)
            assertEquals(perChunk, chunk.length)
            assertFalse(chunk.isEmpty)
        }
        assertEquals(total - 1L, chunks.last().endInclusive)
        assertEquals(total, chunks.sumOf { it.length })
    }

    @Test
    fun `split 四 MiB 加一字节时第二块多一字节`() {
        val total = 4_194_305L
        val chunks = ChunkPlanner.split(total, 2)
        assertEquals(2, chunks.size)
        assertEquals(ChunkRange(index = 0, start = 0L, endInclusive = 2_097_151L), chunks[0])
        assertEquals(ChunkRange(index = 1, start = 2_097_152L, endInclusive = 4_194_304L), chunks[1])
        assertEquals(2_097_152L, chunks[0].length)
        assertEquals(2_097_153L, chunks[1].length)
        assertEquals(total, chunks.sumOf { it.length })
    }

    @Test
    fun `split 各块首尾相接且总长度等于文件长度`() {
        val total = 1_000_000_000L
        val chunks = ChunkPlanner.split(total, 7)
        assertEquals(7, chunks.size)
        var expectedStart = 0L
        chunks.forEachIndexed { i, chunk ->
            assertEquals(i, chunk.index)
            assertEquals(expectedStart, chunk.start)
            assertTrue(chunk.length > 0L)
            expectedStart = chunk.endInclusive + 1L
        }
        assertEquals(total, expectedStart)
        assertEquals(total, chunks.sumOf { it.length })
    }

    @Test
    fun `split 总长为 0 或负数时抛 IllegalArgumentException`() {
        val zero = assertThrows(IllegalArgumentException::class.java) {
            ChunkPlanner.split(0L, 4)
        }
        assertTrue(zero.message.orEmpty().contains("总长度必须大于 0"))
        assertTrue(zero.message.orEmpty().contains("0"))

        val negative = assertThrows(IllegalArgumentException::class.java) {
            ChunkPlanner.split(-1L, 4)
        }
        assertTrue(negative.message.orEmpty().contains("总长度必须大于 0"))
        assertTrue(negative.message.orEmpty().contains("-1"))
    }

    @Test
    fun `split 块数为 0 或负数时抛 IllegalArgumentException`() {
        val zero = assertThrows(IllegalArgumentException::class.java) {
            ChunkPlanner.split(100L, 0)
        }
        assertTrue(zero.message.orEmpty().contains("块数必须大于 0"))
        assertTrue(zero.message.orEmpty().contains("0"))

        val negative = assertThrows(IllegalArgumentException::class.java) {
            ChunkPlanner.split(100L, -3)
        }
        assertTrue(negative.message.orEmpty().contains("块数必须大于 0"))
        assertTrue(negative.message.orEmpty().contains("-3"))
    }

    // ---------- suggestChunkCount：目标块大小、并发上限与钳制 ----------

    @Test
    fun `suggestChunkCount 总长非正时返回一块`() {
        assertEquals(1, ChunkPlanner.suggestChunkCount(0L, 4))
        assertEquals(1, ChunkPlanner.suggestChunkCount(-1L, 4))
        assertEquals(1, ChunkPlanner.suggestChunkCount(0L, 8))
    }

    @Test
    fun `suggestChunkCount 不超过目标块大小时返回一块`() {
        assertEquals(1, ChunkPlanner.suggestChunkCount(1L, 4))
        assertEquals(1, ChunkPlanner.suggestChunkCount(ChunkPlanner.MIN_CHUNK_BYTES, 4))
        assertEquals(1, ChunkPlanner.suggestChunkCount(ChunkPlanner.MIN_CHUNK_BYTES + 1L, 4))
        assertEquals(1, ChunkPlanner.suggestChunkCount(ChunkPlanner.TARGET_CHUNK_BYTES, 4))
    }

    @Test
    fun `suggestChunkCount 超过目标块大小时按四 MiB 向上取整`() {
        assertEquals(2, ChunkPlanner.suggestChunkCount(ChunkPlanner.TARGET_CHUNK_BYTES + 1L, 4))
        assertEquals(2, ChunkPlanner.suggestChunkCount(ChunkPlanner.TARGET_CHUNK_BYTES * 2L, 4))
        assertEquals(5, ChunkPlanner.suggestChunkCount(20_971_520L, 4))
    }

    @Test
    fun `suggestChunkCount 块数上限为并发数乘四`() {
        // 25 MiB → ceil(25/4)=7 块；并发 4 时上限 16，结果仍为 7。
        assertEquals(7, ChunkPlanner.suggestChunkCount(26_214_400L, 4))
        // 100 MiB → ceil(100/4)=25 块；并发 1 上限 4、并发 4 上限 16、并发 8 上限 32。
        assertEquals(4, ChunkPlanner.suggestChunkCount(104_857_600L, 1))
        assertEquals(16, ChunkPlanner.suggestChunkCount(104_857_600L, 4))
        assertEquals(25, ChunkPlanner.suggestChunkCount(104_857_600L, 8))
        // 80 MiB → ceil(80/4)=20 块；并发 2 上限 8。
        assertEquals(8, ChunkPlanner.suggestChunkCount(83_886_080L, 2))
    }

    @Test
    fun `suggestChunkCount 并发数非正时按一处理`() {
        // 80 MiB 原始需要 20 块，但并发 0 / 负数一律钳到 1 → 上限 4 块。
        assertEquals(4, ChunkPlanner.suggestChunkCount(83_886_080L, 0))
        assertEquals(4, ChunkPlanner.suggestChunkCount(83_886_080L, -3))
    }

    @Test
    fun `suggestChunkCount 大文件达到并发上限后不再增长`() {
        // 1 TiB = 262144 个 4 MiB 块，远大于并发 16 × 4 = 64。
        assertEquals(64, ChunkPlanner.suggestChunkCount(1_099_511_627_776L, 16))
        assertEquals(8, ChunkPlanner.suggestChunkCount(1_099_511_627_776L, 2))
        // 16 × 4 MiB + 1 字节 → ceil=17，但并发 2 的上限是 8。
        assertEquals(8, ChunkPlanner.suggestChunkCount(67_108_865L, 2))
    }

    @Test
    fun `suggestChunkCount 三 MiB 文件在并发 8 下仍只建议一块`() {
        // 现行公式：ceil(3 MiB / 4 MiB) = 1，1 <= 8*4 且 3 MiB / 1 >= 1 MiB，直接返回 1。
        // KDoc 里「3 MiB 会切 3 个 1 MiB 块」与代码不符；这里按源码真实语义断言。
        assertEquals(1, ChunkPlanner.suggestChunkCount(3L * 1024L * 1024L, 8))
    }
}
