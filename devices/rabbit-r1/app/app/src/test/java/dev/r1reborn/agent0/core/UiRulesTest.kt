package dev.r1reborn.agent0.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiRulesTest {
    // ---------- language ----------

    @Test
    fun chineseUnlessEnglishWasChosen() {
        // Nothing chosen yet: Chinese, even though the R1's system language is en-US.
        assertEquals(Language.ZH, Language.fromTag(null))
        assertEquals(Language.ZH, Language.fromTag(""))
        assertEquals(Language.ZH, Language.fromTag("zh-CN"))
        assertEquals(Language.ZH, Language.fromTag("zh-Hans-CN"))
        assertEquals(Language.ZH, Language.fromTag("fr-FR"))
        assertEquals(Language.EN, Language.fromTag("en"))
        assertEquals(Language.EN, Language.fromTag("en-US"))
        assertEquals(Language.EN, Language.fromTag("EN-gb"))
        assertEquals(Language.EN, Language.ZH.other())
        assertEquals(Language.ZH, Language.EN.other())
        assertEquals(Language.ZH, Language.fromTag(Language.ZH.tag))
        assertEquals(Language.EN, Language.fromTag(Language.EN.tag))
    }

    @Test
    fun bothLanguagesHaveTheSameStrings() {
        // values/ is English (the default) plus the untranslatable strings; values-zh-rCN/ is Chinese.
        val en = ResStrings.load("values")
        val zh = ResStrings.load("values-zh-rCN")
        val enKeys = en.filterValues { it.translatable }.keys
        assertEquals("keys only in values/ or only in values-zh-rCN/", enKeys.sorted(), zh.keys.sorted())
        assertTrue("values-zh-rCN/ repeats an untranslatable string", zh.keys.none { en[it]?.translatable == false })
        val arg = Regex("%(\\d+\\$)?[sd]")
        for (k in enKeys) {
            assertEquals("placeholders of $k", arg.findAll(en.getValue(k).value).map { it.value }.toList().sorted(),
                arg.findAll(zh.getValue(k).value).map { it.value }.toList().sorted())
        }
    }

    @Test
    fun englishLabelsAreLowerCase() {
        val en = ResStrings.load("values")
        // Short labels on keys and rows: lower case as in the mockup (wi-fi, mac mini, r1 included).
        for (k in listOf("home_record", "home_photo", "home_clip", "home_chat", "settings", "back", "go_home", "stop",
            "pause", "resume", "discard", "send_now", "take_photo", "chat_talk", "chat_send", "see_reply", "video_wifi_only", "video_720p",
            "retention", "mac_mini", "storage_title", "storage_ok", "net_ok", "lens_out_label", "lens_self_label",
            "step_local", "step_stored", "marks_title", "recording_title", "recording_screen_off_ok",
            "recording_side_key", "home_record_sub_active", "volume_down", "volume_up", "volume_level",
            "album", "album_empty", "album_delete", "album_delete_confirm", "album_broken", "retention_note")) {
            val v = en.getValue(k).value
            assertEquals("$k should be lower case: $v", v.lowercase(), v)
        }
    }

    // ---------- reel ----------

    @Test
    fun reelStepsSixDegreesPerWholeSecond() {
        assertEquals(0f, Reel.turnDegrees(0))
        assertEquals(0f, Reel.turnDegrees(999))
        assertEquals(6f, Reel.turnDegrees(1_000))
        assertEquals(354f, Reel.turnDegrees(59_999))
        assertEquals(0f, Reel.turnDegrees(60_000))
        // The mockup's 12:47.3: floor(767.3) * 6 mod 360.
        assertEquals(282f, Reel.turnDegrees(767_300))
        assertEquals(0f, Reel.turnDegrees(-5))
    }

    @Test
    fun marksAppearAtTheTopAndTurnWithTheReel() {
        // The mockup's marks at 4:12 and 9:41: -m*6 mod 360.
        assertEquals(288f, Reel.markDegrees(252_000))
        assertEquals(114f, Reel.markDegrees(581_000)) // -3486 mod 360
        assertEquals(0f, Reel.markDegrees(0))
        assertEquals(0f, Reel.markDegrees(60_000))
        for (at in listOf(0L, 1_500L, 252_000L, 581_000L, 3_599_000L)) {
            assertEquals(0f, Reel.screenDegrees(at, at))
            assertEquals(60f, Reel.screenDegrees(at + 10_000, at))
        }
    }

    // ---------- home keys ----------

    @Test
    fun wheelWalksTheSixHomeKeysRound() {
        // Top to bottom as drawn: dial, album, settings, then photo, clip, chat.
        assertEquals(HomeKeys.ALBUM, HomeKeys.step(HomeKeys.RECORD, 1))
        assertEquals(HomeKeys.SETTINGS, HomeKeys.step(HomeKeys.ALBUM, 1))
        assertEquals(HomeKeys.PHOTO, HomeKeys.step(HomeKeys.SETTINGS, 1))
        assertEquals(HomeKeys.CHAT, HomeKeys.step(HomeKeys.CLIP, 1))
        assertEquals(HomeKeys.RECORD, HomeKeys.step(HomeKeys.CHAT, 1))
        assertEquals(HomeKeys.CHAT, HomeKeys.step(HomeKeys.RECORD, -1))
        assertEquals(HomeKeys.RECORD, HomeKeys.step(HomeKeys.ALBUM, -1))
        var k = HomeKeys.RECORD
        val seen = HashSet<Int>()
        repeat(HomeKeys.COUNT) { k = HomeKeys.step(k, 1); seen += k }
        assertEquals(HomeKeys.RECORD, k)
        assertEquals(6, seen.size)
    }

    // ---------- change-only updates ----------

    @Test
    fun shownReportsOnlyChanges() {
        val s = Shown<Long>()
        assertTrue(s.changed(0))
        assertFalse(s.changed(0))
        assertFalse(s.changed(0))
        assertTrue(s.changed(1))
        assertFalse(s.changed(1))
        s.forget()
        assertTrue(s.changed(1))
    }

    @Test
    fun aTickerAtFivePerSecondChangesTheTimerOncePerSecond() {
        // The recording screen polls every 200 ms; the timer and the reel may only move per second.
        val shown = Shown<Long>()
        var updates = 0
        var ms = 0L
        while (ms < 10_000) {
            if (shown.changed(ms / 1000)) updates++
            ms += 200
        }
        assertEquals(10, updates)
    }

    @Test
    fun levelHistoryKeepsTheLatestOldestFirst() {
        val h = LevelHistory(4)
        for (v in listOf(0.1f, 0.2f, 0.3f, 0.4f, 0.9f)) h.push(v)
        assertEquals(0.2f, h[0])
        assertEquals(0.9f, h[3])
        h.push(2f)
        assertEquals(1f, h[3])
        h.clear()
        assertEquals(0f, h[0])
        assertTrue(0.9f > LevelHistory.HOT && 0.5f < LevelHistory.HOT)
    }

    // ---------- time ----------

    @Test
    fun displayClocks() {
        assertEquals("00:00:00", Timefmt.hms(0))
        assertEquals("00:12:47", Timefmt.hms(767_300))
        assertEquals("01:00:00", Timefmt.hms(3_600_000))
        assertEquals("06:00:00", Timefmt.hms(6 * 3_600_000L))
        assertEquals("00:00:00", Timefmt.hms(-1))
        assertEquals("0:00", Timefmt.mss(0))
        assertEquals("0:12", Timefmt.mss(12_400))
        assertEquals("0:30", Timefmt.mss(30_000))
        assertEquals("1:05", Timefmt.mss(65_000))
    }
}
