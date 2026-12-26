package dev.r1reborn.agent0.data

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import dev.r1reborn.agent0.App
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.Kinds
import dev.r1reborn.agent0.core.ShotImport
import dev.r1reborn.agent0.core.ShotSource
import dev.r1reborn.agent0.core.SpaceRule
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * System screenshots into the album (0.5.1): the Android part of core.ShotImport. Each new
 * screenshot is decoded, written as a JPEG into the app's own media folder and registered like a
 * photo taken from the home page with "store only" (`to_bot:false`); the uploader sends it to the
 * Mac after recordings and clips. The original in shared storage is only read, never changed, moved
 * or deleted.
 *
 * Passes run on a thread of their own, one at a time ([request] returns at once): whoever reads the
 * album list gets the current one without waiting, and a pass that took in at least one screenshot
 * posts one change, so the album and the home page's lamp follow. Nothing to do: MediaStore's
 * generation is the same as after the last pass that left nothing behind, and nothing is even asked.
 * Without the permission, or with a bridge that cannot store without sending, it does nothing.
 */
class ScreenshotImport(private val app: App) {
    /** Decoding and writing in the background: below the threads the screen and the recorder use. */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "screenshots").apply { isDaemon = true }
    }

    /** A pass is waiting to start; more requests meanwhile are the same pass. */
    private val queued = AtomicBoolean(false)

    // Only on [worker]:
    /** Why the last pass did nothing, so the reason is logged once and not on every pass. */
    private var quietFor: String? = null

    /** elapsedRealtime of the last failed import, 0 if none since the process started (core.ShotImport.mayRun). */
    private var failedAt = 0L

    /** MediaStore's generations after the last pass that handled everything it found (core.ShotImport.unchanged). */
    private var cleanGenerations: Map<String, Long>? = null

    /** Screenshots committed by the pass running now; counted as they land, so a pass cut short still tells. */
    private var importedNow = 0

    private sealed class One {
        object Imported : One()

        class Skipped(val why: ShotImport.Skip, val detail: String) : One()

        /** The file is not there (moved or deleted meanwhile): nothing is remembered, the pass goes on. */
        object Gone : One()

        /** Not the picture's fault (storage, database, memory): nothing is kept or remembered, tried again later. */
        class Failed(val error: Throwable) : One()
    }

    /** A picture wider or taller than [ShotImport.MAX_SIDE], found in its header before it is decoded. */
    private class TooWide(val width: Int, val height: Int) : RuntimeException()

    /**
     * At process start, before any pass: the importer's own half-written files go, and what an import
     * cut short left in the media folder is settled ([settle]). Needs no permission.
     */
    fun start() {
        worker.execute {
            try {
                app.media.partDir().listFiles()?.forEach { if (it.isFile && !it.delete()) Log.w(TAG, "screenshots: leftover not deleted") }
                settlePending()
            } catch (t: Throwable) {
                Log.w(TAG, "screenshots: start: ${t.javaClass.simpleName}")
            }
        }
    }

    /** Asks for a pass on the importer's own thread; returns at once, from any thread. */
    fun request() {
        if (!queued.compareAndSet(false, true)) return
        worker.execute {
            queued.set(false)
            importedNow = 0
            val again = try {
                pass().again
            } catch (t: Throwable) {
                Log.w(TAG, "screenshots: pass stopped: ${t.javaClass.simpleName}")
                false
            } finally {
                // Also when the pass stopped after some were committed: they go to the Mac and show.
                if (importedNow > 0) {
                    app.uploader.kick()
                    app.changes.post()
                }
            }
            // A full pass with more waiting: the next one follows.
            if (again) request()
        }
    }

    private class Result(val imported: Int, val again: Boolean)

    private fun pass(): Result {
        if (!ShotImport.mayRun(failedAt, SystemClock.elapsedRealtime())) return Result(0, false)
        val gate = ShotImport.gate(permitted(), app.settings.config?.storeOnly == true)
        if (gate != ShotImport.Gate.GO) return quiet(gate.name)
        settlePending()
        val generations = generations()
        if (ShotImport.unchanged(generations, cleanGenerations)) return Result(0, false)
        val found = query()
        val now = System.currentTimeMillis()
        var known = app.shots.known()
        val carried = ShotImport.carryOver(found, known)
        if (carried.isNotEmpty()) {
            for ((key, old) in carried) app.shots.carry(key, old)
            Log.i(TAG, "screenshots: ${carried.size} earlier records kept under the new key")
            known = app.shots.known()
        }
        val plan = ShotImport.plan(found, known, now)
        if (plan.isEmpty) {
            cleanGenerations = generations
            return quiet(null)
        }
        quietFor = null
        var skipped = 0
        for ((s, why) in plan.skip) {
            skip(s, why, "${s.sizeBytes} bytes, ${s.width}x${s.height}", now, null)
            skipped++
        }
        val hashes = if (plan.take.isEmpty()) mutableSetOf() else app.shots.hashes()
        val bot = app.settings.currentBot()
        val title = app.texts.getString(R.string.item_screenshot)
        var imported = 0
        var stopped = false
        for (s in plan.take) {
            // Checked before each one: a pass can write up to 30 pictures.
            val free = app.media.freeBytes()
            if (!SpaceRule.canTakePhoto(free)) {
                quiet("space low", SpaceRule.megabytes(free))
                stopped = true
                break
            }
            when (val r = importOne(s, bot, title, now, hashes)) {
                One.Imported -> {
                    imported++
                    importedNow++
                }
                is One.Skipped -> skipped++
                One.Gone -> Log.i(TAG, "screenshots: one is no longer there, nothing remembered")
                is One.Failed -> {
                    // Most likely the same for the next one (storage, database, memory): no pass for a while.
                    Log.w(TAG, "screenshots: one not imported, tried again in ${ShotImport.RETRY_AFTER_MS / 60_000} min: ${r.error.javaClass.simpleName}")
                    failedAt = SystemClock.elapsedRealtime()
                    stopped = true
                    break
                }
            }
        }
        if (!stopped && !plan.more) cleanGenerations = generations
        Log.i(TAG, "screenshots: $imported imported, $skipped skipped, ${found.size} found")
        return Result(imported, again = !stopped && plan.more)
    }

    /** Nothing done; [why] (if any) is logged once, with [detail], until the reason changes. */
    private fun quiet(why: String?, detail: String? = null): Result {
        if (why != null && why != quietFor) Log.i(TAG, "screenshots: not imported: $why" + (detail?.let { " ($it)" } ?: ""))
        quietFor = why
        return Result(0, false)
    }

    private fun skip(s: ShotSource, why: ShotImport.Skip, detail: String, now: Long, sha: String?) {
        app.shots.skipped(ShotImport.key(s), why.wire, now, sha)
        Log.i(TAG, "screenshots: one skipped (${why.wire}: $detail)")
    }

    private fun permitted(): Boolean =
        app.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED

    /** MediaStore's generation of each external volume; null if it cannot be read (then the query runs). */
    private fun generations(): Map<String, Long>? = try {
        MediaStore.getExternalVolumeNames(app).associateWith { MediaStore.getGeneration(app, it) }
    } catch (e: Exception) {
        null
    }

    /** Screenshots as MediaStore lists them: only the screenshot folders, finished PNGs and JPEGs. */
    private fun query(): List<ShotSource> {
        val patterns = ShotImport.likePatterns()
        val sel = "(" + patterns.joinToString(" OR ") { "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" } + ")" +
            " AND ${MediaStore.MediaColumns.IS_PENDING}=0" +
            " AND ${MediaStore.MediaColumns.MIME_TYPE} IN (" + ShotImport.MIMES.joinToString(",") { "?" } + ")"
        val args = (patterns + ShotImport.MIMES).toTypedArray()
        val out = ArrayList<ShotSource>()
        app.contentResolver.query(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), COLUMNS, sel, args, null)?.use { c ->
            while (c.moveToNext()) {
                out += ShotSource(
                    volume = c.getString(1) ?: MediaStore.VOLUME_EXTERNAL_PRIMARY,
                    mediaId = c.getLong(0),
                    dateAddedS = c.long(2),
                    dateTakenMs = c.long(3),
                    dateModifiedS = c.long(4),
                    sizeBytes = c.long(5),
                    relativePath = c.getString(6),
                    mime = c.getString(7),
                    pending = c.long(8) != 0L,
                    width = c.long(9).toInt(),
                    height = c.long(10).toInt(),
                    displayName = c.getString(11),
                )
            }
        }
        return out
    }

    /**
     * Every open pending note (core.ShotImport.ownFileName): if its item was committed, the note just
     * goes; if not, the one album copy with exactly that id's name is deleted, if it is there. Nothing
     * else in the media folder is ever deleted here.
     */
    private fun settlePending() {
        for (id in app.shots.pending()) settle(id)
    }

    private fun settle(id: String) {
        if (!app.items.exists(id)) {
            val name = ShotImport.ownFileName(id)
            if (name != null) {
                val f = File(app.media.dir(Kinds.PHOTO), name)
                if (f.exists() && !f.delete()) {
                    Log.w(TAG, "screenshots: unregistered copy not deleted, tried again later")
                    return
                }
            }
        }
        app.shots.clearPending(id)
    }

    private fun importOne(s: ShotSource, bot: String, title: String, now: Long, hashes: MutableSet<String>): One {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(s.volume), s.mediaId)
        val key = ShotImport.key(s)
        val sha = try {
            hash(uri)
        } catch (e: SecurityException) {
            // The permission went away meanwhile: nothing is remembered, the pass stops.
            throw e
        } catch (e: FileNotFoundException) {
            return problem(s, ShotImport.Problem.MISSING, e, now, null, hashes)
        } catch (t: Throwable) {
            return One.Failed(t)
        }
        ShotImport.byContent(sha, hashes)?.let { why ->
            // The same picture under another name or folder: remembered under this key too, not imported again.
            skip(s, why, "already handled", now, sha)
            return One.Skipped(why, "already handled")
        }
        val bmp = try {
            decode(uri)
        } catch (e: SecurityException) {
            throw e
        } catch (e: TooWide) {
            return problem(s, ShotImport.Problem.TOO_WIDE, e, now, sha, hashes, "${e.width}x${e.height}")
        } catch (e: ImageDecoder.DecodeException) {
            return problem(s, ShotImport.Problem.DECODE, e, now, sha, hashes)
        } catch (e: FileNotFoundException) {
            // Hashed, then gone (moved meanwhile): neither key nor hash, so its new place is imported.
            return problem(s, ShotImport.Problem.MISSING, e, now, sha, hashes)
        } catch (t: Throwable) {
            // Memory, a passing read error: not the picture's fault, so not remembered.
            return One.Failed(t)
        }
        val id = UUID.randomUUID().toString()
        val file = app.media.newFile(Kinds.PHOTO, id, "jpg")
        val part = File(app.media.partDir(), "$id.jpg")
        val reg = ShotImport.registration(s, now)
        return try {
            FileOutputStream(part).use { out ->
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, ShotImport.JPEG_QUALITY, out)) throw IOException("JPEG not written")
                out.fd.sync()
            }
            val size = part.length()
            val copySha = MediaFiles.sha256(part)
            // Committed first: if the process dies after the move below, this names the file to take away.
            app.shots.notePending(id, now)
            // The rows, the file's move into the album, the source's record and the note's end: all or nothing.
            app.shots.imported(key, id, sha, now) {
                // A new row only, never over an existing one, and never over an existing file.
                app.items.insertCapturing(
                    id = id, kind = reg.kind, botId = bot, createdMs = reg.createdMs, path = file.path,
                    title = title, toBot = reg.toBot, priority = reg.priority, replace = false,
                )
                app.items.finish(id, size, copySha, null, queue = true)
                if (file.exists()) throw IOException("album copy already there")
                if (!part.renameTo(file)) throw IOException("not moved into the album")
            }
            hashes += sha
            One.Imported
        } catch (t: Throwable) {
            part.delete()
            try {
                settle(id)
            } catch (e: Throwable) {
                Log.w(TAG, "screenshots: not settled now, at the next pass: ${e.javaClass.simpleName}")
            }
            One.Failed(t)
        } finally {
            bmp.recycle()
        }
    }

    /**
     * After [p] (core.ShotImport.afterProblem, backOff): remembered as skipped (with its hash, if
     * known), nothing remembered and on to the next one, or a failure that stops the pass.
     */
    private fun problem(
        s: ShotSource, p: ShotImport.Problem, e: Throwable, now: Long, sha: String?, hashes: MutableSet<String>,
        detail: String = e.javaClass.simpleName,
    ): One {
        val why = ShotImport.afterProblem(p)
        if (why != null) {
            skip(s, why, detail, now, sha)
            if (sha != null) hashes.add(sha)
            return One.Skipped(why, detail)
        }
        return if (ShotImport.backOff(p)) One.Failed(e) else One.Gone
    }

    /** SHA-256 of the source's bytes, read through MediaStore (at most [ShotImport.MAX_BYTES], checked before). */
    private fun hash(uri: Uri): String {
        val md = MessageDigest.getInstance("SHA-256")
        val ins = app.contentResolver.openInputStream(uri) ?: throw FileNotFoundException("no stream")
        ins.use {
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return MediaFiles.hex(md.digest())
    }

    /**
     * Upright (EXIF), in memory we can write from, at most [ShotImport.DECODE_MAX_SIDE] on its long
     * edge; a picture too large is refused from its header.
     */
    private fun decode(uri: Uri): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(app.contentResolver, uri)) { d, info, _ ->
            val w = info.size.width
            val h = info.size.height
            if (ShotImport.tooWide(w, h)) throw TooWide(w, h)
            val (tw, th) = ShotImport.decodeSize(w, h)
            if (tw != w || th != h) d.setTargetSize(tw, th)
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

    private fun Cursor.long(i: Int): Long = if (isNull(i)) 0 else getLong(i)

    private companion object {
        const val TAG = "agent0"

        val COLUMNS = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING,
            MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DISPLAY_NAME,
        )
    }
}
