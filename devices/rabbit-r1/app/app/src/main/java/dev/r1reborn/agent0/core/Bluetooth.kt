package dev.r1reborn.agent0.core

/*
 * The Bluetooth page (spec 0.4.0 section 5): pairing and connecting headphones or a speaker on our
 * own page, because Android's settings page cannot be used on the R1's small screen. The decisions
 * only; the radio is hw.BtRadio and the page ui.BluetoothActivity. Times are one monotonic clock in
 * milliseconds (the page uses uptimeMillis, so a deadline can be posted as it is).
 */

/** A device as the radio reports it. [cls] is BluetoothClass.getDeviceClass(); [rssi] in dBm, null if unknown. */
data class BtDevice(val address: String, val name: String?, val cls: Int = BtRules.CLASS_UNKNOWN, val rssi: Int? = null)

/** The adapter: none at all, off (or turning off), turning on, on. */
enum class BtPower { NONE, OFF, TURNING_ON, ON }

/** BluetoothDevice.BOND_* */
enum class BtBond { NONE, BONDING, BONDED }

/** The A2DP (audio) connection of one device: BluetoothProfile.STATE_*. */
enum class BtAudio { DISCONNECTED, CONNECTING, CONNECTED, DISCONNECTING }

/** BLUETOOTH_SCAN and BLUETOOTH_CONNECT together ("nearby devices"). */
enum class BtPerm {
    /** Not granted and not asked yet on this page. */
    UNKNOWN,

    /** The system dialog is up. */
    ASKING,
    GRANTED,

    /** Refused; the dialog can be shown again. */
    REFUSED,

    /** Refused, and the system does not show the dialog any more: granted another way. */
    BLOCKED,
}

object BtRules {
    /** BluetoothClass.Device.Major: the bits of the major class, and audio/video. */
    const val MAJOR_MASK = 0x1F00
    const val MAJOR_AUDIO_VIDEO = 0x0400
    const val CLASS_UNKNOWN = 0x1F00

    /** After pairing, this long for the headset to connect back by itself before we ask. */
    const val AUTO_CONNECT_WAIT_MS = 6_000L

    /** After asking for the audio connection, this long before the page gives the plain hint. */
    const val CONNECT_WAIT_MS = 10_000L

    fun audio(cls: Int): Boolean = cls and MAJOR_MASK == MAJOR_AUDIO_VIDEO

    /** The name to show, or null: a device without a name is not shown. */
    fun shownName(name: String?): String? = name?.trim()?.takeIf { it.isNotEmpty() }

    /** The system dialog answered: [canAskAgain] is shouldShowRequestPermissionRationale after it. */
    fun afterAnswer(granted: Boolean, canAskAgain: Boolean): BtPerm = when {
        granted -> BtPerm.GRANTED
        canAskAgain -> BtPerm.REFUSED
        else -> BtPerm.BLOCKED
    }
}

/**
 * The page's state, fed with what the radio reports, and what it shows ([view]). Every event is
 * a method; those that need the radio to do something return it. Not thread-safe: main thread.
 */
class BtPage {
    /** What fills the page. */
    enum class Screen {
        /** No Bluetooth on this device. */
        ABSENT,

        /** Permission refused: one line and a key. */
        PERMISSION,

        /** Waiting for the permission dialog: the hint, nothing else. */
        WAITING,

        /** Bluetooth off: one line and "turn on". */
        OFF,
        TURNING_ON,
        READY,
    }

    /** The status line under the hint. */
    enum class Status { IDLE, SEARCHING, DONE, FAILED }

    /** A device row's word on the right. */
    enum class State { CONNECTED, CONNECTING, PAIRED, PAIRING }

    /** A device row's sentence under its name, after something went wrong. */
    enum class Note { PAIR_FAILED, NOT_CONNECTED }

    /** A row's lamp: grey (found), dark (paired), orange (connected). */
    enum class Light { OFF, MARKED, LIT }

    /** What a tap on a row asks of the radio (discovery is cancelled first for both). */
    enum class Tap { NOTHING, PAIR, CONNECT }

    /** What the permission key does. */
    enum class PermKey { ASK, ELSEWHERE }

    data class Row(val address: String, val name: String, val paired: Boolean, val light: Light, val state: State?, val note: Note?)

