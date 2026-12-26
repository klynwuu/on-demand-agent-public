package dev.r1reborn.agent0.hw

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import dev.r1reborn.agent0.core.BtAudio
import dev.r1reborn.agent0.core.BtBond
import dev.r1reborn.agent0.core.BtDevice
import dev.r1reborn.agent0.core.BtPower
import dev.r1reborn.agent0.core.BtRules
import java.lang.reflect.InvocationTargetException

/**
 * What the Bluetooth page needs from the radio. Events arrive on the main thread between [start]
 * and [stop]. A debug build can put an invented radio in its place ([BtRadios.factory]).
 */
interface BtRadio {
    interface Listener {
        fun onPower(power: BtPower)
        fun onDiscovery(running: Boolean)

        /** Found by discovery ([found]), or only its name became known. */
        fun onSeen(device: BtDevice, found: Boolean)
        fun onBond(address: String, bond: BtBond)
        fun onAudio(address: String, state: BtAudio)

        /** The audio profile is ready: [connectedAudio] can be asked now. */
        fun onAudioReady()
    }

    fun start(listener: Listener)
    fun stop()
    fun power(): BtPower
    fun bonded(): List<BtDevice>
    fun bondState(address: String): BtBond

    /** Devices with audio connected; null until the profile is ready. */
    fun connectedAudio(): Set<String>?
    fun startDiscovery(): Boolean
    fun cancelDiscovery()
    fun pair(address: String): Boolean

    /** Asks for the audio connection; false if that could not even be asked. */
    fun connectAudio(address: String): Boolean

    /** Starts turning the radio on; returns the system dialog to show for it, if one is needed. */
    fun turnOn(): Intent?
}

object BtRadios {
    /** Makes the page's radio. A debug build may replace it (see BuildHooks). */
    @Volatile var factory: (Context) -> BtRadio = { AndroidBtRadio(it.applicationContext) }
}

/**
 * The real radio. Every call needs BLUETOOTH_CONNECT or BLUETOOTH_SCAN, which the page checks
 * before it calls anything; a SecurityException (taken away meanwhile) counts as "did not work".
 * Device names and addresses are never logged.
 */
@SuppressLint("MissingPermission")
class AndroidBtRadio(private val context: Context) : BtRadio {
    private val adapter: BluetoothAdapter? = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var listener: BtRadio.Listener? = null
    private var a2dp: BluetoothA2dp? = null

