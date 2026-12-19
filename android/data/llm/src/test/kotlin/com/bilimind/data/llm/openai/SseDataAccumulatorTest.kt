package com.bilimind.data.llm.openai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SseDataAccumulatorTest {

    @Test
    fun `single complete json data line is emitted immediately without blank separator`() {
        val accumulator = SseDataAccumulator()
        val payloads = accumulator.onLine("""data: {"choices":[{"delta":{"content":"你好"}}]}""")
        assertEquals(1, payloads.size)
        assertTrue(payloads[0].contains("你好"))
    }

    @Test
    fun `multi line data payloads accumulate until blank line`() {
        val accumulator = SseDataAccumulator()
        assertTrue(accumulator.onLine("""data: {"choices":[""").isEmpty())
        assertTrue(accumulator.onLine("""data: [{"delta":{"content":"hi"}}]}""").isEmpty())
        val payloads = accumulator.onLine("")
        assertEquals(1, payloads.size)
        assertEquals(
            """{"choices":[""" + "\n" + """[{"delta":{"content":"hi"}}]}""",
            payloads[0],
        )
    }

    @Test
    fun `done marker is emitted immediately and flushes pending data`() {
        val accumulator = SseDataAccumulator()
        assertTrue(accumulator.onLine("""data: {"choices":[""").isEmpty())
        val payloads = accumulator.onLine("data: [DONE]")
        assertEquals(2, payloads.size)
        assertTrue(payloads.last() == "[DONE]")
        assertTrue(accumulator.flush().isEmpty())
    }

    @Test
    fun `bom comment and event field are ignored`() {
        val accumulator = SseDataAccumulator()
        assertTrue(accumulator.onLine("\uFEFF: keep-alive").isEmpty())
        assertTrue(accumulator.onLine("event: message").isEmpty())
        val payloads = accumulator.onLine("\uFEFFdata: [DONE]")
        assertEquals(listOf("[DONE]"), payloads)
    }

    @Test
    fun `flush returns payload left without trailing blank line`() {
        val accumulator = SseDataAccumulator()
        assertTrue(accumulator.onLine("""data: {"choices":[""").isEmpty())
        val payloads = accumulator.flush()
        assertEquals(1, payloads.size)
        assertTrue(payloads[0].startsWith("{"))
        assertTrue(accumulator.flush().isEmpty())
    }
}
