package dev.r1reborn.agent0.data

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.Share
import java.io.File
import java.io.FileNotFoundException

/**
 * Serves the album viewer's "send" (0.5.1) to the app that receives it (Tailscale, or what the owner
 * picks in the chooser). Not exported: only an app this one granted a URI to (FLAG_GRANT_READ_URI_PERMISSION
 * on the share intent) can reach it, and only that URI, read only.
 *
 * A URI names an album item by its id, never a path (core.Share.parse): "/item/<id>" is the item's
 * own file, "/crop/<id>/<tag>" its photo rendered with the album crop the tag names. The item is
 * looked up in the database each time and served only as core.Share.serves allows it now: a photo
 * or a clip of the album whose file is still there, a cropped photo only cropped and only with the
 * crop stored now; and only a file whose canonical path lies inside the app's media folder (a crop:
 * inside the share folder, under the name made from id and tag). Nothing is kept in memory, so it
 * works the same after the process was restarted between the tap and the reading (a crop gone with
 * the restart is rendered again). Answers DISPLAY_NAME (core.Share.fileName) and SIZE.
 */
class ShareProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    private class Served(val file: File, val name: String, val crop: Boolean)

    /** The app, once its start has finished (calls can arrive while it still runs; never on the main thread). */
    private fun app(): App? {
        val app = context?.applicationContext as? App ?: return null
        return if (app.awaitReady()) app else null
    }

    /** [uri] as one of ours: right authority, nothing but the path, a path of the exact shape. */
    private fun ref(uri: Uri): Share.Ref? {
        val ctx = context ?: return null
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority != Share.authority(ctx.packageName)) return null
        if (uri.encodedQuery != null || uri.encodedFragment != null) return null
        return Share.parse(uri.path)
    }

    /** The album item [ref] names, if [ref] may be served for it now (core.Share.serves), file kept. */
    private fun row(app: App, ref: Share.Ref): ItemRow? {
        val row = app.items.byId(ref.id) ?: return null
        if (row.fileDeleted || row.localState != LocalState.QUEUED) return null
        return row.takeIf { Share.serves(ref, it.kind, app.items.cropOf(ref.id)) }
    }

    /**
     * The file to serve, checked where it lies; null for anything else. A crop is rendered if it is
     * not there. Only under [ShareFiles.lock], so the share folder is not emptied meanwhile.
     */
    private fun resolve(app: App, uri: Uri): Served? {
        val ref = ref(uri) ?: return null
        val row = row(app, ref) ?: return null
        val file = when (ref.variant) {
            Share.Variant.FILE -> File(row.path).canonicalFile.takeIf { Share.inside(it.path, app.media.root.canonicalPath) }
            Share.Variant.CROP -> ShareFiles.crop(app, ref.id, ref.tag ?: return null)?.canonicalFile?.takeIf {
                it.name == Share.cropFileName(ref.id, ref.tag) && Share.inside(it.path, ShareFiles.dir(app).canonicalPath)
            }
        } ?: return null
        if (!file.isFile) return null
        return Served(file, name(app, row), ref.variant == Share.Variant.CROP)
    }

    /** "R1-20261221-111005.jpg"; a clip's parts from its first part's time, "-2", "-3" … after the first. */
    private fun name(app: App, row: ItemRow): String {
        val video = row.kind == Kinds.VIDEO
        val start = if (video && row.groupId != null) app.items.clipStartMs(row.groupId) ?: row.createdMs else row.createdMs
        return Share.fileName(start, if (video) row.part ?: 1 else 1, video)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val app = app() ?: return null
        val cols = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        // Under the share folder's lock, as openFile: a crop is not emptied away between its render and its size.
        val values = synchronized(ShareFiles.lock) {
            val s = resolve(app, uri) ?: return null
            cols.map { if (it == OpenableColumns.DISPLAY_NAME) s.name else s.file.length() }
        }
        return MatrixCursor(cols, 1).apply { addRow(values) }
    }

    /** By the item's kind (a crop: only of a photo cropped so now); no file is touched. */
    override fun getType(uri: Uri): String? {
        val ref = ref(uri) ?: return null
        val app = app() ?: return null
        val row = row(app, ref) ?: return null
        return Kinds.mime(if (ref.variant == Share.Variant.CROP) Kinds.PHOTO else row.kind)
    }

    /** Callers without a grant learn nothing, not even the type. */
    override fun getTypeAnonymous(uri: Uri): String? = null

    /** Read only: any other mode is refused. */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        val app = app() ?: throw FileNotFoundException("not ready")
        // Under the share folder's lock: a crop rendered here is not emptied away before it is open.
        synchronized(ShareFiles.lock) {
            val s = resolve(app, uri) ?: throw FileNotFoundException("not shared")
            Log.i(TAG, "share: ${if (s.crop) "cropped " else ""}${s.name} read by ${runCatching { callingPackage }.getOrNull() ?: "?"}")
            return ParcelFileDescriptor.open(s.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("read only")

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("read only")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("read only")

    private companion object {
        const val TAG = "agent0"
    }
}
