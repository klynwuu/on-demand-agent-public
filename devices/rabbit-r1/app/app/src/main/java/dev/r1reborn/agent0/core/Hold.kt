package dev.r1reborn.agent0.core

/**
 * Nothing of a recording leaves the R1 before it has ended and the owner has had [GRACE_MS] to
 * change their mind (spec 0.4.0 section 2). Its files and the photos taken during it are held:
 * every such row carries the recording's group and a `hold_until_ms` on the elapsedRealtime clock,
 * [WHILE_RECORDING] while it runs, the end of the grace once it stopped, and [NONE] when it may go.
 *
 * Holds only live as long as the process: a recording cannot outlive its process, so at every
 * process start all holds are let go and whatever is there is sent normally (crash, reboot,
 * update). Nothing is ever stranded.
 */
object HoldRule {
    const val GRACE_MS = 10_000L
    const val NONE = 0L
    const val WHILE_RECORDING = Long.MAX_VALUE

    /** How a recording ended. */
    enum class Stop {
        /** The stop key or the notification's stop: the owner gets the grace. */
        ASKED,

        /** Paused for too long; stopped and saved like a stop, grace included. */
        PAUSE_TIMEOUT,

        /** Stopped on its own with an alert (microphone gone, space, length limit): sent at once. */
        AUTOMATIC,
    }

    /** The hold once the recording stopped at [nowElapsed]. */
    fun afterStop(stop: Stop, nowElapsed: Long): Long = when (stop) {
        Stop.ASKED, Stop.PAUSE_TIMEOUT -> nowElapsed + GRACE_MS
        Stop.AUTOMATIC -> NONE
    }

    fun held(until: Long, nowElapsed: Long): Boolean = until > nowElapsed

    /** Whole seconds left in a grace, rounded up ("sending in 10 s"); 0 when it is over or still recording. */
    fun secondsLeft(until: Long, nowElapsed: Long): Int =
        if (until == WHILE_RECORDING || until <= nowElapsed) 0 else ((until - nowElapsed + 999) / 1000).toInt()

    /** How long until the first of [untils] runs out on its own; null if none will (none, or still recording). */
    fun wakeInMs(untils: Iterable<Long>, nowElapsed: Long): Long? =
        untils.filter { it != WHILE_RECORDING && it > nowElapsed }.minOrNull()?.let { it - nowElapsed }
}

/**
 * The holds of the recordings of this process, by group. Pure bookkeeping; the app keeps the rows
 * in step (rec.Holds) and calls this under one lock, so a row is always written with the value the
 * book has at that moment.
 */
class HoldBook {
    enum class State {
        /** Still recording (or paused). */
        RECORDING,

        /** Stopped; the grace is running. */
        GRACE,

        /** Let go: sent, or being sent. */
        SENDING,

        /** Thrown away; nothing was sent. */
        DISCARDED,
    }

    private val until = HashMap<String, Long>()
    private val discarded = HashSet<String>()

    fun begin(group: String) {
        discarded.remove(group)
        until[group] = HoldRule.WHILE_RECORDING
    }

    /** The recording stopped; returns the hold its rows get now. Unknown or finished groups stay let go. */
    fun stop(group: String, stop: HoldRule.Stop, nowElapsed: Long): Long {
        val was = until[group] ?: return HoldRule.NONE
        if (was != HoldRule.WHILE_RECORDING) return was
        val next = HoldRule.afterStop(stop, nowElapsed)
        until[group] = next
        return next
    }

    /** "Send now": let go at once. False if it was not held any more (or thrown away). */
    fun sendNow(group: String, nowElapsed: Long): Boolean {
        if (group in discarded) return false
        val was = until[group] ?: return false
        if (!HoldRule.held(was, nowElapsed)) return false
        until[group] = HoldRule.NONE
        return true
    }

    /**
     * Thrown away. Only while still held: once the grace is over (or "send now"), uploading may have
     * begun and nothing is deleted any more. True if it is now discarded.
     */
    fun discard(group: String, nowElapsed: Long): Boolean {
        if (group in discarded) return true
        val was = until[group] ?: return false
        if (!HoldRule.held(was, nowElapsed)) {
            // Seen running out: from here on it stays let go.
            until[group] = HoldRule.NONE
            return false
        }
        discarded += group
        until[group] = HoldRule.WHILE_RECORDING
        return true
    }

    /**
     * The uploader is about to send a row of [group]: false while it is held or thrown away. Once
     * claimed it stays let go, so a discard that comes a moment later is refused instead of
     * deleting a file that is being sent. Groups this process does not know are sent normally.
     */
    fun claim(group: String, nowElapsed: Long): Boolean {
        if (group in discarded) return false
        val u = until[group] ?: return true
        if (HoldRule.held(u, nowElapsed)) return false
        until[group] = HoldRule.NONE
        return true
    }

