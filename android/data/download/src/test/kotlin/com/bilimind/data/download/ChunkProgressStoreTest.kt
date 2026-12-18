package com.bilimind.data.download

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [ChunkProgressStore] 的纯 JVM 单测。
 *
 * 断点记录文件是 `.part.chunks` 纯文本（每行 `块下标:已写字节数`，`#` 开头为注释），
 * 这里用 JUnit 临时目录覆盖「缺文件 / 正常解析 / 非法行容错 / 重复 key / 排序写出 /
 * 覆盖旧内容 / 自动建父目录 / 往返一致 / clear」等分支。
 *
 * 不覆盖 `IOException` 时的 `AppLogger.w` 分支：`AppLogger` 走 `android.util.Log`，
 * 本模块单测不允许设置 `testOptions.unitTests.isReturnDefaultValues = true`。
 * 正常路径不会调用 `AppLogger`，可放心在纯 JVM 跑。
 */
class ChunkProgressStoreTest {

    private lateinit var directory: File
    private lateinit var file: File
    private lateinit var store: ChunkProgressStore

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("chunk-progress-test").toFile()
        file = File(directory, "video.m4a.part.chunks")
        store = ChunkProgressStore(file)
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    // ---------- load ----------

    @Test
    fun `load 记录文件不存在时返回空表`() {
        assertFalse(file.exists())
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun `load 记录文件为空时返回空表`() {
        file.writeText("")
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun `load 跳过注释空行与非法行并保留合法记录`() {
        file.writeText(
            buildString {
                appendLine("# BiliMind 分块断点续传记录，格式 块下标:已写字节数")
                appendLine("")
                appendLine("0:100")
                appendLine("1:200")
                appendLine("2:0")
                appendLine("abc:100")
                appendLine("-1:100")
                appendLine("3:-5")
                appendLine("4:")
                appendLine(":100")
                appendLine("5:abc")
                appendLine("6:2:3")
                appendLine("  7 : 300  ")
                appendLine("not a record")
            }
        )

        assertEquals(
            mapOf(0 to 100L, 1 to 200L, 2 to 0L, 7 to 300L),
            store.load(),
        )
    }

    @Test
    fun `load 重复块下标以最后一次为准且 key 顺序按首次出现`() {
        file.writeText("2:20\n0:10\n2:30\n0:15\n1:5\n")

        val loaded = store.load()

        assertEquals(listOf(2, 0, 1), loaded.keys.toList())
        assertEquals(30L, loaded[2])
        assertEquals(15L, loaded[0])
        assertEquals(5L, loaded[1])
    }

    @Test
    fun `load 接受 0 字节与超大字节记录`() {
        file.writeText("0:0\n1:${Long.MAX_VALUE}\n")

        assertEquals(mapOf(0 to 0L, 1 to Long.MAX_VALUE), store.load())
    }

    // ---------- save ----------

    @Test
    fun `save 按块下标升序写入且省略不大于 0 的进度`() {
        store.save(
            mapOf(
                3 to 30L,
                0 to 10L,
                2 to 0L,
                1 to 20L,
                4 to -5L,
            )
        )

        // 2 与 4 的字节数不大于 0，不写出；其余按 key 升序。
        assertEquals(
            "# BiliMind 分块断点续传记录，格式 块下标:已写字节数\n0:10\n1:20\n3:30\n",
            file.readText(),
        )
    }

    @Test
    fun `save 空进度仅写入注释头`() {
        store.save(emptyMap())

        assertTrue(file.isFile)
        assertEquals(
            "# BiliMind 分块断点续传记录，格式 块下标:已写字节数\n",
            file.readText(),
        )
    }

    @Test
    fun `save 自动创建不存在的父目录`() {
        val nested = File(File(directory, "nested/child"), "video.part.chunks")
        val nestedStore = ChunkProgressStore(nested)

        nestedStore.save(mapOf(0 to 1L))

        assertTrue(nested.isFile)
        assertEquals(mapOf(0 to 1L), ChunkProgressStore(nested).load())
    }

    @Test
    fun `save 覆盖已有记录而不是追加`() {
        file.writeText("old content 0:999\n")

        store.save(mapOf(1 to 5L))

        assertEquals(
            "# BiliMind 分块断点续传记录，格式 块下标:已写字节数\n1:5\n",
            file.readText(),
        )
        assertEquals(mapOf(1 to 5L), store.load())
    }

    @Test
    fun `save 与 load 往返一致`() {
        val progress = mapOf(0 to 1024L, 1 to 2048L, 5 to 100L)

        store.save(progress)

        assertEquals(progress, store.load())
        assertEquals(listOf(0, 1, 5), store.load().keys.toList())
    }

    @Test
    fun `save 完成后不残留临时文件`() {
        store.save(mapOf(0 to 100L))

        val temp = File(directory, file.name + ".tmp")
        assertFalse(temp.exists())
        assertTrue(file.isFile)
        assertEquals(mapOf(0 to 100L), store.load())
    }

    // ---------- clear ----------

    @Test
    fun `clear 删除已存在的记录文件`() {
        store.save(mapOf(0 to 100L))
        assertTrue(file.isFile)

        store.clear()

        assertFalse(file.exists())
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun `clear 对不存在的文件不抛异常`() {
        store.clear()
        store.clear()

        assertFalse(file.exists())
    }
}
