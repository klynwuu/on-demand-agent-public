package dev.r1reborn.agent0.core

import dev.r1reborn.agent0.core.NetLink
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetLinkTest {
    private val good = NetLink(carrier = true, internet = true, validated = true, metered = false, wifi = true)

    @Test fun vpnWithNothingBelowIsOffline() {
        assertFalse(NetLink(carrier = false, internet = true, validated = true).online)
        assertFalse(NetLink().online)
        assertTrue(good.online)
    }

    @Test fun hotspotComingBackUnderTheVpnIsBetter() {
        assertTrue(good.betterThan(good.copy(carrier = false, wifi = false)))
        assertTrue(good.copy(metered = true).betterThan(NetLink(internet = true)))
    }

    @Test fun validationAndUnmeteredAreBetter() {
        assertTrue(good.betterThan(good.copy(validated = false)))
        assertTrue(good.betterThan(good.copy(metered = true)))
    }

    @Test fun sameOrWorseIsNot() {
        assertFalse(good.betterThan(good))
        assertFalse(good.copy(metered = true).betterThan(good))
        assertFalse(good.copy(validated = false).betterThan(good))
        assertFalse(NetLink().betterThan(good))
    }
}
