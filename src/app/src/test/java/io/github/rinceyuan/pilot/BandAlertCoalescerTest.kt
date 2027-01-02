package io.github.rinceyuan.pilot.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BandAlertCoalescerTest {
    @Test
    fun repeatWithinWindowIsDropped_hostPrefixIgnored_laterRepeatSent() {
        val c = BandAlertCoalescer(dedupMs = 30_000L)
        assertEquals(BandAlertCoalescer.Offer.QUEUED_FIRST, c.offer("已完成 · A", "done", 0L))
        assertEquals("已完成 · A" to "done", c.drain()?.let { it.title to it.body })
        assertEquals(BandAlertCoalescer.Offer.DUPLICATE, c.offer("[PC] 已完成 · A", "done", 5_000L))
        assertNull(c.drain())
        assertEquals(BandAlertCoalescer.Offer.QUEUED_FIRST, c.offer("已完成 · A", "done", 31_000L))
    }

    @Test
    fun alertsArrivingTogetherAreSentAsOne() {
        val c = BandAlertCoalescer()
        assertEquals(BandAlertCoalescer.Offer.QUEUED_FIRST, c.offer("[PC] 已完成 · A", "x", 0L))
        assertEquals(BandAlertCoalescer.Offer.QUEUED, c.offer("[PC] 已完成 · B", "y", 10L))
        assertEquals("2 个会话有更新" to "已完成 · A\n已完成 · B", c.drain()?.let { it.title to it.body })
    }

    @Test
    fun drainedNotificationNamesItsSessionOnlyWhenThereIsOne() {
        val c = BandAlertCoalescer()
        c.offer("已完成 · A", "x", 0L, sid = "a")
        assertEquals("a", c.drain()?.sid)
        c.offer("已完成 · A", "y", 1L, sid = "a")
        c.offer("已完成 · B", "z", 2L, sid = "b")
        assertNull("a batch of several opens the list", c.drain()?.sid)
    }

    @Test
    fun anAlertThatNeverReachedTheBandIsNotADuplicateOfItself() {
        val c = BandAlertCoalescer(dedupMs = 30_000L)
        c.offer("已完成 · A", "done", 0L)
        c.notSent(c.drain()!!, 1_000L)
        assertEquals(BandAlertCoalescer.Offer.QUEUED_FIRST, c.offer("已完成 · A", "done", 5_000L))
    }

    @Test
    fun twoSessionsWithOneTitleBothAlert() {
        val c = BandAlertCoalescer(dedupMs = 30_000L)
        val generic = "后台会话已完成运行 · 点击直达"
        assertEquals(BandAlertCoalescer.Offer.QUEUED_FIRST, c.offer("[PC] 已完成 · Copilot 会话", generic, 0L, sid = "a"))
        c.sent(c.drain()!!)
        assertEquals(BandAlertCoalescer.Offer.QUEUED_FIRST, c.offer("[NAS] 已完成 · Copilot 会话", generic, 1_000L, sid = "b"))
        assertEquals(BandAlertCoalescer.Offer.DUPLICATE, c.offer("已完成 · Copilot 会话", generic, 2_000L, sid = "b"))
    }

    @Test
    fun aSessionsNewerAlertReplacesItsQueuedOne() {
        val c = BandAlertCoalescer()
        assertEquals(BandAlertCoalescer.Offer.QUEUED_FIRST, c.offer("待处理 · A", "x", 0L, sid = "a"))
        assertEquals(BandAlertCoalescer.Offer.QUEUED, c.offer("已完成 · A", "y", 10L, sid = "a"))
        val d = c.drain()!!
        assertEquals("已完成 · A" to "y", d.title to d.body)
        assertEquals("a", d.sid)
    }

    @Test
    fun aRepeatWhileItsNotificationFailsIsSentAfterAll() {
        val c = BandAlertCoalescer(dedupMs = 30_000L)
        c.offer("已完成 · A", "done", 0L, sid = "a")
        val d = c.drain()!!
        assertEquals(BandAlertCoalescer.Offer.DUPLICATE, c.offer("[PC] 已完成 · A", "done", 3_000L, sid = "a"))
        assertTrue(c.notSent(d, 10_000L))
        assertEquals("[PC] 已完成 · A", c.drain()?.title)
        // Sent fine: a repeat while on its way stays a duplicate.
        c.offer("已完成 · B", "done", 20_000L, sid = "b")
        val ok = c.drain()!!
        assertEquals(BandAlertCoalescer.Offer.DUPLICATE, c.offer("已完成 · B", "done", 21_000L, sid = "b"))
        c.sent(ok)
        assertNull(c.drain())
    }
}