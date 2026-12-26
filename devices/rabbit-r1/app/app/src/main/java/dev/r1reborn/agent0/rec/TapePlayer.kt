package dev.r1reborn.agent0.rec

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.core.AlbumEntry
import dev.r1reborn.agent0.core.AudioTurn
import dev.r1reborn.agent0.core.PlayerRules
import dev.r1reborn.agent0.core.Tape

/**
 * The album's recording player (spec 0.5.0 section 4): one recording, in one file or several
 * played one after another as one tape, at 1x, 1.5x or 2x with the pitch kept. It lives with the
 * app, not with the page, so it goes on with the screen off; the page only shows it.
 *
 * Who may make a sound is decided in [AudioTurn]: it does not start while the microphone is in use,
 * the microphone stops it ([pauseForMic]), and replies wait while it plays (rec.Speech). Main
 * thread only. Nothing ticks here: the page asks for the position while it is visible.
 */
class TapePlayer(private val app: App) {
    private val audio = app.getSystemService(AudioManager::class.java)

    /** Held only across the seam from one file to the next (the player holds its own while it plays). */
    private val seam = app.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agent0:player").apply { setReferenceCounted(false) }

    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    private var mp: MediaPlayer? = null
    private var prepared = false
    private var focus: AudioFocusRequest? = null
    private var paths: List<String> = emptyList()

    /** The file open (or to open) and where on the tape to be once it is ready. */
    private var index = 0
    private var heldMs = 0L

    /** Play as soon as the open file is ready. */
    private var wantPlay = false

    /** The album entry (its first file's id) loaded; null when closed. */
    var entryId: String? = null
        private set

    var tape = Tape(emptyList())
        private set

    /** Sound is coming (or about to, right after play was pressed); false while paused. */
    @Volatile var playing = false
        private set

    var speed: Float = app.settings.playerSpeed
        private set

    /** The page: play state, position jump or speed changed. */
    var listener: (() -> Unit)? = null

    /** Loads [entry] paused at its start, unless it is already the one loaded. */
    fun load(entry: AlbumEntry) {
        if (entryId == entry.id && paths.size == entry.parts.size) return
        close()
        entryId = entry.id
        paths = entry.parts.map { it.path }
        tape = Tape(entry.parts.map { it.durationMs ?: 0 })
        index = 0
        heldMs = 0
    }

    /** Where on the tape it is now. */
    fun position(): Long {
        val p = mp
        return if (p != null && prepared && playing) tape.global(index, p.currentPosition.toLong()) else heldMs
    }

