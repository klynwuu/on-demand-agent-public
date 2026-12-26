package dev.r1reborn.agent0.ui

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.BotChoice
import dev.r1reborn.agent0.core.HoldBook
import dev.r1reborn.agent0.core.ItemStates
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.LocalPolicy
import dev.r1reborn.agent0.core.SegmentTitle
import dev.r1reborn.agent0.core.ShotRoute
import dev.r1reborn.agent0.core.Shown
import dev.r1reborn.agent0.core.Timefmt
import dev.r1reborn.agent0.core.TwoTapConfirm
import dev.r1reborn.agent0.core.UpStep
import dev.r1reborn.agent0.data.ItemRow
import dev.r1reborn.agent0.data.LocalState
import dev.r1reborn.agent0.hw.Lens
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * "Where is it now": the steps from the R1 to the Mac Mini to the bot for the item just made, and
 * "see reply" once the bot has answered. Reasons for waiting (hotspot, Wi-Fi, a failed upload) take
 * the place of the second step, as before.
 */
class StatusActivity : BaseActivity() {
    private lateinit var kind: TextView
    private lateinit var made: TextView
    private lateinit var big: TextView
    private lateinit var steps: LinearLayout
    private lateinit var stepLine: View
    private lateinit var detail: TextView
    private lateinit var replyBtn: View
    private lateinit var discardBtn: KeyButton
    private lateinit var sendNowBtn: View
    private lateinit var playBtn: KeyButton
    private lateinit var homeBtn: View
    private lateinit var voicePlay: KeyButton
    private var itemId: String? = null

    /** The recording's hold group, if it has one: during its grace it can still be thrown away. */
    private var holdGroup: String? = null
    private var groupRead = false
    private val discardConfirm = TwoTapConfirm()
    private val shownArmed = Shown<Boolean>()

