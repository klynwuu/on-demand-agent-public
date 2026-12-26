package dev.r1reborn.agent0

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.LocaleList
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.camera.camera2.Camera2Config
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraXConfig
import dev.r1reborn.agent0.core.Album
import dev.r1reborn.agent0.core.AlbumEntry
import dev.r1reborn.agent0.core.AttachPick
import dev.r1reborn.agent0.core.Language
import dev.r1reborn.agent0.core.LensRule
import dev.r1reborn.agent0.core.RecordTap
import dev.r1reborn.agent0.core.ReplyWatch
import dev.r1reborn.agent0.core.TitleWords
import dev.r1reborn.agent0.data.AgentDb
import dev.r1reborn.agent0.data.ItemStore
import dev.r1reborn.agent0.data.MediaFiles
import dev.r1reborn.agent0.data.MessageStore
import dev.r1reborn.agent0.data.ScreenshotImport
import dev.r1reborn.agent0.data.SecretStore
import dev.r1reborn.agent0.data.Settings
import dev.r1reborn.agent0.data.ShareFiles
import dev.r1reborn.agent0.data.ShareOut
import dev.r1reborn.agent0.data.ShotStore
import dev.r1reborn.agent0.data.Thumbs
import dev.r1reborn.agent0.hw.AacFileRecorder
import dev.r1reborn.agent0.hw.AutoLensMotor
import dev.r1reborn.agent0.hw.EvdevSideKeys
import dev.r1reborn.agent0.hw.FakeLensMotor
import dev.r1reborn.agent0.hw.Lens
import dev.r1reborn.agent0.hw.LensMotor
import dev.r1reborn.agent0.hw.Recorder
import dev.r1reborn.agent0.hw.Root
import dev.r1reborn.agent0.hw.SideKeyAccessibilityService
import dev.r1reborn.agent0.hw.SideKeyCodes
import dev.r1reborn.agent0.hw.SideKeyRouter
import dev.r1reborn.agent0.hw.SysfsLensMotor
import dev.r1reborn.agent0.net.BridgeHttp
import dev.r1reborn.agent0.net.BridgeStatus
import dev.r1reborn.agent0.net.EventPoller
import dev.r1reborn.agent0.net.NetState
import dev.r1reborn.agent0.net.UploadWorker
import dev.r1reborn.agent0.rec.Holds
import dev.r1reborn.agent0.rec.RecordingService
import dev.r1reborn.agent0.rec.Recovery
import dev.r1reborn.agent0.rec.Speech
import dev.r1reborn.agent0.rec.TapePlayer
import dev.r1reborn.agent0.rec.Talk
import dev.r1reborn.agent0.rec.VideoSession
import dev.r1reborn.agent0.ui.Alerts
import dev.r1reborn.agent0.ui.Notifier
import dev.r1reborn.agent0.ui.RecordActivity
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Wires the app together. One process; everything long-lived hangs off here. */
class App : Application(), SideKeyRouter.Actions, CameraXConfig.Provider {
    val main = Handler(Looper.getMainLooper())
    val io = Executors.newSingleThreadExecutor { r -> Thread(r, "io").apply { isDaemon = true } }
    private val motorThread = Executors.newSingleThreadExecutor { r -> Thread(r, "lens").apply { isDaemon = true } }

    /**
     * The R1 has one camera, reported as facing back (the arm turns it toward the user). Limiting
     * CameraX to it means a front camera is never asked for, and CameraX does not spend seconds
     * retrying its startup check for a front camera that a device claims but does not have.
     */
    override fun getCameraXConfig(): CameraXConfig =
        CameraXConfig.Builder.fromConfig(Camera2Config.defaultConfig())
            .setAvailableCamerasLimiter(CameraSelector.DEFAULT_BACK_CAMERA)
            .setMinimumLoggingLevel(Log.WARN)
            .build()

    lateinit var settings: Settings
    lateinit var secrets: SecretStore
    lateinit var items: ItemStore
    lateinit var messages: MessageStore

    /** System screenshots already taken into the album or skipped (0.5.1). */
    lateinit var shots: ShotStore
    lateinit var screenshots: ScreenshotImport
    lateinit var media: MediaFiles
    lateinit var net: NetState
    val status = BridgeStatus()
    val api = BridgeHttp({ settings.bridgeUrl }, { secrets.token() })
    lateinit var uploader: UploadWorker
    lateinit var poller: EventPoller
    lateinit var sideKeys: SideKeyRouter
    lateinit var talk: Talk
    lateinit var holds: Holds
    lateinit var speech: Speech
    lateinit var player: TapePlayer
    lateinit var notifier: Notifier
    lateinit var alerts: Alerts
    val replyWatch = ReplyWatch()
    val changes = Changes()

    /** Album pictures and their decoding thread; started the first time a picture is needed. */
    val thumbs by lazy { Thumbs(this) }

