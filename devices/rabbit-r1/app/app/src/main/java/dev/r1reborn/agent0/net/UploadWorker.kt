package dev.r1reborn.agent0.net

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.core.ApiResult
import dev.r1reborn.agent0.core.Backoff
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.LocalPolicy
import dev.r1reborn.agent0.core.MessageMachine
import dev.r1reborn.agent0.core.MsgState
import dev.r1reborn.agent0.core.Outbox
import dev.r1reborn.agent0.core.Protocol
import dev.r1reborn.agent0.core.ReplyWatch
import dev.r1reborn.agent0.core.Retention
import dev.r1reborn.agent0.core.ShotRoute
import dev.r1reborn.agent0.core.Signal
import dev.r1reborn.agent0.core.UploadMachine
import dev.r1reborn.agent0.core.UploadRecord
import dev.r1reborn.agent0.data.CropState
import dev.r1reborn.agent0.data.FileContentSource
import java.io.File

/**
 * The persistent, offline-first upload queue (protocol.md 3.1 to 3.3, plus section 4 messages).
 * One background thread works through SQLite rows; it sleeps until new work, a retry time, or the
 * network coming back. It holds a partial wake lock only while it is actually sending.
 */
class UploadWorker(private val app: App) {
    private val lock = Object()
    private var kicked = true
    private val clock = { System.currentTimeMillis() }
    private val machine = UploadMachine(app.api, FileContentSource(), clock, Backoff(), { app.settings.maxChunkBytes() })
    private val messages = MessageMachine(app.api, clock, Backoff())
    private val wake = app.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agent0:upload").apply { setReferenceCounted(false) }
    private var lastConfigMs = 0L
    @Volatile private var lastAuthProbeMs = 0L
    private var lastHousekeepingMs = 0L

    @Volatile var busyWith: String? = null
        private set

    fun start() {
        Thread(::loop, "uploader").apply { isDaemon = true; start() }
    }

    fun kick() {
        synchronized(lock) {
            kicked = true
            lock.notifyAll()
        }
    }

    private fun loop() {
        while (true) {
            val sleepMs = try {
                housekeeping()
                runOnce()
            } catch (t: Throwable) {
                Log.e(TAG, "upload loop", t)
                10_000L
            } finally {
                busyWith = null
                if (wake.isHeld) wake.release()
            }
            synchronized(lock) {
                if (!kicked && sleepMs > 0) lock.wait(sleepMs)
                kicked = false
            }
        }
    }

    /** Does one unit of work; returns how long to sleep before looking again (0 = at once). */
    private fun runOnce(): Long {
        val s = app.settings
        if (s.bridgeUrl.isBlank() || app.secrets.token().isNullOrEmpty()) return IDLE_MS
        if (!app.net.online) return IDLE_MS
        val now = clock()
        if (app.status.authFailed) {
            // Paused by a 401. Ask again now and then, so a token fixed on the Mac side heals
            // without touching the R1 (a successful answer clears authFailed).
            if (now - lastAuthProbeMs < IDLE_MS) return IDLE_MS
            lastAuthProbeMs = now
            lastConfigMs = now
            if (!refreshConfig()) return IDLE_MS
        }
        if (now - lastConfigMs > CONFIG_EVERY_MS) {
            lastConfigMs = now
            refreshConfig()
        }
        if (app.status.incompatible) return IDLE_MS

        releaseWaiting()
        app.messages.nextPending(now)?.let { m ->
            wake.acquire(WAKE_MS)
            val (out, sig) = messages.step(m)
            app.messages.save(out)
            // 409 incomplete: the Mac answered, it only lacks an attachment still on its way.
            onSignal(if (sig == Signal.WAIT && out.lastError == MessageMachine.INCOMPLETE) Signal.CONTINUE else sig, out.lastError)
            if (sig == Signal.WAIT || sig == Signal.FAILED) app.changes.post()
            if (sig == Signal.DONE) {
                app.replyWatch.expect(out.id, now + ReplyWatch.MESSAGE_WINDOW_MS)
                app.poller.kick()
                app.changes.post()
            }
            return 0
        }

        val allowVideo = LocalPolicy.mayUploadNow(Kinds.VIDEO, s.videoWifiOnly, app.net.online, app.net.metered)
        val elapsed = SystemClock.elapsedRealtime()
        // Stored-only items wait while the bridge does not say it can store without sending (0.5.1).
        val holdStored = ShotRoute.holdStoredOnly(s.config?.storeOnly == true)
        val ready = app.items.nextReady(now, allowVideo, elapsed, holdStored)
        // A recording's rows wait until it ended and its grace is over; the claim makes a "discard"
        // that comes a moment later find it already on its way (and delete nothing).
        if (ready != null && app.holds.claim(ready.second)) {
            wake.acquire(WAKE_MS)
            sendItem(ready.first)
            return 0
        }
        if (ready != null) return HOLD_RECHECK_MS
        if (sendCrop(now)) return 0
        val next = listOfNotNull(app.items.nextWakeMs(allowVideo, elapsed, holdStored), app.messages.nextWakeMs(), cropRetryAt.takeIf { it > now }).minOrNull()
        val sleep = if (next == null) IDLE_MS else (next - now).coerceIn(500, IDLE_MS)
        // A grace that ends sends its recording on time, also with the screen off (Holds keeps the CPU up).
        return app.holds.wakeInMs()?.let { minOf(sleep, it.coerceAtLeast(50)) } ?: sleep
    }

