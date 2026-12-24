package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MergeSetsTest {
    private val t0 = 1_750_000_000_000L

    private fun shot(n: Int, sec: Int, exposure: Double = 1.0 / 250, focal: Double = 24.0) =
        MergeShot("drive.$n", "DSC_$n.NEF", t0 + sec * 1000L, exposure, 8.0, 100, focal, "NIKKOR Z 24-70mm f/4 S")

    @Test
    fun `a bracket a second apart is an HDR set`() {
        val sets = MergeFinder.find(listOf(shot(1, 0, 1.0 / 1000), shot(2, 0, 1.0 / 250), shot(3, 1, 1.0 / 60)))
        assertEquals(listOf(FoundSet(MergeKind.HDR, listOf("drive.1", "drive.2", "drive.3"))), sets)
    }

    @Test
    fun `a burst at one exposure is no bracket and too few for a panorama`() {
        assertEquals(emptyList(), MergeFinder.find(listOf(shot(1, 0), shot(2, 0))))
    }

    @Test
    fun `a long bracket waits for its shutter time`() {
        // 4 s, then the next starts 5 s later: within the 4 s exposure plus a second
        val sets = MergeFinder.find(listOf(shot(1, 0, 4.0), shot(2, 5, 1.0), shot(3, 7, 0.25)))
        assertEquals(1, sets.size)
        assertEquals(3, sets[0].photos.size)
        // 10 s later is a new run
        assertEquals(emptyList(), MergeFinder.find(listOf(shot(1, 0, 1.0), shot(2, 10, 4.0))))
    }

    @Test
    fun `photos a few seconds apart at one focal length are a panorama`() {
        val sets = MergeFinder.find((1..5).map { shot(it, it * 3) })
        assertEquals(listOf(FoundSet(MergeKind.PANORAMA, (1..5).map { "drive.$it" })), sets)
        // a zoom change or a long pause ends it
        val split = MergeFinder.find((1..3).map { shot(it, it * 3) } + shot(4, 12, focal = 70.0) + (5..7).map { shot(it, 60 + it * 2) })
        assertEquals(listOf(listOf("drive.1", "drive.2", "drive.3"), listOf("drive.5", "drive.6", "drive.7")), split.map { it.photos })
    }

    @Test
    fun `brackets at several positions are an HDR panorama`() {
        val ev = listOf(1.0 / 1000, 1.0 / 250, 1.0 / 60)
        val shots = (0 until 9).map { shot(it + 1, it / 3 * 2, ev[it % 3]) }
        val sets = MergeFinder.find(shots)
        assertEquals(1, sets.size)
        assertEquals(MergeKind.PANORAMA, sets[0].kind)
        assertEquals(3, sets[0].bracket)
        assertEquals(9, sets[0].photos.size)
    }

    @Test
    fun `merged files and switched off kinds are left out`() {
        assertTrue(MergeFinder.isMergeResult("DSC_1-HDR.dng"))
        assertTrue(MergeFinder.isMergeResult("DSC_1-HDR-Pano.dng"))
        val bracket = listOf(shot(1, 0, 1.0 / 1000), shot(2, 0, 1.0 / 60))
        assertEquals(emptyList(), MergeFinder.find(bracket, hdr = false))
        val withResult = bracket + MergeShot("drive.9", "DSC_1-HDR.dng", t0, 1.0 / 250, 8.0, 100, 24.0, null)
        assertEquals(listOf("drive.1", "drive.2"), MergeFinder.find(withResult).single().photos)
    }

    @Test
    fun `records round trip`() {
        val set = MergeSet(
            MergeKind.PANORAMA, "drive.album", listOf("a", "b", "c"), foundAt = 5, decision = MergeDecision.MERGE, decisionAt = 7,
            leaveOut = listOf("c"), shape = "cylindrical", work = MergeWork.PREVIEWED, workAt = 6, preview = byteArrayOf(9, 8),
            previewOf = listOf("a", "b"), note = "about 90° wide",
        )
        val r = MergeRecord("sKEY", "dev", "Pixel 8", set = set)
        val back = assertNotNull(MergeRecord.decode(r.encode()))
        val s = assertNotNull(back.set)
        assertEquals(listOf("a", "b"), s.used)
        assertContentEquals(byteArrayOf(9, 8), s.preview)
        assertEquals(MergeDecision.MERGE, s.decision)
        assertEquals("cylindrical", s.shape)
        val album = MergeRecord("defaults", "dev", "Pixel 8", album = MergeAlbum(MergeAlbum.DEFAULTS, true, false, since = 3, modified = 4, device = "dev"))
        assertEquals(album.album, MergeRecord.decode(album.encode())?.album)
        assertNull(MergeRecord.decode("""{"format":"shutterkeep-merge","version":2}""".toByteArray()))
    }

    @Test
    fun `the newest decision and the newest work win on their own`() {
        val found = MergeSet(MergeKind.HDR, "alb", listOf("a", "b"), foundAt = 1, work = MergeWork.FOUND, workAt = 1)
        val worker = found.copy(work = MergeWork.PREVIEWED, workAt = 5, preview = byteArrayOf(1), previewOf = listOf("a", "b"))
        val user = found.copy(decision = MergeDecision.MERGE, decisionAt = 9)
        val state = MergeState.of(listOf(
            MergeRecord("k", "phone", "Phone", set = user.copy(work = MergeWork.FOUND, workAt = 1)),
            MergeRecord("k", "tablet", "Tablet", set = worker.copy(workDevice = "tablet")),
        ))
        val s = assertNotNull(state.sets["k"])
        assertEquals(MergeDecision.MERGE, s.decision)
        assertEquals(MergeWork.PREVIEWED, s.work)
        assertEquals(MergeStep.MERGE, s.nextStep(MergeAlbum("alb", true, true, whileCharging = false, modified = 1, device = "x"), charging = false))
        assertNull(s.nextStep(MergeAlbum("alb", true, true, whileCharging = true, modified = 1, device = "x"), charging = false))
    }

    @Test
    fun `album settings and the defaults for new albums`() {
        val state = MergeState.of(listOf(
            MergeRecord("defaults", "p", "P", album = MergeAlbum(MergeAlbum.DEFAULTS, true, true, since = 100, modified = 1, device = "p")),
            MergeRecord("a1", "p", "P", album = MergeAlbum("old", false, false, modified = 2, device = "p")),
        ))
        assertNotNull(state.settingsFor("new", firstTaken = 200))
        assertNull(state.settingsFor("older", firstTaken = 50))
        assertNull(state.settingsFor("old", firstTaken = 200))
    }

    @Test
    fun `a preview is made again when a photo is left out`() {
        val on = MergeAlbum("alb", true, true, modified = 1, device = "x")
        val s = MergeSet(MergeKind.PANORAMA, "alb", listOf("a", "b", "c"), work = MergeWork.PREVIEWED, workAt = 2, preview = byteArrayOf(1), previewOf = listOf("a", "b", "c"))
        assertNull(s.nextStep(on, charging = true))
        assertEquals(MergeStep.PREVIEW, s.copy(leaveOut = listOf("c"), decisionAt = 3).nextStep(on, charging = true))
        assertEquals(MergeStep.FORGET_PREVIEW, s.copy(decision = MergeDecision.SKIP, decisionAt = 3).nextStep(on, charging = true))
    }

    @Test
    fun `a set found again keeps its preview`() {
        val found = MergeSet(MergeKind.HDR, "alb", listOf("a", "b"), foundAt = 1, work = MergeWork.FOUND, workAt = 1)
        val state = MergeState.of(listOf(
            MergeRecord("k", "phone", "Phone", set = found.copy(foundAt = 20, workAt = 20)),
            MergeRecord("k", "lc", "LightCraft", set = found.copy(work = MergeWork.PREVIEWED, workAt = 5, preview = byteArrayOf(1), previewOf = listOf("a", "b"))),
        ))
        assertEquals(MergeWork.PREVIEWED, state.sets["k"]?.work)
        assertEquals(listOf("k"), state.asking("alb").map { it.first })
    }

    @Test
    fun `a preview dropped after Not this one is made again when that is taken back`() {
        val on = MergeAlbum("alb", true, true, modified = 1, device = "x")
        val dropped = MergeSet(MergeKind.HDR, "alb", listOf("a", "b"), decision = MergeDecision.SKIP, decisionAt = 3, work = MergeWork.PREVIEWED, workAt = 4)
        assertNull(dropped.nextStep(on, charging = true))
        assertEquals(MergeStep.PREVIEW, dropped.copy(decision = null, decisionAt = 5).nextStep(on, charging = true))
    }

    @Test
    fun `a merge asked for once more is made again, once`() {
        val made = MergeSet(MergeKind.HDR, "a", listOf("x", "y"), 0, 1, MergeDecision.MERGE, 2, work = MergeWork.DONE, workAt = 3, result = "dng", picture = "jpg")
        fun state(vararg s: MergeSet) = MergeState.of(s.mapIndexed { i, x -> MergeRecord.decode(MergeRecord("k", "dev$i", "", set = x).encode())!! }).sets.getValue("k")
        assertNull(state(made).nextStep(null, charging = true))
        val again = state(made, made.copy(work = MergeWork.FOUND, workAt = 1, decisionAt = 10, again = true))
        assertEquals(null to MergeStep.MERGE, again.result to again.nextStep(null, charging = true))
        val done = state(again.copy(work = MergeWork.DONE, workAt = 11, result = "dng2"))
        assertEquals("dng2" to null, done.result to done.nextStep(null, charging = true))
    }

    @Test
    fun `record ids name their key`() {
        val id = DriveSync.mergeRecordId("s0123", "device-1")
        assertTrue(id.startsWith(DriveSync.MERGE_PREFIX))
        assertEquals("s0123", DriveSync.mergeKeyOf(id))
        assertEquals(MergeSet.keyOf(MergeKind.HDR, listOf("b", "a")), MergeSet.keyOf(MergeKind.HDR, listOf("a", "b")))
    }

    @Test
    fun `a merge another device gave up on is free again after its time, not before`() {
        val set = MergeSet(MergeKind.HDR, "drive.album", listOf("drive.1", "drive.2"), decision = MergeDecision.MERGE, decisionAt = t0,
            work = MergeWork.MERGING, workAt = t0 + 1000, workUntil = t0 + 60_000, picture = "drive.9", workDevice = "dev-a", workDeviceName = "Phone")
        val read = assertNotNull(MergeRecord.decode(MergeRecord("s1", "dev-a", "Phone", set = set).encode())!!.set)
        assertEquals(t0 + 60_000, read.workUntil)
        assertNull(read.freed("dev-b", t0 + 59_000).nextStep(null, charging = true))
        assertEquals(MergeStep.MERGE, read.freed("dev-b", t0 + 60_000).nextStep(null, charging = true))
        assertEquals("drive.9", read.freed("dev-b", t0 + 60_000).picture, "whoever takes over knows of the picture already saved")
        // the device merging it decides for itself
        assertEquals(MergeWork.MERGING, read.freed("dev-a", t0 + 60_000).work)
        // a record of an app that doesn't know about this yet
        val old = read.copy(workUntil = 0)
        assertNull(old.freed("dev-b", t0 + 3_600_000).nextStep(null, charging = true))
        assertEquals(MergeStep.MERGE, old.freed("dev-b", t0 + 1000 + MERGE_LEASE_MS).nextStep(null, charging = true))
        // only a merge going on carries a time
        assertEquals(0, MergeRecord.decode(MergeRecord("s1", "dev-a", "Phone", set = set.copy(work = MergeWork.DONE)).encode())!!.set!!.workUntil)
    }
}
