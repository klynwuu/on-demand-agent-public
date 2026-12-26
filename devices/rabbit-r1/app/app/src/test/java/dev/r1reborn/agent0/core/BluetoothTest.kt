package dev.r1reborn.agent0.core

import dev.r1reborn.agent0.core.BtPage.Light
import dev.r1reborn.agent0.core.BtPage.Note
import dev.r1reborn.agent0.core.BtPage.Screen
import dev.r1reborn.agent0.core.BtPage.State
import dev.r1reborn.agent0.core.BtPage.Status
import dev.r1reborn.agent0.core.BtPage.Tap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Bluetooth page (0.4.0): which rows, in what order, the status line, and what taps and events do. */
class BluetoothTest {
    private val headphones = 0x240418 // audio/video, headphones (major and minor bits, as getDeviceClass() gives them)
    private val speaker = 0x240414
    private val phone = 0x5A020C
    private val laptop = 0x010C

    /** Permission there, radio on, search running: where every scenario starts. */
    private fun ready(): BtPage = BtPage().apply {
        permission(true)
        power(BtPower.ON)
        assertTrue(wantsScan())
        scanStarted(true)
    }

    private fun BtPage.row(address: String): BtPage.Row = view().rows.single { it.address == address }

    private fun BtPage.names(): List<String> = view().rows.map { it.name }

    // ---------- rows ----------

    @Test
    fun audioClassIsTheMajorClass() {
        assertTrue(BtRules.audio(headphones))
        assertTrue(BtRules.audio(speaker))
        assertTrue(BtRules.audio(0x0400))
        assertFalse(BtRules.audio(phone))
        assertFalse(BtRules.audio(laptop))
        assertFalse(BtRules.audio(BtRules.CLASS_UNKNOWN))
    }

    @Test
    fun pairedFirstThenFoundAudioFirstEachByStrongestSignal() {
        val p = ready()
        p.bondedList(listOf(BtDevice("K", "Keyboard", 0x0540), BtDevice("S", "Kitchen speaker", speaker)), 0)
        p.audioList(setOf("S"))
        p.seen(BtDevice("L", "Office laptop", laptop, -40))
        p.seen(BtDevice("A", "Headphones A", headphones, -70))
        p.seen(BtDevice("B", "Headphones B", headphones, -50))
        p.seen(BtDevice("N", null, headphones, -30))
        p.seen(BtDevice("W", "   ", headphones, -35))
        p.seen(BtDevice("U", "Unknown signal", headphones, null))
        // The paired speaker is found as well: it stays in the paired part, once.
        p.seen(BtDevice("S", "Kitchen speaker", speaker, -45))
        assertEquals(
            listOf("Kitchen speaker", "Keyboard", "Headphones B", "Headphones A", "Unknown signal", "Office laptop"),
            p.names(),
        )
        assertEquals(listOf(true, true, false, false, false, false), p.view().rows.map { it.paired })
        assertEquals(BtPage.Row("S", "Kitchen speaker", true, Light.LIT, State.CONNECTED, null), p.row("S"))
        assertEquals(BtPage.Row("K", "Keyboard", true, Light.MARKED, State.PAIRED, null), p.row("K"))
        assertEquals(BtPage.Row("A", "Headphones A", false, Light.OFF, null, null), p.row("A"))
    }

    @Test
    fun theConnectedOneLeadsThePairedPart() {
        val p = ready()
        p.bondedList(listOf(BtDevice("O", "Old speaker", speaker), BtDevice("H", "Headphones A", headphones)), 0)
        assertEquals(listOf("Headphones A", "Old speaker"), p.names()) // both audio, no signal: by name
        p.audio("O", BtAudio.CONNECTED)
        assertEquals(listOf("Old speaker", "Headphones A"), p.names())
        p.audio("O", BtAudio.DISCONNECTED)
        assertEquals(State.PAIRED, p.row("O").state)
        assertEquals(Light.MARKED, p.row("O").light)
    }

