package dev.r1reborn.agent0.hw

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import dev.r1reborn.agent0.core.Adts
import dev.r1reborn.agent0.core.AudioClock
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

data class Recorded(val file: File, val durationMs: Long, val bytes: Long)

/** Records the microphone into a file. One recording at a time per instance. */
interface Recorder {
    val running: Boolean

    /** Position on the file's own timeline (samples written), for photo offsets. */
    fun positionMs(): Long

    /** Recent input level, 0 to 1, for the on-screen meter. */
    fun level(): Float

    /** True if Android is feeding silence (another app holds the mic, or the app lost mic access). */
    val silenced: Boolean

    /** `SystemClock.elapsedRealtime()` when samples last arrived (the start time before the first ones). */
    fun lastSampleAtMs(): Long

    /**
     * Called once, on the capture thread, when capture ends without [stop] being asked for: codec
     * error, stalled encoder, full disk, a microphone that keeps failing. The reason is for logs.
     */
    var onEnd: ((reason: String) -> Unit)?

    fun start(output: File): Boolean

    /** Stops, flushes and closes, also when capture already ended on its own. Null if nothing usable was written. */
    fun stop(): Recorded?
}

/** 16-bit mono PCM from the microphone (an [AudioRecord] that is already recording). */
interface PcmInput {
    /** Like [AudioRecord.read]: bytes read, or a negative error code. */
    fun read(buf: ByteArray, len: Int): Int

    /** Android is feeding silence to this client. */
    fun clientSilenced(): Boolean

    /** Stops and releases; a read blocked in another thread returns. Safe to call twice. */
    fun close()
}

/** The real microphone. */
class MicInput private constructor(private val rec: AudioRecord) : PcmInput {
    override fun read(buf: ByteArray, len: Int): Int = rec.read(buf, 0, len)

    override fun clientSilenced(): Boolean = rec.activeRecordingConfiguration?.isClientSilenced == true

    override fun close() {
        runCatching { rec.stop() }
        runCatching { rec.release() }
    }

    companion object {
        /** Opens and starts the microphone, or null. */
        fun open(context: Context, sampleRate: Int): PcmInput? {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
            val min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) return null
            val size = maxOf(min * 4, sampleRate) // >= 0.5 s of 16-bit mono
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
            } catch (e: Exception) {
                Log.w("agent0", "AudioRecord failed", e)
                return null
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return null
            }
            try {
                rec.startRecording()
            } catch (e: Exception) {
                Log.w("agent0", "startRecording failed", e)
            }
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { rec.release() }
                return null
            }
            return MicInput(rec)
        }
    }
}

/**
 * AAC-LC 48 kHz mono 64 kbps, written as ADTS straight to disk. The file is flushed and fsynced
 * every [syncEveryMs], so a crash or power loss costs at most that much audio, and whatever was
 * written stays playable (every frame carries its own header).
 */
