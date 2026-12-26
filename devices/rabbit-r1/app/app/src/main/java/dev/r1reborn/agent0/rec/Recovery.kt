package dev.r1reborn.agent0.rec

import android.graphics.BitmapFactory
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.core.Adts
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.ReplyWatch
import dev.r1reborn.agent0.core.SegmentTitle
import dev.r1reborn.agent0.data.ItemRow
import dev.r1reborn.agent0.data.MediaFiles
import java.io.File

/**
 * Runs once per process start, on rows that were still being written when the last process died
 * (crash, kill, power loss). Recordings are cut back to their last whole ADTS frame and queued;
 * nothing that can be played is thrown away.
 */
object Recovery {
    private const val TAG = "agent0"

    data class Report(val recordings: Int, val dropped: Int, val groups: Int)

    /** [stale] is a snapshot taken at process start, before anything new can begin capturing. */
    fun run(app: App, stale: List<ItemRow>): Report {
        var recovered = 0
        var dropped = 0
        for (row in stale) {
            val f = File(row.path)
            try {
                when (row.kind) {
                    Kinds.RECORDING -> {
                        val scan = if (f.isFile) Adts.repair(f) else null
                        if (scan != null && scan.frames > 0) {
                            app.items.finish(
                                row.id, f.length(), MediaFiles.sha256(f), scan.durationMs, queue = true,
                                title = SegmentTitle.of(app.words(), partOf(app, row), scan.durationMs, recovered = true),
                            )
                            app.replyWatch.expect(row.id, System.currentTimeMillis() + ReplyWatch.recordingWindowMs(scan.durationMs))
                            recovered++
                            Log.i(TAG, "recovered recording ${row.id}: ${scan.durationMs} ms")
                        } else {
                            drop(app, row, f); dropped++
                        }
                    }
                    Kinds.PHOTO, Kinds.KEYFRAME -> {
                        if (f.isFile && isJpeg(f)) {
                            app.items.finish(row.id, f.length(), MediaFiles.sha256(f), null, queue = true)
                        } else {
                            drop(app, row, f); dropped++
                        }
                    }
                    // A half-written MP4 has no index and cannot be played; a half-said question
                    // has lost its conversation. Neither is worth sending.
                    else -> {
                        drop(app, row, f); dropped++
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "recovery of ${row.id} failed", e)
            }
        }
        // Video groups whose last part was cut off: close them with the parts that did finish.
        var groups = 0
        for ((groupId, parts) in app.items.capturedGroups()) {
            if (groupId == VideoSession.activeGroupId) continue
            closeGroup(app, groupId, parts)
            groups++
        }
        if (recovered + groups > 0) app.uploader.kick()
        return Report(recovered, dropped, groups)
    }

    fun closeGroup(app: App, groupId: String, parts: List<ItemRow>) {
        app.items.finishGroup(groupId, parts.size)
        Keyframes.extractForGroup(app, groupId)
        if (parts.first().toBot) app.replyWatch.expect(parts.first().id, System.currentTimeMillis() + ReplyWatch.VIDEO_WINDOW_MS)
    }

    /** A continuation file carries its part number in the title while it is written, in either language. */
    private fun partOf(app: App, row: ItemRow): Int = SegmentTitle.partOf(row.title, app.allWords())

    private fun drop(app: App, row: ItemRow, f: File) {
        f.delete()
        app.items.delete(row.id)
        Log.i(TAG, "dropped unfinished ${row.kind} ${row.id}")
    }

    private fun isJpeg(f: File): Boolean {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        return o.outWidth > 0 && o.outHeight > 0
    }
}
