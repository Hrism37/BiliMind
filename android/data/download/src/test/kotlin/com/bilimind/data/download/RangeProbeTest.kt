package com.bilimind.data.download

import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Range 探测链路里**纯函数 / 纯数据类**的单测：`Content-Range` 解析、[HttpHead]、[HttpStream]
 * 与相关常量。
 *
 * 为什么不测 [RangeProbe.probe]：它的成功 / 降级 / 失败三条路径都会调用 `AppLogger`，
 * 而 `AppLogger` 直接走 `android.util.Log`；本模块的 `build.gradle.kts` 不允许添加
 * `testOptions.unitTests.isReturnDefaultValues = true`，在纯 JVM 单测里调用会抛
 * `Method ... not mocked`。因此这里只钉死 probe 依赖的两个解析函数与响应对象语义。
 */
class RangeProbeTest {

    // ---------- parseContentRangeTotal ----------

    @Test
    fun `parseContentRangeTotal 解析标准 206 响应头`() {
        assertEquals(12_345L, parseContentRangeTotal("bytes 0-0/12345"))
    }

    @Test
    fun `parseContentRangeTotal 解析不同起点与总长`() {
        assertEquals(1_000L, parseContentRangeTotal("bytes 100-199/1000"))
        assertEquals(5_678L, parseContentRangeTotal("bytes 12-34/5678"))
    }

    @Test
    fun `parseContentRangeTotal 总长为星号时返回 null`() {
        assertNull(parseContentRangeTotal("bytes 0-0/*"))
        assertNull(parseContentRangeTotal("bytes */*"))
    }

    @Test
    fun `parseContentRangeTotal 总长为 0 或负数时返回 null`() {
        // 0 被视作无效：调用方应回退到 Content-Length，而不是把总长当 0。
        assertNull(parseContentRangeTotal("bytes 0-0/0"))
        assertNull(parseContentRangeTotal("bytes 0-0/-5"))
    }

    @Test
    fun `parseContentRangeTotal 总长不是数字时返回 null`() {
        assertNull(parseContentRangeTotal("bytes 0-0/abc"))
        assertNull(parseContentRangeTotal("bytes 0-0/12345.5"))
    }

    @Test
    fun `parseContentRangeTotal 缺少斜杠或以斜杠结尾时返回 null`() {
        assertNull(parseContentRangeTotal("bytes 0-0"))
        assertNull(parseContentRangeTotal("bytes 0-0/"))
    }

    @Test
    fun `parseContentRangeTotal 空白或 null 输入返回 null`() {
        assertNull(parseContentRangeTotal(null))
        assertNull(parseContentRangeTotal(""))
        assertNull(parseContentRangeTotal("   "))
    }

    @Test
    fun `parseContentRangeTotal 总长两侧允许空白`() {
        assertEquals(12_345L, parseContentRangeTotal("bytes 0-0/ 12345 "))
    }

    @Test
    fun `parseContentRangeTotal 多个斜杠时只取最后一个斜杠之后的内容`() {
        assertNull(parseContentRangeTotal("bytes 0-0/12345/extra"))
        assertEquals(6_789L, parseContentRangeTotal("bytes 0-0/12345/6789"))
    }

    @Test
    fun `parseContentRangeTotal 支持 1TiB 量级的总长`() {
        assertEquals(1_099_511_627_776L, parseContentRangeTotal("bytes 0-0/1099511627776"))
    }

    @Test
    fun `parseContentRangeTotal 只有斜杠与数字时也能解析`() {
        // 函数不校验 "bytes " 前缀（按 lastIndexOf('/') 切分），这里记录真实行为。
        assertEquals(12_345L, parseContentRangeTotal("/12345"))
    }

    // ---------- parseContentRangeStart ----------

    @Test
    fun `parseContentRangeStart 解析标准 206 响应头`() {
        assertEquals(100L, parseContentRangeStart("bytes 100-199/1000"))
        assertEquals(12L, parseContentRangeStart("bytes 12-34/5678"))
    }

    @Test
    fun `parseContentRangeStart 起点为 0 时返回 0`() {
        assertEquals(0L, parseContentRangeStart("bytes 0-0/12345"))
        assertEquals(0L, parseContentRangeStart("bytes 0-0"))
    }

    @Test
    fun `parseContentRangeStart 总长未知或缺失时仍能取起点`() {
        assertEquals(0L, parseContentRangeStart("bytes 0-0/*"))
        assertEquals(100L, parseContentRangeStart("bytes 100-199"))
    }

    @Test
    fun `parseContentRangeStart 忽略输入两侧空白`() {
        assertEquals(100L, parseContentRangeStart("  bytes 100-199/1000 "))
        assertEquals(0L, parseContentRangeStart("   bytes 0-0/12345   "))
    }

    @Test
    fun `parseContentRangeStart 缺少 bytes 前缀或空格时返回 null`() {
        assertNull(parseContentRangeStart("bytes100-199/1000"))
        assertNull(parseContentRangeStart("100-199/1000"))
    }

    @Test
    fun `parseContentRangeStart 起点为负或非数字时返回 null`() {
        assertNull(parseContentRangeStart("bytes -1-5/100"))
        assertNull(parseContentRangeStart("bytes abc-199/1000"))
    }

