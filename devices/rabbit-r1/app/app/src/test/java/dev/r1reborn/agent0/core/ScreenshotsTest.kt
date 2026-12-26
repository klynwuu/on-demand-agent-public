package dev.r1reborn.agent0.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.5.1: system screenshots join the album as stored-only photos (core.ShotImport). */
class ScreenshotsTest {
    private val now = 1_800_000_000_000L

    private fun shot(
        id: Long, addedS: Long = 1_700_000_000L + id, path: String? = "Pictures/Screenshots/", mime: String? = "image/png",
        pending: Boolean = false, size: Long = 35_000, takenMs: Long = 0, modifiedS: Long = 0, w: Int = 480, h: Int = 640,
        volume: String = "external_primary", name: String? = "Screenshot_$id.png",
    ) = ShotSource(volume, id, addedS, takenMs, modifiedS, size, path, mime, pending, w, h, name)

    private fun keys(list: List<ShotSource>) = list.map { ShotImport.key(it) }.toSet()

    // ---------- which images ----------

    @Test
    fun onlyTheScreenshotFoldersAreRead() {
        assertTrue(ShotImport.inFolder("Pictures/Screenshots/"))
        assertTrue(ShotImport.inFolder("DCIM/Screenshots/"))
        assertTrue(ShotImport.inFolder("Pictures/Screenshots/Agent 0/"))
        // Shared storage does not tell the case apart: the same folder.
        assertTrue(ShotImport.inFolder("pictures/screenshots/"))
        for (p in listOf("Pictures/Other/", "Download/", "DCIM/Camera/", "Pictures/", "DCIM/", "Pictures/ScreenshotsOld/",
            "Android/media/x/Pictures/Screenshots/", "Movies/Screenshots/", "", null)) {
            assertFalse("$p", ShotImport.inFolder(p))
        }
        val found = listOf(
            shot(1, path = "Pictures/Other/"), shot(2, path = "Download/"), shot(3, path = "DCIM/Camera/"),
            shot(4, path = null), shot(5), shot(6, path = "DCIM/Screenshots/"),
        )
        assertEquals(listOf(6L, 5L), ShotImport.plan(found, emptySet(), now).take.map { it.mediaId })
    }

    @Test
    fun aPendingRowIsNotImported() {
        assertFalse(ShotImport.eligible(shot(1, pending = true)))
        assertTrue(ShotImport.plan(listOf(shot(1, pending = true)), emptySet(), now).isEmpty)
        // Once MediaStore says it is finished, it is taken.
        assertEquals(listOf(1L), ShotImport.plan(listOf(shot(1)), emptySet(), now).take.map { it.mediaId })
    }

    @Test
    fun onlyPngAndJpeg() {
        assertTrue(ShotImport.eligible(shot(1, mime = "image/png")))
        assertTrue(ShotImport.eligible(shot(2, mime = "image/jpeg")))
        assertTrue(ShotImport.eligible(shot(3, mime = "IMAGE/PNG")))
        for (m in listOf("image/webp", "image/gif", "image/heic", "video/mp4", "", null)) assertFalse("$m", ShotImport.eligible(shot(4, mime = m)))
        // The query asks MediaStore for the same.
        assertEquals(listOf("image/png", "image/jpeg"), ShotImport.MIMES)
        assertEquals(listOf("Pictures/Screenshots/%", "DCIM/Screenshots/%"), ShotImport.likePatterns())
    }

    // ---------- when a pass looks at all ----------

    @Test
    fun noPermissionOrNoStoreOnlyMeansNoPass() {
        assertEquals(ShotImport.Gate.NO_PERMISSION, ShotImport.gate(permission = false, storeOnlyFeature = true))
        assertEquals(ShotImport.Gate.NO_PERMISSION, ShotImport.gate(permission = false, storeOnlyFeature = false))
        assertEquals(ShotImport.Gate.NO_STORE_ONLY, ShotImport.gate(permission = true, storeOnlyFeature = false))
        assertEquals(ShotImport.Gate.GO, ShotImport.gate(permission = true, storeOnlyFeature = true))
        // A 0.4.0 bridge (no features.store_only) or none at all: a screenshot would go to the bot, so none is taken.
        val old = Protocol.parseConfig("""{"protocol":1,"bots":[],"features":{"speech":true,"crop":true}}""")!!
        assertEquals(ShotImport.Gate.NO_STORE_ONLY, ShotImport.gate(true, old.storeOnly))
        val none: BridgeConfig? = null
        assertEquals(ShotImport.Gate.NO_STORE_ONLY, ShotImport.gate(true, none?.storeOnly == true))
        val v5 = Protocol.parseConfig("""{"protocol":1,"bots":[],"features":{"store_only":true}}""")!!
        assertEquals(ShotImport.Gate.GO, ShotImport.gate(true, v5.storeOnly))
    }

