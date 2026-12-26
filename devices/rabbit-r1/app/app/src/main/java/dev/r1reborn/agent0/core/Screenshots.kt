package dev.r1reborn.agent0.core

/**
 * One image as MediaStore lists it, with only the columns the screenshot import needs (0.5.1).
 * Dates as MediaStore keeps them: [dateTakenMs] in milliseconds, the other two in seconds; 0 when
 * unknown. [width] and [height] are 0 when MediaStore does not know them (the decoder checks again).
 * [mediaId] and [dateAddedS] are MediaStore's own: they change when the media index is rebuilt, so
 * they never identify a screenshot ([ShotImport.key]).
 */
data class ShotSource(
    val volume: String,
    val mediaId: Long,
    val dateAddedS: Long,
    val dateTakenMs: Long,
    val dateModifiedS: Long,
    val sizeBytes: Long,
    val relativePath: String?,
    val mime: String?,
    val pending: Boolean,
    val width: Int = 0,
    val height: Int = 0,
    val displayName: String? = null,
)

/**
 * System screenshots in the album (0.5.1): the decisions only; the MediaStore query, the decoding
 * and the JPEG copy are in data.ScreenshotImport.
 *
 * A screenshot becomes an ordinary photo that is stored on the Mac only (`to_bot:false`): a JPEG
 * copy in the app's own media folder, newest first, at most [MAX_PER_PASS] a pass. Each source is
 * taken once: its [key] (from the file, not from MediaStore's index) and the SHA-256 of its bytes
 * are remembered, imported or skipped, also after the album copy is deleted. Only the screenshot
 * folders are ever read, and the original is never changed.
 */
object ShotImport {
    /** At most this many screenshots are handled (imported or skipped) in one pass. */
    const val MAX_PER_PASS = 30

    /** A larger file is skipped. */
    const val MAX_BYTES = 20L * 1024 * 1024

    /** A wider or taller picture is skipped. */
    const val MAX_SIDE = 4096

    /** A picture is decoded at most this long on its long edge (smaller ones as they are). */
    const val DECODE_MAX_SIDE = 2048

    const val JPEG_QUALITY = 95

    /** After a screenshot could not be written (storage, database, memory): no pass for this long. */
    const val RETRY_AFTER_MS = 10 * 60_000L

    /** Where Android puts system screenshots (RELATIVE_PATH); nothing outside them is ever read. */
    val FOLDERS = listOf("Pictures/Screenshots/", "DCIM/Screenshots/")

    val MIMES = listOf("image/png", "image/jpeg")

    /** The MediaStore LIKE patterns for [FOLDERS]; [inFolder] decides, the query only narrows. */
    fun likePatterns(): List<String> = FOLDERS.map { "$it%" }

    enum class Gate {
        GO,

        /** No READ_MEDIA_IMAGES: the album stays as it was, nothing is asked for. */
        NO_PERMISSION,

        /** The bridge cannot store without sending (no `features.store_only`): tried again later. */
        NO_STORE_ONLY,
    }

    /** Whether a pass may look at all. A screenshot never goes to the bot by itself. */
    fun gate(permission: Boolean, storeOnlyFeature: Boolean): Gate = when {
        !permission -> Gate.NO_PERMISSION
        !storeOnlyFeature -> Gate.NO_STORE_ONLY
        else -> Gate.GO
    }

    /**
     * After a failed import ([failedAtMs], elapsedRealtime; 0 = none since the process started) no
     * pass for [RETRY_AFTER_MS]: the album refreshes on every upload chunk, and the same failure would
     * otherwise be tried at each of them.
     */
    fun mayRun(failedAtMs: Long, nowMs: Long): Boolean = failedAtMs <= 0 || nowMs - failedAtMs >= RETRY_AFTER_MS

    /**
     * Nothing can be new: MediaStore's generation of every volume ([now]) is the one of the last pass
     * that left nothing behind ([lastClean]). Unknown on either side: look.
     */
    fun unchanged(now: Map<String, Long>?, lastClean: Map<String, Long>?): Boolean =
        now != null && lastClean != null && now.isNotEmpty() && now == lastClean

