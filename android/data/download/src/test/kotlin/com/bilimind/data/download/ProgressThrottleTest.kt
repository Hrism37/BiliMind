package com.bilimind.data.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ProgressThrottle] / [TimeGate] 的纯 JVM 单测。
 *
 * 两者都注入 `clock: () -> Long`，用假时钟驱动，不依赖 `Thread.sleep`、不碰 Android。
 * 重点钉死「时间 OR 百分比」的双门限语义与边界：
 * - 首次调用永远放行（否则 UI 前 200ms 没有任何进度）；
 * - 时间差恰好等于 interval 才放行（199ms 不放、200ms 放）；
 * - 百分比按「相对上次放行时」的增量算，而不是累计进度；
 * - 时间或百分比任一放行后，时间戳与字节数同时刷新（即百分比放行会重置 200ms 窗口）；
 * - totalBytes <= 0 时退化为纯时间节流。
 *
 * 源码没有 force 方法；下载完成时的 100% 上报由 ChunkedDownloader 在标块完成时无条件
 * 调用 updateProgress 完成，不经过本闸门，所以这里用「0 → total 的 100% 增量」验证
 * 「完成时必发」这一语义。
 */
class ProgressThrottleTest {

    // ---------- ProgressThrottle：时间门限 ----------

    @Test
    fun `首次调用无条件放行即使已下载字节为 0`() {
        var now = 1_000L
        val throttle = ProgressThrottle(totalBytes = 10_000L, clock = { now })
        assertTrue(throttle.shouldEmit(0L))
        // 时间未推进、进度未变 → 不放行
        assertFalse(throttle.shouldEmit(0L))
    }

