package dev.r1reborn.agent0.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.RecordTap
import dev.r1reborn.agent0.core.Reel
import dev.r1reborn.agent0.core.Shown
import dev.r1reborn.agent0.core.SideButtonGestures
import dev.r1reborn.agent0.core.SpaceRule
import dev.r1reborn.agent0.core.TapCounter
import dev.r1reborn.agent0.core.Timefmt
import dev.r1reborn.agent0.core.TwoTapConfirm
import dev.r1reborn.agent0.data.MediaFiles
import dev.r1reborn.agent0.hw.CameraBackend
import dev.r1reborn.agent0.hw.CameraMode
import dev.r1reborn.agent0.hw.CameraXBackend
import dev.r1reborn.agent0.hw.Lens
import dev.r1reborn.agent0.rec.RecordingService
import java.util.UUID

/**
 * The recording screen. Starting the microphone service happens here because Android 14 only
 * allows a visible activity to start it. Photos taken here hang off the recording at their offset.
 *
 * 0.4.0: pause and continue, discard (two taps), and the photo key's double press for a selfie
 * (the arm turns to the owner and back; no other photo meanwhile). The side key only turns the
 * screen off and on.
 */
class RecordActivity : BaseActivity() {
    private lateinit var timer: TextView
    private lateinit var level: LevelBars
    private lateinit var warning: TextView
    private lateinit var recNote: TextView
    private lateinit var reel: ReelView
    private lateinit var markRows: Array<View>
    private lateinit var markTexts: Array<TextView>
    private lateinit var photoKey: View
    private lateinit var photoLabel: TextView
    private lateinit var photoSub: TextView
    private lateinit var pauseKey: View
    private lateinit var pauseIcon: ImageView
    private lateinit var pauseLabel: TextView
    private lateinit var stopKey: View
    private lateinit var stopLabel: TextView
    private lateinit var homeBtn: View
    private lateinit var discardBtn: KeyButton
    private lateinit var recLamp: Lamp
    private lateinit var recTitle: TextView
    private var camera: CameraBackend? = null
    private var shooting = false

    /** What the photo key says while the arm moves for a selfie (0 = nothing special). */
    private var turning = 0
    private var shotLens = Lens.OUT

    private val discardConfirm = TwoTapConfirm()
    private val shownPaused = Shown<Boolean>()
    private val shownArmed = Shown<Boolean>()
    private val disarm = Runnable { refresh() }

    /** One press or two on the photo key, decided after 350 ms (or at the second press). */
    private val taps by lazy {
        TapCounter(
            { delay, action ->
                val r = Runnable(action)
                app.main.postDelayed(r, delay)
                SideButtonGestures.Cancellable { app.main.removeCallbacks(r) }
            },
            { n -> if (n >= 2) takePhoto(Lens.SELF) else takePhoto(Lens.OUT) },
        )
    }
    private var pendingStart = false
    private var stopping = false
    private var sawActive = false

    /** Why the last photo was not taken, shown in the warning line for a while (a toast can be missed). */
    private var notice: String? = null
    private var noticeUntil = 0L

    // What is on screen now, so a tick that changes nothing touches nothing.
    private val shownSecond = Shown<Long>()
    private var lastElapsed = 0L
    private val shownMarks = Shown<Int>()
    private var markDegrees = FloatArray(8)

    /**
     * Five times a second while on screen: the level bars (only that view is redrawn); the timer and
     * the reel move once a second. Stops in onPause, so also when the screen goes off.
     */
    private val ticker = object : Runnable {
        override fun run() {
            if (level.visibility == View.VISIBLE) level.push(RecordingService.instance?.level() ?: 0f)
            refresh()
            app.main.postAtTime(this, TICK, SystemClock.uptimeMillis() + 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_record)
        timer = findViewById(R.id.timer)
        level = findViewById(R.id.level)
        warning = findViewById(R.id.warning)
        recNote = findViewById(R.id.recNote)
        reel = findViewById(R.id.reel)
        recLamp = findViewById(R.id.recLamp)
        recLamp.lit = true
        recTitle = findViewById(R.id.recTitle)
        markRows = arrayOf(findViewById(R.id.mark1), findViewById(R.id.mark2))
        markTexts = arrayOf(findViewById(R.id.mark1Text), findViewById(R.id.mark2Text))
        photoKey = findViewById(R.id.photoKey)
        photoLabel = findViewById(R.id.photoLabel)
        photoSub = findViewById(R.id.photoSub)
        pauseKey = findViewById(R.id.pauseKey)
        pauseIcon = pauseKey.findViewById(R.id.icon)
        pauseLabel = pauseKey.findViewById(R.id.label)
        stopKey = findViewById(R.id.stopKey)
        stopLabel = findViewById(R.id.stopLabel)
        homeBtn = findViewById(R.id.homeBtn)
        discardBtn = findViewById(R.id.discardBtn)
        photoKey.setOnClickListener { photoTapped() }
        pauseKey.setOnClickListener { pauseOrContinue() }
        stopKey.setOnClickListener { stop() }
        homeBtn.setOnClickListener { goHome() }
        discardBtn.setOnClickListener { discardTapped() }
        // Not again when the screen is only drawn anew (language switch): that would start a second recording.
        pendingStart = savedInstanceState == null && intent.getBooleanExtra(EXTRA_START, false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_START, false)) pendingStart = true
    }