    /**
     * In a screenshot folder or one below it. Case does not matter: Android's shared storage does not
     * tell "Pictures/Screenshots" from "pictures/screenshots", they are the same folder.
     */
    fun inFolder(relativePath: String?): Boolean =
        relativePath != null && FOLDERS.any { relativePath.startsWith(it, ignoreCase = true) }

    /** A finished PNG or JPEG in a screenshot folder. */
    fun eligible(s: ShotSource): Boolean =
        inFolder(s.relativePath) && !s.pending && s.mime?.lowercase() in MIMES

    /**
     * The source as remembered: only what comes from the file itself (volume, folder, name, size,
     * last change), so the same file keeps its key when MediaStore indexes it again with a new _ID
     * and DATE_ADDED. The folder in lower case, as shared storage does not tell case apart.
     */
    fun key(s: ShotSource): String =
        "${s.volume}/${s.relativePath.orEmpty().lowercase()}/${s.displayName.orEmpty()}/${s.sizeBytes}/${s.dateModifiedS}"

    /**
     * The key the first 0.5.1 builds remembered a source by (volume, _ID, DATE_ADDED, size). Only read,
     * to carry such a record over to [key] while the index has not been rebuilt since ([carryOver]);
     * never written.
     */
    fun legacyKey(s: ShotSource): String = "${s.volume}/${s.mediaId}/${s.dateAddedS}/${s.sizeBytes}"

    /**
     * Sources of [found] remembered only under their [legacyKey]: each pair is (new key, old key), the
     * old record (imported or skipped, also with its album copy deleted) to be remembered under the
     * new key too, so the screenshot is not taken in a second time.
     */
    fun carryOver(found: List<ShotSource>, known: Set<String>): List<Pair<String, String>> =
        found.asSequence()
            .filter { eligible(it) }
            .map { key(it) to legacyKey(it) }
            .filter { (k, old) -> k !in known && old in known }
            .distinctBy { it.first }
            .toList()

    /** When the screenshot was taken, so it sorts where it belongs: taken, else added, else modified, else [nowMs]. */
    fun createdMs(s: ShotSource, nowMs: Long): Long = when {
        s.dateTakenMs > 0 -> s.dateTakenMs
        s.dateAddedS > 0 -> s.dateAddedS * 1000
        s.dateModifiedS > 0 -> s.dateModifiedS * 1000
        else -> nowMs
    }

    /** Why a screenshot was not taken in; remembered, so it is not tried again. */
    enum class Skip(val wire: String) {
        TOO_BIG("too_big"),
        TOO_WIDE("too_wide"),
        UNREADABLE("unreadable"),

        /** The same bytes were already taken in or skipped under another name or folder. */
        SAME_CONTENT("same_content"),
    }

    fun tooBig(bytes: Long): Boolean = bytes > MAX_BYTES

    fun tooWide(width: Int, height: Int): Boolean = width > MAX_SIDE || height > MAX_SIDE

    /** What is known before decoding: the file size, and the picture size if MediaStore has it. */
    fun precheck(s: ShotSource): Skip? = when {
        tooBig(s.sizeBytes) -> Skip.TOO_BIG
        tooWide(s.width, s.height) -> Skip.TOO_WIDE
        else -> null
    }

    /**
     * Once the bytes of a new source are hashed: a hash already [recorded] (imported or skipped, also
     * if its album copy was deleted since) means the same picture renamed or moved. It is remembered
     * under its new key too, without being decoded or imported.
     */
    fun byContent(sha256: String, recorded: Set<String>): Skip? = if (sha256 in recorded) Skip.SAME_CONTENT else null

    /** What went wrong while reading one source (data.ScreenshotImport names the exceptions). */
    enum class Problem {
        /** The decoder could not make a picture of the bytes (ImageDecoder.DecodeException). */
        DECODE,