    fun state(group: String, nowElapsed: Long): State? {
        if (group in discarded) return State.DISCARDED
        val u = until[group] ?: return null
        return when {
            u == HoldRule.WHILE_RECORDING -> State.RECORDING
            HoldRule.held(u, nowElapsed) -> State.GRACE
            else -> State.SENDING
        }
    }

    /** The hold a row of [group] written now must carry: what the group has, or none if it is unknown. */
    fun untilFor(group: String): Long = until[group] ?: HoldRule.NONE

    /** Groups whose rows must stay held now: recording, in their grace, or being thrown away. */
    fun held(nowElapsed: Long): Set<String> = until.filter { (g, u) -> g in discarded || HoldRule.held(u, nowElapsed) }.keys

    /** Groups whose grace is running, for the uploader's next wake. */
    fun graceEnds(nowElapsed: Long): List<Long> =
        until.filter { (g, u) -> g !in discarded && u != HoldRule.WHILE_RECORDING && HoldRule.held(u, nowElapsed) }.values.toList()
}

/**
 * Time of a recording that can be paused: what counts is the time it was running. Paused time is
 * not counted, and a pause longer than [maxPauseMs] ends the recording (saved).
 */
class PauseClock(val maxPauseMs: Long = MAX_PAUSE_MS) {
    private var startedAt = 0L
    private var pausedTotal = 0L
    private var pausedAt = -1L

    val paused: Boolean get() = pausedAt >= 0

    fun start(nowElapsed: Long) {
        startedAt = nowElapsed
        pausedTotal = 0
        pausedAt = -1
    }

    /** False if it was paused already. */
    fun pause(nowElapsed: Long): Boolean {
        if (paused) return false
        pausedAt = nowElapsed
        return true
    }

    /** False if it was not paused. */
    fun resume(nowElapsed: Long): Boolean {
        if (!paused) return false
        pausedTotal += (nowElapsed - pausedAt).coerceAtLeast(0)
        pausedAt = -1
        return true
    }

    /** How long it has been running, pauses left out. */
    fun activeMs(nowElapsed: Long): Long {
        val end = if (paused) pausedAt else nowElapsed
        return (end - startedAt - pausedTotal).coerceAtLeast(0)
    }

    /** How long the current pause has lasted (0 when running). */
    fun pausedForMs(nowElapsed: Long): Long = if (paused) (nowElapsed - pausedAt).coerceAtLeast(0) else 0

    fun timedOut(nowElapsed: Long): Boolean = paused && pausedForMs(nowElapsed) >= maxPauseMs

    /** When the current pause runs out, or null when running. */
    fun timeoutAt(): Long? = if (paused) pausedAt + maxPauseMs else null

    companion object {
        const val MAX_PAUSE_MS = 30 * 60_000L
    }
}

/**
 * A destructive key that needs a second tap ("tap again" to discard): the first tap arms it for [windowMs],
 * the second within that time goes through. Anything else, or the time running out, disarms it.
 */
class TwoTapConfirm(val windowMs: Long = WINDOW_MS) {
    private var armedAt = -1L

    fun armed(nowMs: Long): Boolean = armedAt >= 0 && nowMs - armedAt in 0 until windowMs

    /** A tap: true if this one confirms; otherwise it arms. */
    fun tap(nowMs: Long): Boolean {
        if (armed(nowMs)) {
            armedAt = -1
            return true
        }
        armedAt = nowMs
        return false
    }

    fun disarm() {
        armedAt = -1
    }

    companion object {
        const val WINDOW_MS = 3_000L
    }
}

/**
 * One tap or two on the recording screen's photo key: a second tap within [windowMs] of the first
 * means a selfie and is decided at once; otherwise the first tap is decided when the time is up.
 * Time is injected (the same scheduler as the side button), so it is tested without Android.
 */
class TapCounter(
    private val scheduler: SideButtonGestures.Scheduler,
    private val onDecided: (taps: Int) -> Unit,
    val windowMs: Long = WINDOW_MS,
) {
    private var count = 0
    private var timer: SideButtonGestures.Cancellable? = null

    /** A first tap is waiting for a possible second one. */
    val waiting: Boolean get() = count > 0

    fun tap() {
        count++
        if (count == 1) {
            timer = scheduler.schedule(windowMs) { decide() }
        } else {
            timer?.cancel()
            decide()
        }
    }

    /** Forgets a tap that is still waiting. */
    fun cancel() {
        timer?.cancel()
        timer = null
        count = 0
    }

    private fun decide() {
        val n = count.coerceAtMost(2)
        timer = null
        count = 0
        if (n > 0) onDecided(n)
    }

    companion object {
        const val WINDOW_MS = 350L
    }
}
