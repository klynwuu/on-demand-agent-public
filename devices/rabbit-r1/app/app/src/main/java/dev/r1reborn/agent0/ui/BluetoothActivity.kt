package dev.r1reborn.agent0.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.BtAudio
import dev.r1reborn.agent0.core.BtBond
import dev.r1reborn.agent0.core.BtDevice
import dev.r1reborn.agent0.core.BtPage
import dev.r1reborn.agent0.core.BtPerm
import dev.r1reborn.agent0.core.BtPower
import dev.r1reborn.agent0.hw.BtRadio
import dev.r1reborn.agent0.hw.BtRadios
import dev.r1reborn.agent0.hw.Root

/**
 * Pairs and connects headphones or a speaker (spec 0.4.0 section 5), because Android's own
 * Bluetooth page does not fit the R1's screen. Searches once when it opens; a tap pairs a found
 * device or connects a paired one. Every decision is in core.BtPage; this page feeds it what the
 * radio reports and draws its view, only when that changed. Nothing ticks: one timer at the next
 * deadline (waiting for a headset to connect), if there is one.
 */
class BluetoothActivity : BaseActivity(), BtRadio.Listener {
    private val page = BtPage()
    private lateinit var radio: BtRadio
    private lateinit var scroll: ScrollView
    private lateinit var blockRow: View
    private lateinit var blockText: TextView
    private lateinit var blockBtn: KeyButton
    private lateinit var hint: View
    private lateinit var statusRow: View
    private lateinit var listLine: View
    private lateinit var status: TextView
    private lateinit var againBtn: KeyButton
    private lateinit var rows: LinearLayout
    private lateinit var empty: View
    private var shown: BtPage.View? = null
    private var started = false
    private var resumed = false

    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        page.answered(permitted(), PERMS.any { shouldShowRequestPermissionRationale(it) })
        Log.i(TAG, "bluetooth: permission ${page.perm}")
        sync()
    }

    private val askTurnOn = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { sync() }

    private val timer = Runnable { onTimer() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bluetooth)
        // ScrollView makes itself focusable in its constructor; the wheel scrolls it, focus never should.
        scroll = findViewById<ScrollView>(R.id.scroll).apply { isFocusable = false }
        blockRow = findViewById(R.id.blockRow)
        blockText = findViewById(R.id.blockText)
        blockBtn = findViewById(R.id.blockBtn)
        hint = findViewById(R.id.hint)
        statusRow = findViewById(R.id.statusRow)
        listLine = findViewById(R.id.listLine)
        status = findViewById(R.id.status)
        againBtn = findViewById(R.id.againBtn)
        rows = findViewById(R.id.rows)
        empty = findViewById(R.id.empty)
        radio = BtRadios.factory(this)

        findViewById<View>(R.id.backBtn).setOnClickListener { finish() }
        againBtn.setOnClickListener {
            if (page.searchAgain()) maybeScan()
            render()
        }
        blockBtn.setOnClickListener { blockKey() }
        // The old system page, as a fallback only.
        findViewById<View>(R.id.systemBtn).setOnClickListener { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
    }

    override fun onStart() {
        super.onStart()
        radio.start(this)
        started = true
        sync(away = true)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (page.shouldAsk() && !permitted()) {
            page.asking()
            askPermission.launch(PERMS)
        }
        sync()
    }

    override fun onPause() {
        resumed = false
        // Discovery slows everything else down and pairing during it is unreliable: never left running.
        if (page.paused()) radio.cancelDiscovery()
        super.onPause()
    }

    override fun onStop() {
        app.main.removeCallbacks(timer)
        radio.stop()
        started = false
        super.onStop()
    }

    private fun now(): Long = SystemClock.uptimeMillis()

    private fun permitted(): Boolean = PERMS.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun canUseRadio(): Boolean = page.perm == BtPerm.GRANTED && page.power == BtPower.ON

    /**
     * Reads everything from the radio again: on open, back from a dialog, permission or power
     * changed. [away]: the page was stopped, so a bond may have changed without us hearing it.
     */
    private fun sync(away: Boolean = false) {
        if (!started) return
        page.permission(permitted())
        page.power(radio.power())
        if (canUseRadio()) {
            syncBonded()
            radio.connectedAudio()?.let(page::audioList)
            if (away) for (a in page.pairing()) page.bond(a, radio.bondState(a), now())
        }
        reschedule()
        maybeScan()
        render()
    }

    private fun syncBonded() {
        if (canUseRadio()) page.bondedList(radio.bonded(), now())
    }

    /** Searches once a visit, when the page is in front and can. */
    private fun maybeScan() {
        if (!resumed || !page.wantsScan()) return
        val ok = radio.startDiscovery()
        page.scanStarted(ok)
        Log.i(TAG, "bluetooth: search ${if (ok) "started" else "did not start"}")
    }

    /** One timer, at the first deadline still to come; none when nothing waits. */
    private fun reschedule() {
        app.main.removeCallbacks(timer)
        val next = page.deadlines().values.minOrNull() ?: return
        app.main.postAtTime(timer, maxOf(next, now()))
    }

    private fun onTimer() {
        val now = now()
        for ((address, until) in page.deadlines()) {
            if (until <= now && page.timeout(address, now) == BtPage.Tap.CONNECT) {
                Log.i(TAG, "bluetooth: no audio connection by itself after pairing; asking for it")
                connect(address)
            }
        }
        reschedule()
        render()
    }

    private fun tap(address: String) {
        when (page.tap(address, now())) {
            BtPage.Tap.PAIR -> {
                radio.cancelDiscovery()
                page.pairTried(address, radio.pair(address))
            }
            BtPage.Tap.CONNECT -> connect(address)
            BtPage.Tap.NOTHING -> return
        }
        reschedule()
        render()
    }

    private fun connect(address: String) {
        radio.cancelDiscovery()
        page.connectTried(address, radio.connectAudio(address), now())
    }

    private fun blockKey() {
        when (page.screen()) {
            BtPage.Screen.PERMISSION -> when (page.permKey()) {
                BtPage.PermKey.ASK -> {
                    page.asking()
                    askPermission.launch(PERMS)
                }
                BtPage.PermKey.ELSEWHERE -> grantElsewhere()
            }
            BtPage.Screen.OFF -> radio.turnOn()?.let { askTurnOn.launch(it) }
            else -> Unit
        }
        render()
    }

    /**
     * Android no longer shows the dialog after two refusals. With root this app's own permission is
     * granted directly (the owner just tapped "allow"); without it, the app's system page opens.
     */
    private fun grantElsewhere() {
        val cmd = PERMS.joinToString(" && ") { "pm grant $packageName $it" }
        app.io.execute {
            val ok = Root.present && Root.run(cmd, 30_000) == 0
            app.main.post {
                if (isDestroyed) return@post
                Log.i(TAG, "bluetooth: permission granted with root: $ok")
                if (ok) {
                    page.answered(permitted(), canAskAgain = false)
                    sync()
                } else {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                }
            }
        }
    }

    // ---------- radio events (main thread) ----------

    override fun onPower(power: BtPower) {
        Log.i(TAG, "bluetooth: power $power")
        sync()
    }

    override fun onDiscovery(running: Boolean) {
        page.discovery(running)
        if (!running) Log.i(TAG, "bluetooth: search ended, ${page.view().rows.size} devices shown")
        render()
    }

    override fun onSeen(device: BtDevice, found: Boolean) {
        page.seen(device, found)
        render()
    }

    override fun onBond(address: String, bond: BtBond) {
        Log.i(TAG, "bluetooth: bond $bond")
        page.bond(address, bond, now())
        syncBonded()
        reschedule()
        render()
    }

    override fun onAudio(address: String, state: BtAudio) {
        Log.i(TAG, "bluetooth: audio $state")
        page.audio(address, state)
        syncBonded()
        reschedule()
        render()
    }

    override fun onAudioReady() {
        if (canUseRadio()) radio.connectedAudio()?.let(page::audioList)
        render()
    }

    // ---------- drawing ----------

    override fun refresh() {
        if (::radio.isInitialized) render()
    }

    private fun render() {
        val v = page.view()
        if (v == shown) return
        shown = v
        val open = v.screen == BtPage.Screen.READY || v.screen == BtPage.Screen.WAITING
        blockRow.shown(!open)
        hint.shown(open)
        statusRow.shown(open)
        listLine.shown(open)
        if (!open) {
            blockText.show(
                getString(
                    when (v.screen) {
                        BtPage.Screen.PERMISSION -> R.string.bt_perm_refused
                        BtPage.Screen.OFF -> R.string.bt_off
                        BtPage.Screen.TURNING_ON -> R.string.bt_turning_on
                        else -> R.string.bt_absent
                    },
                ),
            )
            val key = when (v.screen) {
                BtPage.Screen.PERMISSION -> R.string.bt_allow
                BtPage.Screen.OFF, BtPage.Screen.TURNING_ON -> R.string.bt_turn_on
                else -> null
            }
            blockBtn.shown(key != null)
            if (key != null) blockBtn.show(getString(key))
            val enabled = v.screen != BtPage.Screen.TURNING_ON
            if (blockBtn.isEnabled != enabled) blockBtn.isEnabled = enabled
        }
        status.show(
            when (v.status) {
                BtPage.Status.IDLE -> ""
                BtPage.Status.SEARCHING -> getString(R.string.bt_searching)
                BtPage.Status.DONE -> getString(R.string.bt_search_done)
                BtPage.Status.FAILED -> getString(R.string.bt_search_failed)
            },
        )
        if (againBtn.isEnabled != v.searchEnabled) againBtn.isEnabled = v.searchEnabled
        empty.shown(v.nothingFound)
        while (rows.childCount < v.rows.size) {
            val row = LayoutInflater.from(this).inflate(R.layout.item_bt, rows, false)
            row.setOnClickListener { (it.tag as? String)?.let(::tap) }
            rows.addView(row)
        }
        for (i in 0 until rows.childCount) {
            val view = rows.getChildAt(i)
            val r = v.rows.getOrNull(i)
            view.shown(r != null)
            if (r != null) bind(view, r)
        }
    }

    private fun bind(view: View, r: BtPage.Row) {
        view.tag = r.address
        view.findViewById<TextView>(R.id.name).show(r.name)
        view.findViewById<Lamp>(R.id.lamp).apply {
            lit = r.light == BtPage.Light.LIT
            marked = r.light == BtPage.Light.MARKED
        }
        val state = r.state?.let {
            getString(
                when (it) {
                    BtPage.State.CONNECTED -> R.string.bt_connected
                    BtPage.State.CONNECTING -> R.string.bt_connecting
                    BtPage.State.PAIRED -> R.string.bt_paired
                    BtPage.State.PAIRING -> R.string.bt_pairing
                },
            )
        }.orEmpty()
        view.findViewById<TextView>(R.id.state).show(state)
        val note = view.findViewById<TextView>(R.id.note)
        note.shown(r.note != null)
        if (r.note != null) note.show(getString(if (r.note == BtPage.Note.PAIR_FAILED) R.string.bt_pair_failed else R.string.bt_not_connected))
    }

    override fun onWheel(direction: Int): Boolean {
        // A jump, not a smooth scroll (spec 3: nothing animates).
        scroll.scrollBy(0, direction * dp(80))
        return true
    }

    /** As on the settings page: holding the side button does not talk (held 8 s: the power menu). */
    override fun holdTalks() = false

    private companion object {
        const val TAG = "agent0"
        val PERMS = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    }
}