    /**
     * The camera arm. The simulated one only where there is no arm at all (not an R1): on an R1
     * whose arm cannot be reached every move fails, so no photo is taken of the inside of the case.
     */
    val lensHardware = AutoLensMotor(SysfsLensMotor(), FakeLensMotor()) {
        SideKeyCodes.r1KeyDevicePresent() || SysfsLensMotor.NODE_FILE.exists()
    }

    /** What moves the arm. A debug build wraps it to simulate failed moves (see BuildHooks). */
    var motor: LensMotor = lensHardware

    /** Makes the microphone recorders. A debug build wraps it to simulate failures (see BuildHooks). */
    var recorderFactory: () -> Recorder = { AacFileRecorder(this) }

    fun newRecorder(): Recorder = recorderFactory()

    private var started = 0

    /** Some screen of the app is on screen. */
    val isVisible: Boolean get() = started > 0

    @Volatile var chatVisible = false

    /** The interface language, kept in [Settings]; Chinese until English is chosen. */
    @Volatile var language: Language = Language.ZH
        private set

    /**
     * Strings in the chosen language for code that has no activity of its own: the recording
     * service, notifications, toasts, the titles written into items. Activities set the language
     * on their own resources before they draw (BaseActivity.attachBaseContext).
     */
    @Volatile var texts: Context = this
        private set

    private val wordsCache = ConcurrentHashMap<Language, TitleWords>()

    override fun onCreate() {
        super.onCreate()
        settings = Settings(this)
        applyLanguage(Language.fromTag(settings.language))
        secrets = SecretStore(this)
        val db = AgentDb(this)
        items = ItemStore(db)
        messages = MessageStore(db)
        shots = ShotStore(db)
        media = MediaFiles(this)
        screenshots = ScreenshotImport(this)
        // Its own half-written files, and an album copy an import cut short, before any pass.
        screenshots.start()
        notifier = Notifier(this).also { it.createChannels() }
        alerts = Alerts(this)
        BuildHooks.install(this)
        talk = Talk(this)
        // The adb provisioning drop folder must exist before anyone can push into it.
        getExternalFilesDir(null)

        // Holds do not outlive their process: whatever a crash, a reboot or an update left held is
        // sent normally from here on (before the uploader looks at anything).
        holds = Holds(this)
        items.releaseAllHolds().let { if (it > 0) Log.i("agent0", "$it held items let go at start") }
        val stale = items.capturing()
        uploader = UploadWorker(this)
        poller = EventPoller(this)
        val retryNow = {
            items.resetBackoff()
            messages.resetBackoff()
            uploader.kick()
            poller.kick()
        }
        status.onRecovered = retryNow
        net = NetState(this, retryNow)
        net.start()
        speech = Speech(this)
        player = TapePlayer(this)
        uploader.start()
        poller.start()
        io.execute { Recovery.run(this, stale) }
        // Crops rendered for an earlier "send" (0.5.1), once per process: a no-op if the share provider
        // already used (and so emptied) the folder; it renders a crop again if asked.
        io.execute { ShareFiles.clearAtStart(this) }

        sideKeys = SideKeyRouter(this, EvdevSideKeys(), this)
        Root.onGranted = { main.post { sideKeys.startReader() } }
        sideKeys.start(this)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) {
                started++
                if (started == 1) poller.kick()
            }

            override fun onActivityStopped(a: Activity) {
                started = (started - 1).coerceAtLeast(0)
            }

            override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
            override fun onActivityResumed(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
        ready.countDown()
    }

    /**
     * The end of [onCreate]. The share provider (0.5.1) is published before it runs, so a call from
     * another app right after a process start waits for it here (on a binder thread, never the main one).
     */
    private val ready = CountDownLatch(1)

    fun awaitReady(): Boolean = ready.await(15, TimeUnit.SECONDS)

    /** The album viewer's "send" (0.5.1): Tailscale's share screen, else the system's chooser. */
    val share by lazy { ShareOut(this) }

    // ---------- side button actions (SideKeyRouter.Actions) ----------

    override fun busy(): Boolean = RecordingService.active || VideoSession.filming

