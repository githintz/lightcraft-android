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
        val bracket = listOf(shot(1, 0, 1.0 / 1000), shot(2, 0, 1.0 / 250), shot(3, 0, 1.0 / 60))
        assertEquals(emptyList(), MergeFinder.find(bracket, hdr = false))
        val withResult = bracket + MergeShot("drive.9", "DSC_1-HDR.dng", t0, 1.0 / 250, 8.0, 100, 24.0, null)
        assertEquals(listOf("drive.1", "drive.2", "drive.3"), MergeFinder.find(withResult).single().photos)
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
        val s = MergeSet(MergeKind.PANORAMA, "alb", listOf("a", "b", "c"), work = MergeWork.PREVIEWED, checked = PanoramaCheck.RULES, workAt = 2, preview = byteArrayOf(1), previewOf = listOf("a", "b", "c"))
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

    // ---- brackets, and what only looks like one

    private fun at(second: Int, ev: Double, name: String = "DSC_%04d.NEF".format(second), flag: Boolean? = null, bias: Double? = null, camera: String? = "Z 8") =
        MergeShot(name, name, t0 + second * 1000L, Math.pow(2.0, ev) / 100, 8.0, 100, 24.0, "Z 24-70", camera, flag, bias)

    private fun groups(vararg s: MergeShot) = MergeFinder.groups(s.toList()).map { g -> g.shots.map { it.id.takeLast(8).take(4) }.joinToString(" ") + (if (g.sure) "!" else "") + (if (g.closed) "" else " …") }

    /** A shot of a session in aperture priority: the camera chooses time and sensitivity. */
    private fun auto(second: Int, ev: Double, iso: Int = 100, bias: Double? = 0.0, flag: Boolean? = false) =
        MergeShot("p$second", "DSC_%04d.NEF".format(second), t0 + second * 1000L, Math.pow(2.0, ev) / 100 * 100 / iso, 2.8, iso, 85.0, "Z 85", "Z 8", flag, bias)

    private fun found(vararg s: MergeShot, panoramas: Boolean = false) = MergeFinder.find(s.toList(), panoramas = panoramas).map { it.kind to it.photos }

    @Test
    fun `portraits at slightly different exposures are no HDR set`() {
        // what the owner was asked about: eight shots, the light between -0.3 and +0.4
        val evs = listOf(0.0, 0.1, -0.3, 0.4, 0.0, 0.2, -0.2, 0.3)
        assertEquals(emptyList(), found(*evs.mapIndexed { i, e -> auto(i, e) }.toTypedArray()))
        assertEquals(emptyList(), found(*evs.mapIndexed { i, e -> auto(i, e, bias = null, flag = null) }.toTypedArray()))
        // a cloud goes by: a stop and more, but by no steps
        assertEquals(emptyList(), found(auto(0, 0.0), auto(1, 0.6), auto(2, 1.9), auto(3, 2.1)))
        // the exposure compensation was turned a little between two shots
        assertEquals(emptyList(), found(auto(0, 0.0, bias = 0.0), auto(1, 0.7, bias = 0.7)))
        // even steps by chance, made with the sensitivity
        assertEquals(emptyList(), found(auto(0, 0.0, iso = 100, bias = null), auto(1, 1.0, iso = 200, bias = null), auto(2, 2.0, iso = 400, bias = null)))
        // two shots a stop apart that nothing says belong together
        assertEquals(emptyList(), found(auto(0, 0.0), auto(1, 1.0)))
    }

    @Test
    fun `real brackets are found, however they were made`() {
        val three = listOf("p0", "p1", "p2")
        assertEquals(listOf(MergeKind.HDR to three), found(auto(0, 0.0, flag = true), auto(1, -0.7, flag = true), auto(2, 0.7, flag = true)), "the camera's own bracketing")
        assertEquals(listOf(MergeKind.HDR to three), found(auto(0, 0.0), auto(1, -1.0, bias = -1.0), auto(2, 1.0, bias = 1.0)), "exposure compensation")
        assertEquals(listOf(MergeKind.HDR to three), found(auto(0, -2.0), auto(1, 0.0), auto(2, 2.0)), "the shutter turned by hand, one way")
        assertEquals(listOf(MergeKind.HDR to listOf("p0", "p1")), found(auto(0, 0.0), auto(1, 2.0, bias = 2.0)), "two shots")
    }

    @Test
    fun `a bracket among other shots is found without them`() {
        val run = listOf(auto(0, 0.1), auto(1, 0.3), auto(2, 0.0, flag = true), auto(3, -2.0, flag = true), auto(4, 2.0, flag = true), auto(5, 0.2), auto(6, 0.1))
        assertEquals(listOf(MergeKind.HDR to listOf("p2", "p3", "p4")), found(*run.toTypedArray()))
        // two brackets one after the other are two sets
        val two = (0..5).map { auto(it, listOf(0.0, -2.0, 2.0)[it % 3], flag = true) }
        assertEquals(listOf(listOf("p0", "p1", "p2"), listOf("p3", "p4", "p5")), found(*two.toTypedArray()).map { it.second })
        // which may be one HDR panorama; when that turned out to be none, they are two sets again
        val pano = MergeFinder.find(two).single()
        assertEquals(MergeKind.PANORAMA to 3, pano.kind to pano.bracket)
        assertEquals(listOf(MergeKind.HDR, MergeKind.HDR), MergeFinder.find(two, refused = setOf(pano.key)).map { it.kind })
    }

    @Test
    fun `a burst is not looked at as a panorama`() {
        fun s(i: Int, ms: Long) = auto(i, 0.0).copy(taken = t0 + i * ms)
        assertEquals(emptyList(), MergeFinder.find((0..9).map { s(it, 100) }))
        assertEquals(listOf(MergeKind.PANORAMA), MergeFinder.find((0..4).map { s(it, 1000) }).map { it.kind })
    }

    @Test
    fun `a suggested panorama is looked at again under newer rules unless it was answered`() {
        fun info(s: String) = kotlinx.serialization.json.Json.parseToJsonElement(s) as kotlinx.serialization.json.JsonObject
        assertEquals(PanoramaCheck.Verdict(PanoramaCheck.RULES, null), PanoramaCheck.of(info("""{"sweep":{"fault":null,"new":1.0}}""")))
        assertEquals("The photos show the same scene again", PanoramaCheck.of(info("""{"sweep":{"fault":"nothingNew"}}""")).why)
        assertNotNull(PanoramaCheck.of(info("""{"sweep":{"fault":"something new"}}""")).why)
        assertEquals(0, PanoramaCheck.of(info("{}")).rules)

        val old = MergeSet(MergeKind.PANORAMA, "alb", listOf("a", "b", "c"), work = MergeWork.PREVIEWED, workAt = t0, preview = byteArrayOf(1), previewOf = listOf("a", "b", "c"))
        fun state(s: MergeSet) = MergeState.of(listOf(MergeRecord.decode(MergeRecord("k", "d", "Phone", set = s).encode())!!))
        assertTrue(old.needsPreview)
        assertEquals(emptyList(), state(old).asking("alb"))
        val checked = old.copy(checked = PanoramaCheck.RULES)
        assertEquals(listOf("k"), state(checked).asking("alb").map { it.first })
        assertTrue(!old.copy(decision = MergeDecision.SKIP, decisionAt = t0 + 1).needsPreview)
        assertTrue(!old.copy(kind = MergeKind.HDR).needsPreview)
    }

    @Test
    fun `brackets one after the other are told apart, and so is a burst`() {
        val three = listOf(0.0, -2.0, 2.0)
        assertEquals(listOf("0010 0011 0012!", "0013 0014 0015! …"), groups(*(0..5).map { at(10 + it, three[it % 3], bias = three[it % 3]) }.toTypedArray()))
        assertEquals(listOf("0010", "0011", "0012 …"), groups(at(10, 0.0), at(11, 0.0), at(12, 0.0)))
        // a pause ends a bracket too
        assertEquals(listOf("0010 0011!", "0020 …"), groups(at(10, 0.0, bias = 0.0), at(11, -1.0, bias = -1.0), at(20, 1.0, bias = 1.0)))
        // another camera at the same moment takes no part in it
        assertEquals(
            listOf("0010 0011 0012! …", "0110 0111 …").toSet(),
            groups(at(10, 0.0, bias = 0.0), at(10, 0.0, "DSC_0110.NEF", camera = "Z 6"), at(11, -2.0, bias = -2.0), at(11, 0.7, "DSC_0111.NEF", camera = "Z 6"), at(12, 2.0, bias = 2.0)).toSet(),
        )
    }

    @Test
    fun `light that changes during a burst is no bracket`() {
        // exposure compensation as it was all along: the camera only followed the light
        assertEquals(listOf("0010 0011 0012 …"), groups(at(10, 0.0, bias = 0.3), at(11, 1.0, bias = 0.3), at(12, 2.0, bias = 0.3)))
        assertEquals(listOf("0010 0011 …"), groups(at(10, 0.0, bias = 0.0, flag = false), at(11, 0.7, bias = 0.0, flag = false)))
        // the camera said that it was bracketing, or the steps are a bracket's
        assertEquals(listOf("0010 0011! …"), groups(at(10, 0.0, flag = true), at(11, 0.7, flag = true)))
        assertEquals(listOf("0010 0011 0012! …"), groups(at(10, 0.0), at(11, -1.0), at(12, 1.0)))
        // no steps at all
        assertEquals(listOf("0010 0011 0012 …"), groups(at(10, 0.0, bias = 0.0), at(11, -3.0, bias = -1.0), at(12, 0.6, bias = 0.3)))
        assertTrue(MergeFinder.groups(listOf(at(10, 0.0, flag = true))).single().bracketed)
    }

    @Test
    fun `the middle shot is the one between the darker and the brighter ones`() {
        assertEquals("a", MergeFinder.middle(listOf(at(1, 0.0, "a"), at(2, -2.0, "b"), at(3, 2.0, "c")))?.id)
        assertEquals("b", MergeFinder.middle(listOf(at(1, 0.0, "a"), at(2, -2.0, "b")))?.id)
        assertNull(MergeFinder.middle(emptyList()))
    }

    @Test
    fun `a set a rolling album decided is left to the server for ten minutes, and the user's answer stays above it`() {
        val auto = MergeSet(MergeKind.HDR, "alb", listOf("a", "b"), decision = MergeDecision.MERGE, decisionAt = t0, auto = AutoMerge(AutoMerge.HIGH, server = true))
        val start = ServerStart("my-photos-1", "us-central1", "worker", "starter@my-photos-1.iam.gserviceaccount.com", byteArrayOf(1))
        fun state(set: MergeSet, server: MergeServer) = MergeState.of(listOf(MergeRecord("k", "phone", "", set = set), MergeRecord(MergeServer.KEY, "srv", "", server = server)).map { MergeRecord.decode(it.encode())!! })
        val s = state(auto, MergeServer(start, setAt = 1, awake = 0, sets = true))
        val set = s.sets.getValue("k")
        assertEquals(auto.auto, set.auto)
        assertEquals("high", set.deghost)
        assertEquals(MergeStep.MERGE, set.nextStep(null, charging = true))
        assertEquals(t0 + SERVER_DEVELOP_WAIT_MS, s.serverHas(set))
        // made on a phone, or by a server that doesn't know these yet: at once
        assertEquals(0, s.serverHas(set.copy(auto = AutoMerge())))
        assertEquals(0, state(auto, MergeServer(start, setAt = 1, awake = 0)).let { it.serverHas(it.sets.getValue("k")) })
        // Undo merge, at the same moment even
        val undone = MergeState.of(listOf(MergeRecord("k", "phone", "", set = auto), MergeRecord("k", "aa", "", set = auto.copy(auto = null, decision = MergeDecision.SKIP))))
        assertEquals(MergeDecision.SKIP to null, undone.sets.getValue("k").let { it.decision to it.auto })
        assertEquals("low", undone.sets.getValue("k").deghost)
    }
}