    /** The reply the play key reads. */
    private var replyId: String? = null
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    /** The network flags are not reported as changes, so look once a second; only changes are drawn. */
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            app.main.postAtTime(this, TICK, SystemClock.uptimeMillis() + 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_status)
        kind = findViewById(R.id.kind)
        made = findViewById(R.id.made)
        big = findViewById(R.id.big)
        steps = findViewById(R.id.steps)
        stepLine = findViewById(R.id.stepLine)
        detail = findViewById(R.id.detail)
        replyBtn = findViewById(R.id.replyBtn)
        homeBtn = findViewById(R.id.homeBtn)
        homeBtn.setOnClickListener { goHome() }
        replyBtn.setOnClickListener {
            startActivity(Intent(this, ChatActivity::class.java))
            finish()
        }
        discardBtn = findViewById(R.id.discardBtn)
        sendNowBtn = findViewById(R.id.sendNowBtn)
        playBtn = findViewById(R.id.playBtn)
        discardBtn.setOnClickListener { discardTapped() }
        sendNowBtn.setOnClickListener {
            discardConfirm.disarm()
            holdGroup?.let { app.holds.sendNow(it) }
            refresh()
        }
        playBtn.setOnClickListener { replyId?.let { app.speech.toggle(it) } }
        voicePlay = findViewById(R.id.voicePlay)
        voicePlay.setOnClickListener { replyId?.let { app.speech.toggle(it) } }
        itemId = intent.getStringExtra(EXTRA_ITEM)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_ITEM)?.let {
            itemId = it
            groupRead = false
        }
    }

    override fun onResume() {
        super.onResume()
        app.main.removeCallbacksAndMessages(TICK)
        app.main.postAtTime(ticker, TICK, SystemClock.uptimeMillis() + 1_000)
    }

    override fun onPause() {
        app.main.removeCallbacksAndMessages(TICK)
        discardConfirm.disarm()
        super.onPause()
    }

    /** "discard" turns into "tap again" for 3 s; the second tap deletes it all, if it is still held. */
    private fun discardTapped() {
        val group = holdGroup ?: return
        if (!discardConfirm.tap(SystemClock.uptimeMillis())) {
            refresh()
            return
        }
        discardBtn.isEnabled = false
        app.io.execute {
            val ok = app.holds.discard(group)
            app.main.post {
                if (isDestroyed) return@post
                if (ok) {
                    app.toast(R.string.discarded)
                    goHome()
                } else {
                    // Its grace ran out just now: it is on its way.
                    discardBtn.isEnabled = true
                    refresh()
                }
            }
        }
    }

    /** Grace keys: shown with the seconds left while it can still be thrown away; gone once it is on its way. */
    private fun showGrace(): Int {
        if (!groupRead) {
            holdGroup = itemId?.let { app.items.holdGroupOf(it) }
            groupRead = true
        }
        val state = app.holds.state(holdGroup)
        val grace = state == HoldBook.State.GRACE
        val left = if (grace) app.holds.secondsLeft(holdGroup) else 0
        discardBtn.shown(grace)
        sendNowBtn.shown(grace)
        val armed = grace && discardConfirm.armed(SystemClock.uptimeMillis())
        if (shownArmed.changed(armed)) {
            discardBtn.text = getString(if (armed) R.string.discard_confirm else R.string.discard)
            discardBtn.accent = armed
            // The longer "tap again" gets the home key's room; leaving still works with back and the side key.
            homeBtn.shown(!armed)
        }
        if (!grace) discardConfirm.disarm()
        return left
    }

    override fun refresh() {
        val id = itemId ?: return
        val row = app.items.byId(id)
        if (row == null) {
            kind.show(getString(R.string.status_gone))
            made.shown(false)
            big.show("")
            steps.shown(false)
            stepLine.shown(false)
            detail.show("")
            replyBtn.shown(false)
            playBtn.shown(false)
            voicePlay.shown(false)
            return
        }
        val graceLeft = showGrace()
        // A short video is several parts: show the one that is furthest behind.
        val group = row.groupId?.let { app.items.group(it) }.orEmpty().ifEmpty { listOf(row) }
        val lead = group.minByOrNull { progress(it) } ?: row
        showDisplay(row, group)

        val uploading = lead.localState == LocalState.QUEUED && lead.upStep != UpStep.DONE && lead.upStep != UpStep.FAILED
        val stored = lead.upStep == UpStep.DONE
        val rank = ItemStates.rank(lead.serverState) ?: if (stored) 1 else -1
        val bot = BotChoice.displayName(row.botId, app.settings.config?.bots.orEmpty())
        val failed = !stored && lead.upStep == UpStep.FAILED
        // Stored on the Mac only (spec 0.5.0 section 1): no bot steps and no waiting for a reply.
        val route = ShotRoute.steps(row.kind, row.toBot)
        val storedLabel = getString(if (row.toBot) R.string.step_stored else R.string.step_stored_only)
        val list = mutableListOf<Pair<String, Boolean>>()
        list += getString(R.string.step_local) to true
        list += when {
            graceLeft > 0 -> getString(R.string.step_grace, graceLeft) to false
            stored -> storedLabel to true
            lead.upStep == UpStep.FAILED -> getString(R.string.step_failed, lead.lastError ?: "") to false
            !app.net.online -> getString(R.string.step_wait_net) to false
            lead.kind == Kinds.VIDEO && !LocalPolicy.mayUploadNow(Kinds.VIDEO, app.settings.videoWifiOnly, app.net.online, app.net.metered) ->
                getString(R.string.step_waiting_wifi) to false
            uploading && lead.sizeBytes != null && lead.sizeBytes > 0 ->
                getString(R.string.step_uploading, (lead.sentBytes * 100 / lead.sizeBytes).toInt()) to false
            else -> storedLabel to false
        }
        if (ShotRoute.Step.TRANSCRIBED in route) list += getString(R.string.step_transcribed) to (rank >= ItemStates.rank("transcribed")!!)
        if (ShotRoute.Step.FORWARDED in route) list += getString(R.string.step_forwarded, bot) to (rank >= ItemStates.rank("forwarded")!!)
        val replied = ShotRoute.Step.REPLIED in route && rank >= ItemStates.rank("replied")!!
        if (ShotRoute.Step.REPLIED in route) list += getString(R.string.step_replied, bot) to replied

        steps.shown(true)
        stepLine.shown(true)
        if (steps.childCount != list.size) {
            steps.removeAllViews()
            repeat(list.size) { steps.addView(LayoutInflater.from(this).inflate(R.layout.item_step, steps, false)) }
            stepLine.layoutParams = stepLine.layoutParams.apply { height = ((list.size - 1) * 25 * resources.displayMetrics.density).toInt() }
        }
        list.forEachIndexed { i, (label, done) ->
            val v = steps.getChildAt(i)
            // The dot's background is only set when it changes (setBackgroundResource skips the same id).
            v.findViewById<View>(R.id.dot).setBackgroundResource(if (done) R.drawable.step_done else R.drawable.step_todo)
            val t = v.findViewById<TextView>(R.id.label)
            t.show(label)
            // A failed upload is said in ink, not in the grey of steps still to come.
            t.isEnabled = done || (failed && i == 1)
        }
        // The reply, if the Mac can read it: a voice reply shows its play key and text here; a text
        // reply gets a play key in the bottom row.
        val reply = if (replied && app.speech.offered) app.messages.replyTo(id)?.takeIf { !it.text.isNullOrBlank() } else null
        replyId = reply?.id
        val voice = reply?.voice == true
        detail.show(
            (if (voice) reply?.text else null)
                ?: lead.serverError
                ?: row.transcript?.take(120)?.let { getString(R.string.status_quote, it) }
                ?: when {
                    replied -> ""
                    failed -> getString(R.string.status_failed_hint)
                    // Nothing to wait for: once on the Mac, say how to show it to the bot after all.
                    !row.toBot -> if (stored) getString(R.string.status_kept) else ""
                    else -> getString(R.string.status_working)
                },
        )
        replyBtn.shown(replied && graceLeft == 0)
        voicePlay.shown(voice)
        playBtn.shown(reply != null && !voice)
        if (reply != null) (if (voice) voicePlay else playBtn).showSpeech(app.speech.key(reply.id), app.speech.cached(reply.id))
    }

    /** What it is, when it was made, and how long (a photo shows the time it was taken). */
    private fun showDisplay(row: ItemRow, group: List<ItemRow>) {
        val time = Instant.ofEpochMilli(row.createdMs).atZone(ZoneId.systemDefault()).format(timeFmt)
        val part = if (row.kind == Kinds.RECORDING) SegmentTitle.partOf(row.title, app.allWords()) else 1
        val label = when (row.kind) {
            Kinds.RECORDING -> getString(R.string.status_recording)
            Kinds.VOICE -> getString(R.string.status_voice)
            Kinds.VIDEO -> if (group.size > 1) getString(R.string.status_clip_parts, group.size) else getString(R.string.status_clip)
            else -> getString(if (row.lens == Lens.SELF.wire) R.string.status_selfie else R.string.status_photo)
        }
        kind.show(label)
        val photo = row.kind == Kinds.PHOTO || row.kind == Kinds.KEYFRAME
        made.shown(!photo)
        if (photo) {
            big.show(time)
        } else {
            made.show(if (part > 1) getString(R.string.status_part, time, part) else time)
            val clock = Timefmt.clock(group.sumOf { it.durationMs ?: 0 })
            // An hour or more ("1:02:03") would not fit next to the label at full size.
            val size = if (clock.length > 5) 27f else 36f
            val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, resources.displayMetrics)
            if (big.textSize != px) big.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
            big.show(clock)
        }
    }

    private fun progress(r: ItemRow): Int = when {
        r.upStep != UpStep.DONE -> -1
        else -> ItemStates.rank(r.serverState) ?: 1
    }

    companion object {
        const val EXTRA_ITEM = "item"
        private val TICK = Any()
    }
}