    @Test
    fun aNameThatComesLaterShowsTheDeviceAndNamesAreTrimmed() {
        val p = ready()
        p.seen(BtDevice("A", null, headphones, -60))
        assertTrue(p.view().rows.isEmpty())
        p.seen(BtDevice("A", "  Headphones A  "), found = false)
        assertEquals(listOf("Headphones A"), p.names())
        // A later report without name, class or signal keeps what was known.
        p.seen(BtDevice("A", null, BtRules.CLASS_UNKNOWN, null))
        assertEquals(listOf("Headphones A"), p.names())
        // A name alone does not make a device "found".
        p.seen(BtDevice("Z", "Not around"), found = false)
        assertEquals(listOf("Headphones A"), p.names())
    }

    // ---------- status line and search ----------

    @Test
    fun theSearchRunsOnceWhenThePageOpens() {
        val p = BtPage()
        assertEquals(Screen.WAITING, p.view().screen)
        assertEquals(Status.IDLE, p.view().status)
        assertFalse(p.wantsScan())
        p.permission(true)
        p.power(BtPower.ON)
        assertTrue(p.wantsScan())
        p.scanStarted(true)
        assertFalse(p.wantsScan())
        assertEquals(Status.SEARCHING, p.view().status)
        assertFalse("no second search while one runs", p.view().searchEnabled)
        p.discovery(true) // the broadcast confirms it
        p.discovery(false)
        assertEquals(Status.DONE, p.view().status)
        assertTrue(p.view().searchEnabled)
        assertTrue("found nothing", p.view().nothingFound)
        assertFalse("not again on its own", p.wantsScan())
    }

    @Test
    fun aSearchThatCannotStartSaysSoAndCanBeTriedAgain() {
        val p = BtPage()
        p.permission(true)
        p.power(BtPower.ON)
        p.scanStarted(false)
        assertEquals(Status.FAILED, p.view().status)
        assertTrue(p.view().searchEnabled)
        assertTrue(p.searchAgain())
        assertTrue(p.wantsScan())
    }

    @Test
    fun leavingThePageCancelsTheSearchAndItRunsAgainOnReturn() {
        val p = ready()
        assertTrue(p.paused())
        p.discovery(false) // the cancel's broadcast
        assertTrue(p.wantsScan())
        p.scanStarted(true)
        p.discovery(false)
        assertFalse("ended by itself: nothing to cancel", p.paused())
        assertFalse(p.wantsScan())
    }

    @Test
    fun searchAgainForgetsWhatWasFoundAndWhatWentWrongButNotThePaired() {
        val p = ready()
        p.bondedList(listOf(BtDevice("P", "Paired speaker", speaker)), 0)
        p.seen(BtDevice("A", "Headphones A", headphones, -60))
        p.seen(BtDevice("B", "Headphones B", headphones, -60))
        assertFalse("still searching", p.searchAgain())
        p.discovery(false)
        assertEquals(Tap.PAIR, p.tap("B", 0))
        p.pairTried("B", false)
        assertEquals(Note.PAIR_FAILED, p.row("B").note)
        assertTrue(p.searchAgain())
        assertEquals(listOf("Paired speaker"), p.names())
        assertTrue(p.wantsScan())
        p.scanStarted(true)
        p.seen(BtDevice("B", "Headphones B", headphones, -55))
        assertNull("the old failure is gone", p.row("B").note)
    }

    // ---------- pairing ----------

    @Test
    fun aTapPairsThenWaitsForTheHeadsetToConnectByItself() {
        val p = ready()
        p.seen(BtDevice("A", "Headphones A", headphones, -60))
        p.seen(BtDevice("B", "Headphones B", headphones, -70))
        assertEquals(Tap.PAIR, p.tap("A", 1_000))
        assertEquals("the search is cancelled before pairing", Status.DONE, p.view().status)
        assertEquals(State.PAIRING, p.row("A").state)
        assertEquals(Light.OFF, p.row("A").light)
        assertFalse(p.view().searchEnabled)
        assertEquals("one at a time", Tap.NOTHING, p.tap("B", 1_100))
        assertEquals(Tap.NOTHING, p.tap("A", 1_200))
        p.pairTried("A", true)
        assertNull(p.bond("A", BtBond.BONDING, 1_300))
        assertEquals(State.PAIRING, p.row("A").state)

        assertEquals(1_500 + BtRules.AUTO_CONNECT_WAIT_MS, p.bond("A", BtBond.BONDED, 1_500))
        assertEquals(BtPage.Row("A", "Headphones A", true, Light.MARKED, State.CONNECTING, null), p.row("A"))
        assertEquals(mapOf("A" to 1_500 + BtRules.AUTO_CONNECT_WAIT_MS), p.deadlines())
        assertEquals("paired part now", listOf("Headphones A", "Headphones B"), p.names())

        p.audio("A", BtAudio.CONNECTING)
        p.audio("A", BtAudio.CONNECTED)
        assertEquals(BtPage.Row("A", "Headphones A", true, Light.LIT, State.CONNECTED, null), p.row("A"))
        assertTrue(p.deadlines().isEmpty())
        assertEquals("the timer that was set does nothing now", Tap.NOTHING, p.timeout("A", 1_500 + BtRules.AUTO_CONNECT_WAIT_MS))
        assertEquals("tapping the connected one does nothing", Tap.NOTHING, p.tap("A", 9_000))
        assertTrue(p.view().searchEnabled)
        assertFalse("no new search on its own", p.wantsScan())
    }

