package dev.r1reborn.agent0.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.camera.view.PreviewView
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.ClipLength
import dev.r1reborn.agent0.core.Finder
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.ReplyWatch
import dev.r1reborn.agent0.core.SpaceRule
import dev.r1reborn.agent0.core.VideoBudget
import dev.r1reborn.agent0.data.MediaFiles
import dev.r1reborn.agent0.hw.CameraBackend
import dev.r1reborn.agent0.hw.CameraMode
import dev.r1reborn.agent0.hw.CameraXBackend
import dev.r1reborn.agent0.hw.Lens
import dev.r1reborn.agent0.hw.LensRotation
import dev.r1reborn.agent0.rec.Keyframes
import dev.r1reborn.agent0.rec.RecordingService
import dev.r1reborn.agent0.rec.VideoSession
import java.io.File
import java.util.UUID

/**
 * Photo and short-video screen. Flipping the arm while filming closes the current part and starts
 * the next one in the same group; the whole group shares one budget (the clip length setting,
 * capped by the bridge).
 *
 * 0.4.0: the picture fills the screen whole (FIT_CENTER, 3:4 like the screen) with the 1:1 and
 * 9:16 guides over it; the finder's shape and the size line follow what the camera really chose.
 */
class CameraActivity : BaseActivity(), CameraBackend.Listener, CameraBackend.VideoListener {
    private lateinit var preview: PreviewView
    private lateinit var cameraMsg: TextView
    private lateinit var guides: FinderGuides
    private lateinit var sizeLabel: TextView
    private lateinit var videoProgress: ProgressBar
    private lateinit var flipBtn: View
    private lateinit var lensLever: Lever
    private lateinit var lensLabel: TextView
    private lateinit var shootBtn: Dial
    private lateinit var camTitle: TextView
    private lateinit var camSub: TextView
    private lateinit var latestKey: ThumbKey

    /** The newest album entry, shown on [latestKey]; null when there is none. */
    private var latestId: String? = null

    private var camera: CameraBackend? = null
    private var video = false
    private var lens = Lens.OUT
    private var lensMoving = false
    private var shooting = false

    /** The last arm move failed: the lens may be inside the case, so nothing is shot until a move works. */
    private var lensFailed = false