    // ---------- once only ----------

    @Test
    fun keyIsMadeOnlyOfWhatComesFromTheFile() {
        val a = shot(7, addedS = 1_700_000_100, size = 35_000, modifiedS = 1_700_000_090, name = "Screenshot_20261221-111005.png")
        assertEquals("external_primary/pictures/screenshots//Screenshot_20261221-111005.png/35000/1700000090", ShotImport.key(a))
        // MediaStore's own numbers and what it reads from the picture do not count.
        assertEquals(ShotImport.key(a), ShotImport.key(a.copy(mediaId = 8, dateAddedS = 5, dateTakenMs = 5, width = 1, height = 1, mime = "image/jpeg")))
        // The folder's case does not count either (shared storage does not tell it apart).
        assertEquals(ShotImport.key(a), ShotImport.key(a.copy(relativePath = "pictures/screenshots/")))
        assertNotEquals(ShotImport.key(a), ShotImport.key(a.copy(volume = "1234-abcd")))
        assertNotEquals(ShotImport.key(a), ShotImport.key(a.copy(relativePath = "DCIM/Screenshots/")))
        assertNotEquals(ShotImport.key(a), ShotImport.key(a.copy(displayName = "Screenshot_20261221-111006.png")))
        assertNotEquals(ShotImport.key(a), ShotImport.key(a.copy(sizeBytes = 35_001)))
        assertNotEquals(ShotImport.key(a), ShotImport.key(a.copy(dateModifiedS = 1_700_000_091)))
    }

    @Test
    fun theSameFileAfterTheMediaIndexWasRebuiltKeepsItsKey() {
        val before = shot(7, addedS = 1_700_000_100, modifiedS = 1_700_000_090)
        // A rebuilt index: a new _ID and a new DATE_ADDED for the very same file.
        val after = before.copy(mediaId = 4_711, dateAddedS = 1_800_000_000)
        assertEquals(ShotImport.key(before), ShotImport.key(after))
        val first = ShotImport.plan(listOf(before), emptySet(), now)
        assertEquals(listOf(before), first.take)
        // Its record (imported, then the album copy deleted: the record stays) keeps it out.
        assertTrue(ShotImport.plan(listOf(after), keys(first.take), now).isEmpty)
    }

    @Test
    fun aRenamedOrMovedCopyWithTheSameBytesIsNotImportedAgain() {
        val sha = "a".repeat(64)
        val s = shot(1, modifiedS = 1_700_000_001)
        // Imported: key and hash recorded. The album copy is deleted afterwards; both records stay.
        val known = keys(ShotImport.plan(listOf(s), emptySet(), now).take)
        val hashes = setOf(sha)
        for (moved in listOf(s.copy(mediaId = 2, displayName = "renamed.png"), s.copy(mediaId = 3, relativePath = "DCIM/Screenshots/"))) {
            // A new key, so it is planned …
            val plan = ShotImport.plan(listOf(s, moved), known, now)
            assertEquals(listOf(moved), plan.take)
            // … but its bytes are known: remembered as the same content, without decoding or importing.
            assertEquals(ShotImport.Skip.SAME_CONTENT, ShotImport.byContent(sha, hashes))
            // Recorded under its own key, it is not planned again either.
            assertTrue(ShotImport.plan(listOf(s, moved), known + keys(plan.take), now).isEmpty)
        }
        // Different bytes under a new name: a new screenshot.
        assertNull(ShotImport.byContent("b".repeat(64), hashes))
        assertEquals("same_content", ShotImport.Skip.SAME_CONTENT.wire)
    }

    @Test
    fun aRecordOfTheFirst051BuildsIsCarriedOverToTheNewKey() {
        val s = shot(7, addedS = 1_700_000_100, size = 35_000, modifiedS = 1_700_000_090)
        assertEquals("external_primary/7/1700000100/35000", ShotImport.legacyKey(s))
        // Imported (or deleted from the album since) under the old key: kept under the new one too.
        val old = setOf(ShotImport.legacyKey(s))
        assertEquals(listOf(ShotImport.key(s) to ShotImport.legacyKey(s)), ShotImport.carryOver(listOf(s, s), old))
        assertTrue(ShotImport.plan(listOf(s), old + ShotImport.key(s), now).isEmpty)
        // Already under the new key, never seen, or not a screenshot: nothing to carry.
        assertTrue(ShotImport.carryOver(listOf(s), old + ShotImport.key(s)).isEmpty())
        assertTrue(ShotImport.carryOver(listOf(s), emptySet()).isEmpty())
        assertTrue(ShotImport.carryOver(listOf(s.copy(relativePath = "DCIM/Camera/")), old).isEmpty())
    }

