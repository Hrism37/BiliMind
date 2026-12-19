package com.bilimind.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompletionExitControllerTest {

    private class FakeScheduler : CompletionExitController.Scheduler {
        data class Task(val delayMs: Long, val action: () -> Unit, var cancelled: Boolean = false)

        val tasks = mutableListOf<Task>()

        override fun schedule(
            delayMs: Long,
            action: () -> Unit,
        ): CompletionExitController.CancelHandle {
            val task = Task(delayMs, action)
            tasks += task
            return CompletionExitController.CancelHandle { task.cancelled = true }
        }
    }

    private var now = 1_000L
    private var kills = 0
    private val scheduler = FakeScheduler()

    private fun controller() = CompletionExitController(
        clock = { now },
        scheduler = scheduler,
        killApp = { kills++ },
        timeoutMs = 60_000L,
    )

    @Test
    fun `background notification schedules one minute exit`() {
        val c = controller()
        c.onAppBackgrounded()
        c.onCompletionNotificationPosted()
        assertEquals(1, scheduler.tasks.size)
        assertEquals(60_000L, scheduler.tasks.single().delayMs)
        assertTrue(c.hasPendingExit)
        assertEquals(now, c.lastCompletionNotificationPostedAt)

        scheduler.tasks.single().action()
        assertEquals(1, kills)
        assertFalse(c.hasPendingExit)
    }

    @Test
    fun `foreground notification never schedules exit`() {
        val c = controller()
        c.onAppForegrounded()
        c.onCompletionNotificationPosted()
        assertTrue(scheduler.tasks.isEmpty())
        assertFalse(c.hasPendingExit)
        assertEquals(0, kills)
        assertEquals(now, c.lastCompletionNotificationPostedAt)
    }

    @Test
    fun `returning to foreground cancels pending exit`() {
        val c = controller()
        c.onAppBackgrounded()
        c.onCompletionNotificationPosted()
        val task = scheduler.tasks.single()
        c.onAppForegrounded()
        assertTrue(task.cancelled)
        assertFalse(c.hasPendingExit)
        // 即使已排队的回调仍被触发，也不能杀进程
        task.action()
        assertEquals(0, kills)
    }

    @Test
    fun `backgrounding again does not re-arm after cancellation`() {
        val c = controller()
        c.onAppBackgrounded()
        c.onCompletionNotificationPosted()
        c.onAppForegrounded()
        c.onAppBackgrounded()
        assertEquals(1, scheduler.tasks.size)
        assertFalse(c.hasPendingExit)
    }

    @Test
    fun `second background notification resets timer and stale callback is ignored`() {
        val c = controller()
        c.onAppBackgrounded()
        c.onCompletionNotificationPosted()
        val first = scheduler.tasks.first()

        now = 30_000L
        c.onCompletionNotificationPosted()
        val second = scheduler.tasks.last()
        assertEquals(2, scheduler.tasks.size)
        assertTrue(first.cancelled)
        assertEquals(now, c.lastCompletionNotificationPostedAt)

        first.action() // 旧计时器即使漏取消也不应杀掉
        assertEquals(0, kills)
        assertTrue(c.hasPendingExit)

        second.action()
        assertEquals(1, kills)
    }

    @Test
    fun `foreground notification while a timer is pending cancels it`() {
        val c = controller()
        c.onAppBackgrounded()
        c.onCompletionNotificationPosted()
        val task = scheduler.tasks.single()
        c.onAppForegrounded()
        c.onCompletionNotificationPosted()
        assertTrue(task.cancelled)
        assertFalse(c.hasPendingExit)
        assertNotNull(c.lastCompletionNotificationPostedAt)
        assertEquals(1, scheduler.tasks.size)
        task.action()
        assertEquals(0, kills)
    }

    @Test
    fun `no notification means no pending exit`() {
        val c = controller()
        c.onAppBackgrounded()
        assertFalse(c.hasPendingExit)
        assertNull(c.lastCompletionNotificationPostedAt)
        assertTrue(scheduler.tasks.isEmpty())
    }

    @Test
    fun `default timeout is one minute`() {
        assertEquals(60_000L, CompletionExitController.DEFAULT_TIMEOUT_MS)
    }
}
