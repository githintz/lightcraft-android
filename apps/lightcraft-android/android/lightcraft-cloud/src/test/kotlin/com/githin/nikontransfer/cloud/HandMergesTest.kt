package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Merges started by hand beside the ones Shutterkeep finds (`docs/MANUAL_MERGE_PLAN.md` › Rules against conflicts). */
@OptIn(StorageManagerApi::class)
class HandMergesTest {
    @TempDir
    lateinit var temp: File
    private var clock = 1_000_000L

    // ---- the rules, whatever order the records are read in

    private fun set(vararg photos: String, kind: MergeKind = MergeKind.HDR) = MergeSet(kind, "alb", photos.toList(), foundAt = 1, work = MergeWork.FOUND, workAt = 1)
    private fun MergeSet.record(device: String) = MergeRecord(MergeSet.keyOf(kind, photos), device, device, set = copy(workDevice = device, workDeviceName = device))
    private fun MergeSet.merge(at: Long) = copy(decision = MergeDecision.MERGE, decisionAt = at)
    private fun MergeSet.done(at: Long, file: String) = copy(work = MergeWork.DONE, workAt = at, result = "$file.dng", picture = "$file.jpg")
    private fun MergeSet.previewed(at: Long) = copy(work = MergeWork.PREVIEWED, workAt = at, preview = byteArrayOf(1), previewOf = photos)

    private fun <T> orders(of: List<T>): List<List<T>> = if (of.size < 2) listOf(of) else of.indices.flatMap { i -> orders(of - listOf(of[i]).toSet()).map { listOf(of[i]) + it } }

    private fun every(vararg records: MergeRecord, check: (MergeState) -> Unit) = orders(records.toList()).forEach { check(MergeState.of(it)) }

    private val on = MergeAlbum("alb", true, true, whileCharging = false, modified = 1, device = "x")

    @Test
    fun `the photos of a waiting set chosen by hand answer that set`() {
        val waiting = set("a", "b", "c").previewed(3)
        every(waiting.record("found"), set("c", "b", "a").merge(5).record("hand")) { s ->
            assertEquals(1, s.sets.size)
            assertEquals(emptyList(), s.asking("alb"))
            assertEquals(MergeStep.MERGE, s.sets.values.single().nextStep(on, charging = false))
        }
    }

    @Test
    fun `a waiting set that shares photos is neither asked about nor previewed, and is back when the other is undone`() {
        val waiting = set("a", "b", "c", "d", "e")
        val hand = set("b", "c", "d").merge(5)
        val key = MergeSet.keyOf(MergeKind.HDR, waiting.photos)
        every(waiting.previewed(3).record("lc"), waiting.record("found"), hand.record("hand")) { s ->
            assertEquals(MergeSet.keyOf(MergeKind.HDR, hand.photos), s.sets[key]?.coveredBy)
            assertEquals(emptyList(), s.asking("alb"))
            assertNull(s.sets[key]!!.nextStep(on, charging = true))
        }
        every(waiting.record("found"), hand.record("hand")) { s -> assertNull(s.sets[key]!!.nextStep(on, charging = true), "no preview of it either") }
        every(waiting.previewed(3).record("lc"), hand.copy(decision = MergeDecision.SKIP, decisionAt = 9).record("hand")) { s ->
            assertEquals(listOf(key), s.asking("alb").map { it.first })
        }
    }

    @Test
    fun `of two answers that share photos the one by hand counts, then the newest, then the key`() {
        val auto = set("a", "b", "c").merge(50).copy(auto = AutoMerge())
        val hand = set("b", "c", "d").merge(5)
        every(auto.record("sk"), hand.record("lc")) { s ->
            assertNull(s.sets.values.single { it.auto == null }.coveredBy)
            assertNotNull(s.sets.values.single { it.auto != null }.coveredBy)
            assertEquals(1, s.sets.values.count { it.nextStep(on, charging = true) == MergeStep.MERGE })
        }
        val other = set("a", "b").merge(6)
        every(hand.record("lc"), other.record("tablet")) { s -> assertEquals(listOf("a", "b"), s.sets.values.single { it.coveredBy == null }.photos) }
        val same = set("a", "b").merge(5)
        val first = minOf(MergeSet.keyOf(MergeKind.HDR, hand.photos), MergeSet.keyOf(MergeKind.HDR, same.photos))
        every(hand.record("lc"), same.record("tablet")) { s -> assertEquals(first, s.sets.entries.single { it.value.coveredBy == null }.key) }
    }

    @Test
    fun `a photo may be in an HDR and in a panorama`() {
        every(set("a", "b", "c").merge(5).record("x"), set("a", "b", "c", kind = MergeKind.PANORAMA).merge(6).record("x")) { s ->
            assertTrue(s.sets.values.all { it.coveredBy == null && it.nextStep(on, charging = true) == MergeStep.MERGE })
        }
    }

