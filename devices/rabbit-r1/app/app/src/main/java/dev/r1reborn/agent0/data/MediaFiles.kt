package dev.r1reborn.agent0.data

import android.content.Context
import android.os.StatFs
import android.os.storage.StorageManager
import dev.r1reborn.agent0.core.ChunkBody
import dev.r1reborn.agent0.core.ContentSource
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Where captured content lives: app-private storage, never shared storage. */
class MediaFiles(context: Context) {
    /** Every captured file is below this folder; the share provider (0.5.1) serves nothing outside it. */
    val root = File(context.filesDir, "media")
    private val storage = context.getSystemService(StorageManager::class.java)

    fun dir(kind: String): File = File(root, kind).apply { mkdirs() }

    fun newFile(kind: String, id: String, ext: String): File = File(dir(kind), "$id.$ext")

    /**
     * Where an imported screenshot is written before it is moved into [dir] in one step (same file
     * system, so a half-written file is never in the album). Empty between imports; anything left
     * here by a process that died is deleted at the next process start.
     */
    fun partDir(): File = File(root, ".part").apply { mkdirs() }

    /**
     * Bytes this app can still get where captures go: free space plus cached data the system
     * would clear for it (what StorageManager recommends asking).
     */
    fun freeBytes(): Long {
        root.mkdirs()
        return try {
            storage.getAllocatableBytes(storage.getUuidForPath(root))
        } catch (e: Exception) {
            StatFs(root.path).availableBytes
        }
    }

    fun usage(): Pair<Long, Int> {
        var bytes = 0L
        var n = 0
        root.walkTopDown().filter { it.isFile }.forEach { bytes += it.length(); n++ }
        return bytes to n
    }

    companion object {
        private const val DIGITS = "0123456789abcdef"

        fun hex(b: ByteArray): String {
            val sb = StringBuilder(b.size * 2)
            for (x in b) {
                val v = x.toInt() and 0xFF
                sb.append(DIGITS[v shr 4]).append(DIGITS[v and 0x0F])
            }
            return sb.toString()
        }

        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { ins ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return hex(md.digest())
        }
    }
}

/** Streams file ranges into upload requests without loading a whole chunk into memory. */
class FileContentSource : ContentSource {
    override fun exists(path: String) = File(path).isFile

    override fun size(path: String) = File(path).length()

    override fun sha256(path: String) = MediaFiles.sha256(File(path))

    override fun chunk(path: String, offset: Long, length: Long): ChunkBody = object : ChunkBody {
        override val length: Long = length

        override fun writeTo(out: OutputStream) {
            RandomAccessFile(path, "r").use { raf ->
                raf.seek(offset)
                val buf = ByteArray(64 * 1024)
                var left = length
                while (left > 0) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw java.io.EOFException("file shorter than registered size")
                    out.write(buf, 0, n)
                    left -= n
                }
            }
        }
    }
}