    /**
     * Outgoing messages that wait for their voice item or attachments (spec 0.5.0 section 2): once
     * everything they need is on the Mac they join the queue, as the same message.
     */
    private fun releaseWaiting() {
        val crop = app.settings.config?.crop == true
        for (m in app.messages.waiting()) {
            val needs = (listOfNotNull(m.itemId) + m.attachments).flatMap { app.items.outboxNeed(it) }
            when (Outbox.decide(needs, crop)) {
                Outbox.Go.SEND -> app.messages.setWaitingState(m.id, MsgState.PENDING)
                Outbox.Go.FAIL -> {
                    Log.w(TAG, "message ${m.id}: an item it needs failed to upload")
                    app.messages.setWaitingState(m.id, MsgState.FAILED)
                    app.changes.post()
                }
                Outbox.Go.WAIT -> Unit
            }
        }
    }

    /** When a crop that could not be sent is tried again (wall clock); 0 = whenever. */
    private var cropRetryAt = 0L

    /**
     * The album's crops (spec 0.4.0 section 4.2), once the item is stored and only if the bridge
     * says it understands them; kept until then. True if one went (or was settled) just now.
     */
    private fun sendCrop(now: Long): Boolean {
        if (app.settings.config?.crop != true || now < cropRetryAt) return false
        val (id, json) = app.items.nextCrop() ?: return false
        wake.acquire(WAKE_MS)
        return when (val r = app.api.putCrop(id, json)) {
            is ApiResult.Ok -> {
                Log.i(TAG, "crop sent for $id")
                app.items.cropDone(id, json, CropState.SENT)
                cropRetryAt = 0
                true
            }
            is ApiResult.Http -> when (r.code) {
                404, 422 -> {
                    Log.w(TAG, "crop for $id refused: ${r.code} ${r.error.code}")
                    app.items.cropDone(id, json, CropState.REFUSED)
                    true
                }
                else -> {
                    if (r.code == 401) app.status.authFailed = true
                    cropRetryAt = now + CROP_RETRY_MS
                    false
                }
            }
            is ApiResult.NetFail -> {
                cropRetryAt = now + CROP_RETRY_MS
                false
            }
        }
    }

