package dev.r1reborn.agent0.core

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** A scheduler on virtual time, so holds and very long presses are tested without waiting. */
class VirtualScheduler : SideButtonGestures.Scheduler {
    var now = 0L
    private val tasks = mutableListOf<Triple<Long, Int, () -> Unit>>()
    private var seq = 0

    override fun schedule(delayMs: Long, action: () -> Unit): SideButtonGestures.Cancellable {
        val t = Triple(now + delayMs, seq++, action)
        tasks += t
        return SideButtonGestures.Cancellable { tasks.remove(t) }
    }

    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = tasks.filter { it.first <= end }.minWithOrNull(compareBy({ it.first }, { it.second })) ?: break
            tasks.remove(next)
            now = next.first
            next.third()
        }
        now = end
    }

    val pending: Int get() = tasks.size
}

class SideButtonGesturesTest {
    private lateinit var clock: VirtualScheduler
    private val events = mutableListOf<String>()
    private var holdAllowed = true
    private lateinit var g: SideButtonGestures

    @Before
    fun setUp() {
        clock = VirtualScheduler()
        events.clear()
        holdAllowed = true
        g = SideButtonGestures(clock, { holdAllowed }, object : SideButtonGestures.Listener {
            override fun onTap() { events += "tap" }
            override fun onHoldStart() { events += "holdStart" }
            override fun onHoldEnd() { events += "holdEnd" }
            override fun onHoldCancel() { events += "holdCancel" }
            override fun onHoldIgnored() { events += "ignored" }
            override fun onVeryLongPress() { events += "veryLong" }
        })
    }

    @Test
    fun shortPressIsTap() {
        g.down()
        clock.advance(120)
        g.up()
        assertEquals(listOf("tap"), events)
        assertEquals(SideButtonGestures.State.IDLE, g.state)
        assertEquals(0, clock.pending)
    }

    @Test
    fun releaseJustBeforeHoldIsStillTap() {
        g.down()
        clock.advance(349)
        g.up()
        assertEquals(listOf("tap"), events)
    }

    @Test
    fun holdAt350msStartsTalkAndReleaseSends() {
        g.down()
        clock.advance(350)
        assertEquals(listOf("holdStart"), events)
        assertEquals(SideButtonGestures.State.TALKING, g.state)
        clock.advance(20_000)
        g.up()
        assertEquals(listOf("holdStart", "holdEnd"), events)
    }

    @Test
    fun talkHoldNeverBecomesPowerMenu() {
        g.down()
        clock.advance(60_000)
        g.up()
        assertEquals(listOf("holdStart", "holdEnd"), events)
    }

    @Test
    fun holdIgnoredWhileRecording() {
        holdAllowed = false
        g.down()
        clock.advance(2_000)
        g.up()
        assertEquals(listOf("ignored"), events)
        assertEquals(0, clock.pending)
    }

    @Test
    fun ignoredHoldKeptDownBecomesVeryLongPress() {
        holdAllowed = false
        g.down()
        clock.advance(7_999)
        assertEquals(listOf("ignored"), events)
        clock.advance(1)
        assertEquals(listOf("ignored", "veryLong"), events)
        g.up()
        assertEquals(listOf("ignored", "veryLong"), events)
    }

    @Test
    fun duplicateDownIsIgnored() {
        g.down()
        clock.advance(100)
        g.down() // second input path or auto repeat
        clock.advance(100)
        g.up()
        assertEquals(listOf("tap"), events)
        assertEquals(0, clock.pending)
    }

    @Test
    fun upWithoutDownDoesNothing() {
        g.up()
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun cancelDuringTalkCancelsWithoutSend() {
        g.down()
        clock.advance(500)
        g.cancel()
        g.up()
        assertEquals(listOf("holdStart", "holdCancel"), events)
    }

    @Test
    fun cancelBeforeHoldProducesNothing() {
        g.down()
        clock.advance(100)
        g.cancel()
        clock.advance(1_000)
        g.up()
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun holdDecisionUsesStateAtHoldTime() {
        holdAllowed = true
        g.down()
        holdAllowed = false // recording started between press and 350 ms
        clock.advance(400)
        g.up()
        assertEquals(listOf("ignored"), events)
    }

    @Test
    fun twoTapsInARow() {
        repeat(2) {
            g.down()
            clock.advance(80)
            g.up()
            clock.advance(80)
        }
        assertEquals(listOf("tap", "tap"), events)
    }
}
