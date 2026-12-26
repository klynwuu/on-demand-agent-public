package dev.r1reborn.agent0.net

import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.core.ApiResult
import dev.r1reborn.agent0.core.Backoff
import dev.r1reborn.agent0.core.BridgeEvent
import dev.r1reborn.agent0.core.Timefmt

/**
 * Long-polls `GET /v1/events` (protocol.md section 5), but only while the app is on screen or a
 * reply is expected; otherwise it sleeps and the radio stays quiet.
 */
class EventPoller(private val app: App) {
    private val lock = Object()
    private var kicked = false
    private val backoff = Backoff(baseMs = 2_000, maxMs = 60_000)

    @Volatile var polling = false
        private set

    fun start() {
        Thread(::loop, "events").apply { isDaemon = true; start() }
    }

    fun kick() {
        synchronized(lock) {
            kicked = true
            lock.notifyAll()
        }
    }

    private fun active(): Boolean {
        val s = app.settings
        if (s.bridgeUrl.isBlank() || app.secrets.token().isNullOrEmpty()) return false
        if (!app.net.online || app.status.authFailed) return false
        return app.isVisible || app.replyWatch.isPending(System.currentTimeMillis())
    }

    private fun loop() {
        var failures = 0
        while (true) {
            val sleep = try {
                if (!active()) {
                    polling = false
                    IDLE_MS
                } else {
                    polling = true
                    // After a failure ask for an answer at once: a long poll with nothing new would
                    // leave the link looking dead for 25 s after it is back.
                    if (pollOnce(if (failures == 0) WAIT_SEC else 0)) {
                        failures = 0
                        0L
                    } else {
                        failures++
                        backoff.delayMs(failures)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "events loop", t)
                10_000L
            }
            if (sleep > 0) synchronized(lock) {
                if (!kicked) lock.wait(sleep)
                kicked = false
            }
        }
    }

    private fun pollOnce(waitSec: Int): Boolean {
        val cursor = app.settings.eventsCursor
        return when (val r = app.api.events(cursor, waitSec)) {
            is ApiResult.Ok -> {
                app.status.ok(System.currentTimeMillis())
                var notify = false
                for (e in r.value.events) when (e) {
                    is BridgeEvent.Item -> app.items.applyStatus(e.item)
                    is BridgeEvent.Message -> {
                        val m = e.message
                        val newReply = m.role == "bot" && !app.messages.exists(m.id)
                        val fresh = app.messages.upsert(m, app.settings.currentBot(), seen = app.chatVisible)
                        if (newReply) app.speech.onReply(m.id, Timefmt.parseEpochMs(m.createdAt) ?: System.currentTimeMillis())
                        app.replyWatch.onReply(m.replyTo)
                        if (fresh) notify = true
                    }
                    is BridgeEvent.Unknown -> Unit // unknown types are skipped (protocol section 1)
                }
                // The bridge's cursor is authoritative (it persists across bridge restarts).
                if (r.value.cursor >= 0 && r.value.cursor != cursor) app.settings.eventsCursor = r.value.cursor
                if (r.value.events.isNotEmpty()) app.changes.post()
                if (notify) app.notifier.newReplies(app.messages.unseenCount())
                true
            }
            is ApiResult.Http -> {
                if (r.code == 401) app.status.authFailed = true
                app.status.fail(System.currentTimeMillis(), "events ${r.code}")
                false
            }
            is ApiResult.NetFail -> {
                app.status.noAnswer(System.currentTimeMillis(), r.message)
                false
            }
        }
    }

    private companion object {
        const val TAG = "agent0"
        const val WAIT_SEC = 25
        const val IDLE_MS = 60_000L
    }
}
