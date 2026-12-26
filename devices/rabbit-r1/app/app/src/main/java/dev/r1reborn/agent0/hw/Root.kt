package dev.r1reborn.agent0.hw

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The one place the app runs `su`, always with a timeout: an unanswered Magisk prompt would
 * otherwise block the caller forever. "No root" is a normal state, reported as -1 or null.
 * Approach adapted from robotOS (MIT), which credits ClawPTT; see NOTICE.
 */
object Root {
    private const val TAG = "agent0"

    /** False once `su` turned out not to exist at all (emulator, unrooted build). */
    @Volatile var present = true
        private set

    @Volatile var granted = false
        private set

    /** Called once, on whichever thread ran it, when `su` first succeeds in this process. */
    @Volatile var onGranted: (() -> Unit)? = null

    fun run(cmd: String, timeoutMs: Long = 5_000): Int = exec(cmd, timeoutMs, false).first

    fun read(cmd: String, timeoutMs: Long = 5_000): String? =
        exec(cmd, timeoutMs, true).let { (code, out) -> if (code == 0) out else null }

    /** A long-running `su -c cmd` whose stdout the caller reads; the caller must destroy() it. */
    fun stream(cmd: String): Process? = try {
        ProcessBuilder("su", "-c", cmd).redirectError(File("/dev/null")).start()
    } catch (e: IOException) {
        present = false
        null
    }

    private fun exec(cmd: String, timeoutMs: Long, collect: Boolean): Pair<Int, String?> {
        if (!present) return -1 to null
        var p: Process? = null
        try {
            p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val proc = p
            val out = ByteArrayOutputStream()
            val drain = Thread {
                runCatching {
                    proc.inputStream.use { ins ->
                        val b = ByteArray(4096)
                        while (true) {
                            val n = ins.read(b)
                            if (n < 0) break
                            if (collect) out.write(b, 0, n)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            if (!proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "su timed out (prompt unanswered?): $cmd")
                proc.destroyForcibly()
                return -1 to null
            }
            drain.join(500)
            val code = proc.exitValue()
            if (code == 0 && !granted) {
                granted = true
                onGranted?.invoke()
            }
            return code to out.toString(Charsets.UTF_8.name())
        } catch (e: IOException) {
            present = false
            return -1 to null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return -1 to null
        } finally {
            runCatching { p?.destroy() }
        }
    }
}