    @Test
    fun `photos left out of a set are free for another`() {
        every(set("a", "b", "c").merge(5).copy(leaveOut = listOf("c")).record("x"), set("c", "d").merge(6).record("y")) { s -> assertTrue(s.sets.values.all { it.coveredBy == null }) }
    }

    @Test
    fun `the choices go into the record and older ones are read as before`() {
        val s = set("a", "b", "c", kind = MergeKind.PANORAMA).merge(5).copy(movement = "high", edges = "fill", replaces = listOf("x", "y"), onPhone = true, bracket = 3)
        val back = assertNotNull(MergeRecord.decode(s.record("d").encode())?.set)
        assertEquals("high" to "fill", back.deghost to back.edges)
        assertEquals(listOf("x", "y") to true, back.replaces to back.onPhone)
        assertTrue(back.chosen)
        val old = assertNotNull(MergeRecord.decode(set("a", "b").merge(5).record("d").encode())?.set)
        assertEquals("low", old.deghost)
        assertTrue(!old.chosen && !old.onPhone && old.edges == null && old.replaces.isEmpty())
    }

    @Test
    fun `only a server that knows the choices is left a merge started by hand`() {
        val start = ServerStart("proj", "region", "job", "a@b.iam.gserviceaccount.com", ByteArray(1))
        fun state(s: MergeSet, hand: Boolean) = MergeState(mapOf("k" to s), emptyMap(), MergeServer(start, setAt = 1, hand = hand, device = "srv"))
        val s = set("a", "b").merge(1_000)
        assertTrue(state(s, false).serverHas(s) > 0, "as before")
        assertEquals(0, s.copy(onPhone = true).let { state(it, true).serverHas(it) })
        assertEquals(0, s.copy(movement = "high").let { state(it, false).serverHas(it) })
        assertTrue(s.copy(movement = "high").let { state(it, true).serverHas(it) } > 0)
        assertEquals(0, s.copy(replaces = listOf("x")).let { state(it, false).serverHas(it) })
    }

    // ---- what chosen photos look like

    private fun shot(n: Int, sec: Int, exposure: Double = 1.0 / 250) = MergeShot("$n", "DSC_$n.NEF", 1_750_000_000_000L + sec * 1000L, exposure, 8.0, 100, 24.0, "lens", "Z 8")

    @Test
    fun `the kind is suggested from the exposures`() {
        val b = listOf(1.0 / 1000, 1.0 / 250, 1.0 / 60)
        assertEquals(MergeKind.HDR, MergeChoice.suggest(b.mapIndexed { i, e -> shot(i, 0, e) })?.kind)
        assertEquals(MergeKind.PANORAMA to 0, MergeChoice.suggest((1..4).map { shot(it, it * 2) })?.let { it.kind to it.bracket })
        assertEquals(MergeKind.PANORAMA to 3, MergeChoice.suggest((0 until 6).map { shot(it, it / 3 * 3, b[it % 3]) })?.let { it.kind to it.bracket })
        assertNull(MergeChoice.suggest(listOf(shot(1, 0), shot(2, 0).copy(exposure = null))))
        assertTrue(MergeChoice.together((1..4).map { shot(it, it * 2) }))
        assertTrue(!MergeChoice.together(listOf(shot(1, 0), shot(2, 60))))
        assertTrue(MergeChoice.together(listOf(shot(1, 0, 30.0), shot(2, 31, 15.0))))
    }

    @Test
    fun `shots of a bracket left out are found`() {
        val five = listOf(1.0 / 4000, 1.0 / 1000, 1.0 / 250, 1.0 / 60, 1.0 / 15).mapIndexed { i, e -> shot(i, 0, e) }
        val next = five.map { it.copy(id = "n" + it.id, name = "DSC_9${it.id}.NEF", taken = it.taken + 1_000) }
        assertEquals(listOf("0", "4"), MergeChoice.missing(five.subList(1, 4), five + next).map { it.id })
        assertEquals(emptyList(), MergeChoice.missing(five, five + next))
        assertEquals(listOf("−4", "−2", "0", "+2", "+4").size, MergeChoice.stops(five).filterNotNull().size)
        assertEquals("0", MergeChoice.stops(five)[2])
    }

    // ---- one library, two devices

