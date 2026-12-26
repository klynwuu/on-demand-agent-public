package dev.r1reborn.agent0.core

import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The album viewer's "send" (0.5.1): a photo or a clip goes to Tailscale's share screen (Taildrop to
 * the owner's other devices), or to the system's chooser when Tailscale is not installed. The rules
 * only; data.ShareOut prepares the files, data.ShareProvider serves them.
 *
 * Files leave through this app's own content provider, never as paths: a URI names an album item by
 * its id ([Ref]), and the provider looks the item up itself. Sending never changes an item.
 *
 * Whether a photo goes as it is or cropped is decided from the crop stored in the database at the
 * moment of sending ([ref]), never from what a page holds in memory, and the provider checks it
 * again for every read ([serves]): the original of a cropped photo is never served, and a crop URI
 * carries a [cropTag] of the crop it was made for, so a grant does not follow a later change.
 */
object Share {
    /** Tailscale's Android app; its share target takes ACTION_SEND and ACTION_SEND_MULTIPLE. */
    const val TAILSCALE = "com.tailscale.ipn"

    /** A cropped photo is rendered as a JPEG of this quality. */
    const val JPEG_QUALITY = 95

    /** A rendered crop is at most this long on its long edge. */
    const val CROP_MAX_SIDE = 2048

    /** The whole picture a crop is cut from is decoded at most this big (8 MP, an R1 photo), so memory stays bounded. */
    const val CROP_MAX_PIXELS = 8_388_608L

    /** Which kind of file a URI names: the item's own file, or its photo rendered with the album's crop. */
    enum class Variant(val segment: String) {
        FILE("item"),
        CROP("crop"),
    }

    /** [tag]: for [Variant.CROP] the [cropTag] of the crop it was made for; null for [Variant.FILE]. */
    data class Ref(val variant: Variant, val id: String, val tag: String? = null)

    /** The provider's authority for this app ([packageName] is the application id). */
    fun authority(packageName: String): String = "$packageName.share"

    /** The URI path of [ref]: "/item/<id>" or "/crop/<id>/<tag>". */
    fun path(ref: Ref): String =
        if (ref.variant == Variant.CROP) "/${ref.variant.segment}/${ref.id}/${ref.tag}" else "/${ref.variant.segment}/${ref.id}"

    private const val ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"

    /** Hex digits of a [cropTag]. */
    const val TAG_LENGTH = 12

    private val ITEM_PATH = Regex("/item/($ID)")
    private val CROP_PATH = Regex("/crop/($ID)/([0-9a-f]{$TAG_LENGTH})")

    /**
     * [path] (the URI's decoded path) back to a [Ref]; null for anything that is not exactly
     * "/item/<id>" or "/crop/<id>/<tag>" with an item id as the app makes them (a lower-case UUID)
     * and a tag of [TAG_LENGTH] lower-case hex digits: no other folder, no file name, no dots, no
     * further segment.
     */
    fun parse(path: String?): Ref? {
        if (path == null) return null
        ITEM_PATH.matchEntire(path)?.let { return Ref(Variant.FILE, it.groupValues[1]) }
        CROP_PATH.matchEntire(path)?.let { return Ref(Variant.CROP, it.groupValues[1], it.groupValues[2]) }
        return null
    }

    /** A stored crop (the item's `crop` column) that is not the whole picture. */
    fun cropped(storedCrop: String?): Boolean = Crop.parse(storedCrop)?.original == false

    /**
     * A short hash of a stored crop: the first [TAG_LENGTH] hex digits of the SHA-256 of its JSON.
     * A crop URI carries it, so it names that crop and no later one.
     */
    fun cropTag(storedCrop: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(storedCrop.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(TAG_LENGTH)
    }

    /**
     * What is sent for one album item of [kind] whose crop stored now is [storedCrop]: a photo with a
     * crop as the album shows it (rendered), any other photo as it is, a clip part as filmed.
     */
    fun ref(kind: String, id: String, storedCrop: String?): Ref =
        if (kind == Kinds.PHOTO && cropped(storedCrop)) Ref(Variant.CROP, id, cropTag(storedCrop!!)) else Ref(Variant.FILE, id)

    /**
     * Whether the provider may serve [ref] for an item of [kind] whose crop stored now is
     * [storedCrop]: exactly what [ref] would make of it now. The original of a cropped photo is
     * refused, and so is a crop URI made for a crop that has changed since. Clips are served as filmed.
     */
    fun serves(ref: Ref, kind: String, storedCrop: String?): Boolean = when (ref.variant) {
        Variant.FILE -> ref.tag == null && (kind == Kinds.VIDEO || (kind == Kinds.PHOTO && !cropped(storedCrop)))
        Variant.CROP -> kind == Kinds.PHOTO && cropped(storedCrop) && ref.tag == cropTag(storedCrop!!)
    }

    /**
     * Whether the viewer shows the key: a photo, or a clip with every one of its parts, all still on
     * the R1 (the album lists only parts whose file is there). Never a recording.
     */
    fun offered(e: AlbumEntry): Boolean {
        val first = e.parts.firstOrNull() ?: return false
        return when (first.kind) {
            Kinds.PHOTO -> e.parts.size == 1
            Kinds.VIDEO -> {
                val n = first.parts ?: e.parts.size
                e.parts.size == n && e.parts.all { it.kind == Kinds.VIDEO } &&
                    (e.parts.any { it.part == null } || e.parts.map { it.part }.toSet() == (1..n).toSet())
            }
            else -> false
        }
    }

    /** At the tap, checked again off the main thread: still offered and every file still there. */
    fun ready(e: AlbumEntry, present: (AlbumPart) -> Boolean): Boolean = offered(e) && e.parts.all(present)

    /** A clip with a crop is sent uncropped; the owner is told so. */
    fun clipSentUncropped(e: AlbumEntry): Boolean = e.isClip && !e.crop.original

    fun mime(video: Boolean): String = if (video) Kinds.mime(Kinds.VIDEO) else Kinds.mime(Kinds.PHOTO)

    /** One file: ACTION_SEND; a clip in several parts: ACTION_SEND_MULTIPLE. */
    fun multiple(count: Int): Boolean = count > 1

    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)

    /**
     * The name the receiver sees: "R1-20261221-111005.jpg" from when the photo or clip was taken
     * ([startMs], for a clip its first part) in the device's time zone; "-2", "-3" … for further parts.
     */
    fun fileName(startMs: Long, part: Int, video: Boolean, zone: ZoneId = ZoneId.systemDefault()): String {
        val stamp = Instant.ofEpochMilli(startMs).atZone(zone).format(STAMP)
        return "R1-$stamp" + (if (part > 1) "-$part" else "") + (if (video) ".mp4" else ".jpg")
    }

    /** The names of [e]'s files in order, as the provider gives them. */
    fun names(e: AlbumEntry, zone: ZoneId = ZoneId.systemDefault()): List<String> =
        if (!e.isClip) listOf(fileName(e.createdMs, 1, false, zone)) else e.parts.indices.map { fileName(e.createdMs, it + 1, true, zone) }

    /** The file a rendered crop is kept in, inside the share folder: a name made from the item and its crop. */
    fun cropFileName(id: String, tag: String): String = "$id-$tag.jpg"

    /**
     * [canonicalChild] lies inside the folder [canonicalDir] (both canonical paths), not the folder
     * itself and not a sibling that only starts with the same letters.
     */
    fun inside(canonicalChild: String, canonicalDir: String): Boolean {
        val dir = canonicalDir.trimEnd('/')
        return dir.isNotEmpty() && canonicalChild.length > dir.length + 1 && canonicalChild.startsWith("$dir/")
    }

    /**
     * How a crop is rendered: the upright [w] x [h] picture decoded at [targetW] x [targetH], and the
     * rectangle of it that is kept ([left], [top], [right], [bottom] in that size). The same frame as
     * the album's (CropGeometry.fitTo, CropGeometry.onScreen); at most [CROP_MAX_SIDE] on the long edge
     * and from at most [CROP_MAX_PIXELS]. Null for the whole picture or an empty one.
     */
    data class CropPlan(val targetW: Int, val targetH: Int, val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    fun cropPlan(crop: Crop, w: Int, h: Int): CropPlan? {
        if (w <= 0 || h <= 0) return null
        val c = CropGeometry.fitTo(crop, w, h)
        if (c.original) return null
        val longEdge = maxOf(c.w * w, c.h * h)
        if (longEdge <= 0) return null
        val scale = minOf(1.0, CROP_MAX_SIDE / longEdge, sqrt(CROP_MAX_PIXELS.toDouble() / (w.toDouble() * h)))
        val tw = maxOf(1, (w * scale).roundToInt())
        val th = maxOf(1, (h * scale).roundToInt())
        val b = CropGeometry.onScreen(c, Box(0, 0, tw, th))
        val left = b.left.coerceIn(0, tw - 1)
        val top = b.top.coerceIn(0, th - 1)
        return CropPlan(tw, th, left, top, b.right.coerceIn(left + 1, tw), b.bottom.coerceIn(top + 1, th))
    }
}
