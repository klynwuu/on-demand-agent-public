package dev.r1reborn.agent0

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.AudioRecord
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import dev.r1reborn.agent0.core.PauseClock
import dev.r1reborn.agent0.core.RecordingLimit
import dev.r1reborn.agent0.core.Share
import dev.r1reborn.agent0.hw.AacFileRecorder
import dev.r1reborn.agent0.hw.BtRadios
import dev.r1reborn.agent0.hw.Lens
import dev.r1reborn.agent0.hw.LensMotor
import dev.r1reborn.agent0.hw.MicInput
import dev.r1reborn.agent0.hw.PcmInput
import dev.r1reborn.agent0.rec.RecordingService
import java.util.concurrent.atomic.AtomicInteger

/**
 * Debug builds only (src/debug; the release build has an empty BuildHooks): wraps the microphone
 * input and the lens motor so failures can be simulated from adb, through [DebugFaultReceiver].
 * The real recorder code runs unchanged; only what it reads from is made to fail. The Bluetooth
 * page can be given an invented radio ([FakeBtRadio]) the same way.
 */
object BuildHooks {
    fun install(app: App) {
        app.recorderFactory = { AacFileRecorder(app, openInput = { DebugFaults.openMic(app) }) }
        app.motor = DebugFaults.FaultyMotor(app.motor)
        val realRadio = BtRadios.factory
        BtRadios.factory = { c -> DebugFaults.btScene?.let { FakeBtRadio(it) } ?: realRadio(c) }
        Log.i(DebugFaults.TAG, "debug fault hooks installed")
    }
}

object DebugFaults {
    const val TAG = "agent0-debug"

    /** The next read throws, as a codec or HAL error would. */
    @Volatile var dieNext = false

    /** The next read never returns (until the input is closed), as a hung audio HAL would. */
    @Volatile var stallNext = false

    /** The next N microphone opens fail. */
    val openFailures = AtomicInteger(0)

    /** The next N reads return an AudioRecord error. */
    val readErrors = AtomicInteger(0)

    /** The next N lens moves fail; -1 means every move until cleared. */
    val lensFailures = AtomicInteger(0)

    /** The Bluetooth page opened from now on uses an invented radio ([FakeBtRadio]) with this scene; null: the real one. */
    @Volatile var btScene: String? = null

    fun clear() {
        dieNext = false
        stallNext = false
        openFailures.set(0)
        readErrors.set(0)
        lensFailures.set(0)
        btScene = null
        RecordingService.maxRecordingMs = RecordingLimit.MAX_MS
    }

    private fun take(counter: AtomicInteger): Boolean {
        while (true) {
            val n = counter.get()
            if (n == 0) return false
            if (n < 0) return true
            if (counter.compareAndSet(n, n - 1)) return true
        }
    }

    fun openMic(app: App): PcmInput? {
        if (take(openFailures)) {
            Log.w(TAG, "injected: microphone open fails (${openFailures.get()} more)")
            return null
        }
        return MicInput.open(app, 48_000)?.let { FaultyPcm(it) }
    }

    class FaultyPcm(private val inner: PcmInput) : PcmInput {
        @Volatile private var closed = false

        override fun read(buf: ByteArray, len: Int): Int {
            if (dieNext) {
                dieNext = false
                Log.w(TAG, "injected: capture fails")
                throw IllegalStateException("injected capture failure")
            }
            if (stallNext) {
                stallNext = false
                Log.w(TAG, "injected: microphone stops delivering")
                while (!closed) SystemClock.sleep(50)
                return AudioRecord.ERROR_DEAD_OBJECT
            }
            if (take(readErrors)) {
                Log.w(TAG, "injected: read error (${readErrors.get()} more)")
                return AudioRecord.ERROR_INVALID_OPERATION
            }
            return inner.read(buf, len)
        }

        override fun clientSilenced(): Boolean = inner.clientSilenced()

        override fun close() {
            closed = true
            inner.close()
        }
    }

    class FaultyMotor(private val inner: LensMotor) : LensMotor by inner {
        override fun moveTo(lens: Lens): Boolean {
            if (take(lensFailures)) {
                Log.w(TAG, "injected: lens move to $lens fails")
                return false
            }
            Log.i(TAG, "lens move to $lens")
            return inner.moveTo(lens)
        }
    }
}