    data class View(
        val screen: Screen,
        val status: Status,
        val searchEnabled: Boolean,
        val rows: List<Row>,
        val nothingFound: Boolean,
    )

    private enum class Step {
        /** createBond asked (or the stack started bonding). */
        PAIRING,

        /** Bonded; waiting for the headset to connect back by itself. */
        WAITING,

        /** The audio connection was asked for. */
        CONNECTING,

        /** Pairing ended without a bond. */
        PAIR_FAILED,

        /** Paired but not connected after asking (or asking was not possible). */
        NOT_CONNECTED,
    }

    private class Attempt(val step: Step, val until: Long = 0L) {
        val running: Boolean get() = step == Step.PAIRING || step == Step.WAITING || step == Step.CONNECTING
    }

    private class Dev(val address: String) {
        var name: String? = null
        var cls = BtRules.CLASS_UNKNOWN
        var rssi: Int? = null
        var bonded = false
        var found = false

        fun take(d: BtDevice) {
            if (d.name != null) name = d.name
            if (d.cls != BtRules.CLASS_UNKNOWN) cls = d.cls
            if (d.rssi != null) rssi = d.rssi
        }
    }

    private enum class Scan { IDLE, RUNNING, DONE, FAILED }

    var perm = BtPerm.UNKNOWN
        private set
    var power = BtPower.OFF
        private set
    private var scan = Scan.IDLE
    private var askedOnce = false
    private val devs = LinkedHashMap<String, Dev>()
    private val audio = HashMap<String, BtAudio>()
    private val attempts = HashMap<String, Attempt>()

    private fun dev(address: String): Dev = devs.getOrPut(address) { Dev(address) }

    // ---------- permission ----------

    /** The permission as checkSelfPermission sees it now (on open and on every resume). */
    fun permission(granted: Boolean) {
        perm = when {
            granted -> BtPerm.GRANTED
            perm == BtPerm.GRANTED -> BtPerm.UNKNOWN // taken away while away from the page
            else -> perm
        }
    }

    /** Ask when the page opens: once, and only if it is not granted. */
    fun shouldAsk(): Boolean = perm == BtPerm.UNKNOWN && !askedOnce

    fun asking() {
        askedOnce = true
        perm = BtPerm.ASKING
    }

    fun answered(granted: Boolean, canAskAgain: Boolean) {
        perm = BtRules.afterAnswer(granted, canAskAgain)
    }

    fun permKey(): PermKey = if (perm == BtPerm.BLOCKED) PermKey.ELSEWHERE else PermKey.ASK

    // ---------- radio ----------

    fun power(p: BtPower) {
        if (p == power) return
        power = p
        if (p != BtPower.ON) {
            // Off (or gone): nothing found stays, nothing is under way; on again, it searches again.
            scan = Scan.IDLE
            devs.values.forEach { it.found = false }
            audio.clear()
            attempts.clear()
        }
    }

    /** The paired devices as the radio lists them now. Returns deadlines to schedule (a pairing that finished while away). */
    fun bondedList(list: List<BtDevice>, now: Long): List<Long> {
        val out = ArrayList<Long>()
        val listed = list.map { it.address }.toSet()
        for (d in list) {
            val e = dev(d.address)
            e.take(d)
            if (!e.bonded) bond(d.address, BtBond.BONDED, now)?.let(out::add)
        }
        for (e in devs.values.toList()) if (e.bonded && e.address !in listed) bond(e.address, BtBond.NONE, now)
        return out
    }

    /** The devices the A2DP profile reports connected now. */
    fun audioList(connected: Set<String>) {
        for (a in audio.filterValues { it == BtAudio.CONNECTED }.keys) if (a !in connected) audio.remove(a)
        for (a in connected) audio(a, BtAudio.CONNECTED)
    }

    // ---------- search ----------

    private fun busy(): Boolean = attempts.values.any { it.running }

    /** Start a search now: permission there, radio on, none yet on this visit, nothing being paired or connected. */
    fun wantsScan(): Boolean = perm == BtPerm.GRANTED && power == BtPower.ON && scan == Scan.IDLE && !busy()

    /** startDiscovery() was called; [ok] is what it returned. */
    fun scanStarted(ok: Boolean) {
        scan = if (ok) Scan.RUNNING else Scan.FAILED
    }

