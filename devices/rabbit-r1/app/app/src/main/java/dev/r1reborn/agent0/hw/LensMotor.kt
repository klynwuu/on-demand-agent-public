package dev.r1reborn.agent0.hw

import android.util.Log
import dev.r1reborn.agent0.core.LensRule
import java.io.File

/** Where the camera arm points. */
enum class Lens(val degrees: Int, val wire: String?) {
    /** 0: toward the user; the image comes out rotated by 180 degrees. */
    SELF(0, "self"),

    /** 90: parked, lens hidden. */
    PARKED(90, null),

    /** 180: away from the user. */
    OUT(180, "out"),
}

/** The motorised camera arm. Blocking: call off the main thread. */
interface LensMotor {
    val available: Boolean
    val position: Lens

    /** No arm here (emulator): moves are only pretended. */
    val simulated: Boolean get() = false

    /** Moves the arm and waits until it should have arrived. Returns false if the move failed. */
    fun moveTo(lens: Lens): Boolean

    /** After boot the driver can be out of step with the arm: cycle 0, 90, 180, then park. */
    fun resync(): Boolean
}

/**
 * The ms35774 stepper driver's sysfs node. The node belongs to `system` and SELinux keeps apps
 * out, so every write goes through `su`.
 */
class SysfsLensMotor(private val settleMs: Long = 900) : LensMotor {
    @Volatile override var position: Lens = Lens.PARKED
        private set

    @Volatile private var found = false
    @Volatile private var probedAt = 0L

    /** Whether the node is there and root can reach it. Blocking; re-checked at most every 30 s. */
    override val available: Boolean
        get() {
            if (found) return true
            if (!Root.present) return false
            val now = android.os.SystemClock.elapsedRealtime()
            if (probedAt != 0L && now - probedAt < 30_000) return false
            probedAt = now
            found = NODE_FILE.exists() || Root.run("test -e $NODE", 8_000) == 0
            return found
        }

    override fun moveTo(lens: Lens): Boolean {
        if (!available) return false
        val ok = Root.run("echo ${lens.degrees} > $NODE", 4_000) == 0
        if (ok) {
            if (position != lens) sleep(settleMs)
            position = lens
        } else Log.w("agent0", "lens move to ${lens.degrees} failed")
        return ok
    }

    override fun resync(): Boolean {
        if (!available) return false
        val ok = Root.run("for v in 0 90 180 90; do echo \$v > $NODE; sleep 1; done", 12_000) == 0
        position = Lens.PARKED
        return ok
    }

    private fun sleep(ms: Long) = try {
        Thread.sleep(ms)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }

    companion object {
        const val NODE = "/sys/devices/platform/step_motor_ms35774/orientation"
        val NODE_FILE = File(NODE)
    }
}

/** No arm (emulator): remembers the position and pretends to move. */
class FakeLensMotor(private val settleMs: Long = 150) : LensMotor {
    @Volatile override var position: Lens = Lens.PARKED
        private set

    val moves = mutableListOf<Lens>()

    override val available = true

    override val simulated = true

    override fun moveTo(lens: Lens): Boolean {
        synchronized(moves) { moves += lens }
        if (position != lens && settleMs > 0) Thread.sleep(settleMs)
        position = lens
        return true
    }

    override fun resync(): Boolean {
        listOf(Lens.SELF, Lens.PARKED, Lens.OUT, Lens.PARKED).forEach { moveTo(it) }
        return true
    }
}

/**
 * The real arm when root and the driver are there. The fake one only when this is not an R1 at all
 * ([isR1] false, the emulator). On an R1 whose arm cannot be reached (root denied, driver missing)
 * there is no arm to use: every move fails and says so, instead of pretending and letting the
 * camera shoot the inside of the case.
 */
class AutoLensMotor(
    private val real: SysfsLensMotor,
    private val fake: FakeLensMotor,
    private val isR1: () -> Boolean,
) : LensMotor {
    /** Which arm moves go to. Blocking (may ask root). */
    val kind: LensRule.Motor get() = LensRule.motor(isR1(), real.available)

    private fun pick(): LensMotor? = when (kind) {
        LensRule.Motor.REAL -> real
        LensRule.Motor.FAKE -> fake
        LensRule.Motor.NONE -> null
    }

    /** True when moves reach real hardware. Blocking. */
    val isReal: Boolean get() = kind == LensRule.Motor.REAL

    override val available: Boolean get() = kind != LensRule.Motor.NONE

    override val simulated: Boolean get() = kind == LensRule.Motor.FAKE

    override val position: Lens get() = pick()?.position ?: Lens.PARKED

    override fun moveTo(lens: Lens): Boolean {
        val m = pick()
        if (m == null) {
            Log.w("agent0", "lens: this R1's arm cannot be reached (root access?), move to $lens refused")
            return false
        }
        return m.moveTo(lens)
    }

    override fun resync(): Boolean = pick()?.resync() ?: false
}
