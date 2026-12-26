package dev.r1reborn.agent0.rec

import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.PowerManager
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.ApiResult
import dev.r1reborn.agent0.core.AudioOutputs
import dev.r1reborn.agent0.core.AudioTurn
import dev.r1reborn.agent0.core.PrepareQueue
import dev.r1reborn.agent0.core.SpeechQueue
import dev.r1reborn.agent0.core.SpeechRules
import java.io.File
import java.util.concurrent.Executors

/**
 * Bot replies read aloud (spec 0.4.0 section 5). The audio is made on the Mac and fetched with
 * the app's own authenticated client into the cache directory, then played on whatever output is
 * current. New replies are read in order on their own only while headphones or a speaker are
 * connected; the play key works any time. Never while recording, filming or holding to talk:
 * starting one of those stops it at once ([stop]).
 *
 * 0.5.0: a reply that arrives with the screen off, and is not read on its own, has its audio fetched
 * quietly into the cache ([prepare]); its play key turns orange and plays at once. While the
 * album's recording player plays, replies wait as during a recording (AudioTurn).
 *
 * Player and queue live on the main thread; fetching runs on its own threads. Nothing ticks.
 */
class Speech(private val app: App) {
    private val audio = app.getSystemService(AudioManager::class.java)
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "speech").apply { isDaemon = true } }
    private val queue = SpeechQueue()
    private val dir = File(app.cacheDir, "speech")
    private val power = app.getSystemService(PowerManager::class.java)
    private val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agent0:speech").apply { setReferenceCounted(false) }

    /** Preparing runs apart from playing, so a play key pressed meanwhile never waits behind it. */
    private val prepWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "speech-prepare").apply { isDaemon = true } }
    private val prepWake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agent0:speech-prepare").apply { setReferenceCounted(false) }
    private val preparing = PrepareQueue()

    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null

    /** The reply being fetched or played; null when quiet. */
    @Volatile var current: String? = null
        private set

    /** It is playing (not only fetching). */
    @Volatile var playing = false
        private set

    /** Started by the owner's key, not by a reply arriving: also on the loudspeaker. */
    private var manual = false

    /** Told once that the Mac has no speech; until then not asked again on its own. */
    private var unavailableTold = false

    /** Headphones or a speaker are connected (Bluetooth, wired or USB). */
    @Volatile var external = false
        private set

    /** The connected Bluetooth audio device's name, for the settings row; null if none. */
    @Volatile var bluetoothName: String? = null
        private set

    /** Debug builds only: pretend headphones are connected (the emulator has none). */
    @Volatile var pretendHeadset = false
        set(v) {
            field = v
            readOutputs()
        }

    init {
        // Recording, filming or holding to talk has ended (every change is posted): read what waited.
        app.changes.add { if (current == null && queue.size > 0 && !busy()) pump() }
        audio.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = readOutputs()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = readOutputs()
        }, app.main)
        readOutputs()
    }

    /** The bridge offers speech (`features.speech`); without it there are no play keys and no setting. */
    val offered: Boolean get() = app.settings.config?.speech == true

    private fun readOutputs() {
        val outs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type to it.productName?.toString() }
        val ext = pretendHeadset || outs.any { AudioOutputs.external(it.first) }
        val bt = AudioOutputs.bluetoothName(outs) ?: if (pretendHeadset) "test headset" else null
        val changed = ext != external || bt != bluetoothName
        external = ext
        bluetoothName = bt
        if (changed) {
            Log.i(TAG, "audio output: ${if (ext) "headphones or speaker" else "built in"}")
            app.changes.post()
        }
        // Unplugged while reading aloud: it stops rather than going on through the loudspeaker.
        if (!ext && current != null && !manual) stop()
    }

    /** The microphone is in use: nothing is read, not even by hand (nor the settings page's volume tone, 0.5.1). */
    fun micBusy(): Boolean = RecordingService.active || VideoSession.filming || app.talk.capturing

    /** Replies wait to be read: the microphone, or the album's recording player (AudioTurn). */
    private fun busy(): Boolean =
        AudioTurn.repliesWait(RecordingService.active, VideoSession.filming, app.talk.capturing, app.player.playing)

    /** A new bot reply arrived (from the event poller, any thread); [createdMs] as the bridge says. Any style. */
    fun onReply(id: String, createdMs: Long) {
        app.main.post {
            val output = if (external) SpeechRules.Output.EXTERNAL else SpeechRules.Output.SPEAKER
            if (unavailableTold) return@post
            val busy = busy()
            when (SpeechRules.onArrival(offered, app.settings.speakReplies, output, busy, createdMs, System.currentTimeMillis())) {
                SpeechRules.Arrival.NO -> considerPreparing(id, createdMs)
                SpeechRules.Arrival.AFTER_BUSY -> if (queue.add(id, busy = true)) Log.i(TAG, "speech: reply waits for the end (${queue.size} waiting)")
                SpeechRules.Arrival.READ -> if (queue.add(id)) {
                    Log.i(TAG, "speech: reply queued (${queue.size} waiting)")
                    pump()
                }
            }
        }
    }

    /**
     * A recording, a clip or holding to talk starts: what plays stops at once; what waits is read
     * afterwards (the latest three). Main thread or any (posted).
     */
    fun interrupt() {
        if (android.os.Looper.myLooper() != app.main.looper) {
            app.main.post { interrupt() }
            return
        }
        queue.keepLatest()
        if (current == null) return
        Log.i(TAG, "speech stopped for a recording (${queue.size} waiting)")
        release()
    }

    /** The play key of a reply: plays it now, or stops it if it is the one playing. Main thread. */
    fun toggle(id: String) {
        if (current == id) {
            stop()
            return
        }
        stop()
        if (micBusy()) {
            app.toast(R.string.speech_busy)
            return
        }
        // The owner's own press wins over the recording player.
        app.player.pause()
        start(id, manualStart = true)
    }

    // ---------- preparing with the screen off (spec 0.5.0 section 3) ----------

    /** The reply's audio is already on the R1: its play key is orange and plays at once. */
    fun cached(id: String): Boolean = File(dir, SpeechRules.fileName(id)).isFile

    private fun shouldPrepare(id: String, createdMs: Long): Boolean = SpeechRules.prepare(
        feature = offered, setting = app.settings.speakReplies,
        output = if (external) SpeechRules.Output.EXTERNAL else SpeechRules.Output.SPEAKER,
        screenOn = power.isInteractive, cached = cached(id), createdMs = createdMs, nowMs = System.currentTimeMillis(),
    )

    /** A reply that will not be read on its own arrived: with the screen off now and 3 s later, fetch it quietly. */
    private fun considerPreparing(id: String, createdMs: Long) {
        if (!shouldPrepare(id, createdMs)) return
        app.main.postDelayed({
            if (shouldPrepare(id, createdMs) && preparing.add(id)) pumpPreparing()
        }, SpeechRules.PREPARE_AFTER_MS)
    }

    private fun pumpPreparing() {
        val id = preparing.start() ?: return
        // Each one keeps the processor up for at most a minute, and lets go as soon as it is done.
        prepWake.acquire(SpeechRules.PREPARE_WAKE_MS)
        val deadline = System.currentTimeMillis() + SpeechRules.PREPARE_WAKE_MS
        prepWorker.execute {
            val ok = runCatching { prepareOne(id, deadline) }.getOrDefault(false)
            app.main.post {
                preparing.done()
                if (prepWake.isHeld) prepWake.release()
                Log.i(TAG, "speech: reply ${if (ok) "prepared" else "not prepared"} with the screen off")
                if (ok) app.changes.post()
                pumpPreparing()
            }
        }
    }

    /**
     * Fetches the audio without a sound, a toast or a retry: false on anything but the audio. Written
     * to its own file first, so a play key pressed meanwhile (which fetches as before) never reads a
     * half file; the finished file is moved in place.
     */
    private fun prepareOne(id: String, deadline: Long): Boolean {
        dir.mkdirs()
        val target = File(dir, SpeechRules.fileName(id))
        val temp = File(dir, SpeechRules.fileName(id) + ".prep")
        var polls = 0
        while (!target.isFile) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 1_000) return false
            val wait = minOf(SpeechRules.WAIT_S.toLong(), (left - 1_000) / 1_000).toInt().coerceAtLeast(0)
            val r = app.api.speech(id, wait, temp)
            val code = when (r) {
                is ApiResult.Ok -> r.code
                is ApiResult.Http -> r.code
                is ApiResult.NetFail -> 0
            }
            when (SpeechRules.next(code, (r as? ApiResult.Http)?.error?.code, polls)) {
                SpeechRules.Next.PLAY -> {
                    val moved = temp.isFile && (target.isFile || temp.renameTo(target))
                    temp.delete()
                    if (moved) trimCache(keep = target.name)
                    return moved
                }
                SpeechRules.Next.ASK_AGAIN -> polls++
                else -> return false
            }
        }
        return true
    }

    /** Stops what plays and forgets what waits (the owner's stop key, or reading switched off). Main thread or any (posted). */
    fun stop() {
        if (android.os.Looper.myLooper() != app.main.looper) {
            app.main.post { stop() }
            return
        }
        queue.clear()
        if (current == null) return
        Log.i(TAG, "speech stopped")
        release()
    }

    private fun pump() {
        if (current != null || busy()) return
        val next = queue.next() ?: return
        start(next, manualStart = false)
    }

    private fun start(id: String, manualStart: Boolean) {
        current = id
        manual = manualStart
        playing = false
        wake.acquire(WAKE_MS)
        app.changes.post()
        val file = File(dir, SpeechRules.fileName(id))
        worker.execute {
            val ok = file.isFile || fetch(id, file, manualStart)
            app.main.post {
                if (current != id) return@post
                if (!ok || (if (manualStart) micBusy() else busy()) || (!manualStart && !external)) finished(id) else play(id, file)
            }
        }
    }

    /** Asks the bridge until the audio is there; false if there is none (and why was said if asked by hand). */
    private fun fetch(id: String, file: File, manualStart: Boolean): Boolean {
        dir.mkdirs()
        var polls = 0
        while (current == id) {
            val r = app.api.speech(id, SpeechRules.WAIT_S, file)
            val code = when (r) {
                is ApiResult.Ok -> r.code
                is ApiResult.Http -> r.code
                is ApiResult.NetFail -> 0
            }
            val error = (r as? ApiResult.Http)?.error?.code
            when (SpeechRules.next(code, error, polls)) {
                SpeechRules.Next.PLAY -> {
                    trimCache(keep = file.name)
                    // The Mac's speech works again (after a 503): new replies are read on their own again.
                    app.main.post { unavailableTold = false }
                    return file.isFile
                }
                SpeechRules.Next.ASK_AGAIN -> polls++
                SpeechRules.Next.NOTHING -> {
                    Log.i(TAG, "speech: nothing to read ($code)")
                    if (manualStart) app.main.post { app.toast(R.string.speech_nothing) }
                    return false
                }
                SpeechRules.Next.UNAVAILABLE -> {
                    Log.w(TAG, "speech: not available on the Mac")
                    app.main.post {
                        if (!unavailableTold || manualStart) app.toastLong(app.texts.getString(R.string.speech_unavailable))
                        unavailableTold = true
                        queue.clear()
                    }
                    return false
                }
                SpeechRules.Next.GIVE_UP -> {
                    Log.w(TAG, "speech: gave up ($code ${error.orEmpty()})")
                    if (manualStart) app.main.post { app.toast(R.string.speech_failed) }
                    return false
                }
            }
        }
        return false
    }

    private fun play(id: String, file: File) {
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener({ change -> if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) stop() }, app.main)
            .build()
        focus = req
        audio.requestAudioFocus(req)
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(attrs)
            mp.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK)
            mp.setDataSource(file.path)
            mp.setOnPreparedListener {
                if (player !== mp) return@setOnPreparedListener
                it.start()
                playing = true
                app.changes.post()
            }
            mp.setOnCompletionListener { finished(id) }
            mp.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "speech cannot play: $what/$extra")
                file.delete()
                finished(id)
                true
            }
            mp.prepareAsync()
            file.setLastModified(System.currentTimeMillis())
            Log.i(TAG, "speech: playing ${file.length()} bytes")
        } catch (t: Exception) {
            Log.w(TAG, "speech cannot open: $t")
            file.delete()
            finished(id)
        }
    }

    private fun finished(id: String) {
        if (current != id) return
        release()
        pump()
    }

    /** What the play key of reply [id] shows: play, preparing (fetching, static) or stop. */
    fun key(id: String): SpeechRules.Key = SpeechRules.key(id, current, playing)

    private fun release() {
        current = null
        playing = false
        manual = false
        player?.let {
            player = null
            it.setOnErrorListener(null)
            it.release()
        }
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        if (wake.isHeld) wake.release()
        app.changes.post()
    }

    /** The cache stays under 20 MB: the oldest files go first, never the one just fetched. */
    private fun trimCache(keep: String) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        val drop = SpeechRules.trim(files.map { SpeechRules.CachedFile(it.name, it.length(), it.lastModified()) }, keep = keep)
        for (name in drop) File(dir, name).delete()
        if (drop.isNotEmpty()) Log.i(TAG, "speech cache: ${drop.size} old files removed")
    }

    private companion object {
        const val TAG = "agent0"
        const val WAKE_MS = 5 * 60_000L
    }
}
