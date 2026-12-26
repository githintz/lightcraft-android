package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.shutterkeep.PhotoStacks
import ai.storyteller.lightcraft.shutterkeep.SkAlbums
import ai.storyteller.lightcraft.shutterkeep.SkDay
import ai.storyteller.lightcraft.shutterkeep.SkTrip
import ai.storyteller.lightcraft.shutterkeep.SkYear
import ai.storyteller.lightcraft.shutterkeep.StackMerge
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a search shows, and under which heading. */
class FoundPlanTest {
    private fun photo(id: Int) = PhotoInfo(
        id.toULong(), "DSC_$id.NEF", "NEF", true, 6000u, 4000u, "2026-12-%02dT10:00:00".format(id), 0.toUByte(), PhotoFlag.UNFLAGGED, false, 0u, "", "NIKON Z 8", "", 1.5, "2026-12-26T10:00:00", null,
    )

    private val list = (1..20).map(::photo)
    private fun day(day: Int, vararg photos: Int) = LocalDate.of(2026, 12, day).let { SkDay("a$it", "x", it, photos.map(Int::toLong)) }
    private val alps = SkTrip("t1", "Alps", listOf(day(1, 1, 2, 3), day(4, 4)), false)
    private val sea = SkTrip("t2", "Sea", listOf(day(5, 5, 6)), false)
    private val albums = SkAlbums(listOf(sea, alps), listOf(SkYear(2026, alps.days + sea.days)), 1)

    private fun base(stacks: PhotoStacks = PhotoStacks.NONE) = LibraryPlan.make(LibraryView.ALL, list, stacks, LibraryFilter(), GridOrder(), albums, LocalDate.of(2026, 12, 26))
    private fun fits(vararg of: Pair<Int, Float>) = of.toMap().let { m -> FoundPlan.Fits(0f, 0.02f) { m[it.toInt()] } }
    private fun LibraryGrid.said() = sections.map { s -> s.key to s.photos.map { it.id.toInt() } }

    @Test
    fun `what fits comes first and what fits partly after it`() {
        val g = FoundPlan.words(base(), "snow", fits(1 to 0.15f, 2 to 0.17f, 3 to 0.10f, 4 to 0.02f), emptySet(), false)
        assertEquals(listOf(FoundPlan.GOOD to listOf(2, 1), FoundPlan.LESS to listOf(3)), g.said())
        val byDay = FoundPlan.words(base(), "snow", fits(1 to 0.17f, 2 to 0.15f, 3 to 0.16f), emptySet(), true)
        assertEquals(listOf(FoundPlan.GOOD to listOf(3, 2, 1)), byDay.said())
        // the grid's own list is the sections' photos, in their order
        assertEquals(g.sections.flatMap { it.photos }, g.photos)
    }

    @Test
    fun `when nothing fits the nearest are shown`() {
        val g = FoundPlan.words(base(), "yellow taxi", fits(*(1..20).map { it to 0.05f + it / 1000f }.toTypedArray()), emptySet(), false)
        assertEquals(listOf(FoundPlan.NEAR), g.sections.map { it.key })
        assertEquals((20 downTo 9).toList(), g.sections[0].photos.map { it.id.toInt() })
    }

    @Test
    fun `a file name finds its photo without a look at the pictures`() {
        val g = FoundPlan.words(base(), "DSC_7", null, setOf(7uL), false)
        assertEquals(listOf(FoundPlan.NAMED to listOf(7)), g.said())
        assertTrue(FoundPlan.words(base(), "DSC_99", null, emptySet(), false).photos.isEmpty())
    }

    @Test
    fun `a merge is found by the shots in it and shown once`() {
        val stacks = PhotoStacks(emptyList(), listOf(StackMerge(1, listOf(2, 3), true, 2, "", "")))
        val g = FoundPlan.words(base(stacks), "snow", fits(2 to 0.17f, 3 to 0.16f, 5 to 0.15f), emptySet(), false)
        assertEquals(listOf(FoundPlan.GOOD to listOf(1, 5)), g.said())
        assertEquals(listOf("Alps" to 1, "Sea" to 1), FoundPlan.trips(g, albums).map { it.first.name to it.second }.sortedBy { it.first })
    }

    @Test
    fun `photos like one leave that one out`() {
        val g = FoundPlan.alike(base(), 1uL, fits(1 to 1f, 2 to 0.95f, 3 to 0.85f, 4 to 0.5f))
        assertEquals(listOf(FoundPlan.SAME to listOf(2), FoundPlan.KIND to listOf(3)), g.said())
        assertEquals(listOf(FoundPlan.NEAR to listOf(4)), FoundPlan.alike(base(), 1uL, fits(1 to 1f, 4 to 0.5f)).said())
    }

    @Test
    fun `trips are counted by their photos and the most come first`() {
        val g = FoundPlan.words(base(), "snow", fits(1 to 0.17f, 2 to 0.17f, 4 to 0.17f, 5 to 0.16f), emptySet(), false)
        assertEquals(listOf("Alps" to 3, "Sea" to 1), FoundPlan.trips(g, albums).map { it.first.name to it.second })
        assertTrue(FoundPlan.trips(g, null).isEmpty())
    }

    @Test
    fun `without words everything that passes the filter is there`() {
        assertEquals(20, FoundPlan.all(base()).photos.size)
        assertEquals(20, FoundPlan.all(base()).photos.first().id.toInt())
    }
}
