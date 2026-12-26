package dev.r1reborn.agent0.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.5.1: the volume row on the settings page (core.VolumeRow, with core.ClipVolume's steps). */
class VolumeRowTest {
    @Test
    fun aChangeIsHeardAsAShortTone() {
        assertTrue(VolumeRow.tone(level = 8, micBusy = false, musicActive = false))
        assertEquals(120, VolumeRow.TONE_MS)
    }

    @Test
    fun noToneAtZeroWhileTheMicrophoneIsInUseOrWhileMusicPlays() {
        assertFalse(VolumeRow.tone(level = 0, micBusy = false, musicActive = false))
        // Recording, filming or holding to talk: the tone would be recorded.
        assertFalse(VolumeRow.tone(level = 8, micBusy = true, musicActive = false))
        // A reply being read, the player, a clip: the change itself is heard.
        assertFalse(VolumeRow.tone(level = 8, micBusy = false, musicActive = true))
        // Busy only with the tone of the step just before: the next step is heard too.
        assertTrue(VolumeRow.tone(level = 8, micBusy = false, musicActive = true, ownTone = true))
        assertFalse(VolumeRow.tone(level = 8, micBusy = true, musicActive = true, ownTone = true))
        assertFalse(VolumeRow.tone(level = 0, micBusy = false, musicActive = true, ownTone = true))
    }

    @Test
    fun theRowSaysWhichOutputTheLevelBelongsTo() {
        assertEquals(VolumeRow.Output.EXTERNAL, VolumeRow.output(external = true))
        assertEquals(VolumeRow.Output.SPEAKER, VolumeRow.output(external = false))
        val zh = ResStrings.load("values-zh-rCN")
        val en = ResStrings.load("values")
        assertEquals("音量", zh.getValue("volume_row").value)
        assertEquals("volume", en.getValue("volume_row").value)
        for (k in listOf("volume_row", "volume_out_speaker", "volume_out_external")) {
            assertTrue(k, zh.getValue(k).value.isNotBlank())
            assertEquals(k, en.getValue(k).value.lowercase(), en.getValue(k).value)
        }
    }

    @Test
    fun theKeysAndTheBarUseThePlayerPagesTwelveSteps() {
        // The R1's music stream is 0..25: a key moves one step and reaches both ends.
        assertEquals(12, ClipVolume.STEPS)
        var v = 0
        val up = ArrayList<Int>()
        while (v < 25) {
            v = ClipVolume.step(v, 1, 25)
            up += v
        }
        assertEquals(12, up.size)
        assertEquals(25, up.last())
        assertEquals(0, ClipVolume.step(ClipVolume.step(0, 1, 25), -1, 25))
        // A touch picks the nearest step.
        assertEquals(25, ClipVolume.atFraction(1f, 25))
        assertEquals(0, ClipVolume.atFraction(0f, 25))
    }
}
