package dev.r1reborn.agent0.core

import java.io.File
import java.io.RandomAccessFile

/**
 * AAC-LC in ADTS framing (protocol.md section 3: `audio/aac`, 48 kHz, mono, 64 kbps).
 * Every encoder frame is written with its own 7-byte header, so a file cut short by a crash is
 * still playable up to its last complete frame.
 */
object Adts {
    const val HEADER = 7
    const val SAMPLES_PER_FRAME = 1024
    private const val PROFILE_LC = 2

    private val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    fun rateIndex(sampleRate: Int): Int = rates.indexOf(sampleRate).also { require(it >= 0) { "unsupported rate $sampleRate" } }

    /** The 7-byte header (no CRC) for a frame whose AAC payload is [payloadLen] bytes. */
    fun header(payloadLen: Int, sampleRate: Int = 48000, channels: Int = 1): ByteArray {
        val frameLen = payloadLen + HEADER
        require(frameLen < (1 shl 13)) { "ADTS frame too long: $frameLen" }
        val freq = rateIndex(sampleRate)
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(), // MPEG-4, layer 0, no CRC
            (((PROFILE_LC - 1) shl 6) or (freq shl 2) or (channels shr 2)).toByte(),
            (((channels and 3) shl 6) or (frameLen shr 11)).toByte(),
            ((frameLen shr 3) and 0xFF).toByte(),
            (((frameLen and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

    /** Frame length from a header at [off], or -1 if [b] has no valid ADTS sync word there. */
    fun frameLength(b: ByteArray, off: Int = 0): Int {
        if (off + HEADER > b.size) return -1
        if (b[off].toInt() and 0xFF != 0xFF || b[off + 1].toInt() and 0xF0 != 0xF0) return -1
        val len = ((b[off + 3].toInt() and 0x03) shl 11) or
            ((b[off + 4].toInt() and 0xFF) shl 3) or
            ((b[off + 5].toInt() and 0xE0) shr 5)
        return if (len >= HEADER) len else -1
    }

    data class Scan(val frames: Long, val validBytes: Long, val sampleRate: Int) {
        val durationMs: Long get() = if (sampleRate > 0) frames * SAMPLES_PER_FRAME * 1000 / sampleRate else 0
    }

    /** Walks the frames of a file; stops at the first damaged or partial frame. */
    fun scan(file: File): Scan {
        if (!file.exists()) return Scan(0, 0, 48000)
        RandomAccessFile(file, "r").use { raf ->
            val size = raf.length()
            val head = ByteArray(HEADER)
            var pos = 0L
            var frames = 0L
            var rate = 48000
            while (pos + HEADER <= size) {
                raf.seek(pos)
                raf.readFully(head)
                val len = frameLength(head)
                if (len < 0 || pos + len > size) break
                if (frames == 0L) {
                    val idx = (head[2].toInt() shr 2) and 0x0F
                    if (idx < rates.size) rate = rates[idx]
                }
                pos += len
                frames++
            }
            return Scan(frames, pos, rate)
        }
    }

    /** Cuts a crashed recording back to its last complete frame. Returns the scan of what is kept. */
    fun repair(file: File): Scan {
        val s = scan(file)
        if (file.exists() && file.length() != s.validBytes) {
            RandomAccessFile(file, "rw").use { it.setLength(s.validBytes) }
        }
        return s
    }
}
