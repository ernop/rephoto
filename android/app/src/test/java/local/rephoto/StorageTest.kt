package local.rephoto

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageTest {
    private fun tempDir(): File = Files.createTempDirectory("rephoto-storage-test").toFile().apply { deleteOnExit() }

    @Test
    fun writeAtomicallyPreservesExistingFileOnFailureAndSupportsLegacyBakRead() {
        val dir = tempDir()
        val target = File(dir, "marks.json")
        writeAtomically(target) { it.write("{\"ok\":1}".toByteArray()) }
        assertEquals("{\"ok\":1}", openReadable(target)!!.readText())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".part") })

        val failed = runCatching {
            writeAtomically(target) { out ->
                out.write("{\"partial\":".toByteArray())
                throw IOException("simulated disk full")
            }
        }
        assertTrue(failed.isFailure)
        assertEquals("{\"ok\":1}", target.readText())
        assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".part") })

        val bakOnly = File(dir, "retakes.json")
        val bak = File(dir, "retakes.json.bak").apply { writeText("[]") }
        assertEquals(bak, openReadable(bakOnly))
        assertNull(openReadable(File(dir, "missing.json")))
        dir.deleteRecursively()
    }

    @Test
    fun reconcileCleansZeroByteAndTempFilesAndRebuildsCorruptIndex() {
        val dir = tempDir()
        val originals = File(dir, "photos").apply { mkdirs() }
        val thumbs = File(dir, "thumbs").apply { mkdirs() }
        val index = File(dir, "photo-cache.json")

        File(originals, "aaa.jpg").writeBytes(ByteArray(1200) { 1 })
        File(originals, "bbb.jpg").writeBytes(ByteArray(800) { 2 })
        File(originals, "zero.jpg").writeBytes(ByteArray(0))
        File(originals, "aaa.jpg.dl-1.part").writeBytes(ByteArray(500))
        File(originals, "old.jpg.new").writeBytes(ByteArray(100))

        File(thumbs, "aaa.jpg").writeBytes(ByteArray(200) { 3 })
        File(thumbs, "zero.jpg").writeBytes(ByteArray(0))
        File(thumbs, "bad.jpg.1.part").writeBytes(ByteArray(50))

        PhotoCache.save(
            index,
            PhotoCacheState(
                shrinkDone = true,
                entries = mapOf("aaa" to CachedPhoto(bytes = 1200L, usedAt = 42L, shrunk = true)),
            ),
        )

        val snap = PhotoCache.reconcile(originals, thumbs, index, nowMs = 999L)
        assertTrue(snap.state.shrinkDone)
        assertEquals(2_000L, snap.totalBytes)
        assertEquals(2, snap.removedZeroByteFiles)
        assertEquals(setOf("aaa", "bbb"), snap.state.entries.keys)
        assertEquals(CachedPhoto(bytes = 1200L, usedAt = 42L, shrunk = true), snap.state.entries["aaa"])
        assertFalse(snap.state.entries.getValue("bbb").shrunk)
        assertEquals(setOf("aaa"), snap.thumbs)
        assertFalse(File(originals, "zero.jpg").exists())
        assertFalse(File(originals, "aaa.jpg.dl-1.part").exists())
        assertFalse(File(originals, "old.jpg.new").exists())
        assertFalse(File(thumbs, "zero.jpg").exists())
        assertFalse(File(thumbs, "bad.jpg.1.part").exists())

        index.writeText("{not json")
        val rebuilt = PhotoCache.reconcile(originals, thumbs, index, nowMs = 777L)
        assertFalse(rebuilt.state.shrinkDone)
        assertEquals(setOf("aaa", "bbb"), rebuilt.state.entries.keys)
        assertEquals(2_000L, rebuilt.totalBytes)
        dir.deleteRecursively()
    }

    @Test
    fun planEvictionRespectsCapFreeSpaceAndPinnedItems() {
        val entries = mapOf(
            "pinned_old" to CachedPhoto(bytes = 900L, usedAt = 1L, shrunk = true),
            "old1" to CachedPhoto(bytes = 400L, usedAt = 10L, shrunk = true),
            "old2" to CachedPhoto(bytes = 400L, usedAt = 20L, shrunk = true),
            "recent" to CachedPhoto(bytes = 400L, usedAt = 30L, shrunk = true),
        )
        assertEquals(
            emptyList<String>(),
            PhotoCache.planEviction(entries, setOf("pinned_old"), usableSpaceBytes = 1_000L, maxBytes = 2_500L, targetBytes = 2_000L, minFreeBytes = 500L),
        )
        assertEquals(
            listOf("old1", "old2"),
            PhotoCache.planEviction(entries, setOf("pinned_old"), usableSpaceBytes = 1_000L, maxBytes = 2_000L, targetBytes = 1_400L, minFreeBytes = 500L),
        )
        assertEquals(
            listOf("old1", "old2"),
            PhotoCache.planEviction(entries, setOf("pinned_old"), usableSpaceBytes = 300L, maxBytes = 5_000L, targetBytes = 4_000L, minFreeBytes = 1_000L),
        )
    }

    @Test
    fun planOrphanCleanupDropsSkippedUnlistedAndUnusedAlignedWhileGuardingEmptyListing() {
        val originals = setOf("listed", "skipped", "dropped", "fav")
        val thumbs = setOf("listed", "skipped", "dropped", "fav")
        val aligned = setOf("r1", "r_dead", "r_aligning")

        val normal = PhotoCache.planOrphanCleanup(
            originals = originals,
            thumbs = thumbs,
            alignedIds = aligned,
            listedShas = setOf("listed"),
            skippedShas = setOf("skipped"),
            pinnedShas = setOf("fav"),
            activeRetakeIds = setOf("r1"),
            aligningIds = setOf("r_aligning"),
        )
        assertEquals(setOf("skipped", "dropped"), normal.dropPhotos)
        assertEquals(setOf("skipped", "dropped"), normal.dropThumbs)
        assertEquals(setOf("r_dead"), normal.dropAligned)

        val noListingYet = PhotoCache.planOrphanCleanup(
            originals = originals,
            thumbs = thumbs,
            alignedIds = aligned,
            listedShas = emptySet(),
            skippedShas = setOf("skipped"),
            pinnedShas = setOf("fav"),
            activeRetakeIds = setOf("r1"),
            aligningIds = setOf("r_aligning"),
        )
        assertEquals(setOf("skipped"), noListingYet.dropPhotos)
        assertEquals(setOf("skipped"), noListingYet.dropThumbs)
    }

    @Test
    fun sweepTempFilesCleansPartFilesAndStaleCameraTempsOnlyOnColdStart() {
        val dir = tempDir()
        val cacheDir = File(dir, "cache").apply { mkdirs() }
        val filesDir = File(dir, "files").apply { mkdirs() }
        val staleShot = File(cacheDir, "shot-1.jpg").apply { writeText("x") }
        val staleSpot = File(cacheDir, "spot-2.jpg").apply { writeText("y") }
        val leftPart = File(filesDir, "photos.json.3.part").apply { writeText("z") }
        val realJson = File(filesDir, "retakes.json").apply { writeText("[]") }

        PhotoCache.sweepTempFiles(listOf(filesDir), cacheDir, cleanCameraTemps = false)
        assertFalse(leftPart.exists())
        assertTrue(staleShot.exists())
        assertTrue(staleSpot.exists())
        assertTrue(realJson.exists())

        PhotoCache.sweepTempFiles(listOf(filesDir), cacheDir, cleanCameraTemps = true)
        assertFalse(staleShot.exists())
        assertFalse(staleSpot.exists())
        assertTrue(realJson.exists())
        dir.deleteRecursively()
    }

    @Test
    fun scanPushedListingExtractsTrailingMetaAndRejectsMalformedJson() {
        val valid = """
            {"made": "2026-11-30T12:00:00-08:00", "tiles": "t", "b2_user_agent": "u",
             "photos": [{"sha256": "aa", "b2_file_id": "4_aa", "lat": 37.4, "lng": -122.1, "taken": "2020-01-01T00:00:00Z", "width": 100, "height": 100, "size": 1}],
             "marks": {"bb": {"favorite": true, "favorite_at": 100, "skipped": false, "skipped_at": null}},
             "not_matches": [["aa", "IMG_1.jpg"]]}
        """.trimIndent()
        val scan = scanPushedListing({ ByteArrayInputStream(valid.toByteArray()) }, setOf("aa", "bb"))
        assertTrue(scan.hasPhotos)
        assertEquals(setOf("bb"), scan.missingChosen)
        assertEquals(true, scan.marks.getValue("bb").favorite)
        assertEquals(listOf(listOf("aa", "IMG_1.jpg")), scan.notMatches)

        val missingPhotos = """{"made": "x", "marks": {}}"""
        val err1 = runCatching { scanPushedListing({ ByteArrayInputStream(missingPhotos.toByteArray()) }, emptySet()) }
        assertTrue(err1.isFailure)

        val truncated = """{"made": "x", "photos": [{"sha256": "aa""""
        val err2 = runCatching { scanPushedListing({ ByteArrayInputStream(truncated.toByteArray()) }, emptySet()) }
        assertTrue(err2.isFailure)
    }
}