    @Test
    fun theAlbumCopysNameComesOnlyFromAnItemIdTheImporterMade() {
        assertEquals("0f8c1e7a-3b2d-4c5e-9f60-7a1b2c3d4e5f.jpg", ShotImport.ownFileName("0f8c1e7a-3b2d-4c5e-9f60-7a1b2c3d4e5f"))
        for (bad in listOf("", "x", "../0f8c1e7a-3b2d-4c5e-9f60-7a1b2c3d4e5f", "0f8c1e7a-3b2d-4c5e-9f60-7a1b2c3d4e5f/..",
            "0F8C1E7A-3B2D-4C5E-9F60-7A1B2C3D4E5F", "0f8c1e7a-3b2d-4c5e-9f60-7a1b2c3d4e5f.jpg", "*", "0f8c1e7a3b2d4c5e9f607a1b2c3d4e5f")) {
            assertNull(bad, ShotImport.ownFileName(bad))
        }
    }

    @Test
    fun afterAFailedImportNoPassForTenMinutes() {
        assertTrue(ShotImport.mayRun(0, 5_000))
        val failed = 1_000_000L
        assertFalse(ShotImport.mayRun(failed, failed))
        assertFalse(ShotImport.mayRun(failed, failed + 9 * 60_000))
        assertFalse(ShotImport.mayRun(failed, failed + ShotImport.RETRY_AFTER_MS - 1))
        assertTrue(ShotImport.mayRun(failed, failed + ShotImport.RETRY_AFTER_MS))
        assertEquals(10 * 60_000L, ShotImport.RETRY_AFTER_MS)
    }

    @Test
    fun onlyAPictureThatCannotBeReadIsSkippedForGood() {
        assertEquals(ShotImport.Skip.UNREADABLE, ShotImport.afterProblem(ShotImport.Problem.DECODE))
        assertEquals(ShotImport.Skip.TOO_WIDE, ShotImport.afterProblem(ShotImport.Problem.TOO_WIDE))
        assertFalse(ShotImport.backOff(ShotImport.Problem.DECODE))
        assertFalse(ShotImport.backOff(ShotImport.Problem.TOO_WIDE))
        // Memory, a passing read error: not remembered, the pass stops and none follows for a while.
        assertNull(ShotImport.afterProblem(ShotImport.Problem.OTHER))
        assertTrue(ShotImport.backOff(ShotImport.Problem.OTHER))
    }

    @Test
    fun aFileGoneMissingIsNotRememberedSoItsMovedCopyIsStillImported() {
        // Hashed, then gone before it was decoded (moved meanwhile): neither key nor hash is kept,
        // and the pass goes on with the next one.
        assertNull(ShotImport.afterProblem(ShotImport.Problem.MISSING))
        assertFalse(ShotImport.backOff(ShotImport.Problem.MISSING))
        val sha = "c".repeat(64)
        val gone = shot(1, modifiedS = 1_700_000_001)
        val known = emptySet<String>()
        val hashes = emptySet<String>()
        // At its new place it is a new key, and its bytes are not known: imported, not "same content".
        val moved = gone.copy(mediaId = 2, relativePath = "DCIM/Screenshots/", displayName = "moved.png")
        assertEquals(listOf(moved), ShotImport.plan(listOf(moved), known, now).take)
        assertNull(ShotImport.byContent(sha, hashes))
        // Had it been remembered as unreadable with its hash, the moved copy would never come in.
        assertEquals(ShotImport.Skip.SAME_CONTENT, ShotImport.byContent(sha, hashes + sha))
    }

    @Test
    fun noQueryWhileMediaStoreIsUnchangedSinceTheLastCleanPass() {
        val gen = mapOf("external_primary" to 41L)
        assertTrue(ShotImport.unchanged(gen, mapOf("external_primary" to 41L)))
        assertFalse(ShotImport.unchanged(mapOf("external_primary" to 42L), gen))
        assertFalse(ShotImport.unchanged(gen + ("1234-abcd" to 3L), gen))
        // No clean pass yet, or the generation could not be read: look.
        assertFalse(ShotImport.unchanged(gen, null))
        assertFalse(ShotImport.unchanged(null, gen))
        assertFalse(ShotImport.unchanged(emptyMap(), emptyMap()))
    }

