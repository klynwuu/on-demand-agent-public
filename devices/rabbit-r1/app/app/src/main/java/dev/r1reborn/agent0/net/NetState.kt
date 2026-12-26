package dev.r1reborn.agent0.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.r1reborn.agent0.core.NetLink

/**
 * Tracks the default network. [onBack] fires when the link gets better (see [NetLink.betterThan])
 * and whenever the default network is replaced by another one: after a reboot Wi-Fi is up some
 * seconds before Tailscale, and only Tailscale can reach the Mac Mini.
 */
class NetState(context: Context, private val onBack: () -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    @Volatile private var link = NetLink()
    private var current: Network? = null

    val online: Boolean get() = link.online
    val metered: Boolean get() = link.metered
    val wifi: Boolean get() = link.wifi

    fun start() {
        current = cm.activeNetwork
        link = read(current?.let { cm.getNetworkCapabilities(it) })
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            // Always followed by onCapabilitiesChanged, which has the details.
            override fun onAvailable(network: Network) = Unit

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val was = link
                val replaced = network != current
                current = network
                link = read(caps)
                if (link.online && (replaced || link.betterThan(was))) onBack()
            }

            // The default network is gone: offline until onCapabilitiesChanged brings a new one.
            override fun onLost(network: Network) {
                current = null
                link = NetLink()
            }
        })
    }

    private fun read(caps: NetworkCapabilities?): NetLink = if (caps == null) NetLink() else NetLink(
        carrier = CARRIERS.any { caps.hasTransport(it) },
        internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
        wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
    )

    private companion object {
        /** Everything but VPN. */
        val CARRIERS = intArrayOf(
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_CELLULAR,
            NetworkCapabilities.TRANSPORT_ETHERNET,
            NetworkCapabilities.TRANSPORT_BLUETOOTH,
            NetworkCapabilities.TRANSPORT_USB,
        )
    }
}

/** What the home screen shows about the Mac Mini link. */
class BridgeStatus {
    @Volatile var lastOkMs = 0L
    @Volatile var lastFailMs = 0L
    @Volatile var lastError: String? = null
    @Volatile var authFailed = false
    @Volatile var incompatible = false

    /** The Mac Mini answers again after requests that never got through. */
    @Volatile var onRecovered: (() -> Unit)? = null
    @Volatile private var unreachable = false

    fun ok(now: Long) {
        lastOkMs = now
        lastError = null
        authFailed = false
        if (unreachable) {
            unreachable = false
            onRecovered?.invoke()
        }
    }

    fun fail(now: Long, why: String) {
        lastFailMs = now
        lastError = why
    }

    /** No answer at all (unlike [fail] for an HTTP error, where waiting longer is right). */
    fun noAnswer(now: Long, why: String) {
        unreachable = true
        fail(now, why)
    }

    /** The bridge answered more recently than it failed. */
    val reachable: Boolean get() = lastOkMs > 0 && lastOkMs >= lastFailMs
}