    @Test
    fun `时间门限边界为 199ms 不放行 200ms 放行`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = 1_000_000L, clock = { now })
        assertTrue(throttle.shouldEmit(0L))

        now = 199L
        assertFalse(throttle.shouldEmit(0L))

        now = 200L
        assertTrue(throttle.shouldEmit(0L))

        // 放行后重新计时，而不是沿用第一次的时间戳
        now = 399L
        assertFalse(throttle.shouldEmit(0L))

        now = 400L
        assertTrue(throttle.shouldEmit(0L))
    }

    // ---------- ProgressThrottle：百分比门限 ----------

    @Test
    fun `百分比门限在时间不动时每前进 1% 放行一次`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = 1_000L, clock = { now })
        assertTrue(throttle.shouldEmit(0L))

        assertFalse(throttle.shouldEmit(9L))  // 0.9% < 1%
        assertTrue(throttle.shouldEmit(10L))  // 恰好 1.0%
        assertFalse(throttle.shouldEmit(19L)) // 距上次 0.9% < 1%
        assertTrue(throttle.shouldEmit(20L))  // 距上次恰好 1.0%
    }

    @Test
    fun `进度一次大幅跳跃时百分比门限立即放行`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = 1_000L, clock = { now })
        assertTrue(throttle.shouldEmit(0L))
        assertTrue(throttle.shouldEmit(500L)) // 一次跳到 50%
        assertFalse(throttle.shouldEmit(500L))
    }

    @Test
    fun `百分比放行会重置时间窗口`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = 1_000L, clock = { now })
        assertTrue(throttle.shouldEmit(0L))

        now = 100L
        assertTrue(throttle.shouldEmit(100L)) // 10% 触发，时间窗口从 100ms 重新计

        now = 250L
        assertFalse(throttle.shouldEmit(100L)) // 距上次 150ms，进度未变

        now = 300L
        assertTrue(throttle.shouldEmit(100L)) // 距上次 200ms
    }

    // ---------- ProgressThrottle：完成态与退化 ----------

    @Test
    fun `下载完成时的 100% 进度在节流窗口内也必发且只发一次`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = 500L, clock = { now })
        assertTrue(throttle.shouldEmit(0L))

        now = 50L
        assertTrue(throttle.shouldEmit(500L)) // 100% 增量 → 放行
        assertFalse(throttle.shouldEmit(500L)) // 同一时刻同一进度不重复
    }

    @Test
    fun `从 99% 到 100% 的最后一个百分点也会放行`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = 1_000L, clock = { now })
        assertTrue(throttle.shouldEmit(0L))
        assertTrue(throttle.shouldEmit(990L))   // 99% 放行
        assertFalse(throttle.shouldEmit(999L))  // 距上次 0.9% < 1%
        assertTrue(throttle.shouldEmit(1_000L)) // 距上次恰好 1.0%（完成）
    }

    @Test
    fun `totalBytes 为 0 时退化为纯时间节流`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = 0L, clock = { now })
        assertTrue(throttle.shouldEmit(100L))

        now = 199L
        assertFalse(throttle.shouldEmit(1_000_000L)) // 字节暴涨也不放行

        now = 200L
        assertTrue(throttle.shouldEmit(1_000_000L))
    }

    @Test
    fun `totalBytes 为负数时同样只按时间节流`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = -1L, clock = { now })
        assertTrue(throttle.shouldEmit(0L))

        now = 10L
        assertFalse(throttle.shouldEmit(1_000L))

        now = 200L
        assertTrue(throttle.shouldEmit(1_000L))
    }

    // ---------- ProgressThrottle：自定义参数与回退 ----------

    @Test
    fun `自定义 intervalMillis 与 percentStep 生效`() {
        var now = 0L
        val throttle = ProgressThrottle(
            totalBytes = 200L,
            intervalMillis = 500L,
            percentStep = 5.0,
            clock = { now },
        )
        assertTrue(throttle.shouldEmit(0L))

        now = 10L
        assertFalse(throttle.shouldEmit(9L))  // 4.5% < 5%，且 10ms < 500ms
        assertTrue(throttle.shouldEmit(10L))  // 5.0% 到达自定义百分比阈值
        assertFalse(throttle.shouldEmit(10L)) // 时间未到、百分比未变

        now = 509L
        assertFalse(throttle.shouldEmit(10L)) // 距上次放行 499ms < 500ms

        now = 510L
        assertTrue(throttle.shouldEmit(10L))  // 距上次放行 500ms
    }

    @Test
    fun `进度回退不会触发百分比门限但时间门限仍生效`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = 1_000L, clock = { now })
        assertTrue(throttle.shouldEmit(500L)) // 首次放行，记下 50%

        assertFalse(throttle.shouldEmit(400L)) // 负增量不足 1%
        assertFalse(throttle.shouldEmit(499L))

        now = 199L
        assertFalse(throttle.shouldEmit(499L))

        now = 200L
        assertTrue(throttle.shouldEmit(499L)) // 时间门限仍会放行
    }

    @Test
    fun `intervalMillis 为 0 时每次调用都放行`() {
        var now = 0L
        val throttle = ProgressThrottle(totalBytes = 1_000L, intervalMillis = 0L, clock = { now })
        assertTrue(throttle.shouldEmit(0L))
        assertTrue(throttle.shouldEmit(0L))
        assertTrue(throttle.shouldEmit(0L))
    }

    // ---------- TimeGate ----------

    @Test
    fun `TimeGate 首次放行并按间隔重新计时`() {
        var now = 0L
        val gate = TimeGate(intervalMillis = 1_000L, clock = { now })
        assertTrue(gate.allow())
        assertFalse(gate.allow())

        now = 999L
        assertFalse(gate.allow())

        now = 1_000L
        assertTrue(gate.allow())

        now = 1_999L
        assertFalse(gate.allow())

        now = 2_000L
        assertTrue(gate.allow())
    }

    @Test
    fun `TimeGate 被拒绝的调用不刷新时间戳`() {
        var now = 0L
        val gate = TimeGate(intervalMillis = 1_000L, clock = { now })
        assertTrue(gate.allow())

        now = 500L
        assertFalse(gate.allow())

        now = 1_000L
        assertTrue(gate.allow()) // 从 0ms 那次放行起算，而非 500ms 的失败调用
    }

    @Test
    fun `TimeGate intervalMillis 为 0 时恒放行`() {
        var now = 0L
        val gate = TimeGate(intervalMillis = 0L, clock = { now })
        assertTrue(gate.allow())
        assertTrue(gate.allow())
    }

    @Test
    fun `TimeGate 时钟回拨时不会放行`() {
        var now = 1_000L
        val gate = TimeGate(intervalMillis = 1_000L, clock = { now })
        assertTrue(gate.allow())

        now = 500L
        assertFalse(gate.allow())

        now = 1_999L
        assertFalse(gate.allow())

        now = 2_000L
        assertTrue(gate.allow())
    }
}
