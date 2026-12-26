package dev.r1reborn.agent0.data

import android.app.Activity
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.core.AlbumEntry
import dev.r1reborn.agent0.core.Crop
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.Share
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Files made for "send" (0.5.1): a photo's album crop rendered as a JPEG, in a folder of its own
 * under the cache dir, named from the item id and the crop's tag (core.Share.cropFileName). The
 * folder is emptied at the next send and once per process before its first use (whichever of the
 * app's start and the provider comes first); the provider renders a crop again when asked for one
 * that is gone (a process restarted between the tap and the receiver reading it). One [lock] for
 * all of it, so the folder is never emptied between a render and the open or the size that follows.
 */
object ShareFiles {
    val lock = Any()

    /** Only under [lock]: the folder was emptied once in this process. */
    private var startCleared = false

    fun dir(context: Context): File = File(context.cacheDir, "share")

    /** Empties the folder (the next send). */
    fun clear(context: Context) {
        synchronized(lock) {
            startCleared = true
            empty(context)
        }
    }

    /** At process start: the crops of earlier sends go, unless the folder was already used (and emptied) since. */
    fun clearAtStart(context: Context) {
        synchronized(lock) { emptyOnce(context) }
    }

    private fun emptyOnce(context: Context) {
        if (startCleared) return
        startCleared = true
        empty(context)
    }

    private fun empty(context: Context) {
        dir(context).listFiles()?.forEach { if (!it.delete()) Log.w(TAG, "share: an old file was not deleted") }
    }

    /** content://<package>.share/item/<id> or …/crop/<id>/<tag>. */
    fun uri(context: Context, ref: Share.Ref): Uri =
        Uri.Builder().scheme(ContentResolver.SCHEME_CONTENT).authority(Share.authority(context.packageName)).path(Share.path(ref)).build()

    /**
     * Photo [id] rendered with its album crop, if the crop stored now is the one [tag] names
     * (core.Share.serves); rendered if it is not there yet. Null if the item is not a photo of the
     * album with that crop, or it cannot be read. Never on the main thread.
     */
    fun crop(app: App, id: String, tag: String): File? {
        synchronized(lock) {
            emptyOnce(app)
            val row = app.items.byId(id) ?: return null
            if (row.fileDeleted || row.localState != LocalState.QUEUED) return null
            val stored = app.items.cropOf(id)
            if (!Share.serves(Share.Ref(Share.Variant.CROP, id, tag), row.kind, stored)) return null
            val crop = Crop.parse(stored) ?: return null
            val source = File(row.path)
            if (!Share.inside(source.canonicalPath, app.media.root.canonicalPath) || !source.isFile) return null
            val dir = dir(app).apply { mkdirs() }
            val out = File(dir, Share.cropFileName(id, tag))
            if (out.isFile && out.length() > 0) return out
            return try {
                render(source, crop, out)
                out
            } catch (t: Throwable) {
                Log.w(TAG, "share: a crop was not rendered: ${t.javaClass.simpleName}")
                null
            }
        }
    }

    /**
     * Decodes only what is needed: the upright picture (EXIF, as the album shows it) scaled to the
     * plan's size with the crop applied by the decoder, so one picture of at most 2048 px on its long
     * edge is in memory. Written to a temporary name first and moved in place.
     */
    private fun render(source: File, crop: Crop, out: File) {
        val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { d, info, _ ->
            val p = Share.cropPlan(crop, info.size.width, info.size.height) ?: throw IOException("no crop to render")
            if (p.targetW != info.size.width || p.targetH != info.size.height) d.setTargetSize(p.targetW, p.targetH)
            d.crop = Rect(p.left, p.top, p.right, p.bottom)
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val tmp = File(out.parentFile, out.name + ".part")
        try {
            FileOutputStream(tmp).use { if (!bmp.compress(Bitmap.CompressFormat.JPEG, Share.JPEG_QUALITY, it)) throw IOException("JPEG not written") }
            if (!tmp.renameTo(out)) throw IOException("not moved in place")
        } finally {
            tmp.delete()
            bmp.recycle()
        }
    }

    private const val TAG = "agent0"
}

/**
 * The viewer's "send" key (0.5.1): reads what to send from the database, renders a crop, finds
 * Tailscale, all off the main thread; then the share screen opens on the main thread. Sends nothing
 * itself, changes and deletes nothing, writes nothing to the database.
 */
class ShareOut(private val app: App) {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "share").apply { isDaemon = true } }
    private val busy = AtomicBoolean(false)

    /** What the share screen gets: the files' URIs in order, their type, and whether Tailscale takes them. */
    class Prepared(val uris: List<Uri>, val mime: String, val tailscale: Boolean)

    /**
     * Prepares [e] off the main thread; [done] runs on the main thread with null if it cannot go (a
     * file is gone, a crop cannot be rendered). False if a send is being prepared already.
     */
    fun prepare(e: AlbumEntry, done: (Prepared?) -> Unit): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        worker.execute {
            val p = try {
                build(e)
            } catch (t: Throwable) {
                Log.w(TAG, "share: not prepared: ${t.javaClass.simpleName}")
                null
            }
            app.main.post {
                busy.set(false)
                done(p)
            }
        }
        return true
    }

    /** One part as the database has it at the moment of sending. */
    private class Stored(val row: ItemRow?, val crop: String?)

    private fun build(e: AlbumEntry): Prepared? {
        if (!Share.offered(e)) return null
        // Read on app.io: a crop saved just before the tap is written there, so it has landed by now.
        // What is sent follows the database, not the page's list (which a reload may have reset).
        val stored = app.io.submit(Callable { e.parts.map { Stored(app.items.byId(it.id), app.items.cropOf(it.id)) } })
            .get(IO_WAIT_S, TimeUnit.SECONDS)
        val byId = e.parts.indices.associate { e.parts[it].id to stored[it] }
        val ok = Share.ready(e) { p ->
            val r = byId[p.id]?.row
            r != null && !r.fileDeleted && r.localState == LocalState.QUEUED && File(r.path).isFile
        }
        if (!ok) return null
        val refs = e.parts.map { p -> byId.getValue(p.id).let { Share.ref(it.row!!.kind, p.id, it.crop) } }
        // The crops of earlier sends go now.
        ShareFiles.clear(app)
        for (r in refs) if (r.variant == Share.Variant.CROP && ShareFiles.crop(app, r.id, r.tag!!) == null) return null
        val uris = refs.map { ShareFiles.uri(app, it) }
        val mime = Share.mime(e.isClip)
        val probe = intent(uris, mime).setPackage(Share.TAILSCALE)
        val tailscale = app.packageManager.queryIntentActivities(probe, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())).isNotEmpty()
        val crops = refs.count { it.variant == Share.Variant.CROP }
        Log.i(TAG, "share: ${uris.size} file(s)${if (crops > 0) ", $crops cropped" else ""}, to ${if (tailscale) "tailscale" else "the chooser"}")
        return Prepared(uris, mime, tailscale)
    }

    /**
     * ACTION_SEND (one file) or ACTION_SEND_MULTIPLE (a clip's parts in order), the files also as
     * ClipData, with a read grant only: nothing else is granted.
     */
    private fun intent(uris: List<Uri>, mime: String): Intent {
        val multiple = Share.multiple(uris.size)
        val i = Intent(if (multiple) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).setType(mime)
        if (multiple) i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris)) else i.putExtra(Intent.EXTRA_STREAM, uris[0])
        val clip = ClipData(ClipDescription(null, arrayOf(mime)), ClipData.Item(uris[0]))
        for (u in uris.drop(1)) clip.addItem(ClipData.Item(u))
        i.clipData = clip
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return i
    }

    /**
     * Main thread: Tailscale's share screen (its package only, any of its share activities), else
     * (not installed, or it cannot be started) the chooser. False if nothing could be started; the
     * page never crashes on it. The app's pages show over the lock screen and these do not: right
     * before the first start the lock screen is asked to go (gone at once without a PIN; with one,
     * Android asks for it), so the share screen is not hidden behind it.
     */
    fun launch(activity: Activity, p: Prepared, chooserTitle: String): Boolean {
        val send = intent(p.uris, p.mime)
        val targets = listOfNotNull(Intent(send).setPackage(Share.TAILSCALE).takeIf { p.tailscale }, Intent.createChooser(send, chooserTitle))
        var keyguardAsked = false
        for (target in targets) {
            if (!keyguardAsked) {
                keyguardAsked = true
                val keyguard = activity.getSystemService(KeyguardManager::class.java)
                if (keyguard?.isKeyguardLocked == true) keyguard.requestDismissKeyguard(activity, null)
            }
            try {
                activity.startActivity(target)
                return true
            } catch (e: RuntimeException) {
                Log.w(TAG, "share: ${if (target.`package` != null) "tailscale" else "the chooser"} not started: ${e.javaClass.simpleName}")
            }
        }
        return false
    }

    private companion object {
        const val TAG = "agent0"

        /** How long a send waits for the io thread to answer (it only reads a few rows). */
        const val IO_WAIT_S = 10L
    }
}
