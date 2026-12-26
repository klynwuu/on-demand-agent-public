package dev.r1reborn.agent0.ui

import android.media.AudioManager
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.Album
import dev.r1reborn.agent0.core.AlbumEntry
import dev.r1reborn.agent0.core.ApiResult
import dev.r1reborn.agent0.core.ClipVolume
import dev.r1reborn.agent0.core.ItemTranscript
import dev.r1reborn.agent0.core.PlayerRules
import dev.r1reborn.agent0.core.Protocol
import dev.r1reborn.agent0.core.RecordTap
import dev.r1reborn.agent0.core.Tape
import dev.r1reborn.agent0.core.Transcript
import dev.r1reborn.agent0.core.UpStep
import dev.r1reborn.agent0.rec.RecordingService
import dev.r1reborn.agent0.rec.TapePlayer
import java.io.File

/**
 * A recording from the album (spec 0.5.0 sections 4 and 4.1): play and pause, the progress bar, the
 * time played and the length, the wheel 10 s back or on, 1x / 1.5x / 2x, the volume as for clips,
 * and under them its transcript with the sentence being played marked.
 *
 * The sound itself is the app's [dev.r1reborn.agent0.rec.TapePlayer], so it goes on with the screen
 * off. Leaving the page with the screen on (back, the side button while paused) stops it. Nothing
 * ticks unless it plays and the page is on screen: then the time once a second, and the transcript
 * only when the sentence changes. The transcript's words are never written to the log.
 */
class PlayerActivity : BaseActivity() {
    private lateinit var title: TextView
    private lateinit var deleteBtn: TextView
    private lateinit var times: TextView
    private lateinit var volumeBar: VolumeBar
    private lateinit var tapeBar: TapeBar
    private lateinit var playBtn: KeyButton
    private lateinit var speedBtn: KeyButton
    private lateinit var transcriptBox: View
    private lateinit var lineList: ListView
    private lateinit var note: TextView
    private lateinit var audio: AudioManager

    private var entry: AlbumEntry? = null
    private var shownTimes = ""
    private var shownPlaying: Boolean? = null
    private var shownSpeed = 0f
    private var shownVolume = -1
    private var confirming = false

    // ---- transcript ----
    private var lines: List<Transcript.Line> = emptyList()
    private var timed = false
    private var current = -1
    private var state = Transcript.State.LOADING
    private var shownState: Transcript.State? = null

    /** The server states of the recording's files when the Mac was last asked (see [Transcript.askAgain]). */
    private var askedStates: List<String?> = emptyList()
    private var asking = false
    private var askSeq = 0
    private var askedAtMs = 0L

    /** Elapsed time of the last finger drag on the list; the list does not follow within 5 s of it. */
    private var lastDragMs: Long? = null

    /** On screen (between onResume and onPause); the lifecycle only says so after onResume has returned. */
    private var onScreen = false

    private val tick = Runnable { tick() }
    private val cancelConfirm = Runnable { setConfirming(false) }