    // Video group state.
    private var filming = false
    private var stopRequested = false
    private var flipPending = false
    private var resumeAfterLoss = false
    private var groupId: String? = null
    private var clipToBot = true
    private val parts = mutableListOf<String>()
    private var budget = VideoBudget(30_000)
    private var partId: String? = null
    private var partMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera)
        // Black around the picture where its shape leaves room (the window paints it, nothing else).
        window.setBackgroundDrawableResource(R.color.ink)
        video = intent.getStringExtra(EXTRA_MODE) == MODE_VIDEO
        preview = findViewById(R.id.preview)
        // TextureView: a SurfaceView ignores View.rotation, which the self-facing arm needs.
        preview.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        // Whole, never cropped: what is on screen is what is recorded.
        preview.scaleType = PreviewView.ScaleType.FIT_CENTER
        cameraMsg = findViewById(R.id.cameraMsg)
        guides = findViewById(R.id.guides)
        sizeLabel = findViewById(R.id.sizeLabel)
        videoProgress = findViewById(R.id.videoProgress)
        flipBtn = findViewById(R.id.flipBtn)
        lensLever = findViewById(R.id.lensLever)
        lensLabel = findViewById(R.id.lensLabel)
        shootBtn = findViewById(R.id.shootBtn)
        camTitle = findViewById(R.id.camTitle)
        camSub = findViewById(R.id.camSub)
        shootBtn.mode = Dial.SHUTTER
        latestKey = findViewById(R.id.latestKey)
        latestKey.setOnClickListener { openLatest() }
        findViewById<View>(R.id.backBtn).setOnClickListener { leave() }
        flipBtn.setOnClickListener { flip() }
        shootBtn.setOnClickListener { shoot() }
    }

    override fun onStart() {
        super.onStart()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.camera_permission_needed, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        if (video && RecordingService.active) {
            Toast.makeText(this, R.string.video_busy_recording, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val cam = CameraXBackend(this) { app.settings.video720p }
        camera = cam
        cam.bind(this, preview, if (video) CameraMode.VIDEO else CameraMode.PHOTO, lens, this)
        applyLensToViews()
        moveArm(lens, null)
        loadLatest()
        refresh()
    }

    override fun onStop() {
        if (filming) {
            // Screen off or another app in front: close the group with what was filmed.
            stopRequested = true
            camera?.stopVideo()
        } else {
            camera?.unbind()
            camera = null
        }
        app.moveLens(Lens.PARKED)
        super.onStop()
        // The camera screens are not kept around; coming back means starting fresh.
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        if (!filming) camera?.unbind()
        super.onDestroy()
    }

    private fun leave() {
        if (filming) {
            stopRequested = true
            camera?.stopVideo()
        }
        goHome()
    }

    // ---------- the last picture ----------

    /** Finds the newest album entry (app.io) and its thumbnail (thumbs thread); the key shows once both are there. */
    private fun loadLatest() {
        app.io.execute {
            // The newest picture: recordings are in the album too (0.5.0) but have none.
            val e = app.albumEntries().firstOrNull { !it.isRecording } ?: return@execute
            val thumbs = app.thumbs
            thumbs.handler.post {
                val bmp = thumbs.square(e)
                app.main.post {
                    if (isDestroyed) return@post
                    latestId = e.id
                    latestKey.picture = bmp
                    refresh()
                }
            }
        }
    }

    /** Opens the last picture in the album; a recording carries on, this screen closes as usual. */
    private fun openLatest() {
        val id = latestId ?: return
        if (shooting || filming) return
        startActivity(Intent(this, AlbumActivity::class.java).putExtra(AlbumActivity.EXTRA_OPEN, id))
    }

    // ---------- camera ----------

    override fun onCameraState(ready: Boolean, error: String?) {
        if (isDestroyed) return
        if (ready) {
            if (!lensFailed) cameraMsg.visibility = View.GONE
            val size = camera?.pictureSize
            guides.setPicture(size)
            if (size != null) {
                sizeLabel.show(Finder.label(size.first, size.second))
                sizeLabel.visibility = View.VISIBLE
            }
            if (resumeAfterLoss && filming && !stopRequested) {
                resumeAfterLoss = false
                startPart()
            }
        } else if (error != null) {
            cameraMsg.text = error
            cameraMsg.visibility = View.VISIBLE
        }
        refresh()
    }

    private fun moveArm(to: Lens, then: (() -> Unit)?) {
        lensMoving = true
        refresh()
        app.moveLens(to) { moved ->
            lensMoving = false
            if (!moved) {
                // App.moveLens has already sent the arm back to parked.
                lensFailed = true
                if (!isDestroyed) {
                    cameraMsg.setText(R.string.lens_failed_shoot)
                    cameraMsg.visibility = View.VISIBLE
                    Toast.makeText(this, R.string.lens_failed_shoot, Toast.LENGTH_LONG).show()
                }
                if (filming) {
                    // A flip mid-video that did not happen: keep the parts filmed so far.
                    stopRequested = true
                    endGroup()
                } else refresh()
                return@moveLens
            }
            if (lensFailed) {
                lensFailed = false
                if (!isDestroyed) cameraMsg.visibility = View.GONE
            }
            lens = to
            camera?.setLens(to)
            if (!isDestroyed) {
                applyLensToViews()
                refresh()
            }
            then?.invoke()
        }
    }

    /**
     * Turned, and facing the user also mirrored. Only the preview: the viewfinder marks (the
     * finder's foreground) and the keys over it are its siblings and stay as they are.
     */
    private fun applyLensToViews() {
        preview.rotation = LensRotation.previewDegrees(lens)
        preview.scaleX = LensRotation.previewScaleX(lens)
    }

    private fun flip() {
        if (lensMoving || shooting) return
        val next = if (lens == Lens.OUT) Lens.SELF else Lens.OUT
        if (filming) {
            if (flipPending || stopRequested) return
            // Close this part; the finalize handler moves the arm and starts the next part.
            flipPending = true
            camera?.stopVideo()
            refresh()
        } else {
            moveArm(next, null)
        }
    }

    private fun shoot() {
        if (video) {
            if (filming) {
                stopRequested = true
                camera?.stopVideo()
                refresh()
            } else startFilming()
        } else takePhoto()
    }

    // ---------- photo ----------

    private fun takePhoto() {
        val cam = camera ?: return
        if (!cam.ready || lensMoving || shooting) return
        if (lensFailed) {
            Toast.makeText(this, R.string.lens_failed_shoot, Toast.LENGTH_LONG).show()
            return
        }
        val free = app.media.freeBytes()
        if (!SpaceRule.canTakePhoto(free)) {
            Log.w(TAG, "photo refused: $free bytes free")
            app.toastLong(getString(R.string.space_low_short, SpaceRule.megabytes(free), SpaceRule.megabytes(SpaceRule.START_SHORT)))
            return
        }
        shooting = true
        refresh()
        val id = UUID.randomUUID().toString()
        val file = app.media.newFile(Kinds.PHOTO, id, "jpg")
        // During a recording the photo hangs off the file being written now, at its place on that file's timeline.
        val anchor = if (RecordingService.active) RecordingService.instance?.anchor() else null
        val parent = anchor?.first
        val offset = anchor?.second
        val part = RecordingService.segmentNo
        val atMs = if (anchor != null) RecordingService.instance?.elapsedMs() else null
        // During a recording it is held with it: nothing leaves before the recording ended and its grace is over.
        val group = if (anchor != null) RecordingService.holdGroup else null
        val shotLens = lens
        val now = System.currentTimeMillis()
        val bot = parent?.let { app.items.byId(it)?.botId } ?: app.settings.currentBot()
        // Stored on the Mac only, or sent to the bot (spec 0.5.0 section 1), decided now.
        val toBot = app.settings.shotToBot(duringRecording = parent != null)
        cam.takePhoto(file) { ok, err ->
            shooting = false
            if (!ok) {
                file.delete()
                Toast.makeText(this, getString(R.string.photo_failed, err ?: ""), Toast.LENGTH_SHORT).show()
                refresh()
                return@takePhoto
            }
            if (parent != null) {
                val n = ++RecordingService.photoCount
                synchronized(RecordingService.marks) { RecordingService.marks += RecordingService.Mark(n, part, offset ?: 0, atMs ?: 0) }
            }
            val title = app.texts.getString(if (shotLens == Lens.SELF) R.string.item_selfie else R.string.item_photo)
            app.io.execute {
                val written = app.holds.stamp(group) { until ->
                    app.items.insertCapturing(
                        id = id, kind = Kinds.PHOTO, botId = bot, createdMs = now, path = file.path,
                        title = title, parentId = parent, offsetMs = offset, lens = shotLens.wire, holdGroup = group, holdUntil = until,
                        toBot = toBot,
                    )
                }
                if (written == null) {
                    // Its recording was thrown away just now.
                    file.delete()
                    app.main.post { if (!isDestroyed) goHome() }
                    return@execute
                }
                app.items.finish(id, file.length(), MediaFiles.sha256(file), null, queue = true)
                // A stored-only photo gets no reply: nothing to listen for, no "waiting for a reply".
                if (parent == null && toBot) app.replyWatch.expect(id, System.currentTimeMillis() + ReplyWatch.PHOTO_WINDOW_MS)
                app.uploader.kick()
                app.main.post {
                    if (!isDestroyed) {
                        startActivity(Intent(this, StatusActivity::class.java).putExtra(StatusActivity.EXTRA_ITEM, id))
                        finish()
                    }
                }
            }
        }
    }

    // ---------- video ----------

    private fun startFilming() {
        val cam = camera ?: return
        if (!cam.ready || lensMoving || filming) return
        if (RecordingService.active) {
            Toast.makeText(this, R.string.video_busy_recording, Toast.LENGTH_SHORT).show()
            return
        }
        if (lensFailed) {
            Toast.makeText(this, R.string.lens_failed_shoot, Toast.LENGTH_LONG).show()
            return
        }
        val maxMs = app.settings.videoMaxMs()
        val free = app.media.freeBytes()
        if (!SpaceRule.canStartVideo(free, maxMs)) {
            Log.w(TAG, "video refused: $free bytes free")
            app.toastLong(getString(R.string.space_low_video, SpaceRule.megabytes(free), SpaceRule.megabytes(SpaceRule.videoNeeds(maxMs))))
            return
        }
        // Reading a reply aloud stops, and so does the recording player: they would be filmed too.
        app.speech.interrupt()
        app.player.pauseForMic()
        groupId = UUID.randomUUID().toString()
        // The whole clip is stored only or sent (spec 0.5.0 section 1); clips are never taken during a recording.
        clipToBot = app.settings.shotToBot(duringRecording = false)
        parts.clear()
        // Fixed for this clip: changing the setting meanwhile does not touch it.
        budget = VideoBudget(maxMs)
        filming = true
        stopRequested = false
        flipPending = false
        VideoSession.filming = true
        VideoSession.activeGroupId = groupId
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startPart()
    }

    private fun startPart() {
        val cam = camera ?: return endGroup()
        val g = groupId ?: return endGroup()
        val id = UUID.randomUUID().toString()
        val file = app.media.newFile(Kinds.VIDEO, id, "mp4")
        app.items.insertCapturing(
            id = id, kind = Kinds.VIDEO, botId = app.settings.currentBot(), createdMs = System.currentTimeMillis(),
            path = file.path, title = app.texts.getString(R.string.item_clip), groupId = g, part = parts.size + 1, lens = lens.wire,
            toBot = clipToBot,
        )
        partId = id
        partMs = 0
        cam.setLens(lens)
        if (!cam.startVideo(file, budget.remainingMs(0), withAudio = true, listener = this)) {
            Log.w(TAG, "video did not start")
            app.items.delete(id)
            file.delete()
            partId = null
            endGroup()
        }
        refresh()
    }

    override fun onVideoStarted() = refresh()

    override fun onVideoProgress(ms: Long) {
        partMs = ms
        if (budget.remainingMs(ms) <= 0 && !stopRequested) {
            stopRequested = true
            camera?.stopVideo()
        }
        if (!isDestroyed) refresh()
    }

    override fun onVideoFinished(file: File, durationMs: Long, ok: Boolean, sourceLost: Boolean, error: String?) {
        val id = partId
        partId = null
        partMs = 0
        if (id != null) {
            if (ok && durationMs > 0) {
                parts += id
                budget.closePart(durationMs)
                app.io.execute {
                    logClipFile(file)
                    app.items.finish(id, file.length(), MediaFiles.sha256(file), durationMs, queue = false)
                }
            } else {
                app.items.delete(id)
                file.delete()
                if (error != null && !isDestroyed) Toast.makeText(this, getString(R.string.video_failed, error), Toast.LENGTH_SHORT).show()
            }
        }
        val alive = !isFinishing && !isDestroyed
        when {
            flipPending && !stopRequested && alive && budget.canStartPart() -> {
                flipPending = false
                moveArm(if (lens == Lens.OUT) Lens.SELF else Lens.OUT) { if (filming && !stopRequested) startPart() }
            }
            sourceLost && !stopRequested && alive && budget.canStartPart() -> {
                // The camera dropped out: carry on in a new part once it is back.
                resumeAfterLoss = true
                if (camera?.ready == true) {
                    resumeAfterLoss = false
                    startPart()
                }
            }
            else -> endGroup()
        }
    }

    /** What the clip file really is (size and rotation tag), to check against the finder. */
    private fun logClipFile(file: File) {
        runCatching {
            MediaMetadataRetriever().use { r ->
                r.setDataSource(file.path)
                val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                val fps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                Log.i(TAG, "clip file: ${w}x$h, rotation $rot, ${fps ?: "?"} fps, ${file.length()} bytes")
            }
        }
    }

    private fun endGroup() {
        val g = groupId
        val done = parts.toList()
        filming = false
        flipPending = false
        resumeAfterLoss = false
        groupId = null
        VideoSession.filming = false
        VideoSession.activeGroupId = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (isFinishing || isDestroyed) {
            camera?.unbind()
            camera = null
        }
        if (g == null || done.isEmpty()) {
            refresh()
            return
        }
        val toBot = clipToBot
        app.io.execute {
            app.items.finishGroup(g, done.size)
            if (toBot) app.replyWatch.expect(done.first(), System.currentTimeMillis() + ReplyWatch.VIDEO_WINDOW_MS)
            app.uploader.kick()
            Keyframes.extractForGroup(app, g)
        }
        if (!isFinishing && !isDestroyed) {
            startActivity(Intent(this, StatusActivity::class.java).putExtra(StatusActivity.EXTRA_ITEM, done.first()))
            finish()
        }
    }

    /** Lever, shutter, labels and the clip bar; only what changed is touched (CameraX reports progress often). */
    override fun refresh() {
        if (isDestroyed) return
        val cam = camera
        camTitle.show(getString(if (video) R.string.cam_clip else R.string.cam_photo))
        val partNo = parts.size + (if (partId != null) 1 else 0)
        val total = budget.totalMs(partMs)
        camSub.show(
            when {
                !video -> getString(R.string.cam_photo_sub)
                filming && partNo > 1 -> getString(R.string.cam_clip_part, ClipLength.timer(total, budget.limitMs), parts.size + 1)
                filming -> ClipLength.timer(total, budget.limitMs)
                else -> getString(R.string.clip_max, ClipLength.clock(app.settings.videoMaxMs()))
            },
        )
        lensLever.right = lens == Lens.SELF
        lensLabel.show(
            when {
                lensMoving -> getString(R.string.lens_turning)
                lens == Lens.SELF -> getString(R.string.lens_self_label)
                else -> getString(R.string.lens_out_label)
            },
        )
        videoProgress.shown(filming)
        if (filming) videoProgress.progress = (total * 1000 / budget.limitMs.coerceAtLeast(1)).toInt().coerceIn(0, 1000)
        shootBtn.mode = if (video && filming) Dial.SHUTTER_STOP else Dial.SHUTTER
        shootBtn.describe(getString(if (!video) R.string.shoot_photo else if (filming) R.string.stop_clip else R.string.start_clip))
        val ready = cam?.ready == true
        shootBtn.isEnabled = ready && !lensMoving && !shooting && !lensFailed && !(filming && stopRequested)
        flipBtn.isEnabled = !lensMoving && !shooting && !(filming && (flipPending || stopRequested))
        latestKey.shown(latestId != null && !shooting && !filming)
    }

    override fun onWheel(direction: Int): Boolean {
        flip()
        return true
    }

    /** Tap = take the photo, or start / stop the video. */
    override fun onSideTap(): Boolean {
        shoot()
        return true
    }

    override fun holdTalks() = !filming

    companion object {
        private const val TAG = "agent0"
        const val EXTRA_MODE = "mode"
        const val MODE_PHOTO = "photo"
        const val MODE_VIDEO = "video"
    }
}