    @Test
    fun noConnectionByItselfThenAskingIsNotPossibleGivesThePlainHint() {
        val p = ready()
        p.seen(BtDevice("S", "Kitchen speaker", speaker, -60))
        p.tap("S", 0)
        p.pairTried("S", true)
        val until = p.bond("S", BtBond.BONDED, 100)!!
        assertEquals("early", Tap.NOTHING, p.timeout("S", until - 1))
        assertEquals(Tap.CONNECT, p.timeout("S", until))
        assertEquals(State.CONNECTING, p.row("S").state)
        assertNull("the hidden call failed", p.connectTried("S", false, until))
        assertEquals(BtPage.Row("S", "Kitchen speaker", true, Light.MARKED, State.PAIRED, Note.NOT_CONNECTED), p.row("S"))
        assertTrue(p.deadlines().isEmpty())
        // Connecting later by itself (out of the case again) clears the hint.
        p.audio("S", BtAudio.CONNECTED)
        assertEquals(BtPage.Row("S", "Kitchen speaker", true, Light.LIT, State.CONNECTED, null), p.row("S"))
    }

    @Test
    fun askingWorksButNothingConnectsInTimeGivesThePlainHint() {
        val p = ready()
        p.seen(BtDevice("S", "Kitchen speaker", speaker, -60))
        p.tap("S", 0)
        val waited = p.bond("S", BtBond.BONDED, 0)!!
        assertEquals(Tap.CONNECT, p.timeout("S", waited))
        val until = p.connectTried("S", true, waited)!!
        assertEquals(waited + BtRules.CONNECT_WAIT_MS, until)
        assertEquals(State.CONNECTING, p.row("S").state)
        assertEquals(Tap.NOTHING, p.timeout("S", until))
        assertEquals(Note.NOT_CONNECTED, p.row("S").note)
        assertEquals(State.PAIRED, p.row("S").state)
    }

    @Test
    fun askingWorksButTheStackGivesUpGivesTheHintAtOnce() {
        val p = ready()
        p.seen(BtDevice("S", "Kitchen speaker", speaker, -60))
        p.tap("S", 0)
        val waited = p.bond("S", BtBond.BONDED, 0)!!
        p.timeout("S", waited)
        p.connectTried("S", true, waited)
        p.audio("S", BtAudio.CONNECTING)
        assertEquals(State.CONNECTING, p.row("S").state)
        p.audio("S", BtAudio.DISCONNECTED)
        assertEquals(Note.NOT_CONNECTED, p.row("S").note)
        assertTrue(p.deadlines().isEmpty())
    }

    @Test
    fun pairingThatEndsWithoutABondSaysSoAndATapTriesAgain() {
        val p = ready()
        p.seen(BtDevice("A", "Headphones A", headphones, -60))
        p.tap("A", 0)
        p.pairTried("A", true)
        p.bond("A", BtBond.BONDING, 10)
        assertNull(p.bond("A", BtBond.NONE, 20))
        assertEquals(BtPage.Row("A", "Headphones A", false, Light.OFF, null, Note.PAIR_FAILED), p.row("A"))
        assertTrue("nothing under way any more", p.view().searchEnabled)
        assertEquals(Tap.PAIR, p.tap("A", 30))
        assertNull(p.row("A").note)
        // createBond() refusing to start counts the same.
        p.pairTried("A", false)
        assertEquals(Note.PAIR_FAILED, p.row("A").note)
    }