    private fun sendItem(start: UploadRecord) {
        var rec = start
        busyWith = rec.meta.id
        var steps = 0
        while (steps++ < 10_000) {
            val r = machine.step(rec)
            rec = r.record
            app.items.save(rec)
            onSignal(r.signal, rec.lastError)
            when (r.signal) {
                Signal.CONTINUE -> {
                    app.changes.post()
                    continue
                }
                Signal.DONE -> {
                    Log.i(TAG, "stored ${rec.meta.kind} ${rec.meta.id}${if (rec.meta.toBot) "" else " (stored only)"}")
                    // A stored-only photo or clip gets no reply: nothing to listen for (spec 0.5.0 section 1).
                    val window = ShotRoute.replyWindowMs(rec.meta.kind, rec.meta.toBot, rec.meta.durationMs)
                    if (window > 0) app.replyWatch.expect(rec.meta.id, clock() + window)
                    app.poller.kick()
                }
                Signal.FAILED -> Log.w(TAG, "upload failed ${rec.meta.id}: ${rec.lastError}")
                Signal.WAIT, Signal.AUTH -> Unit
            }
            app.changes.post()
            return
        }
    }

    private fun onSignal(sig: Signal, why: String?) {
        val now = clock()
        when (sig) {
            Signal.CONTINUE, Signal.DONE -> app.status.ok(now)
            Signal.AUTH -> {
                app.status.authFailed = true
                app.status.fail(now, "unauthorized")
            }
            Signal.WAIT -> app.status.fail(now, why ?: "retry")
            Signal.FAILED -> Unit
        }
    }

    fun refreshConfig(): Boolean = when (val r = app.api.config()) {
        is ApiResult.Ok -> {
            val cropBefore = app.settings.config?.crop == true
            val storeOnlyBefore = app.settings.config?.storeOnly == true
            r.value.raw?.let { app.settings.configJson = it }
            // The Mac has just learnt crops (bridge updated): crops kept until now go out without waiting for the idle wake.
            // Likewise stored-only items held while it could not store without sending (0.5.1).
            if ((r.value.crop && !cropBefore) || (r.value.storeOnly && !storeOnlyBefore)) kick()
            app.status.incompatible = r.value.protocol != Protocol.VERSION
            app.status.ok(clock())
            app.changes.post()
            true
        }
        is ApiResult.Http -> {
            if (r.code == 401) app.status.authFailed = true
            app.status.fail(clock(), "config ${r.code}")
            false
        }
        is ApiResult.NetFail -> {
            app.status.noAnswer(clock(), r.message)
            false
        }
    }

    /** Settings changed (URL or token): try everything again. */
    fun settingsChanged() {
        app.status.authFailed = false
        lastAuthProbeMs = 0
        app.status.incompatible = false
        lastConfigMs = 0
        app.items.resetBackoff()
        app.messages.resetBackoff()
        kick()
    }

    /** Deletes local copies the Mac has stored, as [Retention] says (photos only when space runs low). */
    private fun housekeeping() {
        val now = clock()
        if (now - lastHousekeepingMs < HOUSEKEEPING_EVERY_MS) return
        lastHousekeepingMs = now
        cleanNow(now)
    }

    fun cleanNow(now: Long = clock()): Int {
        val days = app.settings.retentionDays
        val rows = app.items.deletable(now, days).associateBy { it.id }
        val copies = rows.values.map { Retention.Copy(it.id, it.kind, it.upStep, it.createdMs, File(it.path).length()) }
        var n = 0
        for (c in Retention.plan(copies, now, days, app.media.freeBytes())) {
            val f = File(rows.getValue(c.id).path)
            if (!f.exists() || f.delete()) {
                app.items.markFileDeleted(c.id)
                app.thumbs.forget(c.id)
                n++
            }
        }
        app.items.pruneHistory(now - 90 * LocalPolicy.DAY_MS)
        if (n > 0) app.changes.post()
        return n
    }

    companion object {
        private const val TAG = "agent0"
        const val IDLE_MS = 10 * 60_000L
        const val HOLD_RECHECK_MS = 1_000L
        const val CROP_RETRY_MS = 60_000L
        const val WAKE_MS = 10 * 60_000L
        const val CONFIG_EVERY_MS = 30 * 60_000L
        const val HOUSEKEEPING_EVERY_MS = 6 * 3_600_000L

        fun get(c: Context) = App.get(c).uploader
    }
}
