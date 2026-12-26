package dev.r1reborn.agent0.core

/**
 * Turns the side button's raw press and release edges into the gestures of spec-v1 section 2.
 *
 * - Released before [holdMs]: [Listener.onTap].
 * - Still down at [holdMs] and [holdAllowed] says yes: [Listener.onHoldStart], then
 *   [Listener.onHoldEnd] on release. This is "hold to talk".
 * - Still down at [holdMs] while [holdAllowed] says no (recording or filming): the press is
 *   ignored, release does nothing ([Listener.onHoldIgnored] is informational). If such an ignored
 *   press is kept down until [veryLongMs], [Listener.onVeryLongPress] fires: the power-menu route.
 *   A talk hold never turns into a power-menu press, so long questions are safe.
 * - [cancel] drops the gesture; an active talk gets [Listener.onHoldCancel].
 *
 * Pure logic. Time and scheduling are injected so it can be unit tested without Android.
 * Not thread safe: call everything from one thread (the app's main thread).
 */
class SideButtonGestures(
    private val scheduler: Scheduler,
    private val holdAllowed: () -> Boolean,
    private val listener: Listener,
    val holdMs: Long = HOLD_MS,
    val veryLongMs: Long = VERY_LONG_MS,
) {
    fun interface Cancellable {
        fun cancel()
    }

    fun interface Scheduler {
        fun schedule(delayMs: Long, action: () -> Unit): Cancellable
    }

    interface Listener {
        fun onTap()
        fun onHoldStart()
        fun onHoldEnd()
        fun onHoldCancel() {}
        fun onHoldIgnored() {}
        fun onVeryLongPress() {}
    }

    enum class State { IDLE, PRESSED, TALKING, IGNORED, VERY_LONG }

    var state: State = State.IDLE
        private set

    private var timer: Cancellable? = null

    /** A press edge. A second down without an up in between (auto-repeat, two input paths) is ignored. */
    fun down() {
        if (state != State.IDLE) return
        state = State.PRESSED
        timer = scheduler.schedule(holdMs) { onHoldTimer() }
    }

    /** A release edge. */
    fun up() {
        val was = state
        clearTimer()
        state = State.IDLE
        when (was) {
            State.PRESSED -> listener.onTap()
            State.TALKING -> listener.onHoldEnd()
            State.IGNORED, State.VERY_LONG, State.IDLE -> Unit
        }
    }

    /** Abandons the current press without producing a tap or a send. */
    fun cancel() {
        val was = state
        clearTimer()
        state = State.IDLE
        if (was == State.TALKING) listener.onHoldCancel()
    }

    private fun onHoldTimer() {
        timer = null
        if (state != State.PRESSED) return
        if (holdAllowed()) {
            state = State.TALKING
            listener.onHoldStart()
        } else {
            state = State.IGNORED
            listener.onHoldIgnored()
            timer = scheduler.schedule((veryLongMs - holdMs).coerceAtLeast(0)) { onVeryLongTimer() }
        }
    }

    private fun onVeryLongTimer() {
        timer = null
        if (state != State.IGNORED) return
        state = State.VERY_LONG
        listener.onVeryLongPress()
    }

    private fun clearTimer() {
        timer?.cancel()
        timer = null
    }

    companion object {
        const val HOLD_MS = 350L
        const val VERY_LONG_MS = 8_000L
    }
}
