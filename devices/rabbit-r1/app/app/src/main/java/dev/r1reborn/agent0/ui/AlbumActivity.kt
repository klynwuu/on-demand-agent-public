package dev.r1reborn.agent0.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.Album
import dev.r1reborn.agent0.core.AlbumEntry
import dev.r1reborn.agent0.core.AlbumNav
import dev.r1reborn.agent0.core.ClipVolume
import dev.r1reborn.agent0.core.Crop
import dev.r1reborn.agent0.core.CropGeometry
import dev.r1reborn.agent0.core.CropRatio
import dev.r1reborn.agent0.core.Share
import dev.r1reborn.agent0.data.Thumbs
import dev.r1reborn.agent0.rec.RecordingService
import java.io.File
import kotlin.math.abs

/**
 * The album: photos and clips taken on the R1, three across, newest first; and the viewer, one at a
 * time on black. The viewer is a state of this screen, so leaving it lands on the same square.
 *
 * Pictures are decoded on the thumbs thread only, at the size they are shown: the grid keeps about
 * three screens of thumbnails in memory, the viewer one picture. Nothing is redrawn while nothing
 * changes. No ticking timers: two one-shots only, the delete confirmation (3 s) and the volume
 * strip going away while a clip plays (2.5 s).
 *
 * 0.4.0: a crop per photo or clip (original, 1:1, 9:16, 16:9). The R1 only keeps the frame and
 * shows the picture framed; the original is never touched. The frame goes to the Mac, which makes
 * the cropped copy, once the item is stored there (net.UploadWorker).
 */
class AlbumActivity : BaseActivity() {
    private lateinit var gridPage: View
    private lateinit var grid: GridView
    private lateinit var empty: View
    private lateinit var viewer: View
    private lateinit var picture: ImageView
    private lateinit var surface: SurfaceView
    private lateinit var playMark: View
    private lateinit var viewerMsg: View
    private lateinit var bar: View
    private lateinit var whenText: TextView
    private lateinit var indexText: TextView
    private lateinit var deleteBtn: TextView
    private lateinit var cropBtn: TextView
    private lateinit var sendBtn: TextView
    private lateinit var cropFrame: CropFrame
    private lateinit var cropTop: View
    private lateinit var cropBottom: View
    private lateinit var ratioKeys: Map<CropRatio, KeyButton>

    /** The crop editor is open; [editCrop] is the frame being set. */
    private var cropping = false
    private var editCrop: Crop = Crop.NONE

    /** The upright shape of the picture shown (from the decoded picture), for the frame. */
    private var picW = 0
    private var picH = 0
    private lateinit var volumeStrip: View
    private lateinit var volumeBar: VolumeBar
    private lateinit var audio: AudioManager
    private var lengthFont: Typeface? = null

    private var entries: List<AlbumEntry> = emptyList()
    private var loaded = false
    private var loading = false
    private var loadAgain = false
    private var selected = 0

    /** The entry in the viewer, or -1 while the grid is shown. */
    private var viewing = -1

    /** Open this entry in the viewer as soon as the list is there (from the camera's key). */
    private var openId: String? = null

    private var barShown = true
    private var confirming = false
    private var pictureMissing = false

    /** About three screens of thumbnails (RGB_565), by bytes. */
    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val broken = HashSet<String>()

    /** Thumbnails waiting for the thumbs thread; dropped when their square scrolls away first. */
    private val queued = HashMap<String, Runnable>()

    /** Only the newest viewer picture is decoded; older requests see a higher number and give up. */
    @Volatile private var pictureSeq = 0

    private var player: MediaPlayer? = null
    private var playPart = 0
    private var playing = false
    private var wantPlay = false
    private var surfaceReady = false

    /** The volume strip shows over a playing clip for [VOLUME_SHOW_MS] after a start or a change. */
    private var volumeAwake = false

    /** The music stream's level shown on [volumeBar]; -1 before the first read. */
    private var shownVolume = -1

    private var openedAt = 0L
    private var firstPageLogged = false

