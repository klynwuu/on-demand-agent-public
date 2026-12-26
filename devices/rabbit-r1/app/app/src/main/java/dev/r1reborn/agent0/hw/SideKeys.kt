package dev.r1reborn.agent0.hw

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import dev.r1reborn.agent0.core.EvdevNodes
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** A source of raw side-button edges (press = true, release = false), delivered on the main thread. */
interface SideKeys {
    /** True while this source is the one that drives the button. */
    val alive: Boolean

    fun start(onEdge: (down: Boolean) -> Unit)

    fun stop()
}

object SideKeyCodes {
    /** The Magisk module's keylayout turns the R1's KEY_POWER (scancode 116) into BUTTON_1. */
    const val R1_BUTTON = KeyEvent.KEYCODE_BUTTON_1

    /** On the emulator F12 stands in for the side button. */
    const val EMULATOR_BUTTON = KeyEvent.KEYCODE_F12

    const val DEVICE_NAME = "mtk-kpd"
    const val SCANCODE = 116

    fun isSideKey(keyCode: Int) = keyCode == R1_BUTTON || keyCode == EMULATOR_BUTTON

    /** Whether the keylayout remap is active (the R1's key device reports BUTTON_1). */
    fun remapActive(): Boolean = InputDevice.getDeviceIds().any { id ->
        val d = InputDevice.getDevice(id) ?: return@any false
        d.name == DEVICE_NAME && d.hasKeys(R1_BUTTON).firstOrNull() == true
    }

    /** Whether the R1's key device is present at all (false on the emulator). */
    fun r1KeyDevicePresent(): Boolean = InputDevice.getDeviceIds().any { InputDevice.getDevice(it)?.name == DEVICE_NAME }
}

/**
 * Reads the side button straight from its evdev node through a root shell, so a press that wakes
 * the screen is seen too (Android's policy swallows that press before any app or accessibility
 * service sees it). `dd bs=24` copies one raw `struct input_event` per read without buffering.
 * Approach from robotOS (MIT) / ClawPTT; see NOTICE. Only started when the keylayout remap is
 * active, otherwise the button is still the power key and the system would act on it too.
 */
class EvdevSideKeys(
    private val deviceName: String = SideKeyCodes.DEVICE_NAME,
    private val scanCode: Int = SideKeyCodes.SCANCODE,
) : SideKeys {
    @Volatile override var alive = false
        private set

    @Volatile private var running = false
    @Volatile private var proc: Process? = null
    private var thread: Thread? = null
    private val main = Handler(Looper.getMainLooper())

    /** Cuts the wait between two attempts short: root was just granted, or the user asked to retry. */
    private val retryNow = Semaphore(0)

    override fun start(onEdge: (down: Boolean) -> Unit) {
        if (running) {
            if (!alive) retryNow.release()
            return
        }
        running = true
        thread = Thread({ loop(onEdge) }, "side-key-evdev").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        alive = false
        proc?.destroy()
        proc = null
        thread?.interrupt()
        thread = null
    }

    private fun loop(onEdge: (Boolean) -> Unit) {
        var backoff = 2_000L
        while (running) {
            if (!Root.present) {
                running = false
                break
            }
            val wasUp = session(onEdge)
            if (!running) break
            if (wasUp) backoff = 2_000L
            val asked = try {
                retryNow.tryAcquire(backoff, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                break
            }
            retryNow.drainPermits()
            backoff = if (asked) 2_000L else (backoff * 2).coerceAtMost(600_000L)
        }
    }

    private fun session(onEdge: (Boolean) -> Unit): Boolean {
        val devices = Root.read("cat /proc/bus/input/devices") ?: return false
        val node = EvdevNodes.findHandler(devices, deviceName) ?: run {
            Log.w(TAG, "input device $deviceName not found")
            return false
        }
        Root.run("pkill -f 'dd if=$node bs=$EVENT_SIZE'", 3_000)
        val p = Root.stream("test -c $node && echo READY && exec dd if=$node bs=$EVENT_SIZE 2>/dev/null") ?: return false
        proc = p
        var up = false
        var down = false
        try {
            val ins = BufferedInputStream(p.inputStream)
            if (readLine(ins) != "READY") return false
            up = true
            alive = true
            Log.i(TAG, "side key reader up on $node")
            val buf = ByteArray(EVENT_SIZE)
            while (running) {
                if (!readFully(ins, buf)) break
                val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                val type = bb.getShort(16).toInt() and 0xFFFF
                val code = bb.getShort(18).toInt() and 0xFFFF
                val value = bb.getInt(20)
                if (type != EV_KEY || code != scanCode) continue
                when (value) {
                    1 -> if (!down) { down = true; main.post { onEdge(true) } }
                    0 -> if (down) { down = false; main.post { onEdge(false) } }
                }
            }
        } catch (_: IOException) {
        } finally {
            alive = false
            if (down) main.post { onEdge(false) }
            runCatching { p.destroy() }
            if (proc === p) proc = null
        }
        return up
    }

    private fun readLine(ins: InputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 64) {
            val c = ins.read()
            if (c < 0) return null
            if (c == '\n'.code) return sb.toString().trim()
            sb.append(c.toChar())
        }
        return null
    }

    private fun readFully(ins: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = ins.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    companion object {
        private const val TAG = "agent0"
        const val EVENT_SIZE = 24
        const val EV_KEY = 1
    }
}

/** For tests and scripted runs: edges are pushed by hand. */
class FakeSideKeys : SideKeys {
    private var sink: ((Boolean) -> Unit)? = null

    override var alive = false
        private set

    override fun start(onEdge: (down: Boolean) -> Unit) {
        sink = onEdge
        alive = true
    }

    override fun stop() {
        sink = null
        alive = false
    }

    fun press() = sink?.invoke(true)

    fun release() = sink?.invoke(false)
}
