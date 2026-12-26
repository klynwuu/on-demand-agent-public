package dev.r1reborn.agent0.rec

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.KeyframePlan
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.data.ItemRow
import dev.r1reborn.agent0.data.MediaFiles
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Takes three key frames from a finished short video (spec 2: "the R1 takes the key frames after recording") and
 * queues them as `keyframe` items whose parent is the video part they come from.
 */
object Keyframes {
    private const val TAG = "agent0"
    private const val COUNT = 3
    private const val MAX_EDGE = 1280

    /** Blocking. Returns the number of key frames queued. */
    fun extractForGroup(app: App, groupId: String): Int {
        val parts = app.items.group(groupId).filter { File(it.path).isFile }
        if (parts.isEmpty()) return 0
        // Do not extract twice (recovery may call this for a group that already has them).
        if (parts.any { p -> app.items.children(p.id).any { it.kind == Kinds.KEYFRAME } }) return 0
        val picks = KeyframePlan.picks(parts.map { it.durationMs ?: 0 }, COUNT)
        var n = 0
        for ((i, pick) in picks.withIndex()) {
            val part = parts[pick.partIndex]
            val bmp = frameAt(part, pick.atMs) ?: continue
            val id = UUID.randomUUID().toString()
            val file = app.media.newFile(Kinds.KEYFRAME, id, "jpg")
            try {
                FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            } finally {
                bmp.recycle()
            }
            val now = System.currentTimeMillis()
            app.items.insertCapturing(
                id = id, kind = Kinds.KEYFRAME, botId = part.botId, createdMs = now, path = file.path,
                title = app.texts.getString(R.string.item_keyframe, i + 1), parentId = part.id, offsetMs = pick.atMs, lens = part.lens,
                // The same as its clip (protocol 3.1): key frames of a clip kept only are kept only too.
                toBot = part.toBot,
            )
            app.items.finish(id, file.length(), MediaFiles.sha256(file), null, queue = true)
            n++
        }
        app.uploader.kick()
        return n
    }

    private fun frameAt(part: ItemRow, atMs: Long): Bitmap? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(part.path)
            val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val raw = r.getScaledFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MAX_EDGE, MAX_EDGE)
                ?: r.getFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            upright(raw, rotation, w, h)
        } catch (e: Exception) {
            Log.w(TAG, "key frame failed", e)
            null
        } finally {
            runCatching { r.release() }
        }
    }

    /**
     * The retriever normally returns frames already turned by the video's rotation metadata. If a
     * 90/270 frame comes back in the stored (unturned) shape, turn it here so key frames are upright.
     */
    private fun upright(bmp: Bitmap, rotation: Int, videoW: Int, videoH: Int): Bitmap {
        if (rotation != 90 && rotation != 270) return bmp
        if (videoW <= 0 || videoH <= 0 || videoW == videoH) return bmp
        val unturned = (bmp.width > bmp.height) == (videoW > videoH)
        if (!unturned) return bmp
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (out !== bmp) bmp.recycle()
        return out
    }
}