/**
 * `adb shell am broadcast -n dev.r1reborn.agent0/.DebugFaultReceiver --es fault <name> [--ei count N] [--el ms N]`
 * with fault = mic_die, mic_stall, mic_open_fail, mic_hiccup, lens_fail, max_ms, pause_ms, headset, bt, share_probe, clear.
 * `headset` (count 1 or 0) pretends headphones are connected, for reading replies aloud on an emulator;
 * `pause_ms` shortens the 30 minutes after which a paused recording is saved;
 * `bt` with `--es scene search|paired|off|none` gives the Bluetooth page an invented radio the next
 * time it opens (`--es scene real`: the real one again).
 * Needs the DUMP permission, which adb's shell has and apps do not.
 */
class DebugFaultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val fault = intent.getStringExtra("fault")
        val count = intent.getIntExtra("count", 1)
        when (fault) {
            "mic_die" -> DebugFaults.dieNext = true
            "mic_stall" -> DebugFaults.stallNext = true
            "mic_open_fail" -> DebugFaults.openFailures.set(count)
            "mic_hiccup" -> DebugFaults.readErrors.set(count)
            "lens_fail" -> DebugFaults.lensFailures.set(count)
            "max_ms" -> RecordingService.maxRecordingMs = intent.getLongExtra("ms", RecordingLimit.MAX_MS)
            "pause_ms" -> RecordingService.maxPauseMs = intent.getLongExtra("ms", PauseClock.MAX_PAUSE_MS)
            "headset" -> App.get(context).speech.pretendHeadset = count != 0
            "bt" -> DebugFaults.btScene = intent.getStringExtra("scene")?.takeIf { it in FAKE_BT_SCENES }
            "share_probe" -> intent.getStringExtra("id")?.let { id -> Thread { shareProbe(context, id, intent.getStringExtra("old")) }.start() }
            "clear" -> DebugFaults.clear()
            else -> {
                Log.w(DebugFaults.TAG, "unknown fault: $fault")
                return
            }
        }
        Log.i(DebugFaults.TAG, "armed: $fault count=$count")
    }

    /**
     * `share_probe --es id <item id> [--es old <tag>]` (0.5.1): asks the album's share provider, from
     * inside the app, what a receiving app would, and what it must be refused, and logs each answer.
     * The crop URI is made with the tag of the crop stored now (logged); `old` also tries an earlier
     * tag, which must be refused once the crop changed. The provider is not exported, so adb cannot
     * ask it itself.
     */
    private fun shareProbe(context: Context, id: String, oldTag: String?) {
        val app = App.get(context)
        val cr = context.contentResolver
        val base = "content://${context.packageName}.share"
        fun probe(what: String, block: () -> String) {
            val out = try {
                block()
            } catch (t: Throwable) {
                "refused: ${t.javaClass.simpleName}"
            }
            Log.i(DebugFaults.TAG, "share_probe $what -> $out")
        }
        val tag = app.items.cropOf(id)?.let { Share.cropTag(it) } ?: "000000000000"
        Log.i(DebugFaults.TAG, "share_probe crop stored now: ${app.items.cropOf(id)} (tag $tag)")
        val paths = listOfNotNull("item/$id", "crop/$id/$tag", oldTag?.let { "crop/$id/$it" })
        for (path in paths) {
            val uri = Uri.parse("$base/$path")
            val what = if (path.startsWith("crop/") && path.endsWith("/$tag")) "crop" else if (path.startsWith("crop/")) "old crop" else "item"
            probe("$what type") { cr.getType(uri).toString() }
            probe("$what query") {
                cr.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) (0 until c.columnCount).joinToString { "${c.getColumnName(it)}=${c.getString(it)}" } else "no row"
                } ?: "null"
            }
            probe("$what read") { cr.openInputStream(uri)?.use { "${it.readBytes().size} bytes" } ?: "null" }
            for (mode in listOf("w", "rw", "wt")) probe("$what open $mode") { cr.openFileDescriptor(uri, mode)?.use { "opened!" } ?: "null" }
        }
        val item = Uri.parse("$base/item/$id")
        probe("insert") { cr.insert(item, ContentValues()).toString() }
        probe("update") { cr.update(item, ContentValues(), null, null).toString() }
        probe("delete") { cr.delete(item, null, null).toString() }
        for (p in listOf("item/../../databases/agent0.db", "item/$id.jpg", "item/${id.uppercase()}", "files/media/photo/$id.jpg",
            "item/$id/", "item/00000000-0000-4000-8000-000000000000", "item/$id?x=1", "crop/$id", "crop/$id/$tag/x", "item/$id/$tag")) {
            probe("path $p") { cr.openInputStream(Uri.parse("$base/$p"))?.use { "${it.readBytes().size} bytes!" } ?: "null" }
        }
    }

    private companion object {
        val FAKE_BT_SCENES = setOf("search", "paired", "off", "none")
    }
}