    @Test
    fun bondingStartedByTheOtherSideShowsPairingToo() {
        val p = ready()
        p.seen(BtDevice("A", "Headphones A", headphones, -60))
        p.bond("A", BtBond.BONDING, 0)
        assertEquals(State.PAIRING, p.row("A").state)
        assertEquals("busy", Tap.NOTHING, p.tap("A", 1))
    }

    @Test
    fun aDeviceBondedWithoutOurTapIsJustPaired() {
        val p = ready()
        p.seen(BtDevice("A", "Headphones A", headphones, -60))
        p.bondedList(listOf(BtDevice("A", "Headphones A", headphones)), 0)
        // A device paired by some other way has no attempt: nothing to wait for.
        assertEquals(State.PAIRED, p.row("A").state)
        assertTrue(p.deadlines().isEmpty())
    }

    @Test
    fun aPairingThatFinishedWhileThePageWasAwayStillWaitsForAudio() {
        val p = ready()
        p.seen(BtDevice("A", "Headphones A", headphones, -60))
        p.tap("A", 0)
        p.pairTried("A", true)
        assertEquals(listOf("A"), p.pairing())
        // Back: the bonded list has it now (the broadcast was missed).
        assertEquals(listOf(5_000 + BtRules.AUTO_CONNECT_WAIT_MS), p.bondedList(listOf(BtDevice("A", "Headphones A", headphones)), 5_000))
        assertEquals(State.CONNECTING, p.row("A").state)
        assertTrue(p.pairing().isEmpty())
    }

    @Test
    fun aPairedDeviceForgottenElsewhereGoesBackToTheFoundPartOrAway() {
        val p = ready()
        p.bondedList(listOf(BtDevice("A", "Headphones A", headphones), BtDevice("B", "Headphones B", headphones)), 0)
        p.seen(BtDevice("A", "Headphones A", headphones, -60))
        p.bondedList(emptyList(), 1)
        assertEquals(listOf("Headphones A"), p.names())
        assertFalse(p.row("A").paired)
    }

    // ---------- connecting a paired device ----------

    @Test
    fun aTapOnAPairedDeviceAsksToConnect() {
        val p = ready()
        p.bondedList(listOf(BtDevice("H", "Headphones A", headphones)), 0)
        assertEquals(Tap.CONNECT, p.tap("H", 100))
        assertEquals(State.CONNECTING, p.row("H").state)
        assertEquals("the search is cancelled first", Status.DONE, p.view().status)
        val until = p.connectTried("H", true, 120)!!
        assertEquals(120 + BtRules.CONNECT_WAIT_MS, until)
        p.audio("H", BtAudio.CONNECTED)
        assertEquals(State.CONNECTED, p.row("H").state)
        assertEquals(Tap.NOTHING, p.timeout("H", until))
    }

    @Test
    fun aTapOnAPairedDeviceWhenAskingIsNotPossibleGivesTheHintAtOnce() {
        val p = ready()
        p.bondedList(listOf(BtDevice("H", "Headphones A", headphones)), 0)
        assertEquals(Tap.CONNECT, p.tap("H", 100))
        assertNull(p.connectTried("H", false, 100))
        assertEquals(BtPage.Row("H", "Headphones A", true, Light.MARKED, State.PAIRED, Note.NOT_CONNECTED), p.row("H"))
        // And again: the same attempt and the same hint.
        assertEquals(Tap.CONNECT, p.tap("H", 200))
        assertNull(p.row("H").note)
        p.connectTried("H", false, 200)
        assertEquals(Note.NOT_CONNECTED, p.row("H").note)
    }

    @Test
    fun aConnectionAlreadyThereWhenBondingEndsNeedsNoWait() {
        val p = ready()
        p.seen(BtDevice("A", "Headphones A", headphones, -60))
        p.tap("A", 0)
        p.audio("A", BtAudio.CONNECTED)
        assertNull(p.bond("A", BtBond.BONDED, 10))
        assertEquals(State.CONNECTED, p.row("A").state)
        assertTrue(p.deadlines().isEmpty())
    }

    // ---------- permission and power ----------