    private val lineRows = object : BaseAdapter() {
        override fun getCount() = lines.size

        override fun getItem(position: Int): Any = lines[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView as? TextView ?: layoutInflater.inflate(R.layout.item_line, parent, false) as TextView
            bindLine(v, position)
            return v
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        audio = getSystemService(AudioManager::class.java)
        title = findViewById(R.id.title)
        deleteBtn = findViewById(R.id.deleteBtn)
        times = findViewById(R.id.times)
        volumeBar = findViewById(R.id.volumeBar)
        tapeBar = findViewById(R.id.tapeBar)
        playBtn = findViewById(R.id.playBtn)
        speedBtn = findViewById(R.id.speedBtn)
        transcriptBox = findViewById(R.id.transcriptBox)
        lineList = findViewById(R.id.lines)
        note = findViewById(R.id.note)

        findViewById<View>(R.id.backBtn).setOnClickListener { leave() }
        deleteBtn.setOnClickListener { deleteTapped() }
        playBtn.setOnClickListener { playOrPause() }
        speedBtn.setOnClickListener { app.player.cycleSpeed() }
        findViewById<View>(R.id.volDown).setOnClickListener { stepVolume(-1) }
        findViewById<View>(R.id.volUp).setOnClickListener { stepVolume(1) }
        volumeBar.onPick = { setVolume(ClipVolume.atFraction(it, maxVolume())) }
        tapeBar.onSeek = { f -> loaded()?.let { p -> p.seek(PlayerRules.at(f, p.tape.totalMs)) } }
        lineList.adapter = lineRows
        lineList.setOnItemClickListener { _, _, position, _ -> tapLine(position) }
        lineList.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView, scrollState: Int) {
                // A finger moved the list (or its fling ended): it stays where the owner put it for a while.
                lastDragMs = SystemClock.elapsedRealtime()
            }

            override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) = Unit
        })
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = leave()
        })

        val id = intent.getStringExtra(EXTRA_ID)
        if (id == null) {
            finish()
            return
        }
        app.io.execute {
            val e = app.albumEntries().firstOrNull { it.id == id }
            app.main.post {
                if (isDestroyed) return@post
                if (e == null || !e.isRecording) {
                    finish()
                    return@post
                }
                opened(e)
            }
        }
    }

    private fun opened(e: AlbumEntry) {
        entry = e
        app.player.load(e)
        val (day, time) = Album.whenLines(e.createdMs, System.currentTimeMillis())
        title.show("$day $time")
        showPlayer()
        loadTranscript()
    }

    override fun onResume() {
        onScreen = true
        super.onResume()
        // Changed elsewhere meanwhile (the system's own volume).
        readVolume()
        startTicking()
    }

    override fun onPause() {
        onScreen = false
        app.main.removeCallbacks(tick)
        setConfirming(false)
        super.onPause()
    }

    override fun onStop() {
        // Screen off: it plays on. Left with the screen on (another page, home): it stops.
        val screenOn = getSystemService(PowerManager::class.java).isInteractive
        if (screenOn && !isChangingConfigurations && entry != null && app.player.entryId == entry?.id) app.player.close()
        super.onStop()
    }

    override fun onDestroy() {
        app.main.removeCallbacks(tick)
        app.main.removeCallbacks(cancelConfirm)
        askSeq++
        super.onDestroy()
    }

    /** The app's player with this recording in it (loaded again if it was let go meanwhile); null before the page has it. */
    private fun loaded(): TapePlayer? {
        val e = entry ?: return null
        if (app.player.entryId != e.id) app.player.load(e)
        return app.player
    }

    private fun leave() {
        if (entry != null && app.player.entryId == entry?.id) app.player.close()
        finish()
    }

    /** Every change the app reports: the keys and the time; the transcript asked again if it waits for the Mac. */
    override fun refresh() {
        if (entry == null) return
        showPlayer()
        startTicking()
        checkTranscript()
    }

    // ---------- player ----------

    private fun playOrPause() {
        val p = loaded() ?: return
        if (p.playing) {
            p.pause()
        } else if (!p.play()) {
            Toast.makeText(this, R.string.player_busy, Toast.LENGTH_SHORT).show()
        }
    }

    /** The keys, the time, the bar and the marked sentence; each touched only when it changed. */
    private fun showPlayer() {
        val p = app.player
        val playing = p.playing && p.entryId == entry?.id
        if (shownPlaying != playing) {
            shownPlaying = playing
            playBtn.setText(if (playing) R.string.player_pause else R.string.player_play)
            playBtn.accent = !playing
        }
        if (shownSpeed != p.speed) {
            shownSpeed = p.speed
            val label = PlayerRules.label(p.speed)
            speedBtn.show(label)
            speedBtn.describe(getString(R.string.player_speed, label))
        }
        showPosition()
    }

    private fun showPosition() {
        val p = app.player
        val total = if (p.entryId == entry?.id) p.tape.totalMs else entry?.durationMs ?: 0
        val pos = if (p.entryId == entry?.id) p.position() else 0
        val t = PlayerRules.times(pos, total)
        if (t != shownTimes) {
            shownTimes = t
            times.show(t)
            tapeBar.describe(getString(R.string.player_progress, t))
        }
        tapeBar.fraction = PlayerRules.fraction(pos, total)
        markLine(Transcript.current(lines, pos).takeIf { timed } ?: -1)
    }

    /** Once a second while it plays and the page is on screen; never with the screen off. */
    private fun startTicking() {
        app.main.removeCallbacks(tick)
        if (app.player.playing && app.player.entryId == entry?.id && onScreen) app.main.postDelayed(tick, TICK_MS)
    }

    private fun tick() {
        showPosition()
        startTicking()
    }

    // ---------- volume (as for clips) ----------

    private fun maxVolume(): Int = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    private fun readVolume() = showVolume(audio.getStreamVolume(AudioManager.STREAM_MUSIC), maxVolume())

    private fun showVolume(level: Int, max: Int) {
        if (level == shownVolume) return
        shownVolume = level
        volumeBar.lit = ClipVolume.lit(level, max)
        volumeBar.describe(getString(R.string.volume_level, ClipVolume.percent(level, max)))
    }

    private fun stepVolume(direction: Int) {
        setVolume(ClipVolume.step(audio.getStreamVolume(AudioManager.STREAM_MUSIC), direction, maxVolume()))
    }

    private fun setVolume(level: Int) {
        val max = maxVolume()
        val v = level.coerceIn(0, max)
        if (v != audio.getStreamVolume(AudioManager.STREAM_MUSIC)) audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
        showVolume(audio.getStreamVolume(AudioManager.STREAM_MUSIC), max)
    }

    // ---------- transcript ----------

    /**
     * Each file's transcript: the copy kept on the R1, else the Mac's answer (kept when it has text).
     * A file not yet on the Mac waits like one being transcribed. Off the main thread; the area
     * stays empty until every file has answered.
     */
    private fun loadTranscript() {
        val e = entry ?: return
        if (app.settings.config?.transcript != true) {
            setState(Transcript.State.HIDDEN)
            return
        }
        if (asking) return
        asking = true
        askedAtMs = SystemClock.elapsedRealtime()
        val seq = ++askSeq
        val api = app.api
        Thread({
            val rows = e.parts.map { app.items.byId(it.id) }
            val states = rows.map { it?.serverState }
            val parts = ArrayList<ItemTranscript>()
            val answers = ArrayList<Transcript.Answer>()
            for ((i, part) in e.parts.withIndex()) {
                val row = rows[i]
                val kept = app.items.transcriptJson(part.id)?.let { Protocol.parseTranscript(it) }
                if (kept != null) {
                    parts += kept
                    answers += Transcript.Answer.TEXT
                    continue
                }
                if (row == null || row.upStep != UpStep.DONE) {
                    // The Mac does not have it yet: it will transcribe it once it does.
                    parts += empty(part.id)
                    answers += Transcript.Answer.TRANSCRIBING
                    continue
                }
                when (val r = api.transcript(part.id)) {
                    is ApiResult.Ok -> {
                        val t = r.value
                        if (t == null) {
                            parts += empty(part.id)
                            answers += Transcript.Answer.TRANSCRIBING
                        } else {
                            app.items.setTranscriptJson(part.id, Protocol.transcriptJson(t))
                            parts += t
                            answers += Transcript.Answer.TEXT
                        }
                    }
                    is ApiResult.Http -> {
                        parts += empty(part.id)
                        answers += if (r.code in 400..499 && r.code != 401 && r.code != 403) Transcript.Answer.MISSING else Transcript.Answer.OFFLINE
                    }
                    is ApiResult.NetFail -> {
                        parts += empty(part.id)
                        answers += Transcript.Answer.OFFLINE
                    }
                }
            }
            val joined = Transcript.join(parts, Tape(e.parts.map { it.durationMs ?: 0 }))
            // Counts only: the words stay off the log.
            Log.i(TAG, "transcript: ${e.parts.size} file(s), ${joined.size} sentence(s), ${answers.joinToString(",") { it.name.lowercase() }}")
            app.main.post {
                if (isDestroyed || seq != askSeq) return@post
                asking = false
                askedStates = states
                showTranscript(joined, Transcript.state(true, answers, joined.isNotEmpty()))
            }
        }, "transcript").apply { isDaemon = true }.start()
    }

    private fun empty(id: String) = ItemTranscript(id, null, false, emptyList())

    /**
     * Asks again when it waits for the Mac and a file of the recording has moved on to `transcribed`
     * (an item event), or, without the Mac, now and then once it is reachable again.
     */
    private fun checkTranscript() {
        val e = entry ?: return
        if (asking) return
        val feature = app.settings.config?.transcript == true
        if (!feature) {
            if (state != Transcript.State.HIDDEN) setState(Transcript.State.HIDDEN)
            return
        }
        when (state) {
            Transcript.State.HIDDEN -> loadTranscript()
            Transcript.State.OFFLINE -> {
                if (app.net.online && SystemClock.elapsedRealtime() - askedAtMs >= OFFLINE_RETRY_MS) loadTranscript()
            }
            Transcript.State.TRANSCRIBING -> {
                val asked = askedStates
                app.io.execute {
                    val now = e.parts.map { app.items.byId(it.id)?.serverState }
                    if (Transcript.askAgain(Transcript.State.TRANSCRIBING, now, asked)) app.main.post { if (!isDestroyed && !asking) loadTranscript() }
                }
            }
            else -> Unit
        }
    }

    private fun showTranscript(joined: List<Transcript.Line>, s: Transcript.State) {
        if (joined != lines) {
            lines = joined
            timed = Transcript.timed(joined)
            current = -1
            lineRows.notifyDataSetChanged()
        }
        setState(s)
        showPosition()
        if (current >= 0) lineList.setSelectionFromTop(current, 0)
    }

    private fun setState(s: Transcript.State) {
        state = s
        if (shownState == s) return
        shownState = s
        transcriptBox.shown(s != Transcript.State.HIDDEN)
        lineList.shown(s == Transcript.State.SHOWN)
        val words = when (s) {
            Transcript.State.TRANSCRIBING -> R.string.transcript_working
            Transcript.State.NONE -> R.string.transcript_none
            Transcript.State.OFFLINE -> R.string.transcript_offline
            else -> 0
        }
        note.shown(words != 0)
        if (words != 0) note.setText(words)
    }

    private fun bindLine(v: TextView, position: Int) {
        val line = lines[position]
        v.show(line.text)
        val now = timed && position == current
        // Untimed: plain text, nothing marked, a tap does nothing.
        v.setTextColor(getColor(if (now || !timed) R.color.ink else R.color.ink2))
        if (now) v.setBackgroundResource(R.drawable.bg_line_now) else v.background = null
    }

    /** Marks sentence [i]: only the rows that change are drawn again; the list follows unless a finger moved it lately. */
    private fun markLine(i: Int) {
        if (i == current) return
        val old = current
        current = i
        val first = lineList.firstVisiblePosition
        for (pos in intArrayOf(old, i)) {
            if (pos < 0) continue
            val child = lineList.getChildAt(pos - first) as? TextView ?: continue
            bindLine(child, pos)
        }
        if (i < 0 || state != Transcript.State.SHOWN) return
        if (!Transcript.follows(SystemClock.elapsedRealtime(), lastDragMs)) return
        // A jump, not a scroll: once the sentence leaves the bottom it comes to the top.
        val child = lineList.getChildAt(i - first)
        val whole = child != null && child.top >= 0 && child.bottom <= lineList.height
        if (!whole) lineList.setSelectionFromTop(i, 0)
    }

    private fun tapLine(position: Int) {
        if (!timed) return
        val at = Transcript.seekFor(lines, position) ?: return
        val p = loaded() ?: return
        p.seek(at)
        lastDragMs = null
        if (!p.playing && !p.play()) Toast.makeText(this, R.string.player_busy, Toast.LENGTH_SHORT).show()
    }

    // ---------- delete ----------

    private fun deleteTapped() {
        val e = entry ?: return
        if (!confirming) {
            if (!e.uploaded) {
                Toast.makeText(this, R.string.album_not_uploaded, Toast.LENGTH_SHORT).show()
                return
            }
            setConfirming(true)
            return
        }
        setConfirming(false)
        app.player.close()
        // Checked again against the database: nothing the Mac has not stored is deleted.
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
            }
            app.main.post {
                if (!ok) Toast.makeText(this, R.string.album_not_uploaded, Toast.LENGTH_SHORT).show()
                app.changes.post()
                if (gone && !isDestroyed) finish()
            }
        }
    }

    private fun setConfirming(on: Boolean) {
        app.main.removeCallbacks(cancelConfirm)
        if (on) app.main.postDelayed(cancelConfirm, CONFIRM_MS)
        if (confirming == on) return
        confirming = on
        deleteBtn.setText(if (on) R.string.album_delete_confirm else R.string.album_delete)
        deleteBtn.setTextColor(getColor(R.color.ink))
        if (on) deleteBtn.setBackgroundResource(R.drawable.bg_pill_accent) else deleteBtn.background = null
    }

    // ---------- keys ----------

    /** The wheel: 10 s back (up) or on (down). */
    override fun onWheel(direction: Int): Boolean {
        val p = loaded() ?: return true
        p.seek(PlayerRules.jump(p.position(), direction, p.tape.totalMs))
        return true
    }

    override fun onEnterKey(): Boolean {
        playOrPause()
        return true
    }

    /** While it plays the side button only turns the screen off (RecordTap); paused, back to the album. */
    override fun onSideTap(): Boolean {
        val action = RecordTap.decide(RecordingService.active, fromScreenOff = false, playing = app.player.playing)
        if (action == RecordTap.Action.SCREEN_OFF) app.sleepScreen() else leave()
        return true
    }

    companion object {
        private const val TAG = "agent0"
        const val EXTRA_ID = "id"
        private const val TICK_MS = 1_000L
        private const val CONFIRM_MS = 3_000L
        private const val OFFLINE_RETRY_MS = 15_000L
    }
}
