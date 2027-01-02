package ai.storyteller.lightcraft.shutterkeep

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CloudEditsTest {
    @get:Rule val temp = TemporaryFolder()

    private val content = "ab".repeat(32)

    private fun fields(exposure: Double = 0.0, rating: Int = 0, edited: Boolean = true) =
        EditFields("""{"light":{"exposure":$exposure}}""", rating, "none", null, edited)

    private fun record(modified: Long, device: String = "dev-b", f: EditFields = fields(1.0), content: String = this.content) =
        EditRecord("drive.00000000000000aa", content, device, "Pixel 8", modified, f, "0.20.0")

    @Test
    fun aRecordReadsBackAsWritten() {
        val r = record(1234).copy(thumbnail = "AAAA", fields = EditFields("""{"light":{"exposure":1.5}}""", 4, "pick", "red", true))
        assertEquals(r, EditRecord.decode(r.encode()))
        val text = r.encode().decodeToString()
        assertTrue(text, text.contains("\"format\":\"lightcraft-edit\"") && text.contains("\"version\":1"))
    }

    @Test
    fun recordsOfAnotherFormatOrVersionOrDamagedAreNotRead() {
        val good = record(1).encode().decodeToString()
        assertNull(EditRecord.decode(good.replace("\"version\":1", "\"version\":2").toByteArray()))
        assertNull(EditRecord.decode(good.replace("lightcraft-edit", "something-else").toByteArray()))
        assertNull(EditRecord.decode(good.replace("\"flag\":\"none\"", "\"flag\":\"maybe\"").toByteArray()))
        assertNull(EditRecord.decode("not json".toByteArray()))
        assertNull(EditRecord.decode(good.replace("\"modified\":1,", "").toByteArray()))
    }

    @Test
    fun aPhotoNeverEditedCountsByRatingFlagAndLabelOnly() {
        // settings LightCraft gives it itself (an import's) aren't a change
        assertEquals(fields(0.0, edited = false).signature(), fields(0.7, edited = false).signature())
        assertNotEquals(fields(0.0, edited = false).signature(), fields(0.0, rating = 3, edited = false).signature())
        assertNotEquals(fields(0.0).signature(), fields(0.7).signature())
        assertTrue(fields(edited = false).untouched)
        assertTrue(!fields(rating = 1, edited = false).untouched)
    }

    @Test
    fun picksAndStarsOfAPhotoNeverEditedNeedNoRecordOfTheirOwn() {
        assertTrue(fields(rating = 4, edited = false).copy(flag = "pick").onlyMarks)
        assertTrue(!fields(rating = 4).onlyMarks)
        assertTrue(!fields(edited = false).copy(label = "red").onlyMarks)
        assertTrue(!fields(edited = false).copy(variants = listOf(VariantRecord("Edit 1", "", "{}"))).onlyMarks)
        // what stays known of such a photo ("never edited") lets another device's edit in, however old
        val state = EditState(fields(rating = 4, edited = false).signature(), 0)
        val theirs = record(50)
        assertEquals(EditStep.Take(theirs), EditPlanner.decide(content, state, false, listOf(theirs)))
        // and the mark set after that edit stays
        assertEquals(4 to "pick", theirs.fields.marked(Mark("pick", 4, 60), theirs.modified).let { it.rating to it.flag })
        assertEquals(0 to "none", theirs.fields.marked(Mark("pick", 4, 40), theirs.modified).let { it.rating to it.flag })
        assertEquals(theirs.fields, theirs.fields.marked(null, theirs.modified))
    }

    @Test
    fun theNewestRecordOfAnotherDeviceIsTaken() {
        val state = EditState(fields(0.0).signature(), 100)
        val older = record(50)
        val newer = record(200, f = fields(2.0))
        assertEquals(EditStep.Keep, EditPlanner.decide(content, state, false, listOf(older)))
        assertEquals(EditStep.Take(newer), EditPlanner.decide(content, state, false, listOf(older, newer)))
        // same time: the larger device id, so every device picks the same
        val tieA = record(200, "dev-a")
        val tieC = record(200, "dev-c", fields(3.0))
        assertEquals(EditStep.Take(tieC), EditPlanner.decide(content, state, false, listOf(tieA, tieC)))
        // already what is here
        assertEquals(EditStep.Keep, EditPlanner.decide(content, EditState(newer.fields.signature(), 100), false, listOf(newer)))
    }

    @Test
    fun aRecordMadeOnOtherContentIsIgnored() {
        assertEquals(EditStep.Keep, EditPlanner.decide(content, null, false, listOf(record(500, content = "cd".repeat(32)))))
    }

    @Test
    fun aPhotoSeenForTheFirstTimeTakesTheRecordedEdit() {
        val r = record(10)
        assertEquals(EditStep.Take(r), EditPlanner.decide(content, null, false, listOf(r)))
    }

    @Test
    fun whenBothChangedTheLaterEditWins() {
        // the edit last shared was made at 100; this device's unsent edit at 200 or 400
        val sig = fields(0.5).signature()
        val theirs = record(300)
        // ours made before theirs: theirs is taken (ours stays in the history)
        assertEquals(EditStep.Take(theirs), EditPlanner.decide(content, EditState(sig, 200, base = 100), true, listOf(theirs)))
        // ours made after theirs: ours is kept on top, theirs goes into the history
        assertEquals(EditStep.KeepOurs(theirs), EditPlanner.decide(content, EditState(sig, 400, base = 100), true, listOf(theirs)))
        // theirs older than the edit ours replaced: it lost already, ours is sent
        assertEquals(EditStep.Keep, EditPlanner.decide(content, EditState(sig, 400, base = 350), true, listOf(theirs)))
    }

    @Test
    fun statesAndSeenRecordsAreKept() {
        val file = temp.newFile("edits.json").also { it.delete() }
        EditStates(file).apply {
            put("drive.1", EditState("sig1", 5, base = 3))
            put("drive.2", EditState("sig2", 6))
            markSeen("lcedit.x.y", "c1")
            forget(listOf("drive.2"))
        }
        val back = EditStates(file)
        assertEquals(EditState("sig1", 5, base = 3), back.get("drive.1"))
        assertNull(back.get("drive.2"))
        assertEquals("c1", back.seen("lcedit.x.y"))
        back.clear()
        assertNull(EditStates(file).get("drive.1"))
    }

    @Test
    fun manyChangesAreWrittenOnceWhenFlushed() {
        val file = temp.newFile("edits2.json").also { it.delete() }
        val states = EditStates(file)
        for (i in 0 until 1000) {
            states.put("drive.$i", EditState("sig$i", i.toLong()))
            states.markSeen("lcedit.$i.d", "c$i")
        }
        assertTrue("nothing is written photo by photo", !file.exists())
        states.flush()
        val back = EditStates(file)
        assertEquals(EditState("sig999", 999), back.get("drive.999"))
        assertEquals("c5", back.seen("lcedit.5.d"))
        val written = file.lastModified()
        states.flush()
        assertEquals("nothing new: not written again", written, file.lastModified())
    }

    @Test
    fun variantsReadBackAsWrittenAndRecordsWithoutThemAreUnchanged() {
        val plain = fields(1.0)
        val withVariants = plain.copy(
            variants = listOf(VariantRecord("Edit", "2026-12-21T10:00:00", """{"light":{"exposure":1.0}}"""), VariantRecord("Warm", "2026-12-21T10:05:00", """{"light":{"exposure":0.3}}""", thumbnail = "AQID")),
            variant = "Edit",
            main = "Warm",
            mainAt = 77,
        )
        val r = record(5, f = withVariants)
        assertEquals(r, EditRecord.decode(r.encode()))
        // a record from before variants: no variant keys, and its signature as before
        val old = record(5).encode().decodeToString()
        assertTrue(old, !old.contains("variant") && !old.contains("\"main\""))
        assertEquals(EditFields(plain.develop, 0, "none", null, true).signature(), plain.signature())
        assertNotEquals(plain.signature(), withVariants.signature())
        // a look made later, or the time of a choice, is no change of the edit
        assertEquals(withVariants.signature(), withVariants.copy(mainAt = 0, variants = withVariants.variants.map { it.copy(thumbnail = null) }).signature())
        assertNotEquals(withVariants.signature(), withVariants.copy(main = "Edit").signature())
    }
}
