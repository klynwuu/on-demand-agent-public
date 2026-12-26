package dev.r1reborn.agent0.rec

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.Adts
import dev.r1reborn.agent0.core.HoldRule
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.PauseClock
import dev.r1reborn.agent0.core.RecordingLimit
import dev.r1reborn.agent0.core.ReplyWatch
import dev.r1reborn.agent0.core.RestartPolicy
import dev.r1reborn.agent0.core.SegmentTitle
import dev.r1reborn.agent0.core.SpaceRule
import dev.r1reborn.agent0.core.StallWatch
import dev.r1reborn.agent0.data.MediaFiles
import dev.r1reborn.agent0.hw.Recorder
import dev.r1reborn.agent0.ui.Notifier
import dev.r1reborn.agent0.ui.RecordActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * The long recording: a microphone foreground service with a partial wake lock, so it keeps going
 * with the screen off. Android 14 only lets a visible activity start it ([RecordActivity] does);
 * once running, the service keeps its microphone access in the background, which is what lets it
 * reopen the microphone on its own.
 *
 * A recording is a series of files ("segments"). Normally there is one. If the capture dies
 * (codec error, stalled encoder, a microphone that stops delivering for [STALL_MS]), the file so
 * far is closed and queued at once and a new file starts, titled as the continuation. After three
 * restarts in a row that go nowhere, the service stops and raises an alert; it never ends silently.
 * It also stops, saved and with the alert, when free space runs low and at the length limit.
 *
 * Pause (0.4.0) stops the capture and lets go of the microphone; continue appends to the same file
 * (ADTS frames simply follow on), so paused time is not in the recording. Nothing of a recording
 * is sent before it ended and its grace is over ([Holds]); a discard deletes it all.
 *
 * Everything that changes the series runs on one control thread, in order.
 */
class RecordingService : Service() {
    private lateinit var ctlThread: HandlerThread
    private lateinit var ctl: Handler
    private var wake: PowerManager.WakeLock? = null

    @Volatile private var recorder: Recorder? = null
    @Volatile private var stopping = false
    @Volatile private var starting = false

    private val restart = RestartPolicy()
    private val stall = StallWatch(STALL_MS)
    private var segmentStartedAt = 0L
    private var lastSpaceCheckAt = 0L
    private var restarting = false
    private var interruptedAtWall = 0L
    private var lastSavedId: String? = null
    private var botId = ""
    private var silenceLogged = false

    /** Running time without the pauses: the length limit and the notification's clock. */
    private var pauseClock = PauseClock()

    /** The open file's audio before the current recorder started (it was paused and continued). */
    @Volatile private var segmentBaseMs = 0L

    /** The open file's length while paused. */
    @Volatile private var pausedPosMs = 0L

    /** The open file's row is still CAPTURING (it may have no recorder: paused, or reopening). */
    private var segmentOpen = false

    /** Paused while the microphone was being reopened: continue starts the next file. */
    private var resumeInNewFile = false