    @Test
    fun aPassThatCouldNotTakeEverythingSaysSo() {
        val found = (1L..31L).map { shot(it) }
        assertTrue(ShotImport.plan(found, emptySet(), now).more)
        assertFalse(ShotImport.plan(found.take(30), emptySet(), now).more)
        assertFalse(ShotImport.plan(found, keys(found.take(1)), now).more)
    }

    @Test
    fun theDecodedPictureIsAtMost2048OnItsLongEdge() {
        assertEquals(480 to 640, ShotImport.decodeSize(480, 640))
        assertEquals(2048 to 2048, ShotImport.decodeSize(2048, 2048))
        assertEquals(1536 to 2048, ShotImport.decodeSize(3000, 4000))
        assertEquals(2048 to 1000, ShotImport.decodeSize(4096, 2000))
        assertEquals(2048 to 1, ShotImport.decodeSize(4096, 1))
        assertEquals(0 to 0, ShotImport.decodeSize(0, 0))
    }

    @Test
    fun aScreenshotIsRegisteredAsAStoredOnlyPhotoUploadedAfterRecordingsAndClips() {
        val s = shot(1, takenMs = 1_700_000_000_123L)
        val r = ShotImport.registration(s, now)
        assertEquals(Kinds.PHOTO, r.kind)
        assertFalse(r.toBot)
        assertEquals(1_700_000_000_123L, r.createdMs)
        assertEquals(ShotImport.UPLOAD_PRIORITY, r.priority)
        // The queue takes the lowest number first: recordings and clips go before screenshots.
        assertTrue(r.priority > Kinds.priority(Kinds.RECORDING))
        assertTrue(r.priority > Kinds.priority(Kinds.VIDEO))
        // Camera photos keep theirs.
        assertEquals(1, Kinds.priority(Kinds.PHOTO))
        assertTrue(Kinds.priority(Kinds.PHOTO) < Kinds.priority(Kinds.RECORDING))
    }

    @Test
    fun anImportedScreenshotWhoseAlbumCopyWasDeletedIsNotImportedAgain() {
        val s = shot(1)
        val first = ShotImport.plan(listOf(s), emptySet(), now)
        assertEquals(listOf(s), first.take)
        // Imported: the source is remembered. The album copy is deleted later; the record stays.
        val known = keys(first.take)
        assertTrue(ShotImport.plan(listOf(s), known, now).isEmpty)
        // A skipped one is remembered the same way and not tried again.
        val big = shot(2, size = ShotImport.MAX_BYTES + 1)
        val skipped = ShotImport.plan(listOf(big), emptySet(), now).skip.map { it.first }
        assertTrue(ShotImport.plan(listOf(s, big), known + keys(skipped), now).isEmpty)
    }

    @Test
    fun aSecondPassWithNothingNewPlansNothing() {
        val found = (1L..5L).map { shot(it) }
        val first = ShotImport.plan(found, emptySet(), now)
        assertEquals(5, first.take.size)
        val second = ShotImport.plan(found, keys(first.take), now)
        assertTrue(second.isEmpty)
        assertTrue(second.take.isEmpty() && second.skip.isEmpty())
        assertTrue(ShotImport.plan(emptyList(), emptySet(), now).isEmpty)
    }

    @Test
    fun theSameRowTwiceIsTakenOnce() {
        val plan = ShotImport.plan(listOf(shot(1), shot(1)), emptySet(), now)
        assertEquals(1, plan.take.size)
    }

    // ---------- order and bounds ----------

    @Test
    fun newestFirstAtMostThirtyAPassTheRestNextTime() {
        val found = (1L..45L).map { shot(it, addedS = 1_700_000_000L + it * 60) }.shuffled(java.util.Random(4))
        val first = ShotImport.plan(found, emptySet(), now)
        assertEquals(ShotImport.MAX_PER_PASS, first.take.size)
        assertEquals((45L downTo 16L).toList(), first.take.map { it.mediaId })
        val second = ShotImport.plan(found, keys(first.take), now)
        assertEquals((15L downTo 1L).toList(), second.take.map { it.mediaId })
        assertTrue(ShotImport.plan(found, keys(first.take) + keys(second.take), now).isEmpty)
    }