class AacFileRecorder(
    private val context: Context,
    private val sampleRate: Int = 48_000,
    private val bitRate: Int = 64_000,
    private val syncEveryMs: Long = 2_000,
    private val openInput: () -> PcmInput? = { MicInput.open(context, sampleRate) },
) : Recorder {
    @Volatile override var running = false
        private set

    @Volatile private var levelValue = 0f
    @Volatile override var silenced = false
        private set

    override var onEnd: ((reason: String) -> Unit)? = null

    private var clock = AudioClock(sampleRate)
    private var thread: Thread? = null
    private var file: File? = null

    @Volatile private var stopAsked = false
    @Volatile private var input: PcmInput? = null
    @Volatile private var lastSampleAt = 0L

    override fun positionMs(): Long = clock.positionMs(SystemClock.elapsedRealtime())

    override fun level(): Float = levelValue

    override fun lastSampleAtMs(): Long = lastSampleAt

    override fun start(output: File): Boolean {
        if (running || thread != null) return false
        output.parentFile?.mkdirs()
        file = output
        clock = AudioClock(sampleRate)
        stopAsked = false
        lastSampleAt = SystemClock.elapsedRealtime()
        running = true
        val started = Object()
        var answered = false
        var startedOk = false
        thread = Thread({
            runCapture(output) { success ->
                synchronized(started) {
                    startedOk = success
                    answered = true
                    started.notifyAll()
                }
            }
        }, "aac-recorder").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        synchronized(started) { if (!answered) started.wait(3_000) }
        if (!startedOk) {
            stopAsked = true
            running = false
            input?.close()
            thread?.join(1_000)
            thread = null
        }
        return startedOk
    }

    override fun stop(): Recorded? {
        val t = thread ?: return null
        stopAsked = true
        running = false
        // A read that never returns (dead audio HAL) is released by closing the input under it.
        t.join(1_500)
        if (t.isAlive) {
            input?.close()
            t.join(3_500)
        }
        thread = null
        val f = file ?: return null
        val scan = Adts.scan(f)
        if (scan.frames == 0L) return null
        return Recorded(f, scan.durationMs, f.length())
    }

    private fun runCapture(output: File, started: (Boolean) -> Unit) {
        var codec: MediaCodec? = null
        var fos: FileOutputStream? = null
        var out: BufferedOutputStream? = null
        var signalled = false
        var capturing = false
        var endReason: String? = null
        try {
            val first = openInput()
            if (first == null) {
                started(false); signalled = true
                return
            }
            input = first
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
                }
                configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            fos = FileOutputStream(output, true)
            out = BufferedOutputStream(fos, 64 * 1024)
            started(true); signalled = true
            capturing = true
            val buf = ByteArray(4096) // ~43 ms
            val info = MediaCodec.BufferInfo()
            var samplesFed = 0L
            var lastSync = SystemClock.elapsedRealtime()
            var lastSilenceCheck = 0L
            var errors = 0
            while (running) {
                val mic = input ?: break
                val n = mic.read(buf, buf.size)
                if (!running) break
                if (n < 0) {
                    // Dead audio server or revoked access: try a fresh AudioRecord a few times.
                    Log.w(TAG, "AudioRecord.read = $n")
                    if (++errors > MAX_READ_ERRORS) {
                        endReason = "microphone read failed $errors times in a row ($n)"
                        break
                    }
                    mic.close()
                    input = null
                    SystemClock.sleep(300)
                    val again = openInput()
                    if (again == null) {
                        endReason = "microphone could not be reopened"
                        break
                    }
                    input = again
                    continue
                }
                if (n == 0) continue
                // Isolated hiccups over a long meeting must not add up to a stop.
                errors = 0
                val now = SystemClock.elapsedRealtime()
                lastSampleAt = now
                clock.onSamples(n / 2, now)
                levelValue = rms(buf, n)
                samplesFed = feed(codec, buf, n, samplesFed, false)
                drain(codec, info, out, false)
                if (now - lastSync >= syncEveryMs) {
                    out.flush()
                    fos.fd.sync()
                    lastSync = now
                }
                if (now - lastSilenceCheck > 2_000) {
                    lastSilenceCheck = now
                    silenced = mic.clientSilenced()
                }
            }
            if (stopAsked) {
                feed(codec, ByteArray(0), 0, samplesFed, true)
                drain(codec, info, out, true)
            }
            out.flush()
            fos.fd.sync()
        } catch (e: Exception) {
            Log.e(TAG, "recording failed", e)
            endReason = e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")
            if (!signalled) {
                started(false); signalled = true
            }
        } finally {
            running = false
            input?.close()
            input = null
            // Also after a failure: frames still in the buffer are whole and worth keeping.
            runCatching { out?.flush() }
            runCatching { fos?.fd?.sync() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { fos?.close() }
        }
        // Started fine, then ended with nobody asking: the owner must hear about it.
        if (capturing && !stopAsked) {
            val why = endReason ?: "capture ended"
            Log.w(TAG, "recording ended unexpectedly: $why")
            onEnd?.invoke(why)
        }
    }

    private fun feed(codec: MediaCodec, pcm: ByteArray, len: Int, samplesFed: Long, eos: Boolean): Long {
        var off = 0
        var fed = samplesFed
        var spins = 0
        while (off < len || eos) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i < 0) {
                if (++spins > 300) throw IllegalStateException("encoder input stalled")
                continue
            }
            val ib = codec.getInputBuffer(i) ?: throw IllegalStateException("no input buffer")
            ib.clear()
            val n = minOf(ib.remaining(), len - off)
            ib.put(pcm, off, n)
            val pts = fed * 1_000_000L / sampleRate
            codec.queueInputBuffer(i, 0, n, pts, if (eos) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
            fed += n / 2
            off += n
            if (eos) break
        }
        return fed
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, out: BufferedOutputStream, eos: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 3_000
        while (true) {
            val o = codec.dequeueOutputBuffer(info, if (eos) 10_000 else 0)
            when {
                o == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!eos || SystemClock.elapsedRealtime() > deadline) return
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                o >= 0 -> {
                    val ob = codec.getOutputBuffer(o)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (ob != null && !config && info.size > 0) {
                        val frame = ByteArray(info.size)
                        ob.position(info.offset)
                        ob.get(frame, 0, info.size)
                        out.write(Adts.header(info.size, sampleRate, 1))
                        out.write(frame)
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun rms(buf: ByteArray, n: Int): Float {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < n) {
            val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
            sum += s.toDouble() * s
            count++
            i += 8 // every 4th sample is plenty for a meter
        }
        if (count == 0) return 0f
        return (sqrt(sum / count) / 8000.0).toFloat().coerceIn(0f, 1f)
    }

    private companion object {
        const val TAG = "agent0"
        const val MAX_READ_ERRORS = 5
    }
}
