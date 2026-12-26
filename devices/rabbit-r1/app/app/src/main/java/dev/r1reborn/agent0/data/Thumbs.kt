package dev.r1reborn.agent0.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import dev.r1reborn.agent0.core.AlbumEntry
import dev.r1reborn.agent0.core.AlbumNav
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Pictures for the album, made on one background thread ([handler]). Thumbnails are [SIZE] px
 * square JPEGs in cacheDir/thumbs, named by item id and made the first time they are shown. A file
 * that cannot be read leaves an empty thumbnail behind, so it is not tried again.
 *
 * Nothing is ever decoded whole: photos are decoded straight to the size needed (the JPEG decoder
 * samples down, like inSampleSize) and upright (EXIF); clips give their first frame, also scaled.
 */
class Thumbs(context: Context) {
    private val dir = File(context.cacheDir, "thumbs")
    private val filter = Paint(Paint.FILTER_BITMAP_FLAG)

    /** The one thread that decodes, started when first needed. Jobs check whether they are still wanted before they start. */
    val handler: Handler by lazy { Handler(HandlerThread("thumbs", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }.looper) }

    fun file(id: String) = File(dir, "$id.jpg")

    /** The local copy is gone: its thumbnail goes too. */
    fun forget(id: String) {
        file(id).delete()
    }

    /** On [handler]'s thread. The square for [e] in RGB_565, or null if the picture cannot be read. */
    fun square(e: AlbumEntry): Bitmap? {
        val f = file(e.id)
        if (f.isFile) {
            if (f.length() == 0L) return null
            BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 })?.let { return it }
            f.delete()
        }
        val made = try {
            if (e.isClip) frameSquare(e.parts.first().path) else photoSquare(File(e.parts.first().path))
        } catch (t: Throwable) {
            Log.w(TAG, "no thumbnail for ${e.id}: $t")
            null
        }
        dir.mkdirs()
        val tmp = File(dir, "${e.id}.tmp")
        try {
            FileOutputStream(tmp).use { out -> made?.compress(Bitmap.CompressFormat.JPEG, 85, out) }
            tmp.renameTo(f)
        } catch (t: Throwable) {
            Log.w(TAG, "thumbnail not saved: $t")
            tmp.delete()
        }
        return made
    }

    /**
     * On [handler]'s thread. [e] fitted into [boxW] x [boxH] for the viewer: a photo upright, a clip's
     * first frame. Null if it cannot be read.
     */
    fun picture(e: AlbumEntry, boxW: Int, boxH: Int): Bitmap? = try {
        if (e.isClip) {
            frame(e.parts.first().path, boxW, boxH, Bitmap.Config.ARGB_8888)
        } else {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(e.parts.first().path))) { d, info, _ ->
                val (w, h) = AlbumNav.fit(info.size.width, info.size.height, boxW, boxH)
                if (w != info.size.width || h != info.size.height) d.setTargetSize(w, h)
            }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "cannot show ${e.id}: $t")
        null
    }

    private fun photoSquare(f: File): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)) { d, info, _ ->
        val w = info.size.width
        val h = info.size.height
        val scale = SIZE.toFloat() / minOf(w, h)
        val tw = maxOf(SIZE, (w * scale).roundToInt())
        val th = maxOf(SIZE, (h * scale).roundToInt())
        d.setTargetSize(tw, th)
        d.crop = Rect((tw - SIZE) / 2, (th - SIZE) / 2, (tw - SIZE) / 2 + SIZE, (th - SIZE) / 2 + SIZE)
        d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        d.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
    }

    private fun frameSquare(path: String): Bitmap? {
        // Twice the square each way, so the short side still covers it for anything up to 2:1.
        val src = frame(path, SIZE * 2, SIZE * 2, Bitmap.Config.RGB_565) ?: return null
        val side = minOf(src.width, src.height)
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.RGB_565)
        val from = Rect((src.width - side) / 2, (src.height - side) / 2, (src.width + side) / 2, (src.height + side) / 2)
        Canvas(out).drawBitmap(src, from, Rect(0, 0, SIZE, SIZE), filter)
        src.recycle()
        return out
    }

    /** A clip's first frame, scaled to fit [boxW] x [boxH] (upright: the retriever applies the rotation). */
    private fun frame(path: String, boxW: Int, boxH: Int, config: Bitmap.Config): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(path)
            val params = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = config }
            r.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, boxW, boxH, params)
        } finally {
            r.release()
        }
    }

    companion object {
        private const val TAG = "agent0"

        /** Thumbnail side in px: one grid square on the R1 (480 px wide, three across). */
        const val SIZE = 148
    }
}
