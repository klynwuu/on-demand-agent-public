package dev.r1reborn.agent0.ui

import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.Formatter
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.ApiResult
import dev.r1reborn.agent0.core.BotChoice
import dev.r1reborn.agent0.core.ClipLength
import dev.r1reborn.agent0.core.ClipVolume
import dev.r1reborn.agent0.core.Language
import dev.r1reborn.agent0.core.Protocol
import dev.r1reborn.agent0.core.ShotRoute
import dev.r1reborn.agent0.core.SpaceRule
import dev.r1reborn.agent0.core.UrlRule
import dev.r1reborn.agent0.core.VolumeRow
import dev.r1reborn.agent0.data.ProvisionImport
import dev.r1reborn.agent0.hw.Lens

/**
 * Language, Wi-Fi, bridge address and token, video options, retention, storage, lens test, about. Holding the side
 * button here does not talk: held for 8 s it opens the power menu instead. 0.5.1: the music stream's volume
 * (spoken replies, the player, clips) for the output in use.
 */
class SettingsActivity : BaseActivity() {
    private lateinit var scroll: ScrollView
    private lateinit var urlField: EditText
    private lateinit var tokenField: EditText
    private lateinit var tokenState: TextView
    private lateinit var testResult: TextView
    private lateinit var retention: TextView
    private lateinit var storage: TextView
    private lateinit var storageState: TextView
    private lateinit var lensState: TextView
    private lateinit var wifiLever: Lever
    private lateinit var hdLever: Lever
    private lateinit var langLever: Lever
    private lateinit var langZh: TextView
    private lateinit var langEn: TextView
    private lateinit var macLamp: Lamp
    private lateinit var macState: TextView
    private lateinit var netLamp: Lamp
    private lateinit var netState: TextView
    private lateinit var btLamp: Lamp
    private lateinit var btState: TextView
    private lateinit var speakRow: View
    private lateinit var speakLever: Lever
    private lateinit var shotsBox: View
    private lateinit var shotsLever: Lever
    private lateinit var clipBtn: KeyButton
    private lateinit var clipLabel: TextView
    private lateinit var volumeOut: TextView
    private lateinit var volumeBar: VolumeBar
    private lateinit var audio: AudioManager

    /** What the volume row shows: the music stream's level (-1 before the first read) and its output. */
    private var shownVolume = -1
    private var shownOutput: VolumeRow.Output? = null

    /** The tone after a volume change: made at the first one, let go in onPause; none if it cannot be made. */
    private var tone: ToneGenerator? = null
    private var toneUnavailable = false
    private var toneAt = 0L