    private val restartRun = Runnable { tryRestart() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ctlThread = HandlerThread("recording-control").also { it.start() }
        ctl = Handler(ctlThread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (!active && !starting) {
                starting = true
                // Right away, before anything can fail: a started foreground service must say so.
                startForeground(Notifier.RECORDING_ID, notification(System.currentTimeMillis(), 1), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                ctl.post { begin() }
            }
            ACTION_STOP -> finish(null)
            ACTION_PAUSE -> pause()
            ACTION_RESUME -> resume()
            ACTION_PAUSE_TIMEOUT -> ctl.post { pauseTimeout() }
            else -> if (!active && !starting) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------- control thread ----------

    private fun begin() {
        val app = App.get(this)
        // A reply being read aloud, or the album's recording player, would be recorded too.
        app.speech.interrupt()
        app.player.pauseForMic()
        val free = app.media.freeBytes()
        if (!SpaceRule.canStartRecording(free)) {
            Log.w(TAG, "not recording: $free bytes free")
            app.main.post { app.toastLong(str(R.string.space_low_record, SpaceRule.megabytes(free), SpaceRule.megabytes(SpaceRule.START_LONG))) }
            abortStart()
            return
        }
        val now = System.currentTimeMillis()
        startedWallMs = now
        startedElapsed = SystemClock.elapsedRealtime()
        segmentNo = 0
        doneMs = 0
        photoCount = 0
        synchronized(marks) { marks.clear() }
        lastSavedId = null
        restarting = false
        paused = false
        resumeInNewFile = false
        pauseClock = PauseClock(maxPauseMs)
        pauseClock.start(startedElapsed)
        botId = app.settings.currentBot()
        val group = UUID.randomUUID().toString()
        holdGroup = group
        app.holds.begin(group)
        if (!startSegment()) {
            app.main.post { app.toastLong(str(R.string.mic_unavailable)) }
            abortStart()
            return
        }
        restart.onStarted(byRestart = false)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agent0:recording").apply {
            setReferenceCounted(false)
            // Only a backstop: the tick below ends the recording at the limit, while the CPU is still held.
            acquire(maxRecordingMs + 10 * 60_000L)
        }
        lastSpaceCheckAt = SystemClock.elapsedRealtime()
        instance = this
        active = true
        starting = false
        ctl.postDelayed(tick, TICK_MS)
        app.changes.post()
    }

    private fun abortStart() {
        App.get(this).main.post {
            starting = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** Opens the next file and starts the microphone into it. */
    private fun startSegment(): Boolean {
        val app = App.get(this)
        val n = segmentNo + 1
        val id = UUID.randomUUID().toString()
        val file = app.media.newFile(Kinds.RECORDING, id, "aac")
        val group = holdGroup
        app.holds.stamp(group) { until ->
            app.items.insertCapturing(
                id = id, kind = Kinds.RECORDING, botId = botId, createdMs = System.currentTimeMillis(),
                path = file.path, title = SegmentTitle.capturing(app.words(), n), holdGroup = group, holdUntil = until,
                toBot = true,
            )
        }
        val rec = app.newRecorder()
        rec.onEnd = { reason -> ctl.post { if (rec === recorder) segmentDied(reason) } }
        if (!rec.start(file)) {
            Log.w(TAG, "recording part $n: microphone did not start")
            app.items.delete(id)
            file.delete()
            return false
        }
        itemId = id
        segmentBaseMs = 0
        segmentOpen = true
        recorder = rec
        segmentNo = n
        segmentStartedAt = SystemClock.elapsedRealtime()
        silenceLogged = false
        if (n > 1) {
            Log.i(TAG, "recording continues in part $n: $id")
            notifyState()
        }
        app.changes.post()
        return true
    }

    /** The capture ended on its own (or stalled): save what is there and carry on in a new file. */
    private fun segmentDied(reason: String) {
        if (!active || stopping) return
        val app = App.get(this)
        val rec = recorder ?: return
        val id = itemId
        val ran = SystemClock.elapsedRealtime() - segmentStartedAt
        recorder = null
        interruptedAtWall = System.currentTimeMillis()
        Log.w(TAG, "recording part $segmentNo ended after $ran ms: $reason")
        if (id != null) doneMs += closeSegment(id, rec, segmentNo)
        app.changes.post()
        decide(restart.onDied(ran))
    }

    private fun decide(d: RestartPolicy.Decision) {
        when (d) {
            is RestartPolicy.Decision.Retry -> {
                restarting = true
                ctl.postDelayed(restartRun, d.afterMs)
            }
            RestartPolicy.Decision.GiveUp -> {
                Log.w(TAG, "recording: ${restart.failures} restarts failed, giving up")
                endSeries(str(R.string.alert_interrupted, clockTime(interruptedAtWall)), null, HoldRule.Stop.AUTOMATIC)
            }
        }
    }

    private fun tryRestart() {
        if (!active || stopping || !restarting || paused) return
        if (startSegment()) {
            restarting = false
            restart.onStarted(byRestart = true)
        } else {
            decide(restart.onStartFailed())
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active || stopping || paused) return
            val app = App.get(this@RecordingService)
            val now = SystemClock.elapsedRealtime()
            val rec = recorder
            if (rec != null && stall.stalled(now, rec.lastSampleAtMs())) {
                segmentDied("no audio for ${now - rec.lastSampleAtMs()} ms")
            } else if (rec != null && !silenceLogged && now - segmentStartedAt > 3_000) {
                silenceLogged = true
                Log.i(TAG, "recording part $segmentNo: silenced=${rec.silenced}")
            }
            if (!active || stopping) return
            if (RecordingLimit.reached(pauseClock.activeMs(now), maxRecordingMs)) {
                endSeries(str(R.string.alert_limit, durationText(maxRecordingMs), clockTime(System.currentTimeMillis())), null, HoldRule.Stop.AUTOMATIC)
                return
            }
            if (now - lastSpaceCheckAt >= SpaceRule.CHECK_EVERY_MS) {
                lastSpaceCheckAt = now
                val free = app.media.freeBytes()
                if (SpaceRule.mustStopRecording(free)) {
                    Log.w(TAG, "recording: only $free bytes free, stopping")
                    endSeries(str(R.string.alert_space, clockTime(System.currentTimeMillis())), null, HoldRule.Stop.AUTOMATIC)
                    return
                }
            }
            ctl.postDelayed(this, TICK_MS)
        }
    }

    /**
     * Closes a file: whatever holds whole frames is kept and queued (also when the recorder had
     * nothing to say), an empty one is removed with its row. Returns the duration kept.
     */
    private fun closeSegment(id: String, rec: Recorder?, n: Int): Long {
        val app = App.get(this)
        runCatching { rec?.stop() }.onFailure { Log.w(TAG, "recorder stop failed", it) }
        segmentOpen = false
        val row = app.items.byId(id) ?: return 0
        val f = File(row.path)
        val scan = if (f.isFile) Adts.repair(f) else null
        if (scan != null && scan.frames > 0) {
            app.items.finish(id, f.length(), MediaFiles.sha256(f), scan.durationMs, queue = true, title = SegmentTitle.of(app.words(), n, scan.durationMs))
            app.replyWatch.expect(id, System.currentTimeMillis() + ReplyWatch.recordingWindowMs(scan.durationMs))
            lastSavedId = id
            Log.i(TAG, "stored recording part $n locally: $id, ${scan.durationMs} ms")
            return scan.durationMs
        }
        app.items.delete(id)
        f.delete()
        Log.i(TAG, "recording part $n had no audio, removed")
        return 0
    }

    /**
     * Ends the recording: the open file is saved, the service goes away; [alert] if it was not asked
     * for. [how] decides whether it waits out the grace before it is sent. A [discard] deletes the
     * recording and its photos instead (nothing was sent: it was held all along).
     */
    private fun endSeries(alert: String?, done: ((String?) -> Unit)?, how: HoldRule.Stop, discard: Boolean = false) {
        if (stopping) return
        stopping = true
        restarting = false
        ctl.removeCallbacks(tick)
        ctl.removeCallbacks(restartRun)
        cancelPauseTimeout()
        val app = App.get(this)
        val rec = recorder
        val id = itemId
        recorder = null
        if (id != null && segmentOpen) doneMs += closeSegment(id, rec, segmentNo)
        val group = holdGroup
        val dropped = discard && group != null && app.holds.discard(group)
        if (!dropped && group != null) app.holds.stop(group, how)
        if (alert != null && !dropped) {
            Log.w(TAG, "recording stopped: $alert")
            app.alerts.recordingStopped(alert, lastSavedId)
        }
        val saved = if (dropped) null else lastSavedId
        if (dropped) synchronized(marks) { marks.clear() }
        app.main.post {
            active = false
            paused = false
            lastItemId = saved
            lastHoldGroup = if (dropped) null else group
            holdGroup = null
            itemId = null
            segmentNo = 0
            instance = null
            stopping = false
            wake?.let { if (it.isHeld) it.release() }
            wake = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            app.changes.post()
            done?.invoke(saved)
        }
    }

    // ---------- called from the app ----------

    /** Stops and saves. [done] gets the ID of the last saved file on the main thread. */
    fun finish(done: ((String?) -> Unit)?) {
        ctl.post {
            if (!active || stopping) {
                val id = lastItemId ?: itemId
                App.get(this).main.post { done?.invoke(id) }
            } else {
                endSeries(null, done, HoldRule.Stop.ASKED)
            }
        }
    }

    /** "discard": stops and deletes every part and photo of this recording; nothing is sent. [done] on the main thread. */
    fun discard(done: (() -> Unit)?) {
        ctl.post {
            if (!active || stopping) App.get(this).main.post { done?.invoke() } else endSeries(null, { done?.invoke() }, HoldRule.Stop.ASKED, discard = true)
        }
    }

    /** Stops the capture and lets go of the microphone; the file stays open for [resume]. */
    fun pause() {
        ctl.post {
            if (!active || stopping || paused) return@post
            val app = App.get(this)
            val now = SystemClock.elapsedRealtime()
            ctl.removeCallbacks(tick)
            val rec = recorder
            recorder = null
            if (restarting) {
                // The microphone was being reopened: continue starts the next file instead.
                restarting = false
                ctl.removeCallbacks(restartRun)
                resumeInNewFile = true
            }
            if (rec != null) {
                runCatching { rec.stop() }.onFailure { Log.w(TAG, "recorder stop failed", it) }
                // Whole frames only, so what follows on continue joins cleanly.
                val f = itemId?.let { app.items.byId(it) }?.path?.let(::File)
                pausedPosMs = f?.takeIf { it.isFile }?.let { Adts.repair(it)?.durationMs } ?: (segmentBaseMs + rec.positionMs())
            } else {
                pausedPosMs = segmentBaseMs
                if (!resumeInNewFile && !segmentOpen) resumeInNewFile = true
            }
            pauseClock.pause(now)
            paused = true
            wake?.let { if (it.isHeld) it.release() }
            schedulePauseTimeout()
            Log.i(TAG, "recording paused at ${elapsedMs()} ms")
            notifyState()
            app.changes.post()
        }
    }

    /** Continues into the same file (or the next one if it had to be closed). */
    fun resume() {
        ctl.post {
            if (!active || stopping || !paused) return@post
            val app = App.get(this)
            val now = SystemClock.elapsedRealtime()
            cancelPauseTimeout()
            pauseClock.resume(now)
            paused = false
            wake?.acquire((maxRecordingMs - pauseClock.activeMs(now)).coerceAtLeast(60_000) + 10 * 60_000L)
            val id = itemId
            val f = id?.let { app.items.byId(it) }?.path?.let(::File)
            val continued = !resumeInNewFile && segmentOpen && f != null && continueSegment(f)
            if (!continued) {
                if (segmentOpen && id != null) doneMs += closeSegment(id, null, segmentNo)
                resumeInNewFile = false
                if (startSegment()) {
                    restart.onStarted(byRestart = true)
                } else {
                    decide(restart.onStartFailed())
                }
            }
            Log.i(TAG, "recording continued at ${elapsedMs()} ms")
            lastSpaceCheckAt = 0
            ctl.postDelayed(tick, TICK_MS)
            notifyState()
            app.changes.post()
        }
    }

    /** A new recorder appending to the open file [f]. */
    private fun continueSegment(f: File): Boolean {
        val app = App.get(this)
        val base = if (f.isFile) Adts.repair(f)?.durationMs ?: 0 else 0
        val rec = app.newRecorder()
        rec.onEnd = { reason -> ctl.post { if (rec === recorder) segmentDied(reason) } }
        if (!rec.start(f)) {
            Log.w(TAG, "recording part $segmentNo: microphone did not start again")
            return false
        }
        segmentBaseMs = base
        recorder = rec
        segmentStartedAt = SystemClock.elapsedRealtime()
        silenceLogged = false
        return true
    }

    private fun pauseTimeout() {
        if (!active || stopping || !paused) return
        val now = SystemClock.elapsedRealtime()
        if (pauseClock.timedOut(now)) {
            Log.i(TAG, "paused for ${pauseClock.pausedForMs(now)} ms: stopping")
            endSeries(str(R.string.alert_pause_timeout, durationText(pauseClock.maxPauseMs)), null, HoldRule.Stop.PAUSE_TIMEOUT)
        } else {
            schedulePauseTimeout()
        }
    }

    /** The CPU sleeps while paused, so the 30 minutes are an alarm (inexact: a few minutes late is fine). */
    private fun schedulePauseTimeout() {
        val at = pauseClock.timeoutAt() ?: return
        getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pauseTimeoutIntent())
    }

    private fun cancelPauseTimeout() {
        getSystemService(AlarmManager::class.java).cancel(pauseTimeoutIntent())
    }

    private fun pauseTimeoutIntent(): PendingIntent = PendingIntent.getService(
        this, 5, Intent(this, RecordingService::class.java).setAction(ACTION_PAUSE_TIMEOUT),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The file a photo taken now belongs to, and where on that file's timeline; null between two files. */
    fun anchor(): Pair<String, Long>? {
        val id = itemId ?: return null
        if (paused) return if (segmentOpen) id to pausedPosMs else null
        val rec = recorder ?: return null
        return id to segmentBaseMs + rec.positionMs()
    }

    fun level(): Float = recorder?.level() ?: 0f

    fun silenced(): Boolean = recorder?.silenced == true

    /** Audio saved so far over all files of this recording (pauses are not in it). */
    fun elapsedMs(): Long {
        if (paused) return doneMs + if (segmentOpen) pausedPosMs else 0
        val rec = recorder ?: return doneMs
        return doneMs + segmentBaseMs + rec.positionMs()
    }

    override fun onDestroy() {
        if (active && !stopping) {
            // Killed by the system: close the file cleanly so nothing is lost.
            ctl.removeCallbacksAndMessages(null)
            cancelPauseTimeout()
            val id = itemId
            if (id != null && segmentOpen) closeSegment(id, recorder, segmentNo)
            recorder = null
            // Not asked for: what there is goes at once.
            holdGroup?.let { App.get(this).holds.stop(it, HoldRule.Stop.AUTOMATIC) }
            active = false
            paused = false
            instance = null
        }
        wake?.let { if (it.isHeld) it.release() }
        ctlThread.quitSafely()
        super.onDestroy()
    }

    private fun notifyState() {
        if (!active && !starting) return
        getSystemService(NotificationManager::class.java).notify(Notifier.RECORDING_ID, notification(System.currentTimeMillis() - elapsedMs(), segmentNo.coerceAtLeast(1)))
    }

    private fun notification(startMs: Long, part: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, RecordActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 2, Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val toggle = PendingIntent.getService(
            this, 3, Intent(this, RecordingService::class.java).setAction(if (paused) ACTION_RESUME else ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = when {
            paused -> str(R.string.paused_note, dev.r1reborn.agent0.core.Timefmt.hms(elapsedMs()))
            part > 1 -> str(R.string.recording_continued, part)
            else -> str(R.string.recording_screen_off_ok)
        }
        return Notification.Builder(this, Notifier.CHANNEL_RECORDING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(str(if (paused) R.string.paused_title else R.string.recording_title))
            .setContentText(text)
            .setWhen(startMs)
            .setUsesChronometer(!paused)
            .setShowWhen(!paused)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, str(if (paused) R.string.resume else R.string.pause), toggle).build())
            .addAction(Notification.Action.Builder(null, str(R.string.stop), stop).build())
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /** In the chosen language (the service's own resources may lag behind a switch). */
    private fun str(id: Int, vararg args: Any): String = App.get(this).texts.getString(id, *args)

    /** The language was switched: the same notification, in the new language. The recording is not touched. */
    fun relabel() {
        if (!active || stopping) return
        notifyState()
    }

    private fun clockTime(wallMs: Long): String = SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(wallMs))

    private fun durationText(ms: Long): String =
        if (ms >= 3_600_000L && ms % 3_600_000L == 0L) str(R.string.hours, (ms / 3_600_000L).toInt())
        else str(R.string.minutes, (ms / 60_000L).toInt().coerceAtLeast(1))

    /**
     * A photo taken during the recording: its number, the file ([part]) and place in that file it
     * belongs to, and where the whole recording was ([atMs], what the timer showed).
     */
    class Mark(val n: Int, val part: Int, val offsetMs: Long, val atMs: Long)

    companion object {
        private const val TAG = "agent0"
        const val ACTION_START = "dev.r1reborn.agent0.action.START_RECORDING"
        const val ACTION_STOP = "dev.r1reborn.agent0.action.STOP_RECORDING"
        const val ACTION_PAUSE = "dev.r1reborn.agent0.action.PAUSE_RECORDING"
        const val ACTION_RESUME = "dev.r1reborn.agent0.action.RESUME_RECORDING"
        private const val ACTION_PAUSE_TIMEOUT = "dev.r1reborn.agent0.action.PAUSE_TIMEOUT"
        const val STALL_MS = 5_000L
        private const val TICK_MS = 1_000L

        /** The length limit; only a debug build changes it (to test the limit without waiting 6 h). */
        @Volatile var maxRecordingMs = RecordingLimit.MAX_MS

        /** A pause this long ends the recording (saved); only a debug build changes it. */
        @Volatile var maxPauseMs = PauseClock.MAX_PAUSE_MS

        @Volatile var active = false
            private set

        /** The file being written now. */
        @Volatile var itemId: String? = null
            private set

        @Volatile var lastItemId: String? = null
            private set

        /** Paused: no capture, the microphone is free; still [active] (the side key only turns the screen off and on). */
        @Volatile var paused = false
            private set

        /** The hold group of this recording (its parts and photos), for photos taken during it. */
        @Volatile var holdGroup: String? = null
            private set

        /** The hold group of the recording that ended last, for the status page's grace. */
        @Volatile var lastHoldGroup: String? = null
            private set

        /** 1 for the first file; more after the microphone had to be restarted. */
        @Volatile var segmentNo = 0
            private set

        @Volatile var startedWallMs = 0L
            private set

        @Volatile var startedElapsed = 0L
            private set

        /** Audio in the files already closed. */
        @Volatile private var doneMs = 0L

        @Volatile var photoCount = 0

        /** Photos taken during this recording, for the recording screen (lock the list to read it). */
        val marks = mutableListOf<Mark>()

        @Volatile var instance: RecordingService? = null
            private set

        /** Must be called from a visible activity (Android 14 microphone FGS rule). */
        fun start(context: Context) {
            context.startForegroundService(Intent(context, RecordingService::class.java).setAction(ACTION_START))
        }
    }
}
