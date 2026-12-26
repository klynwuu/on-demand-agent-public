package dev.r1reborn.agent0.core

/**
 * What the app knows about its default network. On the R1 that is normally Tailscale's VPN on top
 * of Wi-Fi, and the VPN stays the default network while the Wi-Fi (or iPhone hotspot) under it
 * comes and goes. [carrier] says whether there is a real link: a VPN with nothing below is offline.
 */
data class NetLink(
    val carrier: Boolean = false,
    val internet: Boolean = false,
    val validated: Boolean = false,
    val metered: Boolean = true,
    val wifi: Boolean = false,
) {
    val online: Boolean get() = carrier && internet

    /** Something got better since [was], so uploads that are waiting out a retry delay should go now. */
    fun betterThan(was: NetLink): Boolean = online &&
        (!was.online || (was.metered && !metered) || (!was.wifi && wifi) || (!was.validated && validated))
}