    override fun onResume() {
        super.onResume()
        if (pendingStart && !RecordingService.active) {
            pendingStart = false
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, R.string.mic_permission_needed, Toast.LENGTH_LONG).show()
                startActivity(Intent(this, SetupActivity::class.java))
                finish()
                return
            }
            val free = app.media.freeBytes()
            if (!SpaceRule.canStartRecording(free)) {
                Log.w("agent0", "recording refused: $free bytes free")
                app.toastLong(getString(R.string.space_low_record, SpaceRule.megabytes(free), SpaceRule.megabytes(SpaceRule.START_LONG)))
                goHome()
                return
            }
            // Visible activity: allowed to start the microphone foreground service.
            lastElapsed = 0
            RecordingService.start(this)
            level.clear()
            // If it could not start (it says why), this screen has nothing to show.
            app.main.postDelayed({ if (!RecordingService.active && !sawActive && !isFinishing) goHome() }, 5_000)
        } else if (!RecordingService.active && !stopping) {
            pendingStart = false
            // Nothing running and nothing asked for: this screen has nothing to show.
            app.main.postDelayed({ if (!RecordingService.active && !isFinishing) goHome() }, 1_500)
        }
        app.main.removeCallbacksAndMessages(TICK)
        app.main.postAtTime(ticker, TICK, SystemClock.uptimeMillis() + 200)
    }

    override fun onPause() {
        app.main.removeCallbacksAndMessages(TICK)
        app.main.removeCallbacks(disarm)
        discardConfirm.disarm()
        taps.cancel()
        super.onPause()
    }

    override fun onStop() {
        camera?.unbind()
        camera = null
        if (shooting) {
            shooting = false
            turning = 0
            app.moveLens(Lens.PARKED)
        }
        super.onStop()
    }

    /** Timer, reel, warnings, marks and keys; each is only touched when its value changed. */
    override fun refresh() {
        val svc = RecordingService.instance
        if (RecordingService.active) sawActive = true
        if (sawActive && !RecordingService.active && !stopping) {
            // Ended without the stop button (microphone gone for good, disk full, length limit):
            // the alert has been raised; show what was saved.
            sawActive = false
            val saved = RecordingService.lastItemId
            if (saved != null) startActivity(Intent(this, StatusActivity::class.java).putExtra(StatusActivity.EXTRA_ITEM, saved))
            finish()
            return
        }
        if (!RecordingService.active) lastElapsed = 0
        val reopening = RecordingService.active && svc?.anchor() == null
        // While the microphone is being reopened the service counts only finished parts: keep the
        // time shown instead of dropping back.
        val elapsed = (svc?.elapsedMs() ?: 0).let { if (reopening) maxOf(it, lastElapsed) else it }
        lastElapsed = elapsed
        if (shownSecond.changed(elapsed / 1000)) {
            timer.show(Timefmt.hms(elapsed))
            reel.setTurn(Reel.turnDegrees(elapsed))
        }
        val part = RecordingService.segmentNo
        val shownNotice = notice?.takeIf { SystemClock.elapsedRealtime() < noticeUntil }
        val warn = when {
            shownNotice != null -> shownNotice
            svc?.silenced() == true -> getString(R.string.mic_silenced)
            reopening -> getString(R.string.recording_reopening)
            else -> null
        }
        if (warn != null) warning.show(warn)
        warning.shown(warn != null)
        level.shown(warn == null)
        val paused = RecordingService.paused
        recNote.show(
            when {
                paused -> getString(R.string.paused_hint)
                part > 1 -> getString(R.string.recording_part, part)
                else -> getString(R.string.recording_side_key)
            },
        )
        if (shownPaused.changed(paused)) {
            recLamp.lit = !paused
            recTitle.setText(if (paused) R.string.paused_title else R.string.recording_title)
            pauseIcon.setImageResource(if (paused) R.drawable.ic_resume else R.drawable.ic_pause)
            pauseLabel.setText(if (paused) R.string.resume else R.string.pause)
            if (paused) level.clear()
        }
        showMarks()
        val photoOk = RecordingService.active && !shooting && !stopping
        photoKey.isEnabled = photoOk
        photoLabel.isEnabled = photoOk
        photoLabel.show(getString(if (turning != 0) turning else if (shooting) R.string.photo_taking else R.string.take_photo))
        val stopOk = RecordingService.active && !stopping
        stopKey.isEnabled = stopOk
        stopLabel.isEnabled = stopOk
        pauseKey.isEnabled = stopOk
        pauseLabel.isEnabled = stopOk
        discardBtn.isEnabled = stopOk
        val armed = stopOk && discardConfirm.armed(SystemClock.uptimeMillis())
        if (shownArmed.changed(armed)) {
            homeBtn.shown(!armed)
            discardBtn.setText(if (armed) R.string.discard_confirm else R.string.discard)
            discardBtn.accent = armed
        }
    }

    private fun pauseOrContinue() {
        val svc = RecordingService.instance ?: return
        if (stopping) return
        discardConfirm.disarm()
        if (RecordingService.paused) svc.resume() else svc.pause()
    }

    /** First tap: "tap again" for 3 s. Second: the whole recording and its photos are deleted, nothing sent. */
    private fun discardTapped() {
        if (stopping || !RecordingService.active) return
        app.main.removeCallbacks(disarm)
        if (!discardConfirm.tap(SystemClock.uptimeMillis())) {
            app.main.postDelayed(disarm, TwoTapConfirm.WINDOW_MS + 50)
            refresh()
            return
        }
        stopping = true
        taps.cancel()
        refresh()
        val svc = RecordingService.instance ?: return goHome()
        svc.discard {
            app.toast(R.string.discarded)
            goHome()
        }
    }

    /** Marks on the reel and the latest two in the list; only when one was added. */
    private fun showMarks() {
        val count = synchronized(RecordingService.marks) { RecordingService.marks.size }
        if (!shownMarks.changed(count)) return
        val marks = synchronized(RecordingService.marks) { RecordingService.marks.toList() }
        if (markDegrees.size < marks.size) markDegrees = FloatArray(marks.size * 2)
        marks.forEachIndexed { i, m -> markDegrees[i] = Reel.markDegrees(m.atMs) }
        reel.setMarks(markDegrees, marks.size)
        val last = marks.takeLast(2)
        for (i in 0..1) {
            val m = last.getOrNull(i)
            markRows[i].shown(m != null)
            if (m != null) markTexts[i].show(Timefmt.clock(m.atMs))
        }
    }

    private fun stop() {
        if (stopping) return
        stopping = true
        discardConfirm.disarm()
        taps.cancel()
        refresh()
        RecordingService.instance?.finish { id ->
            if (id != null) startActivity(Intent(this, StatusActivity::class.java).putExtra(StatusActivity.EXTRA_ITEM, id))
            finish()
        } ?: goHome()
    }

    private fun photoTapped() {
        if (!RecordingService.active || shooting || stopping) return
        discardConfirm.disarm()
        taps.tap()
    }

    /**
     * A photo during the recording: arm out (or to the owner for a selfie), shoot, arm back. The
     * audio is not interrupted, and it may be paused: the mark is then where it paused.
     */
    private fun takePhoto(lens: Lens) {
        if (!RecordingService.active || shooting || stopping) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.camera_permission_needed, Toast.LENGTH_SHORT).show()
            return
        }
        val free = app.media.freeBytes()
        if (!SpaceRule.canTakePhoto(free)) {
            Log.w("agent0", "photo refused: $free bytes free")
            app.toastLong(getString(R.string.space_low_short, SpaceRule.megabytes(free), SpaceRule.megabytes(SpaceRule.START_SHORT)))
            return
        }
        shooting = true
        shotLens = lens
        val selfie = lens == Lens.SELF
        turning = if (selfie) R.string.turning_to_selfie else 0
        refresh()
        val cam = CameraXBackend(this) { app.settings.video720p }
        camera = cam
        var shot = false
        cam.bind(this, null, CameraMode.STILL_NO_PREVIEW, lens, object : CameraBackend.Listener {
            override fun onCameraState(ready: Boolean, error: String?) {
                if (!ready || shot) return
                shot = true
                app.moveLens(lens) { moved ->
                    if (!moved) {
                        // The lens may still be inside the case: no photo.
                        done(cam, getString(if (selfie) R.string.lens_failed_selfie else R.string.lens_failed_shoot))
                        return@moveLens
                    }
                    turning = 0
                    refresh()
                    // Give exposure a moment after the arm arrives.
                    app.main.postDelayed({ capture(cam, lens) }, 400)
                }
            }
        })
        app.main.postDelayed({
            if (shooting && !shot && camera === cam) {
                shot = true
                done(cam, getString(R.string.photo_failed, getString(R.string.camera_not_open)))
            }
        }, 10_000)
    }

    private fun capture(cam: CameraBackend, lens: Lens) {
        if (!shooting) return
        // The file being written at the moment of the shot (a restarted recording has a new one)
        // and the place on its timeline.
        val anchor = RecordingService.instance?.anchor()
        if (anchor == null) {
            done(cam, getString(R.string.photo_failed, getString(R.string.recording_reopening)))
            return
        }
        val (recId, offset) = anchor
        val part = RecordingService.segmentNo
        val atMs = RecordingService.instance?.elapsedMs() ?: offset
        val id = UUID.randomUUID().toString()
        val file = app.media.newFile(Kinds.PHOTO, id, "jpg")
        val now = System.currentTimeMillis()
        val bot = app.items.byId(recId)?.botId ?: app.settings.currentBot()
        // Held with the recording: nothing leaves before it ended and its grace is over.
        val group = RecordingService.holdGroup
        cam.takePhoto(file) { ok, err ->
            if (!ok) {
                file.delete()
                done(cam, getString(R.string.photo_failed, err ?: ""))
                return@takePhoto
            }
            val n = ++RecordingService.photoCount
            synchronized(RecordingService.marks) { RecordingService.marks += RecordingService.Mark(n, part, offset, atMs) }
            val title = app.texts.getString(if (lens == Lens.SELF) R.string.item_selfie_n else R.string.item_photo_n, n)
            app.io.execute {
                val written = app.holds.stamp(group) { until ->
                    app.items.insertCapturing(
                        id = id, kind = Kinds.PHOTO, botId = bot, createdMs = now, path = file.path,
                        title = title, parentId = recId, offsetMs = offset, lens = lens.wire, holdGroup = group, holdUntil = until,
                        // Goes with its recording to the bot (spec 0.5.0 section 1).
                        toBot = true,
                    )
                }
                if (written == null) {
                    // The recording was thrown away just now: so is its photo.
                    file.delete()
                    return@execute
                }
                app.items.finish(id, file.length(), MediaFiles.sha256(file), null, queue = true)
                app.uploader.kick()
            }
            done(cam, null)
        }
    }

    /** The camera is let go and the arm goes back; after a selfie no new photo until it is back. */
    private fun done(cam: CameraBackend, error: String?) {
        cam.unbind()
        if (camera === cam) camera = null
        val wasSelfie = shotLens == Lens.SELF
        turning = if (wasSelfie) R.string.turning_back else 0
        if (wasSelfie) {
            refresh()
            app.moveLens(Lens.PARKED) {
                turning = 0
                shooting = false
                if (!isDestroyed) refresh()
            }
        } else {
            shooting = false
            app.moveLens(Lens.PARKED)
        }
        if (error != null) {
            Log.w("agent0", "photo during recording not taken: $error")
            notice = error
            noticeUntil = SystemClock.elapsedRealtime() + 10_000
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
        }
        refresh()
    }

    /**
     * Tap = screen off, the recording goes on (RecordTap): people press the button to turn the
     * screen off and on, so it never stops the recording; the stop key does. Nothing running: home.
     */
    override fun onSideTap(): Boolean {
        val action = RecordTap.decide(RecordingService.active, fromScreenOff = false, playing = app.player.playing)
        if (action == RecordTap.Action.SCREEN_OFF) app.sleepScreen() else goHome()
        return true
    }

    override fun holdTalks() = false

    companion object {
        const val EXTRA_START = "start"
        private val TICK = Any()
    }
}