    /**
     * The Wi-Fi and Mac Mini rows follow the in-memory link flags, the volume row the music stream and
     * its output; once a second, drawn only on change.
     */
    private val ticker = object : Runnable {
        override fun run() {
            showLink()
            showVolume()
            app.main.postAtTime(this, TICK, SystemClock.uptimeMillis() + 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        // ScrollView makes itself focusable in its constructor; the wheel scrolls it, focus never should.
        scroll = findViewById<ScrollView>(R.id.scroll).apply { isFocusable = false }
        urlField = findViewById(R.id.urlField)
        tokenField = findViewById(R.id.tokenField)
        tokenState = findViewById(R.id.tokenState)
        testResult = findViewById(R.id.testResult)
        retention = findViewById(R.id.retention)
        storage = findViewById(R.id.storage)
        storageState = findViewById(R.id.storageState)
        lensState = findViewById(R.id.lensState)
        wifiLever = findViewById(R.id.wifiLever)
        hdLever = findViewById(R.id.hdLever)
        langLever = findViewById(R.id.langLever)
        langZh = findViewById(R.id.langZh)
        langEn = findViewById(R.id.langEn)
        macLamp = findViewById(R.id.macLamp)
        macState = findViewById(R.id.macState)
        netLamp = findViewById(R.id.netLamp)
        netState = findViewById(R.id.netState)
        btLamp = findViewById(R.id.btLamp)
        btState = findViewById(R.id.btState)
        speakRow = findViewById(R.id.speakRow)
        speakLever = findViewById(R.id.speakLever)
        shotsBox = findViewById(R.id.shotsBox)
        shotsLever = findViewById(R.id.shotsLever)
        clipBtn = findViewById(R.id.clipBtn)
        clipLabel = findViewById(R.id.clipLabel)
        volumeOut = findViewById(R.id.volumeOut)
        volumeBar = findViewById(R.id.volumeBar)
        audio = getSystemService(AudioManager::class.java)
        // 0.5.1: as on the player page, a key is one step, a touch on the bar the nearest step.
        findViewById<View>(R.id.volDownBtn).setOnClickListener { setVolume(ClipVolume.step(level(), -1, maxVolume())) }
        findViewById<View>(R.id.volUpBtn).setOnClickListener { setVolume(ClipVolume.step(level(), 1, maxVolume())) }
        volumeBar.onPick = { setVolume(ClipVolume.atFraction(it, maxVolume())) }
        // Not focusable until tapped: a wheel step that leaves touch mode (no accessibility
        // service) would otherwise put the focus, and the page, on the address field.
        for (field in listOf(urlField, tokenField)) {
            field.isFocusable = false
            field.setOnClickListener { v ->
                if (!v.isFocusable) {
                    v.isFocusableInTouchMode = true
                    v.requestFocus()
                    getSystemService(InputMethodManager::class.java).showSoftInput(v, 0)
                }
            }
        }

        findViewById<View>(R.id.backBtn).setOnClickListener { goHome() }
        findViewById<View>(R.id.saveBtn).setOnClickListener { save() }
        findViewById<View>(R.id.testBtn).setOnClickListener { test() }
        // Language: the lever swaps, either word picks itself. Takes effect at once (the screens
        // are drawn again in the new language); a recording carries on.
        findViewById<View>(R.id.langBtn).setOnClickListener { setLanguage(app.language.other()) }
        langZh.setOnClickListener { setLanguage(Language.ZH) }
        langEn.setOnClickListener { setLanguage(Language.EN) }
        for (id in intArrayOf(R.id.netRow, R.id.netBtn)) {
            findViewById<View>(id).setOnClickListener { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }
        }
        for (id in intArrayOf(R.id.btRow, R.id.btBtn)) {
            findViewById<View>(id).setOnClickListener { startActivity(Intent(this, BluetoothActivity::class.java)) }
        }
        // 0.5.0: photos and clips from the home page go to the bot too; off = stored on the Mac only.
        findViewById<View>(R.id.shotsRow).setOnClickListener {
            app.settings.sendShotsToBot = !app.settings.sendShotsToBot
            showSwitches()
        }
        speakRow.setOnClickListener {
            app.settings.speakReplies = !app.settings.speakReplies
            if (!app.settings.speakReplies) app.speech.stop()
            showSwitches()
        }
        // One tap: the next length. A clip being filmed keeps the length it started with.
        for (id in intArrayOf(R.id.clipRow, R.id.clipBtn)) {
            findViewById<View>(id).setOnClickListener {
                app.settings.clipSeconds = ClipLength.next(app.settings.clipSeconds)
                showClipLength()
            }
        }
        findViewById<View>(R.id.wifiRow).setOnClickListener {
            app.settings.videoWifiOnly = !app.settings.videoWifiOnly
            app.uploader.kick()
            showSwitches()
        }
        findViewById<View>(R.id.hdRow).setOnClickListener {
            app.settings.video720p = !app.settings.video720p
            showSwitches()
        }
        findViewById<View>(R.id.lessBtn).setOnClickListener { app.settings.retentionDays = app.settings.retentionDays - 1; refresh() }
        findViewById<View>(R.id.moreBtn).setOnClickListener { app.settings.retentionDays = app.settings.retentionDays + 1; refresh() }
        findViewById<View>(R.id.cleanBtn).setOnClickListener {
            app.io.execute {
                val n = app.uploader.cleanNow()
                app.main.post { Toast.makeText(this, getString(R.string.cleaned, n), Toast.LENGTH_SHORT).show(); refresh() }
            }
        }
        findViewById<View>(R.id.retryBtn).setOnClickListener {
            val n = app.items.retryFailed()
            app.messages.retryFailed()
            app.uploader.kick()
            Toast.makeText(this, getString(R.string.retried, n), Toast.LENGTH_SHORT).show()
            refresh()
        }
        findViewById<View>(R.id.lensOutBtn).setOnClickListener { lens(Lens.OUT) }
        findViewById<View>(R.id.lensSelfBtn).setOnClickListener { lens(Lens.SELF) }
        findViewById<View>(R.id.lensParkBtn).setOnClickListener { lens(Lens.PARKED) }
        findViewById<View>(R.id.lensSyncBtn).setOnClickListener {
            lensState.setText(R.string.lens_moving)
            app.resyncLens { ok -> lensResult(ok, getString(R.string.lens_park)) }
        }
        findViewById<View>(R.id.setupBtn).setOnClickListener { startActivity(Intent(this, SetupActivity::class.java)) }
        findViewById<View>(R.id.powerBtn).setOnClickListener { app.powerMenu() }

        urlField.setText(app.settings.bridgeUrl)
        showSwitches()
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"
        findViewById<TextView>(R.id.about).text = getString(R.string.about_text, version, Protocol.VERSION)
    }

    override fun onResume() {
        super.onResume()
        if (ProvisionImport.runIfPresent(this) == ProvisionImport.Outcome.Imported) {
            Toast.makeText(this, R.string.provision_imported, Toast.LENGTH_LONG).show()
            urlField.setText(app.settings.bridgeUrl)
        }
        app.main.removeCallbacksAndMessages(TICK)
        app.main.postAtTime(ticker, TICK, SystemClock.uptimeMillis() + 1_000)
        // Changed elsewhere meanwhile (the player page, headphones connected).
        showVolume()
    }

    override fun onPause() {
        app.main.removeCallbacksAndMessages(TICK)
        tone?.release()
        tone = null
        toneUnavailable = false
        super.onPause()
    }

    // ---------- volume (0.5.1) ----------

    private fun maxVolume(): Int = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)

    private fun level(): Int = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

    /** The level and the output it belongs to; each view is touched only when its value changed. */
    private fun showVolume() {
        val v = level()
        if (v != shownVolume) {
            shownVolume = v
            val max = maxVolume()
            volumeBar.lit = ClipVolume.lit(v, max)
            volumeBar.describe(getString(R.string.volume_level, ClipVolume.percent(v, max)))
        }
        val out = VolumeRow.output(app.speech.external)
        if (out != shownOutput) {
            shownOutput = out
            volumeOut.show(getString(if (out == VolumeRow.Output.EXTERNAL) R.string.volume_out_external else R.string.volume_out_speaker))
        }
    }

    /** Sets the music stream without the system's volume panel (flags 0); a change is heard as a short tone. */
    private fun setVolume(level: Int) {
        val before = level()
        val v = level.coerceIn(0, maxVolume())
        if (v != before) audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
        val now = level()
        showVolume()
        if (now != before) beep(now)
    }

    private fun beep(level: Int) {
        val ownTone = tone != null && SystemClock.uptimeMillis() - toneAt < VolumeRow.TONE_MS + 150
        if (!VolumeRow.tone(level, app.speech.micBusy(), audio.isMusicActive, ownTone)) return
        val t = tone ?: run {
            if (toneUnavailable) return
            try {
                ToneGenerator(AudioManager.STREAM_MUSIC, ToneGenerator.MAX_VOLUME)
            } catch (e: RuntimeException) {
                toneUnavailable = true
                return
            }
        }
        tone = t
        t.startTone(ToneGenerator.TONE_PROP_BEEP, VolumeRow.TONE_MS)
        toneAt = SystemClock.uptimeMillis()
    }

    private fun setLanguage(l: Language) {
        if (l == app.language) return
        app.setLanguage(l)
    }

    private fun showSwitches() {
        val zh = app.language == Language.ZH
        langLever.right = !zh
        langZh.paint(zh)
        langEn.paint(!zh)
        wifiLever.right = app.settings.videoWifiOnly
        hdLever.right = app.settings.video720p
        speakLever.right = app.settings.speakReplies
        shotsLever.right = app.settings.sendShotsToBot
        showClipLength()
    }

    private fun lengthText(ms: Long): String {
        val (n, minutes) = ClipLength.parts(ms)
        return getString(if (minutes) R.string.length_min else R.string.length_s, n)
    }

    /** The chosen length; under it, the Mac's limit when that makes clips shorter (an older bridge: 30 s). */
    private fun showClipLength() {
        val chosen = app.settings.clipSeconds
        clipBtn.show(lengthText(chosen * 1000L))
        val bridge = app.settings.bridgeVideoMaxMs()
        val name = getString(R.string.clip_length)
        clipLabel.show(if (ClipLength.capped(chosen, bridge)) name + "\n" + getString(R.string.clip_length_capped, lengthText(bridge)) else name)
    }

    /** The chosen language in ink and medium weight, the other in grey. */
    private fun TextView.paint(chosen: Boolean) {
        val color = getColor(if (chosen) R.color.ink else R.color.ink2)
        if (currentTextColor != color) setTextColor(color)
        val weight = if (chosen) 500 else 300
        if (typeface?.weight != weight) typeface = android.graphics.Typeface.create(typeface, weight, false)
        isSelected = chosen
    }

    private fun showLink() {
        val wifi = app.net.wifi
        netState.show(getString(if (wifi) R.string.wifi_on else R.string.wifi_off))
        netLamp.lit = wifi
        val s = app.status
        val (text, ok) = when {
            app.settings.bridgeUrl.isBlank() || app.secrets.token().isNullOrEmpty() -> getString(R.string.net_unset) to false
            !app.net.online -> getString(R.string.net_offline) to false
            s.authFailed -> getString(R.string.net_auth) to false
            s.incompatible -> getString(R.string.net_incompatible) to false
            s.reachable || s.lastFailMs == 0L -> getString(R.string.net_ok) to true
            else -> getString(R.string.net_unreachable) to false
        }
        macState.show(text)
        macLamp.lit = ok
        val bt = app.speech.bluetoothName
        btState.show(bt ?: getString(R.string.bt_none))
        btLamp.lit = bt != null
        val offered = app.speech.offered
        speakRow.shown(offered)
        shotsBox.shown(ShotRoute.switchShown(app.settings.config?.storeOnly == true))
    }

    override fun refresh() {
        showClipLength()
        val token = app.secrets.masked()?.let { getString(R.string.token_saved, it) } ?: getString(R.string.token_none)
        tokenState.show(getString(if (app.secrets.usingFallback) R.string.token_line_fallback else R.string.token_line, token))
        retention.show(app.settings.retentionDays.toString())
        showSwitches()
        showLink()
        showVolume()
        app.io.execute {
            val (bytes, files) = app.media.usage()
            val free = app.media.freeBytes()
            val pending = app.items.pendingCount()
            val failed = app.items.failedCount()
            app.main.post {
                if (isDestroyed) return@post
                val size = Formatter.formatShortFileSize(this, bytes)
                val freeLine = getString(
                    if (SpaceRule.canStartRecording(free)) R.string.storage_free else R.string.storage_free_low,
                    Formatter.formatShortFileSize(this, free),
                )
                val lines = mutableListOf(getString(R.string.storage_detail, size, files, pending))
                if (failed > 0) lines += getString(R.string.storage_failed, failed)
                lines += freeLine
                storage.show(lines.joinToString("\n"))
                storageState.show(getString(if (SpaceRule.canStartRecording(free)) R.string.storage_ok else R.string.storage_low))
            }
        }
    }

    private fun save() {
        val url = UrlRule.normalize(urlField.text.toString())
        if (url.isNotEmpty() && !UrlRule.isAcceptable(url)) {
            Toast.makeText(this, R.string.bridge_url_bad, Toast.LENGTH_SHORT).show()
            return
        }
        app.settings.bridgeUrl = url
        val token = tokenField.text.toString().trim()
        if (token.isNotEmpty() && !app.secrets.setToken(token)) {
            Toast.makeText(this, getString(R.string.provision_rejected, "token_store"), Toast.LENGTH_LONG).show()
            return
        }
        tokenField.setText("")
        for (field in listOf(urlField, tokenField)) {
            field.clearFocus()
            field.isFocusable = false
        }
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(urlField.windowToken, 0)
        app.uploader.settingsChanged()
        app.poller.kick()
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show()
        refresh()
    }

    private fun test() {
        testResult.setText(R.string.testing)
        app.io.execute {
            val health = app.api.health()
            val text = if (health is ApiResult.NetFail) {
                getString(R.string.test_fail, health.message)
            } else when (val r = app.api.config()) {
                is ApiResult.Ok -> {
                    r.value.raw?.let { app.settings.configJson = it }
                    app.status.ok(System.currentTimeMillis())
                    app.status.authFailed = false
                    app.status.incompatible = r.value.protocol != Protocol.VERSION
                    app.uploader.kick()
                    val bot = BotChoice.displayName(app.settings.currentBot(), r.value.bots)
                    getString(R.string.test_ok, r.value.bots.size, bot)
                }
                is ApiResult.Http -> if (r.code == 401) getString(R.string.test_auth_fail) else getString(R.string.test_fail, "HTTP ${r.code}")
                is ApiResult.NetFail -> getString(R.string.test_fail, r.message)
            }
            app.main.post { if (!isDestroyed) testResult.text = text }
        }
    }

    private fun lens(to: Lens) {
        lensState.setText(R.string.lens_moving)
        val label = getString(when (to) { Lens.OUT -> R.string.lens_out; Lens.SELF -> R.string.lens_self; Lens.PARKED -> R.string.lens_park })
        app.moveLens(to) { ok -> lensResult(ok, label) }
    }

    private fun lensResult(ok: Boolean, label: String) {
        if (isDestroyed) return
        app.io.execute {
            val simulated = app.motor.simulated
            app.main.post {
                if (isDestroyed) return@post
                lensState.text = when {
                    !ok -> getString(R.string.lens_failed)
                    simulated -> getString(R.string.lens_fake)
                    else -> getString(R.string.lens_result, label)
                }
            }
        }
    }

    override fun onWheel(direction: Int): Boolean {
        // A jump, not a smooth scroll (spec 3: nothing animates).
        scroll.scrollBy(0, direction * dp(80))
        return true
    }

    override fun holdTalks() = false

    override fun onSideTap(): Boolean {
        goHome()
        return true
    }

    private companion object {
        val TICK = Any()
    }
}
