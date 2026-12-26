package dev.r1reborn.agent0

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.r1reborn.agent0.core.BtAudio
import dev.r1reborn.agent0.core.BtBond
import dev.r1reborn.agent0.core.BtDevice
import dev.r1reborn.agent0.core.BtPower
import dev.r1reborn.agent0.hw.BtRadio

/**
 * Debug builds only: an invented radio for the Bluetooth page, so the page can be seen and used
 * on the emulator (which has no headphones). Armed with the `bt` fault (see DebugFaultReceiver):
 *
 * - `search`: Bluetooth on, nothing paired; the search finds four named devices and one without a
 *   name, and ends after 12 s as Android's does.
 * - `paired`: "Headphones A" paired and connected, "Kitchen speaker" paired; the search ends at once.
 * - `off`: Bluetooth off; "turn on" turns it on after a moment, then as `search`.
 * - `none`: no Bluetooth at all.
 *
 * Pairing works on every found device: bonding, then bonded after 2.5 s. "Headphones A" and
 * "Headphones B" then connect by themselves; the others do not, and asking them to connect is
 * "not possible", as the hidden call is expected to be on Android 14 (the page's plain hint).
 * "Office laptop" refuses to pair. All names are invented.
 */
class FakeBtRadio(private val scene: String) : BtRadio {
    private val main = Handler(Looper.getMainLooper())
    private var listener: BtRadio.Listener? = null
    private var power = when (scene) {
        "off" -> BtPower.OFF
        "none" -> BtPower.NONE
        else -> BtPower.ON
    }
    private val known = LinkedHashMap<String, BtDevice>()
    private val bonds = HashMap<String, BtBond>()
    private val connected = HashSet<String>()
    private var discovering = false

    private val around = listOf(
        BtDevice("00:00:00:00:00:A1", "Headphones A", AUDIO_HEADPHONES, -58),
        BtDevice("00:00:00:00:00:B2", "Kitchen speaker", AUDIO_SPEAKER, -71),
        BtDevice("00:00:00:00:00:C3", "Office laptop", COMPUTER, -49),
        BtDevice("00:00:00:00:00:D4", "Headphones B with a rather long name", AUDIO_HEADPHONES, -80),
        BtDevice("00:00:00:00:00:E5", null, AUDIO_HEADPHONES, -40),
    )

    init {
        if (scene == "paired") {
            for (d in around.take(2)) {
                known[d.address] = d.copy(rssi = null)
                bonds[d.address] = BtBond.BONDED
            }
            connected += around[0].address
        }
    }

    private fun later(ms: Long, block: (BtRadio.Listener) -> Unit) {
        main.postDelayed({ listener?.let(block) }, ms)
    }

    override fun start(listener: BtRadio.Listener) {
        this.listener = listener
        later(50) { it.onAudioReady() }
        Log.i(DebugFaults.TAG, "bluetooth: invented radio, scene $scene")
    }

    override fun stop() {
        listener = null
        main.removeCallbacksAndMessages(null)
        discovering = false
    }

    override fun power(): BtPower = power

    override fun bonded(): List<BtDevice> =
        if (power != BtPower.ON) emptyList() else bonds.filterValues { it == BtBond.BONDED }.keys.mapNotNull { known[it]?.copy(rssi = null) }

    override fun bondState(address: String): BtBond = bonds[address] ?: BtBond.NONE

    override fun connectedAudio(): Set<String>? = if (power == BtPower.ON) connected.toSet() else emptySet()

    override fun startDiscovery(): Boolean {
        if (power != BtPower.ON) return false
        discovering = true
        later(100) { l ->
            l.onDiscovery(true)
            if (scene == "paired") {
                for (d in around.drop(2)) seen(l, d)
                later(300) { finish(it) }
                return@later
            }
            around.forEachIndexed { i, d -> later(400L * (i + 1)) { seen(it, d) } }
            later(12_000) { finish(it) }
        }
        return true
    }

    private fun seen(l: BtRadio.Listener, d: BtDevice) {
        if (!discovering) return
        known[d.address] = d
        l.onSeen(d, found = true)
    }

    private fun finish(l: BtRadio.Listener) {
        if (!discovering) return
        discovering = false
        l.onDiscovery(false)
    }

    override fun cancelDiscovery() {
        if (!discovering) return
        discovering = false
        later(50) { it.onDiscovery(false) }
    }

    override fun pair(address: String): Boolean {
        val d = known[address] ?: return false
        bonds[address] = BtBond.BONDING
        later(100) { it.onBond(address, BtBond.BONDING) }
        later(2_500) { l ->
            if (d.cls == COMPUTER) {
                bonds[address] = BtBond.NONE
                l.onBond(address, BtBond.NONE)
                return@later
            }
            bonds[address] = BtBond.BONDED
            l.onBond(address, BtBond.BONDED)
            if (d.name?.startsWith("Headphones") == true) {
                later(1_500) {
                    connected += address
                    it.onAudio(address, BtAudio.CONNECTING)
                    it.onAudio(address, BtAudio.CONNECTED)
                }
            }
        }
        return true
    }

    /** As the hidden call is expected to behave for an ordinary app on Android 14: not there. */
    override fun connectAudio(address: String): Boolean {
        Log.i(DebugFaults.TAG, "bluetooth: invented radio cannot ask to connect")
        return false
    }

    override fun turnOn(): Intent? {
        if (power != BtPower.OFF) return null
        power = BtPower.TURNING_ON
        later(0) { it.onPower(BtPower.TURNING_ON) }
        later(1_500) {
            power = BtPower.ON
            it.onPower(BtPower.ON)
        }
        return null
    }

    companion object {
        // BluetoothClass device classes: audio/video headphones and loudspeaker, computer laptop.
        const val AUDIO_HEADPHONES = 0x0418
        const val AUDIO_SPEAKER = 0x0414
        const val COMPUTER = 0x010C
    }
}
