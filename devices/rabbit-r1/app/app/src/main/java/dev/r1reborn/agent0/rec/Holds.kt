package dev.r1reborn.agent0.rec

import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.core.HoldBook
import dev.r1reborn.agent0.core.HoldRule
import java.io.File

/**
 * Keeps a recording on the R1 until it has ended and its grace is over (spec 0.4.0 section 2), in
 * step with the rows: every row written for a recording (its parts, the photos taken during it)
 * carries its group and the hold the book has at that moment, under one lock, and every change of
 * the book is written to all its rows under the same lock.
 *
 * The uploader only picks rows whose hold has passed ([dev.r1reborn.agent0.data.ItemStore.nextReady])
 * and claims the group before it sends ([claim]). Holds are let go at every process start
 * ([dev.r1reborn.agent0.data.ItemStore.releaseAllHolds]): after a crash, a reboot or an update
 * whatever is there is sent normally.
 */
class Holds(private val app: App) {
    private val book = HoldBook()
    private val lock = Any()

    /** Keeps the CPU up through a grace with the screen off, so it ends on time. */
    private val wake = app.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agent0:grace").apply { setReferenceCounted(false) }

    private fun now() = SystemClock.elapsedRealtime()

    fun begin(group: String) = synchronized(lock) { book.begin(group) }

    /**
     * Runs [write] with the hold a new row of [group] must carry (none without a group), under the
     * lock. Null, without writing, if the recording was thrown away meanwhile (a photo taken just then).
     */
    fun <T> stamp(group: String?, write: (until: Long) -> T): T? = synchronized(lock) {
        if (group != null && book.state(group, now()) == HoldBook.State.DISCARDED) null
        else write(if (group == null) HoldRule.NONE else book.untilFor(group))
    }

    /** The recording ended. Its rows wait out the grace, or go at once after an automatic stop. */
    fun stop(group: String, how: HoldRule.Stop) {
        val now = now()
        val until = synchronized(lock) {
            book.stop(group, how, now).also { app.items.setHold(group, it) }
        }
        Log.i(TAG, "recording ended ($how): ${if (until > now) "sent in ${until - now} ms" else "sent now"}")
        if (until > now) wake.acquire(until - now + WAKE_MARGIN_MS)
        app.uploader.kick()
        app.changes.post()
    }

    /** "send now". False if it was not held any more. */
    fun sendNow(group: String): Boolean {
        val ok = synchronized(lock) {
            book.sendNow(group, now()).also { if (it) app.items.setHold(group, HoldRule.NONE) }
        }
        if (ok) {
            Log.i(TAG, "recording sent before its grace ended")
            app.uploader.kick()
            app.changes.post()
        }
        return ok
    }

    /**
     * "discard": while it is still held, its rows stay held for good and are deleted with their files
     * (on the caller's thread, not the main one). False once sending may have begun; nothing is
     * deleted then.
     */
    fun discard(group: String): Boolean {
        val ok = synchronized(lock) {
            book.discard(group, now()).also { if (it) app.items.setHold(group, HoldRule.WHILE_RECORDING) }
        }
        if (!ok) return false
        var n = 0
        for (row in app.items.held(group)) {
            File(row.path).delete()
            app.thumbs.forget(row.id)
            app.replyWatch.onReply(row.id)
            app.items.delete(row.id)
            n++
        }
        Log.i(TAG, "recording discarded: $n files deleted, nothing sent")
        app.changes.post()
        return true
    }

    /** The uploader is about to send a row of [group]: false if it must wait (or was thrown away). */
    fun claim(group: String?): Boolean = group == null || synchronized(lock) { book.claim(group, now()) }

    fun state(group: String?): HoldBook.State? = if (group == null) null else synchronized(lock) { book.state(group, now()) }

    /** Seconds left of [group]'s grace (0 when there is none). */
    fun secondsLeft(group: String?): Int = if (group == null) 0 else synchronized(lock) { HoldRule.secondsLeft(book.untilFor(group), now()) }

    /** How long until a grace ends on its own, for the uploader's sleep; null if none is running. */
    fun wakeInMs(): Long? = synchronized(lock) { now().let { HoldRule.wakeInMs(book.graceEnds(it), it) } }

    private companion object {
        const val TAG = "agent0"
        const val WAKE_MARGIN_MS = 5_000L
    }
}