    /**
     * A tap with no screen of ours in front, or from screen off: starts a recording; during one it
     * turns the screen off, or (from screen off) only wakes it. It never stops one ([RecordTap]).
     */
    override fun backgroundTap(fromScreenOff: Boolean) {
        when (RecordTap.decide(RecordingService.active, fromScreenOff, player.playing)) {
            RecordTap.Action.START -> startActivity(
                Intent(this, RecordActivity::class.java)
                    .putExtra(RecordActivity.EXTRA_START, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
            RecordTap.Action.SCREEN_OFF -> sleepScreen()
            RecordTap.Action.NONE -> Log.i("agent0", "side tap from screen off while recording or playing: screen on only")
        }
    }

    override fun talkStart() = talk.sideHoldStart()

    override fun talkEnd(send: Boolean) = talk.sideHoldEnd(send)

    override fun powerMenu() {
        if (!SideKeyAccessibilityService.powerDialog()) io.execute { Root.run("input keyevent --longpress 26") }
    }

    /**
     * Screen off now: the screen-off key, and a side tap during a recording. The side button is no
     * power key any more (Magisk module), so the app does it.
     */
    fun sleepScreen() {
        if (!SideKeyAccessibilityService.lockScreen()) io.execute { Root.run("input keyevent 223") }
    }

    /**
     * Moves the camera arm off the main thread, then runs [then] on the main thread with whether it
     * got there. After a failed move the arm is sent back to parked.
     */
    fun moveLens(lens: Lens, then: ((Boolean) -> Unit)? = null) {
        motorThread.execute {
            val ok = motor.moveTo(lens)
            if (LensRule.afterMove(ok, lens == Lens.PARKED).parkAgain) {
                Log.w("agent0", "lens did not reach $lens; parking")
                motor.moveTo(Lens.PARKED)
            }
            if (then != null) main.post { then(ok) }
        }
    }

    fun resyncLens(then: ((Boolean) -> Unit)? = null) {
        motorThread.execute {
            val ok = motor.resync()
            if (!ok) motor.moveTo(Lens.PARKED)
            if (then != null) main.post { then(ok) }
        }
    }

    /**
     * Photos, clips and recordings the album shows, newest first, only files still on disk. Not on the
     * main thread (app.io). The list as it is now: every reader (the album, the chat's "+" picker and
     * strip, the camera's last-picture key, the player) also asks for new system screenshots (0.5.1,
     * [ScreenshotImport]) on the importer's own thread; a pass that takes one in posts a change.
     */
    fun albumEntries(): List<AlbumEntry> {
        screenshots.request()
        return Album.group(items.albumParts().filter { File(it.path).isFile })
    }

    /**
     * The photos and clips chosen in the chat for the next message (spec 0.5.0 section 2): kept in
     * memory only, so leaving the chat keeps them and starting the app again clears them. Main thread.
     */
    val attach = AttachPick()

    /** The ids the next message carries: none when the bridge takes no attachments. */
    fun attachedIds(): List<String> = if (settings.config?.attach != true) emptyList() else attach.ids

    /** A message with these went into the outbox: the strip lets go of them. Main thread. */
    fun attachmentsSent(ids: List<String>) {
        val gone = attach.entries.filter { e -> e.parts.any { it.id in ids } }.map { it.id }
        gone.forEach { attach.remove(it) }
        if (gone.isNotEmpty()) changes.post()
    }

    // ---------- language ----------

    private fun applyLanguage(l: Language) {
        language = l
        texts = localized(l)
    }

    /**
     * A context whose resources are in [l] only (one locale, so no fallback to the system's).
     * The APK is side-loaded with every language inside, not an app bundle split by language.
     */
    @SuppressLint("AppBundleLocaleChanges")
    fun localized(l: Language): Context {
        val c = Configuration(resources.configuration)
        c.setLocales(LocaleList(Locale.forLanguageTag(l.tag)))
        return createConfigurationContext(c)
    }

    /**
     * Switches the interface now and remembers it. Screens draw themselves again (BaseActivity);
     * services keep running, so a recording carries on untouched (only its notification is
     * re-labelled).
     *
     * Not Android's per-app language (LocaleManager): it reaches the app asynchronously, and on the
     * R1 the first screen after an install stayed in English although Chinese had been set.
     */
    fun setLanguage(l: Language) {
        if (l == language) return
        Log.i("agent0", "language: $l")
        settings.language = l.tag
        applyLanguage(l)
        notifier.createChannels()
        RecordingService.instance?.relabel()
        changes.post()
    }

    /** Recording title patterns in [l] (default: the current language). */
    fun words(l: Language = language): TitleWords = wordsCache.getOrPut(l) {
        val c = localized(l)
        TitleWords(
            first = c.getString(R.string.title_rec),
            part = c.getString(R.string.title_rec_part),
            firstRecovered = c.getString(R.string.title_rec_recovered),
            partRecovered = c.getString(R.string.title_rec_part_recovered),
        )
    }

    /** Both languages' patterns: titles already written may be in either. */
    fun allWords(): List<TitleWords> = Language.entries.map { words(it) }

    fun toast(res: Int) = Toast.makeText(this, texts.getString(res), Toast.LENGTH_SHORT).show()

    fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    fun toastLong(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        fun get(c: Context): App = c.applicationContext as App
    }
}

/** "Something changed": UI screens refresh. Posts to the main thread. */
class Changes {
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun add(l: () -> Unit) = listeners.add(l)

    fun remove(l: () -> Unit) = listeners.remove(l)

    fun post() {
        main.post { listeners.forEach { it() } }
    }
}
