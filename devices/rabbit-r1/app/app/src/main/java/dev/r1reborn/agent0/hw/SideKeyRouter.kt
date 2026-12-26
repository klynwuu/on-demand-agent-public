package dev.r1reborn.agent0.hw

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.r1reborn.agent0.core.PressContext
import dev.r1reborn.agent0.core.SideButtonGestures

/** A screen that reacts to the side button while it is in front. */
interface SideKeyTarget {
    /** A tap while this screen is in front; false falls back to the default ([SideKeyRouter.Actions.backgroundTap]). */
    fun onSideTap(): Boolean

    /** Whether holding the button on this screen means "talk to the bot". */
    fun holdTalks(): Boolean = true

    /** The wheel turned one step: -1 up, +1 down. False lets the key through. */
    fun onWheel(direction: Int): Boolean = false
}

/**
 * Feeds side-button edges into [SideButtonGestures] and turns gestures into app actions.
 *
 * Two edge sources: the root evdev reader (every press, screen on or off) and the framework key
 * path (accessibility service or the front activity; screen on only). While the reader is alive it
 * is the only source, so one press is never counted twice.
 */
class SideKeyRouter(context: Context, private val evdev: SideKeys, private val actions: Actions) {
    interface Actions {
        /** A recording or a video is running: holds are ignored. */
        fun busy(): Boolean

        /**
         * A tap that no screen of ours took: another app in front, or [fromScreenOff] (the press
         * came while the screen was off, or had just woken it; then it belongs to no screen).
         */
        fun backgroundTap(fromScreenOff: Boolean)
        fun talkStart()
        fun talkEnd(send: Boolean)
        fun powerMenu()
    }

    private val main = Handler(Looper.getMainLooper())
    private val power = context.getSystemService(PowerManager::class.java)

    /** The screen in front, set by activities in onResume and cleared in onPause. */
    var foreground: SideKeyTarget? = null

    @Volatile private var lastScreenOnMs = 0L

    /**
     * Screen-off broadcast seen, no screen-on one since. During a recording a press from screen off
     * must not count as a press on the screen in front (that would turn the screen off again), and
     * the wake can beat the screen-on broadcast to the app.
     */
    @Volatile private var offSeen = !power.isInteractive

    private var pressTarget: SideKeyTarget? = null

    /** The current press came from screen off (decided at the press, like [pressTarget]). */
    private var pressFromOff = false

    private val gestures = SideButtonGestures(
        scheduler = { delay, action ->
            val r = Runnable { action() }
            main.postDelayed(r, delay)
            SideButtonGestures.Cancellable { main.removeCallbacks(r) }
        },
        holdAllowed = { !actions.busy() && (pressTarget?.holdTalks() ?: true) },
        listener = object : SideButtonGestures.Listener {
            override fun onTap() {
                val t = pressTarget
                pressTarget = null
                if (t != null && t.onSideTap()) return
                actions.backgroundTap(pressFromOff)
            }

            override fun onHoldStart() = actions.talkStart()

            override fun onHoldEnd() {
                pressTarget = null
                actions.talkEnd(true)
            }

            override fun onHoldCancel() {
                pressTarget = null
                actions.talkEnd(false)
            }

            override fun onHoldIgnored() {
                Log.i(TAG, "side hold ignored (recording or filming)")
            }

            override fun onVeryLongPress() {
                pressTarget = null
                actions.powerMenu()
            }
        },
    )

    val readerAlive: Boolean get() = evdev.alive

    fun start(context: Context) {
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == Intent.ACTION_SCREEN_ON) {
                    lastScreenOnMs = SystemClock.elapsedRealtime()
                    offSeen = false
                } else {
                    offSeen = true
                    gestures.cancel()
                }
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }, Context.RECEIVER_NOT_EXPORTED)
        startReader()
    }

    /** Starts the root reader if the keylayout remap is active (otherwise the key is still POWER). */
    fun startReader() {
        if (SideKeyCodes.remapActive()) evdev.start { down -> edge(down) }
    }

    /** From the accessibility service or an activity: BUTTON_1 (R1) or F12 (emulator). */
    fun frameworkEdge(down: Boolean) {
        if (evdev.alive) return
        edge(down)
    }

    private fun edge(down: Boolean) {
        if (down) {
            if (gestures.state != SideButtonGestures.State.IDLE) return
            val fromOff = PressContext.fromScreenOff(power.isInteractive, offSeen, lastScreenOnMs, SystemClock.elapsedRealtime())
            pressFromOff = fromOff
            pressTarget = if (fromOff) null else foreground
            gestures.down()
        } else {
            gestures.up()
        }
    }

    /** A screen went away mid-press (e.g. hold opened the chat): the press keeps its own route. */
    fun cancelPress() {
        gestures.cancel()
        pressTarget = null
    }

    private companion object {
        const val TAG = "agent0"
    }
}
