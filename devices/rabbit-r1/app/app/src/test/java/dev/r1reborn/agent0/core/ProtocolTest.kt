package dev.r1reborn.agent0.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test
    fun configFromTheContractExample() {
        val c = Protocol.parseConfig(
            """{"protocol":1,"server_time":"2026-12-16T14:32:05.120+08:00",
             "bots":[{"id":"agent","name":"Agent","default":true,"ready":true}],
             "limits":{"max_chunk_bytes":4194304,"video_max_ms":30000,"max_item_bytes":2147483648}}""",
        )!!
        assertEquals(1, c.protocol)
        assertEquals(listOf(Bot("agent", "Agent", isDefault = true, ready = true)), c.bots)
        assertEquals(4_194_304, c.maxChunkBytes)
        assertEquals(30_000, c.videoMaxMs)
        assertEquals(2_147_483_648, c.maxItemBytes)
        assertNotNull(c.raw)
    }

    @Test
    fun configIgnoresUnknownFieldsAndFillsDefaults() {
        val c = Protocol.parseConfig(
            """{"protocol":1,"motd":"hi","bots":[{"id":"agent","ready":false,"color":"orange"},{"name":"no id"},7,
               {"id":"work","name":"Work"}],"limits":{"max_chunk_bytes":0,"future_limit":5},"extra":{"a":[1,2]}}""",
        )!!
        assertEquals(listOf("agent", "work"), c.bots.map { it.id })
        assertEquals("agent", c.bots[0].name)
        assertFalse(c.bots[0].ready)
        assertTrue(c.bots[1].ready)
        assertEquals(Protocol.DEFAULT_MAX_CHUNK, c.maxChunkBytes)
        assertEquals(Protocol.DEFAULT_VIDEO_MAX_MS, c.videoMaxMs)
    }

    @Test
    fun configWithoutLimitsOrBotsAndBrokenJson() {
        val c = Protocol.parseConfig("""{"protocol":2}""")!!
        assertEquals(2, c.protocol)
        assertTrue(c.bots.isEmpty())
        assertEquals(Protocol.DEFAULT_MAX_ITEM, c.maxItemBytes)
        assertNull(Protocol.parseConfig("<html>502</html>"))
    }

    @Test
    fun registrationSendsEveryFieldWithJsonNulls() {
        val json = Protocol.itemRegistration(
            ItemMeta(
                id = "6f1e7f7e-2a7b-4f2e-9d55-0c1c4a0e7b11", kind = "photo", botId = "agent",
                createdAt = "2026-12-16T14:32:05.120+08:00", mime = "image/jpeg", sizeBytes = 812_345,
                sha256 = "ab".repeat(32), parentId = "rec-id", offsetMs = 670_000, lens = "out",
            ),
        )
        val o = JSONObject(json)
        for (k in listOf("id", "kind", "bot_id", "created_at", "mime", "size_bytes", "sha256", "duration_ms", "parent_id", "offset_ms", "group_id", "part", "parts", "lens")) {
            assertTrue("missing $k", o.has(k))
        }
        assertTrue(o.isNull("duration_ms"))
        assertTrue(o.isNull("group_id"))
        assertEquals(670_000, o.getLong("offset_ms"))
        assertEquals(812_345, o.getLong("size_bytes"))
        assertEquals("out", o.getString("lens"))
    }

    @Test
    fun videoPartRegistration() {
        val o = JSONObject(
            Protocol.itemRegistration(
                ItemMeta("v2", "video", "agent", "t", "video/mp4", 10, "00", durationMs = 12_000, groupId = "g", part = 2, parts = 2, lens = "self"),
            ),
        )
        assertEquals(2, o.getInt("part"))
        assertEquals(2, o.getInt("parts"))
        assertEquals("g", o.getString("group_id"))
        assertTrue(o.isNull("parent_id"))
    }

    @Test
    fun itemStatusWithUnknownStateAndNulls() {
        val s = Protocol.parseItemStatus(
            """{"id":"x","kind":"hologram","state":"teleporting","stored":true,"received_bytes":812345,
               "transcript":null,"error":null,"updated_at":"2026-12-16T14:32:05.120+08:00","new_field":1}""",
        )!!
        assertEquals("hologram", s.kind)
        assertEquals("teleporting", s.state)
        assertTrue(s.stored)
        assertEquals(812_345L, s.receivedBytes)
        assertNull(s.transcript)
        assertNull(s.error)
        assertNull(Protocol.parseItemStatus("""{"state":"stored"}"""))
    }

    @Test
    fun unknownStatesNeverMoveProgressBack() {
        assertEquals("forwarded", ItemStates.advance("forwarded", "teleporting"))
        assertEquals("forwarded", ItemStates.advance("forwarded", "stored"))
        assertEquals("replied", ItemStates.advance("forwarded", "replied"))
        assertEquals("stored", ItemStates.advance(null, "stored"))
        assertEquals("stored", ItemStates.advance("mystery", "stored"))
        assertNull(ItemStates.advance(null, "mystery"))
        assertNull(ItemStates.rank("mystery"))
        assertTrue(ItemStates.rank("receiving")!! < ItemStates.rank("stored")!!)
        assertTrue(ItemStates.rank("transcribed")!! < ItemStates.rank("forwarded")!!)
    }

    @Test
    fun errorBodies() {
        val e = Protocol.parseError("""{"error":{"code":"offset_mismatch","message":"expected 1000","received_bytes":1000}}""")
        assertEquals("offset_mismatch", e.code)
        assertEquals(1_000L, e.receivedBytes)
        val beside = Protocol.parseError("""{"error":{"code":"incomplete","message":"…"},"received_bytes":42}""")
        assertEquals(42L, beside.receivedBytes)
        val html = Protocol.parseError("<html>Bad Gateway</html>")
        assertNull(html.code)
        assertEquals("<html>Bad Gateway</html>", html.message)
        assertNull(Protocol.parseError(null).code)
        assertNull(Protocol.parseError("""{"error":{"code":null}}""").code)
    }

    @Test
    fun receivedBytes() {
        assertEquals(4_194_304L, Protocol.parseReceived("""{"received_bytes":4194304}"""))
        assertNull(Protocol.parseReceived("""{}"""))
        assertNull(Protocol.parseReceived("oops"))
    }

    @Test
    fun messageBodyForTextAndVoice() {
        val t = JSONObject(Protocol.messageBody("m1", "agent", "t", "What did we just decide in the meeting?", null))
        assertEquals("What did we just decide in the meeting?", t.getString("text"))
        assertTrue(t.isNull("item_id"))
        val v = JSONObject(Protocol.messageBody("m2", "agent", "t", null, "voice-1"))
        assertTrue(v.has("text"))
        assertTrue(v.isNull("text"))
        assertEquals("voice-1", v.getString("item_id"))
    }

    @Test
    fun eventsFromTheContractExample() {
        val p = Protocol.parseEvents(
            """{"cursor":42,"events":[
             {"seq":41,"type":"item","item":{"id":"i1","kind":"recording","state":"forwarded","stored":true,"received_bytes":5,
               "transcript":"…","error":null,"updated_at":"…"}},
             {"seq":42,"type":"message","message":{"id":"m1","role":"bot","bot_id":"agent","text":"OK",
               "created_at":"2026-12-16T14:32:05.120+08:00","reply_to":"i1"}}]}""",
        )!!
        assertEquals(42, p.cursor)
        assertEquals(2, p.events.size)
        val item = p.events[0] as BridgeEvent.Item
        assertEquals("forwarded", item.item.state)
        val msg = (p.events[1] as BridgeEvent.Message).message
        assertEquals("bot", msg.role)
        assertEquals("i1", msg.replyTo)
        assertEquals("OK", msg.text)
        assertNull("an older bridge says no style: shown as text", msg.style)
    }

    @Test
    fun version040ConfigFeaturesAndMessageStyle() {
        val old = Protocol.parseConfig("""{"protocol":1,"bots":[],"limits":{"video_max_ms":30000}}""")!!
        assertFalse(old.speech)
        assertFalse(old.crop)
        val new = Protocol.parseConfig(
            """{"protocol":1,"bots":[],"limits":{"video_max_ms":120000},"features":{"speech":true,"crop":true}}""",
        )!!
        assertTrue(new.speech)
        assertTrue(new.crop)
        assertEquals(120_000L, new.videoMaxMs)
        val p = Protocol.parseEvents(
            """{"cursor":3,"events":[
             {"seq":1,"type":"message","message":{"id":"m1","role":"bot","text":"ok","style":"voice"}},
             {"seq":2,"type":"message","message":{"id":"m2","role":"bot","text":"ok","style":"text"}},
             {"seq":3,"type":"message","message":{"id":"m3","role":"bot","text":"ok","style":"karaoke"}}]}""",
        )!!
        assertEquals(listOf("voice", "text", "text"), p.events.map { (it as BridgeEvent.Message).message.style })
    }

    @Test
    fun unknownEventTypesAreSkippedSafely() {
        val p = Protocol.parseEvents(
            """{"cursor":50,"events":[
              {"seq":43,"type":"typing","who":"bot"},
              {"seq":44,"type":"message","message":{"role":"bot"}},
              {"seq":45,"type":"item"},
              "garbage",
              {"seq":46,"type":"message","message":{"id":"m9","role":"me","text":null,"bot_id":null}},
              {"seq":47}]}""",
        )!!
        assertEquals(50, p.cursor)
        assertEquals(5, p.events.size)
        assertTrue(p.events[0] is BridgeEvent.Unknown)
        assertEquals("typing", (p.events[0] as BridgeEvent.Unknown).type)
        assertTrue(p.events[1] is BridgeEvent.Unknown)
        assertTrue(p.events[2] is BridgeEvent.Unknown)
        val m = (p.events[3] as BridgeEvent.Message).message
        assertEquals("me", m.role)
        assertNull(m.text) // JSON null, not the string "null"
        assertNull(m.botId)
        assertTrue(p.events[4] is BridgeEvent.Unknown)
    }

    @Test
    fun cursorFallsBackToHighestSeq() {
        assertEquals(9, Protocol.parseEvents("""{"events":[{"seq":7,"type":"x"},{"seq":9,"type":"y"}]}""")!!.cursor)
        val empty = Protocol.parseEvents("""{"cursor":12,"events":[]}""")!!
        assertEquals(12, empty.cursor)
        assertTrue(empty.events.isEmpty())
        assertEquals(-1, Protocol.parseEvents("""{}""")!!.cursor)
        assertNull(Protocol.parseEvents("not json"))
    }

    @Test
    fun kindsAndUnknownKind() {
        assertEquals("audio/aac", Kinds.mime(Kinds.RECORDING))
        assertEquals("audio/aac", Kinds.mime(Kinds.VOICE))
        assertEquals("image/jpeg", Kinds.mime(Kinds.KEYFRAME))
        assertEquals("video/mp4", Kinds.mime(Kinds.VIDEO))
        assertEquals("application/octet-stream", Kinds.mime("hologram"))
        assertTrue(Kinds.priority(Kinds.VOICE) < Kinds.priority(Kinds.PHOTO))
        assertTrue(Kinds.priority(Kinds.RECORDING) < Kinds.priority(Kinds.VIDEO))
        assertTrue(Kinds.priority("hologram") > Kinds.priority(Kinds.VIDEO))
    }
}
