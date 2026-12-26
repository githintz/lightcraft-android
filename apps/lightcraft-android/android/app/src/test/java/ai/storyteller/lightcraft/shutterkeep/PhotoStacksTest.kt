package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.MediaKind
import com.githin.nikontransfer.cloud.MediaSource
import com.githin.nikontransfer.cloud.MergeDecision
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeSet
import com.githin.nikontransfer.cloud.MergeState
import com.githin.nikontransfer.cloud.MergeWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class PhotoStacksTest {
    private fun item(id: String, name: String, album: String = "a") =
        MediaItem(id, name, MediaKind.of(name), MediaSource.DRIVE, 1000, "c-$id", album, "Photos/$album/$name", null, false, 1)

    private fun photo(id: Int, name: String, captured: String? = "2026-12-20T10:00:0$id", edited: Boolean = false) =
        PhotoInfo(id.toULong(), name, name.substringAfterLast('.'), name.endsWith("NEF"), 6000u, 4000u, captured, 0u, PhotoFlag.UNFLAGGED, edited, 0uL, "", "", "", 1.5, "2026-12-21T00:00:00", null)

    // 1..3 NEFs with 11..13 their JPEGs; 5 the merge of 1..3; 6 alone; 7 and 17 a pair
    private val items = (1..3).flatMap { listOf(item("n$it", "DSC_$it.NEF"), item("j$it", "DSC_$it.JPG")) } +
        listOf(item("m", "DSC_1-HDR.dng"), item("n6", "DSC_6.NEF"), item("n7", "dsc_7.nef"), item("j7", "DSC_7.HIF".replace("HIF", "heic")), item("x7", "DSC_7.NEF", "b"))
    private val ids = mapOf("n1" to 1L, "n2" to 2L, "n3" to 3L, "j1" to 11L, "j2" to 12L, "j3" to 13L, "m" to 5L, "n6" to 6L, "n7" to 7L, "j7" to 17L)

    private fun set(work: MergeWork = MergeWork.DONE, decision: MergeDecision? = MergeDecision.MERGE, result: String? = "m") =
        MergeSet(MergeKind.HDR, "a", listOf("n1", "n2", "n3"), decision = decision, work = work, result = result, note = "−2 to +2 EV", workDeviceName = "Pixel")

    private fun stacks(s: MergeSet? = set()) = PhotoStacks.of(items, MergeState(s?.let { mapOf("k" to it) }.orEmpty(), emptyMap()), ids::get)

    private val shown = listOf(photo(5, "DSC_1-HDR.dng", "2026-12-20T00:00:00")) + (1..3).flatMap { listOf(photo(it, "DSC_$it.NEF"), photo(it + 10, "DSC_$it.JPG", "2026-12-20T10:00:0$it")) } +
        listOf(photo(6, "DSC_6.NEF"), photo(17, "DSC_7.heic", "2026-12-20T10:00:07"), photo(7, "dsc_7.nef"))

    private fun List<PhotoInfo>.ids() = map { it.id.toInt() }

    @Test
    fun `a merge stands where its shots were and a RAW for its pair`() {
        val s = stacks()
        assertEquals(listOf(StackPair(1, 11), StackPair(2, 12), StackPair(3, 13), StackPair(7, 17, heif = true)), s.pairs)
        val r = s.arrange(shown)
        assertEquals(listOf(5, 6, 7), r.items.ids())
        assertEquals("2026-12-20T10:00:01", r.items[0].captured)
        assertEquals(mapOf(5uL to "HDR ⧉ 3", 7uL to "RAW+HEIF"), r.badges)
        assertEquals(5uL, r.under[12uL])
        assertEquals(7uL, r.under[17uL])
        // newest first
        assertEquals(listOf(7, 6, 5), s.arrange(shown.reversed()).items.ids())
        assertEquals(shown.size - r.items.size, s.folded.size)
    }

    @Test
    fun `in another order each stands by what it says itself`() {
        val r = stacks().arrange(shown, byCapture = false)
        assertEquals(listOf(5, 6, 7), r.items.ids())
        assertEquals(listOf(6, 7, 5), stacks().arrange(shown.drop(1) + shown.first(), byCapture = false).items.ids())
    }

    @Test
    fun `what is not merged, skipped or filtered out leaves the photos as they are`() {
        for (s in listOf(set(MergeWork.MERGING), set(decision = MergeDecision.SKIP), set(result = null), null)) {
            assertEquals(listOf(5, 1, 2, 3, 6, 7), stacks(s).arrange(shown).items.ids())
        }
        // the merge filtered out: its shots show; a pair's other file filtered out: this one, without a badge
        val raws = shown.filter { it.raw }
        assertEquals(listOf(1, 2, 3, 6), stacks().arrange(raws.filter { it.id != 7uL }).items.ids())
        assertTrue(stacks().arrange(raws).badges.isEmpty())
        // the shots gone: the merge where it is
        val r = stacks().arrange(listOf(photo(6, "DSC_6.NEF"), shown.first()))
        assertEquals(listOf(6, 5), r.items.ids())
        assertEquals("HDR ⧉ 3", r.badges[5uL])
    }

    @Test
    fun `a pair whose JPEG was edited shows that`() {
        val r = stacks(null).arrange(listOf(photo(7, "dsc_7.nef"), photo(17, "DSC_7.heic", edited = true)))
        assertEquals(listOf(17), r.items.ids())
        assertEquals("RAW+HEIF", r.badges[17uL])
        assertEquals(listOf(7), stacks(null).arrange(listOf(photo(7, "dsc_7.nef", edited = true), photo(17, "DSC_7.heic", edited = true))).items.ids())
    }

    @Test
    fun `each photo leads to its stack`() {
        val s = stacks()
        assertEquals(5L, s.mergeOf(2)!!.photo)
        assertEquals(5L, s.mergeOf(12)!!.photo)
        assertNull(s.mergeOf(7))
        assertEquals(7L, s.partnerOf(17))
        assertEquals(StackPair(7, 17, true), s.pairOf(17))
        assertNull(s.pairOf(6))
    }

    @Test
    fun `stacks are kept on the phone`() {
        val dir = Files.createTempDirectory("stacks").toFile()
        val f = java.io.File(dir, "stacks.bin")
        PhotoStacks.write(f, stacks())
        assertEquals(stacks(), PhotoStacks.read(f))
        f.writeBytes(f.readBytes().copyOf(20))
        assertNull(PhotoStacks.read(f))
        dir.deleteRecursively()
    }

    private fun making(vararg more: Pair<String, MergeSet>) = PhotoStacks.of(items, MergeState(more.toMap(), emptyMap()), ids::get)

    @Test
    fun `a merge that isn't there yet stands in place of its shots, and one stopped leaves them`() {
        val s = making("k" to set(MergeWork.MERGING, result = null).copy(onPhone = true, workAt = 1, workUntil = Long.MAX_VALUE))
        val r = s.arrange(shown.drop(1))
        assertEquals(1, r.pending.size)
        val (tile, p) = r.pending.entries.single()
        assertEquals("k", p.key)
        assertEquals("HDR ⧉ 3", r.badges[tile])
        assertTrue(tile.toInt() in listOf(1, 2, 3))
        assertEquals(3, r.items.size)
        // taken off again
        assertEquals(listOf(1, 2, 3, 6, 7), s.with(emptyList(), emptyList(), emptySet()).arrange(shown.drop(1)).items.ids())
    }

    @Test
    fun `a merge undone gives its shots their places back at once`() {
        val s = stacks()
        val undone = s.with(emptyList(), emptyList(), setOf(5L))
        assertEquals(listOf(1, 2, 3, 6, 7), undone.arrange(shown).items.ids())
    }

    @Test
    fun `a merge on its way is kept with the rest on the phone`() {
        val s = making("k" to set(MergeWork.MERGING, result = null).copy(onPhone = true, workAt = 1, workUntil = Long.MAX_VALUE))
        val f = Files.createTempFile("stacks", null).toFile()
        PhotoStacks.write(f, s)
        assertEquals(s, PhotoStacks.read(f))
    }
}
