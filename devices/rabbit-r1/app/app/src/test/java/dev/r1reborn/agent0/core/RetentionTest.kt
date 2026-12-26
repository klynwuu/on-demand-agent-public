package dev.r1reborn.agent0.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RetentionTest {
    private val day = LocalPolicy.DAY_MS
    private val mb = SpaceRule.MB
    private val now = 100 * day
    private val plenty = 10_000 * mb

    private fun copy(id: String, kind: String, ageDays: Long, step: UpStep = UpStep.DONE, bytes: Long = 100 * mb) =
        Retention.Copy(id, kind, step, now - ageDays * day, bytes)

    private fun plan(copies: List<Retention.Copy>, free: Long, days: Int = 7) = Retention.plan(copies, now, days, free).map { it.id }

    @Test
    fun photosAreNotDeletedByAgeWhenThereIsSpace() {
        val copies = listOf(
            copy("photo", Kinds.PHOTO, 60), copy("rec", Kinds.RECORDING, 60), copy("clip", Kinds.VIDEO, 60),
            copy("key", Kinds.KEYFRAME, 60), copy("voice", Kinds.VOICE, 60),
        )
        assertEquals(listOf("rec", "clip", "key", "voice").sorted(), plan(copies, plenty).sorted())
    }

    @Test
    fun everythingElseStillGoesByAgeOnly() {
        val copies = listOf(copy("old", Kinds.RECORDING, 8), copy("young", Kinds.RECORDING, 6), copy("clip", Kinds.VIDEO, 7))
        assertEquals(listOf("clip", "old").sorted(), plan(copies, plenty).sorted())
        assertEquals(listOf("young", "clip", "old").sorted(), plan(copies, plenty, days = 0).sorted())
    }

    @Test
    fun nothingTheMacHasNotStoredIsEverChosen() {
        val waiting = UpStep.entries.filter { it != UpStep.DONE }
        val copies = waiting.flatMap { s ->
            listOf(copy("p-$s", Kinds.PHOTO, 400, s), copy("r-$s", Kinds.RECORDING, 400, s), copy("v-$s", Kinds.VIDEO, 400, s))
        }
        // Not with plenty of space, not with none at all, not with retention 0.
        for (free in listOf(plenty, 0L)) for (days in listOf(0, 7)) assertEquals(emptyList<String>(), plan(copies, free, days))
    }

    @Test
    fun lowSpaceDeletesOldestStoredPhotosUntilAboveTheLine() {
        val floor = SpaceRule.KEEP_PHOTOS_FREE
        val copies = listOf(
            copy("p30", Kinds.PHOTO, 30, bytes = 10 * mb),
            copy("p90", Kinds.PHOTO, 90, bytes = 10 * mb),
            copy("p60", Kinds.PHOTO, 60, bytes = 10 * mb),
            copy("p3", Kinds.PHOTO, 3, bytes = 10 * mb), // younger than the retention days: stays
            copy("pUp", Kinds.PHOTO, 95, UpStep.UPLOAD, 10 * mb), // not on the Mac: stays
        )
        // 25 MB short: three photos, oldest first, then it stops.
        assertEquals(listOf("p90", "p60", "p30"), plan(copies, floor - 25 * mb))
        // 15 MB short: two are enough.
        assertEquals(listOf("p90", "p60"), plan(copies, floor - 15 * mb))
        // Exactly at the line: none.
        assertEquals(emptyList<String>(), plan(copies, floor))
        // Far below: every photo that may go, and no more.
        assertEquals(listOf("p90", "p60", "p30"), plan(copies, 0))
    }

    @Test
    fun recordingsAndClipsFreedFirstCountTowardsTheLine() {
        val floor = SpaceRule.KEEP_PHOTOS_FREE
        val copies = listOf(copy("rec", Kinds.RECORDING, 10, bytes = 50 * mb), copy("photo", Kinds.PHOTO, 50, bytes = 10 * mb))
        // 40 MB short, the old recording gives back 50: the photo stays.
        assertEquals(listOf("rec"), plan(copies, floor - 40 * mb))
        // 55 MB short: the photo goes as well, after the recording.
        assertEquals(listOf("rec", "photo"), plan(copies, floor - 55 * mb))
    }

    @Test
    fun theLineIsAboveTheRecordingFloor() {
        assertTrue(SpaceRule.KEEP_PHOTOS_FREE > SpaceRule.START_LONG)
        assertEquals(2048 * mb, SpaceRule.KEEP_PHOTOS_FREE)
    }
}