        /** The file is not there (FileNotFoundException), as when it was moved meanwhile. */
        MISSING,

        /** Wider or taller than [MAX_SIDE], seen in the header. */
        TOO_WIDE,

        /** Anything else (memory, a passing read error): not the picture's fault. */
        OTHER,
    }

    /**
     * Remembered as skipped for good, or null: not remembered at all. A file that is not there is not
     * remembered, neither its key nor its hash: moved elsewhere it is a new screenshot to take in.
     */
    fun afterProblem(p: Problem): Skip? = when (p) {
        Problem.DECODE -> Skip.UNREADABLE
        Problem.TOO_WIDE -> Skip.TOO_WIDE
        Problem.MISSING, Problem.OTHER -> null
    }

    /**
     * After [p] the pass stops and none follows for [RETRY_AFTER_MS] (most likely the next one fails
     * the same way); otherwise it goes on with the next screenshot.
     */
    fun backOff(p: Problem): Boolean = p == Problem.OTHER

    /** The decoded size: [w] x [h] if its long edge is at most [DECODE_MAX_SIDE], else scaled down to it. */
    fun decodeSize(w: Int, h: Int): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return w to h
        val long = maxOf(w, h)
        if (long <= DECODE_MAX_SIDE) return w to h
        val sw = maxOf(1, ((w.toLong() * DECODE_MAX_SIDE + long / 2) / long).toInt())
        val sh = maxOf(1, ((h.toLong() * DECODE_MAX_SIDE + long / 2) / long).toInt())
        return sw to sh
    }

    /**
     * How an imported screenshot is registered: a photo the bot never gets, dated when it was taken,
     * and uploaded after recordings and clips ([UPLOAD_PRIORITY]), so a backlog of screenshots never
     * keeps them waiting. Camera photos keep their own priority.
     */
    data class Registration(val kind: String, val toBot: Boolean, val createdMs: Long, val priority: Int)

    /** After everything the R1 makes itself: voice, photos, key frames, recordings, clips. */
    val UPLOAD_PRIORITY: Int = Kinds.priority(Kinds.VIDEO) + 1

    fun registration(s: ShotSource, nowMs: Long): Registration =
        Registration(kind = Kinds.PHOTO, toBot = false, createdMs = createdMs(s, nowMs), priority = UPLOAD_PRIORITY)

    /**
     * The name of the album copy made from a screenshot: its item id (a UUID, as the importer makes
     * it) and ".jpg". Null for anything else, so a pending note that is not the importer's own can
     * never name a file to delete.
     */
    fun ownFileName(itemId: String): String? = if (UUID_SHAPE.matches(itemId)) "$itemId.jpg" else null

    private val UUID_SHAPE = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /**
     * One pass: what to import, and what to remember as skipped without reading it. [more]: there
     * were more new screenshots than one pass handles.
     */
    data class Plan(val take: List<ShotSource>, val skip: List<Pair<ShotSource, Skip>>, val more: Boolean = false) {
        val isEmpty: Boolean get() = take.isEmpty() && skip.isEmpty()
    }

    /**
     * The screenshots of [found] not yet [known] (by [key]), newest first, at most [max] of them;
     * those too big to read go to [Plan.skip]. Nothing new: an empty plan.
     */
    fun plan(found: List<ShotSource>, known: Set<String>, nowMs: Long, max: Int = MAX_PER_PASS): Plan {
        val all = found.asSequence()
            .filter { eligible(it) }
            .distinctBy { key(it) }
            .filter { key(it) !in known }
            .sortedWith(compareByDescending<ShotSource> { createdMs(it, nowMs) }.thenByDescending { it.mediaId })
            .toList()
        val fresh = all.take(max.coerceAtLeast(0))
        val take = ArrayList<ShotSource>()
        val skip = ArrayList<Pair<ShotSource, Skip>>()
        for (s in fresh) {
            val why = precheck(s)
            if (why == null) take += s else skip += s to why
        }
        return Plan(take, skip, more = all.size > fresh.size)
    }
}