    @Test
    fun permissionIsAskedOnceAndARefusalShowsOneLineWithAKey() {
        val p = BtPage()
        p.permission(false)
        assertTrue(p.shouldAsk())
        p.asking()
        assertFalse(p.shouldAsk())
        assertEquals(Screen.WAITING, p.view().screen)
        p.permission(false) // a resume while the dialog is up changes nothing
        assertEquals(BtPerm.ASKING, p.perm)
        p.answered(granted = false, canAskAgain = true)
        assertEquals(Screen.PERMISSION, p.view().screen)
        assertEquals(BtPage.PermKey.ASK, p.permKey())
        p.permission(false)
        assertEquals(Screen.PERMISSION, p.view().screen)
        assertFalse("not asked again on its own", p.shouldAsk())
        p.asking()
        p.answered(granted = false, canAskAgain = false)
        assertEquals(BtPerm.BLOCKED, p.perm)
        assertEquals(BtPage.PermKey.ELSEWHERE, p.permKey())
        p.permission(true) // granted elsewhere, seen on return
        assertEquals(BtPerm.GRANTED, p.perm)
        p.power(BtPower.ON)
        assertEquals(Screen.READY, p.view().screen)
        assertTrue(p.wantsScan())
    }

    @Test
    fun permissionAnswers() {
        assertEquals(BtPerm.GRANTED, BtRules.afterAnswer(granted = true, canAskAgain = false))
        assertEquals(BtPerm.REFUSED, BtRules.afterAnswer(granted = false, canAskAgain = true))
        assertEquals(BtPerm.BLOCKED, BtRules.afterAnswer(granted = false, canAskAgain = false))
    }

    @Test
    fun noBluetoothOffAndTurningOn() {
        val none = BtPage()
        none.power(BtPower.NONE)
        assertEquals("even before the permission", Screen.ABSENT, none.view().screen)

        val p = BtPage()
        p.permission(true)
        p.power(BtPower.OFF)
        assertEquals(Screen.OFF, p.view().screen)
        assertFalse(p.wantsScan())
        assertEquals(Status.IDLE, p.view().status)
        assertTrue(p.view().rows.isEmpty())
        p.power(BtPower.TURNING_ON)
        assertEquals(Screen.TURNING_ON, p.view().screen)
        p.power(BtPower.ON)
        assertEquals(Screen.READY, p.view().screen)
        assertTrue("searches as soon as it is on", p.wantsScan())
    }

    @Test
    fun turningOffMidwayForgetsTheSearchAndWhatWasUnderWay() {
        val p = ready()
        p.bondedList(listOf(BtDevice("P", "Paired speaker", speaker)), 0)
        p.seen(BtDevice("A", "Headphones A", headphones, -60))
        p.tap("A", 0)
        p.power(BtPower.OFF)
        assertEquals(Screen.OFF, p.view().screen)
        assertTrue(p.deadlines().isEmpty())
        assertEquals(Tap.NOTHING, p.tap("A", 1))
        p.power(BtPower.ON)
        assertTrue(p.wantsScan())
        assertEquals("paired stays, found is gone", listOf("Paired speaker"), p.names())
    }

    @Test
    fun theBluetoothStringsExistInBothLanguages() {
        val zh = ResStrings.load("values-zh-rCN")
        val en = ResStrings.load("values")
        for (k in listOf("bt_hint", "bt_searching", "bt_search_done", "bt_search_failed", "bt_search_again", "bt_nothing_found",
            "bt_connected", "bt_connecting", "bt_paired", "bt_pairing", "bt_pair_failed", "bt_not_connected", "bt_perm_refused",
            "bt_allow", "bt_off", "bt_turn_on", "bt_turning_on", "bt_absent", "bt_system")) {
            assertTrue("$k in values-zh-rCN/", zh.getValue(k).value.isNotBlank())
            assertTrue("$k in values/", en.getValue(k).value.isNotBlank())
        }
        // Labels in English are lower case, as everywhere else.
        for (k in listOf("bt_searching", "bt_search_done", "bt_search_again", "bt_connected", "bt_paired", "bt_pairing", "bt_allow", "bt_turn_on", "bt_system")) {
            val v = en.getValue(k).value
            assertEquals(v.lowercase(), v)
        }
    }
}