    @Test
    fun skippedOnesCountTowardThePassLimit() {
        val found = (1L..40L).map { shot(it, size = if (it > 20) ShotImport.MAX_BYTES + 1 else 35_000) }
        val plan = ShotImport.plan(found, emptySet(), now)
        assertEquals(ShotImport.MAX_PER_PASS, plan.take.size + plan.skip.size)
        assertEquals(20, plan.skip.size)
        assertEquals(10, plan.take.size)
    }

    @Test
    fun tooBigOrTooWideIsSkippedWithoutReadingIt() {
        assertEquals(ShotImport.Skip.TOO_BIG, ShotImport.precheck(shot(1, size = 20L * 1024 * 1024 + 1)))
        assertNull(ShotImport.precheck(shot(1, size = 20L * 1024 * 1024)))
        assertEquals(ShotImport.Skip.TOO_WIDE, ShotImport.precheck(shot(1, w = 4097)))
        assertEquals(ShotImport.Skip.TOO_WIDE, ShotImport.precheck(shot(1, h = 4097)))
        assertNull(ShotImport.precheck(shot(1, w = 4096, h = 4096)))
        // MediaStore does not know the size yet: the decoder's header decides (tooWide).
        assertNull(ShotImport.precheck(shot(1, w = 0, h = 0)))
        assertTrue(ShotImport.tooWide(5000, 10))
        assertFalse(ShotImport.tooWide(4096, 4096))
        val plan = ShotImport.plan(listOf(shot(1), shot(2, size = ShotImport.MAX_BYTES + 1), shot(3, w = 8000)), emptySet(), now)
        assertEquals(listOf(1L), plan.take.map { it.mediaId })
        assertEquals(mapOf(3L to ShotImport.Skip.TOO_WIDE, 2L to ShotImport.Skip.TOO_BIG), plan.skip.associate { it.first.mediaId to it.second })
        assertEquals(setOf("too_big", "too_wide", "unreadable", "same_content"), ShotImport.Skip.entries.map { it.wire }.toSet())
    }

    @Test
    fun createdWhenTakenElseAddedElseModifiedElseNow() {
        assertEquals(1_700_000_000_123L, ShotImport.createdMs(shot(1, takenMs = 1_700_000_000_123L, addedS = 5, modifiedS = 6), now))
        assertEquals(1_700_000_005_000L, ShotImport.createdMs(shot(1, takenMs = 0, addedS = 1_700_000_005L, modifiedS = 6), now))
        assertEquals(1_700_000_006_000L, ShotImport.createdMs(shot(1, takenMs = 0, addedS = 0, modifiedS = 1_700_000_006L), now))
        assertEquals(now, ShotImport.createdMs(shot(1, takenMs = 0, addedS = 0, modifiedS = 0), now))
        // So it sorts where it belongs: taken time first.
        val older = shot(1, addedS = 1_700_000_900L, takenMs = 1_600_000_000_000L)
        val newer = shot(2, addedS = 1_700_000_000L)
        assertEquals(listOf(2L, 1L), ShotImport.plan(listOf(older, newer), emptySet(), now).take.map { it.mediaId })
    }

    // ---------- in the album like a photo ----------

    @Test
    fun aScreenshotIsAStoredOnlyPhotoThatCanBeAttached() {
        val reg = JSONObject(Protocol.itemRegistration(ItemMeta("i", Kinds.PHOTO, "agent", "t", Kinds.mime(Kinds.PHOTO), 1, "00", toBot = false)))
        assertEquals("photo", reg.getString("kind"))
        assertEquals("image/jpeg", reg.getString("mime"))
        assertFalse(reg.getBoolean("to_bot"))
        val entry = Album.group(listOf(AlbumPart("i", Kinds.PHOTO, 5, "/m/i", null, null, null, true, botId = "agent"))).single()
        assertTrue(Attach.allowed(entry))
        assertFalse(entry.isClip || entry.isRecording)
    }

    @Test
    fun theTitleIsInBothLanguages() {
        val zh = ResStrings.load("values-zh-rCN")
        val en = ResStrings.load("values")
        assertEquals("截图", zh.getValue("item_screenshot").value)
        assertEquals("screenshot", en.getValue("item_screenshot").value)
        for (k in listOf("item_screenshot", "setup_screenshots")) {
            assertTrue(k, en.getValue(k).value.isNotBlank() && zh.getValue(k).value.isNotBlank())
            assertEquals(k, en.getValue(k).value.lowercase(), en.getValue(k).value)
        }
    }
}