    private fun library(): File = File(temp, "library").also { dest -> if (!dest.exists()) File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest) }

    private inner class Device(name: String) {
        val sync = DriveSync.open(
            Vault.open(File(library(), "acct-a/vault.enc").readBytes(), "correct horse battery"), "dev-$name-00000001", File(temp, name),
            { s -> if (s.provider == "folder") FolderProvider(File(library(), s.id), s.label, File(library(), "plain-${s.id}")) else null },
        ).also { it.pull() }
        val book = MergeBook(sync, name)
        val hands = HandMerges(book) { clock }
        fun state() = book.state()
        fun <T> turn(block: Device.() -> T): T { clock += 1_000; sync.pull(); return block().also { sync.save() } }
        fun file(name: String, seed: Int) = PhotoFile(name, ByteArraySource(ByteArray(900) { (it * 31 + seed).toByte() }), LocalDate.of(2026, 6, 14))
        fun alive(id: String?) = id != null && sync.manifest.get(id)?.trashed == false

        /** The merge as an app makes it: the picture first, then the DNG. */
        fun make(key: String, seed: Int): Pair<String, String> {
            val s = state().sets[key]!!
            book.writeSet(key, book.working(key)!!.copy(work = MergeWork.MERGING, workAt = clock, workUntil = clock + 100_000))
            val pic = sync.uploadEdited(s.used.first(), file("M-HDR.jpg", seed), UploadOptions()).entryId
            val dng = sync.uploadMerged(s.used.first(), file("M-HDR.dng", seed + 1), UploadOptions()).entryId
            hands.finish(key, book.working(key)!!.copy(work = MergeWork.DONE, workAt = clock + 1, progress = null, result = dng, picture = pic))
            return dng to pic
        }
    }

    /** Five photos of one album in the library. */
    private fun photos(d: Device): List<String> = d.turn {
        val folder = sync.upload(file("P0.NEF", 100), UploadOptions(folder = "Shoot")).entryId
        listOf(folder) + (1..4).map { sync.upload(file("P$it.NEF", 100 + it), UploadOptions(folder = "Shoot")).entryId }
    }

    private val low = MergeChoices(MergeKind.HDR)
    private fun Device.begin(photos: List<String>, c: MergeChoices = low) = hands.begin("alb", photos, c, onServer = false, preview = byteArrayOf(5), note = "−2 to +2 EV", lease = 100_000)

    @Test
    fun `merged by hand, made again with other choices, stopped, and undone`() {
        val phone = Device("phone")
        val p = photos(phone)
        val three = p.subList(1, 4)
        val key = phone.turn { begin(three) }
        assertEquals(MergeWork.MERGING, phone.state().sets[key]?.work, "this phone has it from the start")
        val (dng, pic) = phone.turn { make(key, 1) }
        assertEquals(dng, phone.state().sets[key]?.result)

        // again: the old one stays until the new one is saved
        phone.turn { begin(three, low.copy(movement = "high")) }
        assertEquals(listOf(dng, pic), phone.state().sets[key]?.replaces)
        assertTrue(phone.alive(dng) && phone.alive(pic))
        // stopped: as it was
        assertTrue(phone.turn { hands.stop(key) })
        phone.state().sets[key]!!.let { assertEquals(Triple(MergeWork.DONE, dng, pic), Triple(it.work, it.result, it.picture)) }
        assertTrue(phone.alive(dng) && phone.alive(pic))
        assertTrue(!phone.turn { hands.stop(key) }, "nothing to stop")

        phone.turn { begin(three, low.copy(movement = "high")) }
        assertEquals("high", phone.state().sets[key]?.deghost)
        val (dng2, pic2) = phone.turn { make(key, 11) }
        assertTrue(!phone.alive(dng) && !phone.alive(pic) && phone.alive(dng2) && phone.alive(pic2))

        phone.turn { hands.undo(key) }
        assertTrue(!phone.alive(dng2) && !phone.alive(pic2))
        assertNull(phone.state().sets[key]!!.nextStep(on, charging = true))
        assertTrue(p.all { phone.alive(it) }, "the photos themselves are never touched")

        // asked for once more: made once more (gap 4 of the plan)
        phone.turn { begin(three) }
        assertEquals(MergeStep.MERGE, phone.state().sets[key]!!.copy(work = MergeWork.PREVIEWED).nextStep(on, charging = true))
        val (dng3, _) = phone.turn { make(key, 21) }
        assertTrue(phone.alive(dng3))
        assertEquals(dng3, phone.state().sets[key]?.result)
        assertTrue(phone.turn { hands.mine(key) })
    }

    @Test
    fun `a merge of other photos takes the place of the old one only when it is saved`() {
        val phone = Device("phone")
        val p = photos(phone)
        val old = phone.turn { begin(p) }
        val (dng, pic) = phone.turn { make(old, 1) }
        val new = phone.turn {
            assertEquals(1, hands.look(MergeKind.HDR, p.subList(1, 4)).merged.size)
            begin(p.subList(1, 4))
        }
        assertTrue(phone.alive(dng) && phone.alive(pic))
        assertTrue(phone.turn { hands.stop(new) })
        assertNull(phone.state().sets[old]?.coveredBy)
        assertEquals(dng, phone.state().sets[old]?.result)

        phone.turn { begin(p.subList(1, 4)) }
        phone.turn { make(new, 11) }
        assertTrue(!phone.alive(dng) && !phone.alive(pic))
        assertEquals(MergeDecision.SKIP, phone.state().sets[old]?.decision)
        // and undone, nothing of either is left
        phone.turn { hands.undo(new) }
        assertTrue(phone.state().sets.values.none { it.decision == MergeDecision.MERGE })
    }

    @Test
    fun `a set Shutterkeep found waits again when its merge is stopped`() {
        val keep = Device("keep")
        val p = photos(keep)
        val key = MergeSet.keyOf(MergeKind.HDR, p)
        keep.turn { book.writeSet(key, MergeSet(MergeKind.HDR, "alb", p, foundAt = clock, work = MergeWork.FOUND, workAt = clock)) }
        val phone = Device("phone")
        phone.turn {
            assertEquals(5, hands.look(MergeKind.HDR, p.subList(1, 4)).larger?.photos?.size)
            assertEquals(key, begin(p))
        }
        phone.turn { hands.stop(key) }
        assertEquals(listOf(key), phone.state().asking("alb").map { it.first })
        assertEquals(MergeWork.PREVIEWED, phone.state().sets[key]?.work)
    }

    @Test
    fun `what another device merges now isn't begun twice`() {
        val phone = Device("phone")
        val p = photos(phone)
        val key = phone.turn { begin(p.subList(0, 3)) }
        val tablet = Device("tablet")
        tablet.turn {
            assertNotNull(hands.look(MergeKind.HDR, p.subList(1, 4)).busy)
            assertFailsWith<IllegalStateException> { begin(p.subList(1, 4)) }
            assertTrue(!hands.mine(key))
            assertNull(state().sets[key]!!.freed(book.device, clock).nextStep(on, charging = true))
        }
        // its time is up: free for whoever comes first
        clock += 200_000
        tablet.turn {
            assertEquals(MergeStep.MERGE, state().sets[key]!!.freed(book.device, clock).nextStep(on, charging = true))
            begin(p.subList(1, 4))
        }
        assertTrue(!phone.turn { hands.mine(key) }, "the other's answer is newer and shares photos: this one stops")
    }

    @Test
    fun `both devices made the same merge, one of them stays`() {
        val phone = Device("phone")
        val p = photos(phone)
        val key = phone.turn { begin(p) }
        val tablet = Device("tablet")
        tablet.turn { assertNotNull(state().sets[key], "it knows of the set") }
        val (dngA, picA) = phone.turn { make(key, 1) }
        // the tablet was still at it, and saves without having heard of that
        clock += 1_000
        val (dngB, picB) = tablet.make(key, 41)
        tablet.sync.save()
        assertEquals(0, tablet.turn { hands.tidy { false } })
        assertEquals(2, phone.turn { hands.tidy { false } })
        assertTrue(!phone.alive(dngA) && !phone.alive(picA) && phone.alive(dngB) && phone.alive(picB))
        assertEquals(0, phone.turn { hands.tidy { false } }, "looked at once")
        for (d in listOf(phone, tablet)) assertEquals(dngB, d.turn { state() }.sets[key]?.result)
    }

    @Test
    fun `an edited file of a merge made twice is kept`() {
        val phone = Device("phone")
        val p = photos(phone)
        val key = phone.turn { begin(p) }
        val tablet = Device("tablet")
        tablet.turn { assertNotNull(state().sets[key], "it knows of the set") }
        val (dngA, _) = phone.turn { make(key, 1) }
        clock += 1_000
        tablet.make(key, 41)
        tablet.sync.save()
        assertEquals(0, phone.turn { hands.tidy { it == dngA } })
        assertTrue(phone.alive(dngA))
    }

    @Test
    fun `how a photo was taken is read from the library, and one that doesn't say is no trouble`() {
        val phone = Device("phone")
        val p = photos(phone)
        val s = MergeChoice.read(phone.sync, p[0])
        assertEquals(Triple(p[0], "P0.NEF", 0L), Triple(s.id, s.name, s.taken))
        phone.turn { sync.trash(listOf(p[1])) }
        assertFailsWith<CloudException.NotFound> { MergeChoice.read(phone.sync, p[1]) }
    }

    @Test
    fun `a photo gone, one photo, or a server too old are refused`() {
        val phone = Device("phone")
        val p = photos(phone)
        phone.turn { sync.trash(listOf(p[1])) }
        phone.turn {
            assertFailsWith<CloudException.NotFound> { begin(p) }
            assertFailsWith<IllegalArgumentException> { begin(p.take(1)) }
            assertFailsWith<IllegalStateException> { hands.begin("alb", p.drop(2), low, onServer = true, preview = null, note = null, lease = 1) }
        }
        assertEquals(0, phone.state().sets.size)
    }
}
