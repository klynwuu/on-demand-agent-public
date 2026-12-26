package dev.r1reborn.agent0.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    private val bots = listOf(Bot("agent", "Agent", isDefault = true, ready = true), Bot("work", "Work", isDefault = false, ready = false))

    @Test
    fun botChoiceFallsBackToDefault() {
        assertEquals("work", BotChoice.current("work", bots))
        assertEquals("agent", BotChoice.current("gone", bots))
        assertEquals("agent", BotChoice.current(null, bots))
        assertEquals("work", BotChoice.current(null, listOf(Bot("work", "W", false, true))))
        // Offline with no cached list: keep what was chosen.
        assertEquals("work", BotChoice.current("work", emptyList()))
        assertEquals(Protocol.DEFAULT_BOT, BotChoice.current(null, emptyList()))
        assertEquals("Work", BotChoice.displayName("work", bots))
        assertEquals("zzz", BotChoice.displayName("zzz", bots))
    }

    @Test
    fun replyWatchOpensAndClosesWindows() {
        val w = ReplyWatch()
        assertFalse(w.isPending(0))
        w.expect("m1", 1_000)
        w.expect("i1", 5_000)
        assertTrue(w.isPending(500))
        w.onReply("m1")
        assertTrue(w.isPending(500))
        w.onReply(null)
        assertTrue(w.isPending(4_999))
        assertFalse(w.isPending(5_000))
        w.expect("x", 100)
        w.expect("x", 50) // never shortened
        assertTrue(w.isPending(99))
        assertEquals(10 * 60_000L, ReplyWatch.recordingWindowMs(60_000))
        assertEquals(60 * 60_000L, ReplyWatch.recordingWindowMs(3 * 60 * 60_000L))
    }

    @Test
    fun provisionFile() {
        val ok = ProvisionParser.parse(
            """{"bridge_url":"https://mac-mini.tail1234.ts.net/","device_token":" abc123 ","bot_id":"agent",
               "video_wifi_only":true,"retention_days":14,"unknown":1}""",
        ) as ProvisionParser.Result.Ok
        assertEquals("https://mac-mini.tail1234.ts.net", ok.p.bridgeUrl)
        assertEquals("abc123", ok.p.deviceToken)
        assertEquals("agent", ok.p.botId)
        assertEquals(true, ok.p.videoWifiOnly)
        assertNull(ok.p.video720p)
        assertEquals(14, ok.p.retentionDays)

        val minimal = ProvisionParser.parse("""{"bridge_url":"http://10.0.2.2:4310","device_token":"t","retention_days":9999}""") as ProvisionParser.Result.Ok
        assertNull(minimal.p.botId)
        assertNull(minimal.p.retentionDays)

        assertEquals(ProvisionParser.Result.Bad("not_json"), ProvisionParser.parse("bridge_url=x"))
        assertEquals(ProvisionParser.Result.Bad("bridge_url"), ProvisionParser.parse("""{"bridge_url":"http://example.com","device_token":"t"}"""))
        assertEquals(ProvisionParser.Result.Bad("device_token"), ProvisionParser.parse("""{"bridge_url":"https://a.b","device_token":null}"""))
        assertEquals(ProvisionParser.Result.Bad("device_token"), ProvisionParser.parse("""{"bridge_url":"https://a.b"}"""))
    }

    @Test
    fun onlyHttpsExceptEmulatorAndLoopback() {
        assertTrue(UrlRule.isAcceptable("https://mac-mini.tail1234.ts.net"))
        assertTrue(UrlRule.isAcceptable("http://10.0.2.2:4310"))
        assertTrue(UrlRule.isAcceptable("http://127.0.0.1:4310"))
        assertFalse(UrlRule.isAcceptable("http://mac-mini.tail1234.ts.net"))
        assertFalse(UrlRule.isAcceptable("https://"))
        assertFalse(UrlRule.isAcceptable("ftp://x"))
        assertEquals("https://a.b", UrlRule.normalize("  https://a.b/// "))
    }

    @Test
    fun pressFromScreenOff() {
        assertTrue(PressContext.fromScreenOff(interactive = false, offSeen = true, lastScreenOnMs = 0, nowMs = 10_000))
        // The press itself woke the screen 100 ms ago.
        assertTrue(PressContext.fromScreenOff(interactive = true, offSeen = false, lastScreenOnMs = 9_900, nowMs = 10_000))
        // The press woke the screen and reached the app before the screen-on broadcast.
        assertTrue(PressContext.fromScreenOff(interactive = true, offSeen = true, lastScreenOnMs = 1_000, nowMs = 10_000))
        assertFalse(PressContext.fromScreenOff(interactive = true, offSeen = false, lastScreenOnMs = 9_000, nowMs = 10_000))
        assertFalse(PressContext.fromScreenOff(interactive = true, offSeen = false, lastScreenOnMs = 0, nowMs = 10_000))
    }

    @Test
    fun theSideButtonNeverStopsARecording() {
        // Not recording: a tap starts one, also from screen off.
        assertEquals(RecordTap.Action.START, RecordTap.decide(recording = false, fromScreenOff = false))
        assertEquals(RecordTap.Action.START, RecordTap.decide(recording = false, fromScreenOff = true))
        // Recording, screen on: the screen goes off and the recording goes on.
        assertEquals(RecordTap.Action.SCREEN_OFF, RecordTap.decide(recording = true, fromScreenOff = false))
        // Recording, from screen off: the press has woken the screen; nothing else.
        assertEquals(RecordTap.Action.NONE, RecordTap.decide(recording = true, fromScreenOff = true))
    }

    @Test
    fun evdevNodeOfTheSideKey() {
        val devices = """
            I: Bus=0019 Vendor=0001 Product=0001 Version=0001
            N: Name="ACCDET"
            H: Handlers=event0 

            I: Bus=0019 Vendor=0001 Product=0001 Version=0001
            N: Name="mtk-kpd"
            P: Phys=
            H: Handlers=kbd event2 
            B: KEY=1000000 0 0 0

            I: Bus=0000 Vendor=0000 Product=0000 Version=0000
            N: Name="och1970_holl_key"
            H: Handlers=kbd event5 
        """.trimIndent()
        assertEquals("/dev/input/event2", EvdevNodes.findHandler(devices, "mtk-kpd"))
        assertEquals("/dev/input/event5", EvdevNodes.findHandler(devices, "och1970_holl_key"))
        assertNull(EvdevNodes.findHandler(devices, "gpio-keys"))
        assertNull(EvdevNodes.findHandler("", "mtk-kpd"))
    }
}