    /** ACTION_DISCOVERY_STARTED / ACTION_DISCOVERY_FINISHED. */
    fun discovery(running: Boolean) {
        if (running) scan = Scan.RUNNING
        else if (scan == Scan.RUNNING) scan = Scan.DONE
    }

    /** The page goes to the background: true if a search runs and must be cancelled; it runs again on return. */
    fun paused(): Boolean {
        if (scan != Scan.RUNNING) return false
        scan = Scan.IDLE
        return true
    }

    /** "Search again": what was found and what went wrong is forgotten; paired devices and anything under way stay. */
    fun searchAgain(): Boolean {
        if (perm != BtPerm.GRANTED || power != BtPower.ON || scan == Scan.RUNNING || busy()) return false
        attempts.clear()
        devs.values.forEach { it.found = false }
        scan = Scan.IDLE
        return true
    }

    /** ACTION_FOUND, or a name that came later (ACTION_NAME_CHANGED). */
    fun seen(d: BtDevice, found: Boolean = true) {
        val e = dev(d.address)
        e.take(d)
        if (found) e.found = true
    }

    // ---------- pairing and connecting ----------

    /** A tap on a row. PAIR and CONNECT: cancel discovery, then ask the radio and report with [pairTried] / [connectTried]. */
    fun tap(address: String, now: Long): Tap {
        if (screen() != Screen.READY) return Tap.NOTHING
        val d = devs[address] ?: return Tap.NOTHING
        if (audio[address] == BtAudio.CONNECTED || busy()) return Tap.NOTHING
        if (scan == Scan.RUNNING) scan = Scan.DONE
        return if (d.bonded) {
            attempts[address] = Attempt(Step.CONNECTING, now + BtRules.CONNECT_WAIT_MS)
            Tap.CONNECT
        } else {
            attempts[address] = Attempt(Step.PAIRING)
            Tap.PAIR
        }
    }

    /** createBond() returned [ok]; false means it never started. */
    fun pairTried(address: String, ok: Boolean) {
        if (!ok && attempts[address]?.step == Step.PAIRING) attempts[address] = Attempt(Step.PAIR_FAILED)
    }

    /**
     * Asking for the audio connection [started] (the hidden call ran and said yes) or not (it is not
     * there, was refused, or said no). Returns the deadline to schedule, or null.
     */
    fun connectTried(address: String, started: Boolean, now: Long): Long? {
        val a = attempts[address] ?: return null // connected meanwhile
        if (a.step != Step.CONNECTING && a.step != Step.WAITING) return null
        if (!started) {
            attempts[address] = Attempt(Step.NOT_CONNECTED)
            return null
        }
        val until = now + BtRules.CONNECT_WAIT_MS
        attempts[address] = Attempt(Step.CONNECTING, until)
        return until
    }

    /** ACTION_BOND_STATE_CHANGED. Returns a deadline to schedule (waiting for the headset to connect back), or null. */
    fun bond(address: String, state: BtBond, now: Long): Long? {
        val d = dev(address)
        val a = attempts[address]
        when (state) {
            BtBond.BONDING -> {
                d.bonded = false
                if (a?.step != Step.PAIRING) attempts[address] = Attempt(Step.PAIRING)
            }
            BtBond.BONDED -> {
                d.bonded = true
                if (audio[address] == BtAudio.CONNECTED) {
                    attempts.remove(address)
                } else if (a?.step == Step.PAIRING) {
                    val until = now + BtRules.AUTO_CONNECT_WAIT_MS
                    attempts[address] = Attempt(Step.WAITING, until)
                    return until
                } else if (a?.step == Step.PAIR_FAILED) {
                    attempts.remove(address)
                }
            }
            BtBond.NONE -> {
                d.bonded = false
                audio.remove(address)
                if (a?.step == Step.PAIRING) attempts[address] = Attempt(Step.PAIR_FAILED)
                else if (a != null && a.step != Step.PAIR_FAILED) attempts.remove(address)
            }
        }
        return null
    }

