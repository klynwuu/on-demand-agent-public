package dev.r1reborn.agent0.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.HomeKeys
import dev.r1reborn.agent0.core.RecordTap
import dev.r1reborn.agent0.data.ProvisionImport
import dev.r1reborn.agent0.rec.RecordingService
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The launcher: the small black screen (time, link, bot), the record dial, album and settings, and
 * photo / clip / chat. The wheel walks through the six; the selected one lights its lamp.
 *
 * Nothing redraws while nothing changes: the clock is touched when the minute turns, the rest when
 * the app reports a change or the network flags differ from what is shown.
 */
class HomeActivity : BaseActivity() {
    private lateinit var clock: TextView
    private lateinit var netLamp: Lamp
    private lateinit var netState: TextView
    private lateinit var botLine: TextView
    private lateinit var dial: Dial
    private lateinit var recordTitle: TextView
    private lateinit var recordSub: TextView
    private lateinit var lamps: Array<Lamp>
    private lateinit var keySubs: Array<TextView>
    private var selected = HomeKeys.RECORD

    private val clockFmt = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    // Read from the database on resume and on app changes only, not on every tick.
    private var pending = 0
    private var unread = 0

    /**
     * Once a second while on screen: compares the minute and the in-memory link flags with what is
     * shown and touches nothing if they are the same. Stops in onPause (also when the screen goes off).
     */
    private val ticker = object : Runnable {
        override fun run() {
            showClock()
            showNet()
            app.main.postAtTime(this, TICK, SystemClock.uptimeMillis() + 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_home)
        clock = findViewById(R.id.clock)
        netLamp = findViewById(R.id.netLamp)
        netState = findViewById(R.id.netState)
        botLine = findViewById(R.id.botLine)
        dial = findViewById(R.id.recordDial)
        recordTitle = findViewById(R.id.recordTitle)
        recordSub = findViewById(R.id.recordSub)
        val keys = listOf(
            Triple(R.id.photoKey, R.drawable.ic_photo, R.string.home_photo),
            Triple(R.id.clipKey, R.drawable.ic_clip, R.string.home_clip),
            Triple(R.id.chatKey, R.drawable.ic_chat, R.string.home_chat),
        ).map { (id, icon, label) ->
            findViewById<View>(id).apply {
                findViewById<ImageView>(R.id.icon).setImageResource(icon)
                findViewById<TextView>(R.id.label).setText(label)
            }
        }
        // In HomeKeys order.
        lamps = arrayOf(
            findViewById(R.id.recordLamp),
            findViewById(R.id.albumLamp),
            findViewById(R.id.settingsLamp),
            keys[0].findViewById(R.id.lamp),
            keys[1].findViewById(R.id.lamp),
            keys[2].findViewById(R.id.lamp),
        )
        keySubs = Array(3) { keys[it].findViewById(R.id.sub) }
        dial.setOnClickListener { open(HomeKeys.RECORD) }
        keys[0].setOnClickListener { open(HomeKeys.PHOTO) }
        keys[1].setOnClickListener { open(HomeKeys.CLIP) }
        keys[2].setOnClickListener { open(HomeKeys.CHAT) }
        findViewById<View>(R.id.settingsKey).setOnClickListener { open(HomeKeys.SETTINGS) }
        findViewById<View>(R.id.albumKey).setOnClickListener { open(HomeKeys.ALBUM) }
        showSelection()
    }

    override fun onResume() {
        super.onResume()
        when (val r = ProvisionImport.runIfPresent(this)) {
            ProvisionImport.Outcome.Imported -> Toast.makeText(this, R.string.provision_imported, Toast.LENGTH_LONG).show()
            is ProvisionImport.Outcome.Rejected -> Toast.makeText(this, getString(R.string.provision_rejected, r.why), Toast.LENGTH_LONG).show()
            ProvisionImport.Outcome.None -> Unit
        }
        if (!app.settings.setupSeen && needsSetup()) {
            app.settings.setupSeen = true
            startActivity(Intent(this, SetupActivity::class.java))
        }
        app.main.removeCallbacksAndMessages(TICK)
        app.main.postAtTime(ticker, TICK, SystemClock.uptimeMillis() + 1_000)
        // 0.5.1: a new system screenshot reaches the Mac without the album being opened (off the
        // main thread; nothing at all when MediaStore has not changed).
        app.screenshots.request()
    }

    override fun onPause() {
        app.main.removeCallbacksAndMessages(TICK)
        super.onPause()
    }

    private fun needsSetup(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ||
            app.settings.bridgeUrl.isBlank()

    /** On resume and whenever the app reports a change. Only views whose value differs are touched. */
    override fun refresh() {
        pending = app.items.pendingCount()
        unread = app.messages.unseenCount()
        showClock()
        showNet()
        botLine.show(app.settings.currentBotName())
        val recording = RecordingService.active
        recordTitle.show(getString(if (recording) R.string.recording_title else R.string.home_record))
        recordSub.show(getString(if (recording) R.string.home_record_sub_active else R.string.home_record_sub))
        dial.describe(getString(if (recording) R.string.home_record_desc_active else R.string.home_record_desc))
        keySubs[0].show(getString(if (recording) R.string.home_photo_sub_rec else R.string.home_photo_sub))
        keySubs[1].show(
            if (recording) getString(R.string.home_clip_sub_busy)
            else getString(R.string.home_clip_sub, (app.settings.videoMaxMs() / 1000).toInt()),
        )
        keySubs[2].show(if (unread > 0) getString(R.string.home_chat_unread, unread) else getString(R.string.home_chat_sub))
        // Orange stays the wheel's; dark says there are pictures.
        lamps[HomeKeys.ALBUM].marked = app.items.hasAlbum()
    }

    private fun showClock() {
        clock.show(LocalTime.now().format(clockFmt))
    }

    private fun showNet() {
        val s = app.status
        val unset = app.settings.bridgeUrl.isBlank() || app.secrets.token().isNullOrEmpty()
        val (text, ok) = when {
            unset -> getString(R.string.net_unset) to false
            !app.net.online -> (if (pending > 0) getString(R.string.net_pending, pending) else getString(R.string.net_offline)) to false
            s.authFailed -> getString(R.string.net_auth) to false
            s.incompatible -> getString(R.string.net_incompatible) to false
            pending > 0 && s.reachable -> getString(R.string.net_uploading, pending) to true
            pending > 0 -> getString(R.string.net_pending, pending) to false
            s.reachable || s.lastFailMs == 0L -> getString(R.string.net_ok) to true
            else -> getString(R.string.net_unreachable) to false
        }
        netState.show(text)
        netLamp.lit = ok
    }

    private fun showSelection() {
        lamps.forEachIndexed { i, lamp -> lamp.lit = i == selected }
    }

    private fun open(i: Int) {
        selected = i
        showSelection()
        when (i) {
            HomeKeys.RECORD -> startActivity(Intent(this, RecordActivity::class.java).putExtra(RecordActivity.EXTRA_START, !RecordingService.active))
            HomeKeys.PHOTO -> startActivity(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_MODE, CameraActivity.MODE_PHOTO))
            HomeKeys.CLIP -> if (RecordingService.active) {
                Toast.makeText(this, R.string.video_busy_recording, Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(this, CameraActivity::class.java).putExtra(CameraActivity.EXTRA_MODE, CameraActivity.MODE_VIDEO))
            }
            HomeKeys.CHAT -> startActivity(Intent(this, ChatActivity::class.java))
            HomeKeys.SETTINGS -> startActivity(Intent(this, SettingsActivity::class.java))
            HomeKeys.ALBUM -> startActivity(Intent(this, AlbumActivity::class.java))
        }
    }

    override fun onWheel(direction: Int): Boolean {
        selected = HomeKeys.step(selected, direction)
        showSelection()
        return true
    }

    override fun onEnterKey(): Boolean {
        open(selected)
        return true
    }

    /** Home: a tap starts a recording; during one it turns the screen off and never stops it (RecordTap). */
    override fun onSideTap(): Boolean {
        when (RecordTap.decide(RecordingService.active, fromScreenOff = false, playing = app.player.playing)) {
            RecordTap.Action.START -> startActivity(Intent(this, RecordActivity::class.java).putExtra(RecordActivity.EXTRA_START, true))
            RecordTap.Action.SCREEN_OFF -> app.sleepScreen()
            RecordTap.Action.NONE -> Unit
        }
        return true
    }

    private companion object {
        val TICK = Any()
    }
}