    /** Play; false (nothing happens) while the microphone is in use. */
    fun play(): Boolean {
        if (entryId == null || paths.isEmpty()) return false
        if (!AudioTurn.playerMayStart(RecordingService.active, VideoSession.filming, app.talk.capturing)) return false
        if (playing) return true
        // A reply being read stops; it and newer ones are read once this stops (AudioTurn).
        app.speech.interrupt()
        val at = PlayerRules.startAt(heldMs, tape.totalMs)
        heldMs = at
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener({ change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) pause()
            }, app.main)
            .build()
        focus = req
        audio.requestAudioFocus(req)
        playing = true
        wantPlay = true
        val (i, inFile) = tape.locate(at)
        if (mp != null && prepared && i == index) {
            mp!!.seekTo(inFile, MediaPlayer.SEEK_CLOSEST)
            start(mp!!)
        } else {
            open(i, inFile)
        }
        changed()
        return true
    }

    fun pause() {
        if (!playing) return
        heldMs = position()
        playing = false
        wantPlay = false
        mp?.takeIf { prepared }?.let { runCatching { it.pause() } }
        letGo()
        changed()
    }

    /** The microphone is about to be used (recording, clip, holding to talk): it stops. Any thread. */
    fun pauseForMic() {
        if (Looper.myLooper() != app.main.looper) {
            app.main.post { pauseForMic() }
            return
        }
        if (playing) Log.i(TAG, "player paused for the microphone")
        pause()
    }

    /** To [globalMs] on the tape (the wheel, a tap on a sentence or the bar), playing on if it was. */
    fun seek(globalMs: Long) {
        if (entryId == null) return
        val at = globalMs.coerceIn(0, tape.totalMs)
        heldMs = at
        if (playing) {
            val (i, inFile) = tape.locate(at)
            val p = mp
            if (p != null && prepared && i == index) p.seekTo(inFile, MediaPlayer.SEEK_CLOSEST) else open(i, inFile)
        }
        changed()
    }

    /** The speed key: 1x, 1.5x, 2x and round; remembered. */
    fun cycleSpeed(): Float {
        speed = PlayerRules.nextSpeed(speed)
        app.settings.playerSpeed = speed
        // Setting a speed on a paused player would start it: only while it plays.
        if (playing) mp?.takeIf { prepared }?.let { runCatching { it.playbackParams = params() } }
        changed()
        return speed
    }

    /** Stops and forgets the recording (the page closed, or the recording was deleted). */
    fun close() {
        val was = playing
        playing = false
        wantPlay = false
        releasePlayer()
        letGo()
        entryId = null
        paths = emptyList()
        tape = Tape(emptyList())
        heldMs = 0
        if (was) changed()
    }

    private fun params(): PlaybackParams = PlaybackParams().setSpeed(speed).setPitch(1f)

    /** Opens file [i] and, once ready, goes to [inFileMs] (and plays if asked). */
    private fun open(i: Int, inFileMs: Long) {
        releasePlayer()
        index = i
        val p = MediaPlayer()
        mp = p
        try {
            p.setAudioAttributes(attrs)
            p.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK)
            p.setDataSource(paths[i])
            p.setOnPreparedListener {
                if (mp !== p) return@setOnPreparedListener
                prepared = true
                if (inFileMs > 0) p.seekTo(inFileMs, MediaPlayer.SEEK_CLOSEST)
                if (wantPlay) start(p)
                if (seam.isHeld) seam.release()
            }
            p.setOnCompletionListener { if (mp === p) ended() }
            p.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "player cannot play file ${i + 1}: $what/$extra")
                if (mp === p) {
                    heldMs = tape.start(i)
                    playing = false
                    wantPlay = false
                    releasePlayer()
                    letGo()
                    changed()
                }
                true
            }
            p.prepareAsync()
        } catch (e: Exception) {
            Log.w(TAG, "player cannot open file ${i + 1}: $e")
            playing = false
            wantPlay = false
            releasePlayer()
            letGo()
            changed()
        }
    }

    /** Starts at the chosen speed (with a speed set, a prepared player starts). */
    private fun start(p: MediaPlayer) {
        try {
            p.playbackParams = params()
            if (!p.isPlaying) p.start()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "player did not start: $e")
        }
    }

    /** A file ended: the next one goes on, or the tape is over (paused at its end). */
    private fun ended() {
        if (index < paths.lastIndex && playing) {
            seam.acquire(SEAM_MS)
            open(index + 1, 0)
            return
        }
        heldMs = tape.totalMs
        playing = false
        wantPlay = false
        releasePlayer()
        letGo()
        changed()
    }

    private fun releasePlayer() {
        prepared = false
        mp?.let {
            mp = null
            it.setOnErrorListener(null)
            it.setOnCompletionListener(null)
            runCatching { it.release() }
        }
    }

    private fun letGo() {
        focus?.let { audio.abandonAudioFocusRequest(it) }
        focus = null
        if (seam.isHeld) seam.release()
    }

    private fun changed() {
        listener?.invoke()
        // Replies that waited for it are read now (rec.Speech listens to every change).
        app.changes.post()
    }

    private companion object {
        const val TAG = "agent0"
        const val SEAM_MS = 30_000L
    }
}