    private val cells = object : BaseAdapter() {
        override fun getCount() = entries.size

        override fun getItem(position: Int): Any = entries[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = convertView as? AlbumCell ?: AlbumCell(this@AlbumActivity).also { it.font = lengthFont }
            val e = entries[position]
            // A square scrolled away before its thumbnail's turn: that job is not needed any more.
            cell.boundId?.let { if (it != e.id) drop(it) }
            val bmp = cache.get(e.id)
            val bad = e.id in broken
            // A recording has no picture: a microphone, its date and its length (0.5.0).
            val whenShown = if (e.isRecording) Album.whenLines(e.createdMs, System.currentTimeMillis()) else null
            cell.bind(e, position, bmp, bad, viewing < 0 && position == selected, whenShown)
            cell.contentDescription = if (e.isRecording) getString(R.string.recording_open, whenShown!!.first + " " + whenShown.second) else null
            if (bmp == null && !bad && !e.isRecording) ask(e)
            return cell
        }
    }

    private val cancelConfirm = Runnable { setConfirming(false) }

    private val hideVolume = Runnable {
        volumeAwake = false
        showClipState()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openedAt = SystemClock.uptimeMillis()
        setContentView(R.layout.activity_album)
        lengthFont = runCatching { resources.getFont(R.font.hanken_grotesk_medium) }.getOrNull()
        gridPage = findViewById(R.id.gridPage)
        // A list view makes itself focusable in touch mode; leaving touch mode would then focus it
        // and eat the wheel's first step (as the settings page does with its scroll view).
        grid = findViewById<GridView>(R.id.grid).apply { isFocusable = false }
        empty = findViewById(R.id.empty)
        viewer = findViewById(R.id.viewer)
        picture = findViewById(R.id.picture)
        surface = findViewById(R.id.surface)
        playMark = findViewById(R.id.playMark)
        viewerMsg = findViewById(R.id.viewerMsg)
        bar = findViewById(R.id.bar)
        bar.addOnLayoutChangeListener { v, _, _, _, bottom, _, _, _, _ -> cropFrame.labelTop = if (v.visibility == View.VISIBLE) bottom else 0 }
        whenText = findViewById(R.id.whenText)
        indexText = findViewById(R.id.indexText)
        deleteBtn = findViewById(R.id.deleteBtn)
        cropBtn = findViewById(R.id.cropBtn)
        sendBtn = findViewById(R.id.sendBtn)
        sendBtn.setOnClickListener { sendTapped() }
        cropFrame = findViewById(R.id.cropFrame)
        cropTop = findViewById(R.id.cropTop)
        cropBottom = findViewById(R.id.cropBottom)
        ratioKeys = mapOf(
            CropRatio.ORIGINAL to findViewById(R.id.cropOriginal), CropRatio.SQUARE to findViewById(R.id.cropSquare),
            CropRatio.PORTRAIT to findViewById(R.id.cropPortrait), CropRatio.LANDSCAPE to findViewById(R.id.cropLandscape),
        )
        for ((r, key) in ratioKeys) key.setOnClickListener { pickRatio(r) }
        cropBtn.setOnClickListener { openCrop() }
        findViewById<View>(R.id.cropCancel).setOnClickListener { closeCrop() }
        findViewById<View>(R.id.cropSave).setOnClickListener { saveCrop() }
        cropFrame.onMove = { dx, dy -> setEditCrop(CropGeometry.move(editCrop, dx, dy)) }
        volumeStrip = findViewById(R.id.volume)
        volumeBar = findViewById(R.id.volumeBar)
        audio = getSystemService(AudioManager::class.java)
        // No volume keys on the R1, but whatever volume keys there are (emulator) set the clip's.
        volumeControlStream = AudioManager.STREAM_MUSIC

        grid.adapter = cells
        grid.setOnItemClickListener { _, _, position, _ -> openViewer(position) }
        findViewById<View>(R.id.backBtn).setOnClickListener { goHome() }
        findViewById<View>(R.id.viewerBack).setOnClickListener { closeViewer() }
        deleteBtn.setOnClickListener { deleteTapped() }
        findViewById<View>(R.id.volumeDown).setOnClickListener { stepVolume(-1) }
        findViewById<View>(R.id.volumeUp).setOnClickListener { stepVolume(1) }
        volumeBar.onPick = { setVolume(ClipVolume.atFraction(it, maxVolume())) }
        findViewById<SwipePad>(R.id.pad).apply {
            onTap = { tapPicture() }
            onSwipe = { move(it) }
        }
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                if (wantPlay && player == null) openPart()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                stopClip()
            }
        })
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (cropping) closeCrop() else if (viewing >= 0) closeViewer() else goHome()
            }
        })

        openId = savedInstanceState?.getString(STATE_VIEWING) ?: intent.getStringExtra(EXTRA_OPEN)
        selected = savedInstanceState?.getInt(STATE_SELECTED) ?: 0
        // Straight to the viewer: nothing of the grid shows while the list loads.
        if (openId != null) showViewerFrame(true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SELECTED, selected)
        entries.getOrNull(viewing)?.let { outState.putString(STATE_VIEWING, it.id) }
    }

    override fun onResume() {
        super.onResume()
        // Changed elsewhere meanwhile (the system's own volume, another app).
        if (volumeStrip.visibility == View.VISIBLE) readVolume()
    }

    override fun onPause() {
        // Leaving the screen or the screen going off: the clip stops and lets go of everything.
        stopClip()
        setConfirming(false)
        app.main.removeCallbacks(hideVolume)
        super.onPause()
    }

    override fun onStop() {
        app.main.removeCallbacks(hideVolume)
        volumeAwake = false
        super.onStop()
    }

    override fun onDestroy() {
        stopClip()
        app.main.removeCallbacks(cancelConfirm)
        app.main.removeCallbacks(hideVolume)
        pictureSeq++
        for (job in queued.values) app.thumbs.handler.removeCallbacks(job)
        queued.clear()
        cache.evictAll()
        super.onDestroy()
    }

    /** On resume and on every change the app reports: the list is read again (on app.io), drawn only if it differs. */
    override fun refresh() {
        // A recording has started: a playing clip would be recorded too.
        if (RecordingService.active && player != null) stopClip()
        load()
    }

    private fun load() {
        if (loading) {
            loadAgain = true
            return
        }
        loading = true
        app.io.execute {
            val list = app.albumEntries()
            app.main.post {
                loading = false
                if (isDestroyed) return@post
                show(list)
                if (loadAgain) {
                    loadAgain = false
                    load()
                }
            }
        }
    }

    private fun show(list: List<AlbumEntry>) {
        if (loaded && list == entries) return
        val selectedId = entries.getOrNull(selected)?.id
        val viewingId = entries.getOrNull(viewing)?.id
        entries = list
        loaded = true
        val ids = list.map { it.id }
        selected = AlbumNav.reselect(ids, selectedId, selected)
        empty.shown(list.isEmpty())
        cells.notifyDataSetChanged()
        val open = openId
        when {
            open != null -> {
                openId = null
                val i = ids.indexOf(open)
                if (i >= 0) openViewer(i) else showViewerFrame(false)
            }
            viewing >= 0 -> {
                val i = ids.indexOf(viewingId)
                when {
                    list.isEmpty() -> closeViewer()
                    i < 0 -> {
                        // Gone meanwhile (cleaned up): show the photo or clip now in its place.
                        val n = AlbumNav.nearestViewable(viewing, viewable())
                        if (n < 0) {
                            closeViewer()
                        } else {
                            viewing = n
                            selected = n
                            showEntry()
                        }
                    }
                    else -> {
                        viewing = i
                        selected = i
                        showInfo()
                    }
                }
            }
        }
        if (list.isEmpty()) logFirstPage()
    }

    // ---------- grid ----------

    private fun ask(e: AlbumEntry) {
        if (queued.containsKey(e.id)) return
        val thumbs = app.thumbs
        val job = Runnable {
            val bmp = thumbs.square(e)
            app.main.post { got(e.id, bmp) }
        }
        queued[e.id] = job
        thumbs.handler.post(job)
    }

    private fun drop(id: String) {
        queued.remove(id)?.let { app.thumbs.handler.removeCallbacks(it) }
    }

    private fun got(id: String, bmp: Bitmap?) {
        queued.remove(id)
        if (isDestroyed) return
        if (bmp == null) broken += id else cache.put(id, bmp)
        for (i in 0 until grid.childCount) (grid.getChildAt(i) as? AlbumCell)?.takePicture(id, bmp)
        logFirstPage()
    }

    /** Once per opening: how long until every square of the first page had its picture. */
    private fun logFirstPage() {
        if (firstPageLogged || !loaded) return
        for (i in 0 until grid.childCount) if ((grid.getChildAt(i) as? AlbumCell)?.settled == false) return
        firstPageLogged = true
        Log.i(TAG, "album: ${entries.size} entries, first page in ${SystemClock.uptimeMillis() - openedAt} ms")
    }

    private fun showSelection() {
        for (i in 0 until grid.childCount) {
            val c = grid.getChildAt(i) as? AlbumCell ?: continue
            c.selectedCell = viewing < 0 && c.position == selected
        }
    }

    /** Jumps (no smooth scroll) so the selected square is whole on screen. */
    private fun ensureVisible(pos: Int) {
        val c0 = grid.getChildAt(0)
        if (c0 == null) {
            grid.setSelection(pos)
            return
        }
        val first = grid.firstVisiblePosition
        val top = c0.top + (pos / COLUMNS - first / COLUMNS) * (c0.height + grid.verticalSpacing)
        val dy = AlbumNav.scrollToShow(top, top + c0.height, grid.listPaddingTop, grid.height - grid.listPaddingBottom)
        when {
            dy == 0 -> Unit
            abs(dy) < grid.height -> grid.scrollListBy(dy)
            else -> grid.setSelection(pos)
        }
    }

    // ---------- viewer ----------

    /** The viewer's black page (window background) with the grid hidden, or the grid back. */
    private fun showViewerFrame(on: Boolean) {
        window.setBackgroundDrawableResource(if (on) R.color.ink else R.color.bg)
        gridPage.visibility = if (on) View.INVISIBLE else View.VISIBLE
        viewer.shown(on)
    }

    private fun openViewer(i: Int) {
        if (i !in entries.indices) return
        if (entries[i].isRecording) {
            // A recording has its own page: the player and its transcript.
            selected = i
            showSelection()
            startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_ID, entries[i].id))
            return
        }
        viewing = i
        selected = i
        barShown = true
        showViewerFrame(true)
        showSelection()
        showEntry()
    }

    private fun closeViewer() {
        if (viewing < 0) return
        closeCrop()
        stopClip()
        setConfirming(false)
        pictureSeq++
        picture.setImageDrawable(null)
        // Hidden with the viewer, so the level is read again when the next clip shows it.
        volumeStrip.shown(false)
        viewing = -1
        showViewerFrame(false)
        showSelection()
        grid.post { ensureVisible(selected) }
    }

    /** Wheel or swipe in the viewer: the next or previous one at once; stops at the ends. */
    private fun move(direction: Int) {
        if (cropping) return
        setConfirming(false)
        val n = AlbumNav.stepViewable(viewing, direction, viewable())
        if (n == viewing) return
        viewing = n
        selected = n
        showEntry()
    }

    /** One flag per entry: a photo or a clip, which the viewer shows (a recording opens the player). */
    private fun viewable(): List<Boolean> = entries.map { !it.isRecording }

    private fun showEntry() {
        stopClip()
        setConfirming(false)
        closeCrop()
        picW = 0
        picH = 0
        showInfo()
        loadPicture()
    }

    private fun showInfo() {
        val e = entries.getOrNull(viewing) ?: return
        whenText.show(Album.whenText(e.createdMs, System.currentTimeMillis()))
        indexText.show(Album.position(viewing, entries.size))
        showCrop()
        showKeys()
    }

    /**
     * Crop and send (0.5.1) on the bar: crop unless the picture cannot be read, send for a photo or a
     * whole clip still on the R1 (core.Share.offered). Both step aside while "confirm delete" shows.
     */
    private fun showKeys() {
        val e = entries.getOrNull(viewing)
        cropBtn.shown(!confirming && !pictureMissing)
        sendBtn.shown(!confirming && e != null && Share.offered(e))
    }

    // ---------- send (0.5.1) ----------

    /**
     * Tailscale's share screen for this photo or clip (the system's chooser without Tailscale). The
     * files are checked again and a crop rendered off the main thread; nothing about the item changes.
     */
    private fun sendTapped() {
        val e = entries.getOrNull(viewing) ?: return
        if (cropping || !Share.offered(e)) return
        setConfirming(false)
        val started = app.share.prepare(e) { p ->
            if (isDestroyed) return@prepare
            if (p == null) {
                Toast.makeText(this, R.string.share_failed, Toast.LENGTH_SHORT).show()
            } else if (!app.share.launch(this, p, getString(R.string.share_title))) {
                Toast.makeText(this, R.string.share_no_app, Toast.LENGTH_SHORT).show()
            }
        }
        if (started && Share.clipSentUncropped(e)) Toast.makeText(this, R.string.share_clip_uncropped, Toast.LENGTH_SHORT).show()
    }

    // ---------- crop ----------

    /** The frame over the picture: the entry's crop when viewing, the one being set when editing. */
    private fun showCrop() {
        val e = entries.getOrNull(viewing)
        if (e == null || picW <= 0) {
            cropFrame.set(0, 0, Crop.NONE, false, "")
            return
        }
        val c = if (cropping) editCrop else CropGeometry.fitTo(e.crop, picW, picH)
        cropFrame.set(picW, picH, c, cropping, if (c.original) "" else c.ratio.wire)
        showKeys()
    }

    private fun openCrop() {
        val e = entries.getOrNull(viewing) ?: return
        if (cropping || picW <= 0 || pictureMissing) return
        stopClip()
        setConfirming(false)
        cropping = true
        editCrop = CropGeometry.fitTo(e.crop, picW, picH)
        // The picture between the two rows of keys, so the frame is never under one.
        setPictureMargins(resources.getDimensionPixelSize(R.dimen.touch) + 2 * resources.getDimensionPixelSize(R.dimen.gap))
        bar.shown(false)
        volumeStrip.shown(false)
        playMark.shown(false)
        cropTop.shown(true)
        cropBottom.shown(true)
        showRatioKeys()
        showCrop()
    }

    private fun closeCrop() {
        if (!cropping) return
        cropping = false
        setPictureMargins(0)
        cropTop.shown(false)
        cropBottom.shown(false)
        showCrop()
        showClipState()
    }

    private fun setPictureMargins(m: Int) {
        for (v in listOf(picture, cropFrame)) {
            val lp = v.layoutParams as FrameLayout.LayoutParams
            if (lp.topMargin == m && lp.bottomMargin == m) continue
            lp.topMargin = m
            lp.bottomMargin = m
            v.layoutParams = lp
        }
    }

    /** A choice: the largest frame of that shape, centred where the current one was. */
    private fun pickRatio(r: CropRatio) {
        if (!cropping) return
        val c = editCrop
        val cx = if (c.original) 0.5 else c.x + c.w / 2
        val cy = if (c.original) 0.5 else c.y + c.h / 2
        setEditCrop(CropGeometry.largest(r, picW, picH, cx, cy) ?: Crop.NONE)
    }

    private fun setEditCrop(c: Crop) {
        if (c == editCrop) return
        editCrop = c
        showRatioKeys()
        showCrop()
    }

    private fun showRatioKeys() {
        for ((r, key) in ratioKeys) key.accent = r == editCrop.ratio
    }

    /** Kept on the R1 for every part (a clip's parts share it) and sent when the Mac has the item. */
    private fun saveCrop() {
        val e = entries.getOrNull(viewing) ?: return closeCrop()
        val c = editCrop
        if (c == CropGeometry.fitTo(e.crop, picW, picH) && (e.parts.first().crop != null || c.original)) return closeCrop()
        val ids = e.parts.map { it.id }
        val json = c.json()
        app.io.execute {
            app.items.setCrop(ids, json)
            app.uploader.kick()
            app.changes.post()
        }
        Log.i(TAG, "crop ${c.ratio.wire} for ${ids.size} part(s)")
        Toast.makeText(this, R.string.crop_saved, Toast.LENGTH_SHORT).show()
        // Shown at once; the list read again carries the same crop.
        entries = entries.toMutableList().also { list ->
            list[viewing] = AlbumEntry(e.parts.map { it.copy(crop = json) })
        }
        closeCrop()
    }

    /** Decodes the picture at screen size on the thumbs thread, ahead of any thumbnails. */
    private fun loadPicture() {
        val e = entries.getOrNull(viewing) ?: return
        val seq = ++pictureSeq
        // One picture at a time: the last one is let go before the next is decoded.
        picture.setImageDrawable(null)
        pictureMissing = false
        viewerMsg.shown(false)
        showClipState()
        if (e.id in broken) {
            // Its thumbnail could not be read either: not tried again.
            pictureMissing = true
            viewerMsg.shown(true)
            showClipState()
            showKeys()
            return
        }
        val w = viewer.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = viewer.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val thumbs = app.thumbs
        thumbs.handler.postAtFrontOfQueue {
            if (pictureSeq != seq) return@postAtFrontOfQueue
            val bmp = thumbs.picture(e, w, h)
            app.main.post {
                if (isDestroyed || pictureSeq != seq) return@post
                pictureMissing = bmp == null
                if (bmp != null) picture.setImageBitmap(bmp) else broken += e.id
                picW = bmp?.width ?: 0
                picH = bmp?.height ?: 0
                viewerMsg.shown(bmp == null)
                showCrop()
                showClipState()
            }
        }
    }

    /** A tap on the picture: plays or pauses a clip, shows or hides the bar over a photo. */
    private fun tapPicture() {
        if (cropping) return
        if (confirming) {
            setConfirming(false)
            return
        }
        val e = entries.getOrNull(viewing) ?: return
        if (e.isClip && !pictureMissing) {
            playOrPause()
        } else {
            barShown = !barShown
            bar.shown(barShown)
        }
    }

    // ---------- delete ----------

    private fun deleteTapped() {
        val e = entries.getOrNull(viewing) ?: return
        if (!confirming) {
            if (!e.uploaded) {
                Toast.makeText(this, R.string.album_not_uploaded, Toast.LENGTH_SHORT).show()
                return
            }
            setConfirming(true)
            return
        }
        setConfirming(false)
        delete(e)
    }

    /** "Delete" turns into an orange "confirm delete" in the same place for 3 s. */
    private fun setConfirming(on: Boolean) {
        app.main.removeCallbacks(cancelConfirm)
        if (on) app.main.postDelayed(cancelConfirm, CONFIRM_MS)
        if (confirming == on) return
        confirming = on
        deleteBtn.setText(if (on) R.string.album_delete_confirm else R.string.album_delete)
        deleteBtn.setTextColor(getColor(if (on) R.color.ink else R.color.display_text))
        if (on) deleteBtn.setBackgroundResource(R.drawable.bg_pill_accent) else deleteBtn.background = null
        // The wider "confirm delete" takes the room of crop and send (0.5.1).
        showKeys()
    }

    /**
     * Deletes this copy on the R1 only (every part of a clip), the way housekeeping does. Checked
     * again against the database first: nothing the Mac has not stored is deleted.
     */
    private fun delete(e: AlbumEntry) {
        stopClip()
        app.io.execute {
            val rows = e.parts.map { app.items.byId(it.id) }
            val ok = Album.mayDelete(rows.map { it?.upStep })
            var gone = ok
            if (ok) {
                for (r in rows.filterNotNull()) {
                    if (r.fileDeleted) continue
                    val f = File(r.path)
                    if (!f.exists() || f.delete()) app.items.markFileDeleted(r.id) else gone = false
                }
                app.thumbs.forget(e.id)
            }
            app.main.post {
                if (!ok) Toast.makeText(this, R.string.album_not_uploaded, Toast.LENGTH_SHORT).show()
                if (gone && !isDestroyed) removed(e)
                app.changes.post()
            }
        }
    }

    private fun removed(e: AlbumEntry) {
        val i = entries.indexOf(e)
        if (i < 0) return
        cache.remove(e.id)
        entries = entries.filterIndexed { k, _ -> k != i }
        cells.notifyDataSetChanged()
        empty.shown(entries.isEmpty())
        if (entries.isEmpty()) {
            selected = 0
            closeViewer()
            return
        }
        if (viewing >= 0) {
            val n = AlbumNav.nearestViewable(viewing, viewable())
            if (n < 0) {
                selected = viewing.coerceAtMost(entries.size - 1)
                closeViewer()
                return
            }
            viewing = n
            selected = n
            showEntry()
        }
    }

    // ---------- clip ----------

    private fun playOrPause() {
        val p = player
        if (p != null && playing) {
            p.pause()
            playing = false
            // Paused, the strip stays without a timer.
            sleepVolume()
            showClipState()
            return
        }
        if (RecordingService.active) {
            // It would be recorded too.
            Toast.makeText(this, R.string.album_no_play_recording, Toast.LENGTH_SHORT).show()
            return
        }
        app.speech.stop()
        if (p != null) {
            p.start()
            playing = true
            wakeVolume()
            return
        }
        wantPlay = true
        playPart = 0
        if (surfaceReady) openPart() else surface.shown(true)
        showClipState()
    }

    /** Opens part [playPart] of the clip into the surface; the parts follow one another. */
    private fun openPart() {
        val part = entries.getOrNull(viewing)?.parts?.getOrNull(playPart)
        if (part == null || !wantPlay) return stopClip()
        val p = player ?: MediaPlayer().also { mp ->
            player = mp
            mp.setOnPreparedListener { if (wantPlay) startPart(it) }
            mp.setOnCompletionListener { partDone() }
            mp.setOnVideoSizeChangedListener { _, w, h -> fitSurface(w, h) }
            mp.setOnInfoListener { _, what, _ ->
                // The clip has drawn its first frame: the still under it can go.
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) picture.shown(false)
                false
            }
            mp.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "clip cannot play: $what/$extra")
                stopClip()
                true
            }
        }
        try {
            p.reset()
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            p.setDataSource(part.path)
            p.setDisplay(surface.holder)
            p.prepareAsync()
        } catch (t: Exception) {
            Log.w(TAG, "clip cannot open: $t")
            stopClip()
        }
    }

    private fun startPart(p: MediaPlayer) {
        if (RecordingService.active) return stopClip()
        p.start()
        // The next part of the same clip plays on without the strip coming back.
        val first = !playing
        playing = true
        if (first) wakeVolume() else showClipState()
    }

    private fun partDone() {
        playPart++
        val parts = entries.getOrNull(viewing)?.parts?.size ?: 0
        if (wantPlay && playPart < parts) openPart() else stopClip()
    }

    /** Sizes the surface to the clip, fitted to the screen (MediaPlayer reports it upright). */
    private fun fitSurface(w: Int, h: Int) {
        val (fw, fh) = AlbumNav.fit(w, h, viewer.width, viewer.height, enlarge = true)
        if (fw <= 0) return
        val lp = surface.layoutParams as FrameLayout.LayoutParams
        if (lp.width == fw && lp.height == fh) return
        lp.width = fw
        lp.height = fh
        surface.layoutParams = lp
    }

    /** Stops and releases the player; the first frame and ▶ come back. Safe to call any time. */
    private fun stopClip() {
        wantPlay = false
        playing = false
        playPart = 0
        sleepVolume()
        player?.let {
            player = null
            it.setOnInfoListener(null)
            it.setOnErrorListener(null)
            it.release()
        }
        if (viewing >= 0) picture.shown(true)
        surface.shown(false)
        showClipState()
    }

    /**
     * ▶ over a clip that is not playing; the bar stays away while a clip plays. The volume strip:
     * over a clip whenever it is not playing, and for a moment after a start or a change while it
     * plays; never over a photo or a file that cannot be read.
     */
    private fun showClipState() {
        if (cropping) return
        val e = entries.getOrNull(viewing)
        val clip = e?.isClip == true
        playMark.shown(clip && !playing && !pictureMissing)
        bar.shown(if (clip) !playing else barShown)
        val volume = clip && !pictureMissing && (!playing || volumeAwake)
        if (volume && volumeStrip.visibility != View.VISIBLE) readVolume()
        volumeStrip.shown(volume)
    }

    // ---------- volume ----------

    private fun maxVolume(): Int = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    /** The stream's level into the bar; the bar is only touched if it differs from what is shown. */
    private fun readVolume() = showVolume(audio.getStreamVolume(AudioManager.STREAM_MUSIC), maxVolume())

    private fun showVolume(level: Int, max: Int) {
        if (level == shownVolume) return
        shownVolume = level
        volumeBar.lit = ClipVolume.lit(level, max)
        volumeBar.describe(getString(R.string.volume_level, ClipVolume.percent(level, max)))
    }

    /** One step louder (+1) or quieter (-1): the keys, and the wheel while a clip plays. */
    private fun stepVolume(direction: Int) {
        setVolume(ClipVolume.step(audio.getStreamVolume(AudioManager.STREAM_MUSIC), direction, maxVolume()))
    }

    /** Sets the music stream without the system's volume panel (flags 0). */
    private fun setVolume(level: Int) {
        val max = maxVolume()
        val v = level.coerceIn(0, max)
        if (v != audio.getStreamVolume(AudioManager.STREAM_MUSIC)) audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
        showVolume(audio.getStreamVolume(AudioManager.STREAM_MUSIC), max)
        if (playing) wakeVolume()
    }

    /** Shows the strip over the playing clip and hides it [VOLUME_SHOW_MS] after the last call. */
    private fun wakeVolume() {
        app.main.removeCallbacks(hideVolume)
        volumeAwake = true
        app.main.postDelayed(hideVolume, VOLUME_SHOW_MS)
        showClipState()
    }

    /** No timer left behind: the clip stopped or paused, or the screen went away. */
    private fun sleepVolume() {
        app.main.removeCallbacks(hideVolume)
        volumeAwake = false
    }

    // ---------- keys ----------

    /** Viewer: while a clip plays, up = louder and down = quieter; otherwise the previous or next one. */
    override fun onWheel(direction: Int): Boolean {
        if (cropping) {
            setEditCrop(CropGeometry.wheel(editCrop, direction))
            return true
        }
        if (viewing >= 0) {
            if (playing) stepVolume(-direction) else move(direction)
            return true
        }
        if (entries.isEmpty()) return true
        val n = AlbumNav.step(selected, direction, entries.size)
        if (n != selected) {
            selected = n
            showSelection()
            ensureVisible(n)
        }
        return true
    }

    override fun onEnterKey(): Boolean {
        if (cropping) {
            saveCrop()
            return true
        }
        if (viewing >= 0) tapPicture() else if (entries.isNotEmpty()) openViewer(selected)
        return true
    }

    /** Viewer: back to the grid, on this square. Grid: home. */
    override fun onSideTap(): Boolean {
        if (cropping) closeCrop() else if (viewing >= 0) closeViewer() else goHome()
        return true
    }

    companion object {
        private const val TAG = "agent0"
        const val EXTRA_OPEN = "open"
        private const val STATE_SELECTED = "selected"
        private const val STATE_VIEWING = "viewing"
        private const val COLUMNS = 3
        private const val CONFIRM_MS = 3_000L
        private const val VOLUME_SHOW_MS = 2_500L

        /** About three screens of squares: 15 a screen (5 rows of 3, the last one partly). */
        private const val CACHE_BYTES = 3 * 15 * Thumbs.SIZE * Thumbs.SIZE * 2
    }
}