    private val profiles = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile != BluetoothProfile.A2DP) return
            if (listener == null) {
                adapter?.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                return
            }
            a2dp = proxy as BluetoothA2dp
            listener?.onAudioReady()
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.A2DP) a2dp = null
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val l = listener ?: return
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED ->
                    l.onPower(power(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF)))
                BluetoothAdapter.ACTION_DISCOVERY_STARTED -> l.onDiscovery(true)
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> l.onDiscovery(false)
                BluetoothDevice.ACTION_FOUND -> {
                    val d = intent.device() ?: return
                    val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE).toInt().takeIf { it != Short.MIN_VALUE.toInt() }
                    val cls = intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS, BluetoothClass::class.java)
                    l.onSeen(describe(d, intent.getStringExtra(BluetoothDevice.EXTRA_NAME), cls, rssi), found = true)
                }
                BluetoothDevice.ACTION_NAME_CHANGED -> {
                    val d = intent.device() ?: return
                    l.onSeen(describe(d, intent.getStringExtra(BluetoothDevice.EXTRA_NAME)), found = false)
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val d = intent.device() ?: return
                    l.onBond(d.address, bond(intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)))
                }
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    val d = intent.device() ?: return
                    l.onAudio(d.address, audio(intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)))
                }
            }
        }
    }

    private fun Intent.device(): BluetoothDevice? = getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)

    private fun describe(d: BluetoothDevice, name: String? = null, cls: BluetoothClass? = null, rssi: Int? = null): BtDevice {
        val n = name ?: safe(null) { d.name }
        val c = cls ?: safe(null) { d.bluetoothClass }
        return BtDevice(d.address, n, c?.deviceClass ?: BtRules.CLASS_UNKNOWN, rssi)
    }

    override fun start(listener: BtRadio.Listener) {
        if (this.listener != null) return
        this.listener = listener
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        }
        // Sent by the Bluetooth service, not by the system server, and protected: a receiver that is
        // not exported would not get them.
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        safe(Unit) { adapter?.getProfileProxy(context, profiles, BluetoothProfile.A2DP) }
    }

    override fun stop() {
        if (listener == null) return
        listener = null
        context.unregisterReceiver(receiver)
        a2dp?.let { safe(Unit) { adapter?.closeProfileProxy(BluetoothProfile.A2DP, it) } }
        a2dp = null
    }

    override fun power(): BtPower = if (adapter == null) BtPower.NONE else power(adapter.state)

    private fun power(state: Int): BtPower = when (state) {
        BluetoothAdapter.STATE_ON -> BtPower.ON
        BluetoothAdapter.STATE_TURNING_ON -> BtPower.TURNING_ON
        else -> BtPower.OFF
    }

    private fun bond(state: Int): BtBond = when (state) {
        BluetoothDevice.BOND_BONDED -> BtBond.BONDED
        BluetoothDevice.BOND_BONDING -> BtBond.BONDING
        else -> BtBond.NONE
    }

    private fun audio(state: Int): BtAudio = when (state) {
        BluetoothProfile.STATE_CONNECTED -> BtAudio.CONNECTED
        BluetoothProfile.STATE_CONNECTING -> BtAudio.CONNECTING
        BluetoothProfile.STATE_DISCONNECTING -> BtAudio.DISCONNECTING
        else -> BtAudio.DISCONNECTED
    }

    override fun bonded(): List<BtDevice> = safe(emptyList()) { adapter?.bondedDevices.orEmpty().map { describe(it) } }

    override fun bondState(address: String): BtBond = safe(BtBond.NONE) { bond(remote(address)?.bondState ?: BluetoothDevice.BOND_NONE) }

    override fun connectedAudio(): Set<String>? = a2dp?.let { p -> safe(null) { p.connectedDevices.map { it.address }.toSet() } }

    override fun startDiscovery(): Boolean = safe(false) { adapter?.startDiscovery() == true }

    override fun cancelDiscovery() {
        safe(Unit) { if (adapter?.isDiscovering == true) adapter.cancelDiscovery() }
    }

    override fun pair(address: String): Boolean {
        val ok = safe(false) { remote(address)?.createBond() == true }
        Log.i(TAG, "bluetooth: pairing ${if (ok) "started" else "did not start"}")
        return ok
    }

    /**
     * BluetoothA2dp.connect(BluetoothDevice) is hidden (a system API). It is called by reflection
     * and may not be there or not be allowed for an ordinary app: anything it throws (no such
     * method, SecurityException, ...) is caught and logged, and the page shows a plain hint.
     */
    override fun connectAudio(address: String): Boolean {
        val proxy = a2dp
        val device = remote(address)
        if (proxy == null || device == null) {
            Log.i(TAG, "bluetooth: audio profile not ready, cannot ask to connect")
            return false
        }
        return try {
            val m = BluetoothA2dp::class.java.getMethod("connect", BluetoothDevice::class.java)
            val ok = m.invoke(proxy, device) == true
            Log.i(TAG, "bluetooth: asked to connect audio: ${if (ok) "accepted" else "refused"}")
            ok
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            Log.w(TAG, "bluetooth: cannot ask to connect audio (${cause.javaClass.simpleName})")
            false
        }
    }

    override fun turnOn(): Intent? = if (adapter == null) null else Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)

    private fun remote(address: String): BluetoothDevice? = safe(null) { adapter?.getRemoteDevice(address) }

    private inline fun <T> safe(fallback: T, block: () -> T): T = try {
        block()
    } catch (e: SecurityException) {
        Log.w(TAG, "bluetooth: permission missing")
        fallback
    } catch (e: IllegalArgumentException) {
        fallback
    }

    private companion object {
        const val TAG = "agent0"
    }
}