    @Test
    fun `parseContentRangeStart 没有连字符时返回 null`() {
        assertNull(parseContentRangeStart("bytes 100/1000"))
    }

    @Test
    fun `parseContentRangeStart 空白或 null 输入返回 null`() {
        assertNull(parseContentRangeStart(null))
        assertNull(parseContentRangeStart(""))
        assertNull(parseContentRangeStart("   "))
    }

    @Test
    fun `parseContentRangeStart 连字符前后允许空白`() {
        assertEquals(100L, parseContentRangeStart("bytes 100 - 199/1000"))
    }

    @Test
    fun `parseContentRangeStart 只有 bytes 令牌时返回 null`() {
        assertNull(parseContentRangeStart("bytes"))
        assertNull(parseContentRangeStart("bytes   "))
    }

    // ---------- HttpHead.acceptsByteRanges ----------

    private fun head(acceptRanges: String?): HttpHead = HttpHead(
        code = HTTP_PARTIAL_CONTENT,
        contentLength = 1L,
        acceptRanges = acceptRanges,
        contentRange = "bytes 0-0/100",
        etag = null,
        lastModified = null,
    )

    @Test
    fun `HttpHead acceptsByteRanges 对 bytes 大小写不敏感`() {
        assertTrue(head("bytes").acceptsByteRanges)
        assertTrue(head("Bytes").acceptsByteRanges)
        assertTrue(head("BYTES").acceptsByteRanges)
    }

    @Test
    fun `HttpHead acceptsByteRanges 接受包含 bytes 的列表`() {
        assertTrue(head("bytes, none").acceptsByteRanges)
        assertTrue(head("none, bytes").acceptsByteRanges)
        assertTrue(head(" bytes ").acceptsByteRanges)
    }

    @Test
    fun `HttpHead acceptsByteRanges 对 none 空串与 null 返回 false`() {
        assertFalse(head("none").acceptsByteRanges)
        assertFalse(head("").acceptsByteRanges)
        assertFalse(head(null).acceptsByteRanges)
        assertFalse(head("byte").acceptsByteRanges)
    }

    // ---------- HttpStream.close ----------

    @Test
    fun `HttpStream close 同时关闭底层流与响应句柄`() {
        var streamClosed = 0
        var closerCalls = 0
        val httpStream = HttpStream(
            code = HTTP_PARTIAL_CONTENT,
            contentLength = 1L,
            contentRange = "bytes 0-0/10",
            stream = object : InputStream() {
                override fun read(): Int = -1
                override fun close() {
                    streamClosed++
                }
            },
            closer = { closerCalls++ },
        )

        httpStream.close()

        assertEquals(1, streamClosed)
        assertEquals(1, closerCalls)
    }

    @Test
    fun `HttpStream 底层流为空时仍调用响应句柄`() {
        var closerCalls = 0
        val httpStream = HttpStream(
            code = HTTP_RANGE_NOT_SATISFIABLE,
            contentLength = 0L,
            contentRange = null,
            stream = null,
            closer = { closerCalls++ },
        )

        httpStream.close()

        assertEquals(1, closerCalls)
    }

    @Test
    fun `HttpStream 响应句柄为空时仍关闭底层流`() {
        var streamClosed = 0
        val httpStream = HttpStream(
            code = HTTP_PARTIAL_CONTENT,
            contentLength = 1L,
            contentRange = null,
            stream = object : InputStream() {
                override fun read(): Int = -1
                override fun close() {
                    streamClosed++
                }
            },
        )

        httpStream.close()

        assertEquals(1, streamClosed)
    }

    @Test
    fun `HttpStream 底层流关闭抛异常时仍释放响应句柄并向上抛出`() {
        var closerCalls = 0
        val httpStream = HttpStream(
            code = HTTP_PARTIAL_CONTENT,
            contentLength = 1L,
            contentRange = null,
            stream = object : InputStream() {
                override fun read(): Int = -1
                override fun close() {
                    throw IOException("close failed")
                }
            },
            closer = { closerCalls++ },
        )

        var caught: IOException? = null
        try {
            httpStream.close()
        } catch (e: IOException) {
            caught = e
        }

        assertEquals("close failed", caught?.message)
        assertEquals(1, closerCalls)
    }

    // ---------- 常量约定 ----------

    @Test
    fun `RangeProbe 未知总长与 bytes 常量约定`() {
        assertEquals(-1L, RangeProbe.UNKNOWN_TOTAL)
        assertEquals("bytes", RangeProbe.ACCEPT_RANGES_BYTES)
    }

    @Test
    fun `HTTP 状态码与直链失效标记常量约定`() {
        assertEquals(200, HTTP_OK)
        assertEquals(206, HTTP_PARTIAL_CONTENT)
        assertEquals(401, HTTP_UNAUTHORIZED)
        assertEquals(403, HTTP_FORBIDDEN)
        assertEquals(416, HTTP_RANGE_NOT_SATISFIABLE)
        assertEquals("http_401_or_403", DETAIL_URL_EXPIRED)
    }
}