    /** BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED. */
    fun audio(address: String, state: BtAudio) {
        when (state) {
            BtAudio.CONNECTED -> {
                audio[address] = BtAudio.CONNECTED
                dev(address).bonded = true
                attempts.remove(address)
            }
            BtAudio.CONNECTING -> audio[address] = BtAudio.CONNECTING
            BtAudio.DISCONNECTED, BtAudio.DISCONNECTING -> {
                val was = audio.remove(address)
                // Our own request was tried and given up by the stack: say so now, not at the deadline.
                if (state == BtAudio.DISCONNECTED && was == BtAudio.CONNECTING && attempts[address]?.step == Step.CONNECTING) {
                    attempts[address] = Attempt(Step.NOT_CONNECTED)
                }
            }
        }
    }

    /**
     * A scheduled deadline came. CONNECT: the headset did not connect back by itself; ask for it
     * now and report with [connectTried].
     */
    fun timeout(address: String, now: Long): Tap {
        val a = attempts[address] ?: return Tap.NOTHING
        if (!a.running || a.until > now) return Tap.NOTHING
        return when (a.step) {
            Step.WAITING -> {
                attempts[address] = Attempt(Step.CONNECTING, now + BtRules.CONNECT_WAIT_MS)
                Tap.CONNECT
            }
            Step.CONNECTING -> {
                attempts[address] = Attempt(Step.NOT_CONNECTED)
                Tap.NOTHING
            }
            else -> Tap.NOTHING
        }
    }

    /** Devices whose pairing is under way (to ask the radio again after the page was away). */
    fun pairing(): List<String> = attempts.filterValues { it.step == Step.PAIRING }.keys.toList()

    /** Deadlines still to come, by device (to schedule again after the page was away). */
    fun deadlines(): Map<String, Long> = attempts.filterValues { it.running && it.until > 0 }.mapValues { it.value.until }

    // ---------- what is shown ----------

    fun screen(): Screen = when {
        power == BtPower.NONE -> Screen.ABSENT
        perm == BtPerm.REFUSED || perm == BtPerm.BLOCKED -> Screen.PERMISSION
        perm != BtPerm.GRANTED -> Screen.WAITING
        power == BtPower.OFF -> Screen.OFF
        power == BtPower.TURNING_ON -> Screen.TURNING_ON
        else -> Screen.READY
    }

    fun view(): View {
        val screen = screen()
        val ready = screen == Screen.READY
        val rows = if (ready) rows() else emptyList()
        val status = if (!ready) Status.IDLE else when (scan) {
            Scan.IDLE -> Status.IDLE
            Scan.RUNNING -> Status.SEARCHING
            Scan.DONE -> Status.DONE
            Scan.FAILED -> Status.FAILED
        }
        return View(
            screen = screen,
            status = status,
            searchEnabled = ready && scan != Scan.RUNNING && !busy(),
            rows = rows,
            nothingFound = ready && rows.isEmpty() && (scan == Scan.DONE || scan == Scan.FAILED),
        )
    }

    private fun rows(): List<Row> {
        val shown = devs.values.filter { (it.bonded || it.found) && BtRules.shownName(it.name) != null }
        val order = compareBy<Dev>({ if (audio[it.address] == BtAudio.CONNECTED) 0 else 1 }, { if (BtRules.audio(it.cls)) 0 else 1 })
            .thenByDescending { it.rssi ?: Int.MIN_VALUE }
            .thenBy { BtRules.shownName(it.name)!!.lowercase() }
            .thenBy { it.address }
        val paired = shown.filter { it.bonded }.sortedWith(order)
        val found = shown.filter { !it.bonded }.sortedWith(order)
        return (paired + found).map(::row)
    }

    private fun row(d: Dev): Row {
        val a = attempts[d.address]
        val au = audio[d.address]
        val name = BtRules.shownName(d.name)!!
        return when {
            au == BtAudio.CONNECTED -> Row(d.address, name, true, Light.LIT, State.CONNECTED, null)
            a?.step == Step.PAIRING -> Row(d.address, name, d.bonded, Light.OFF, State.PAIRING, null)
            a?.step == Step.WAITING || a?.step == Step.CONNECTING || (d.bonded && au == BtAudio.CONNECTING) ->
                Row(d.address, name, true, Light.MARKED, State.CONNECTING, null)
            d.bonded -> Row(d.address, name, true, Light.MARKED, State.PAIRED, if (a?.step == Step.NOT_CONNECTED) Note.NOT_CONNECTED else null)
            else -> Row(d.address, name, false, Light.OFF, null, if (a?.step == Step.PAIR_FAILED) Note.PAIR_FAILED else null)
        }
    }
}
