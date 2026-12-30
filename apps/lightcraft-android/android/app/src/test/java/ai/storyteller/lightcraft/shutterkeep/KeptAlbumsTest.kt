package ai.storyteller.lightcraft.shutterkeep

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.time.LocalDate

class KeptAlbumsTest {
    @Test
    fun `the kept trips and day albums read back the same`() {
        val d1 = SkDay("a1", "13 Jun · Venice", LocalDate.of(2025, 6, 13), listOf(1L, 2L, 3L))
        val d2 = SkDay("a2", "14 Jun", LocalDate.of(2025, 6, 14), listOf(4L))
        val undated = SkDay("a3", "Scans", null, listOf(5L, 6L))
        val lights = SkDay("a4", "Andromeda 3 › Lights", LocalDate.of(2024, 8, 10), listOf(7L))
        val a = SkAlbums(
            trips = listOf(SkTrip("t1", "Venice 2025", listOf(d1, d2), growing = true), SkTrip("t2", "Empty", emptyList(), growing = false)),
            years = listOf(SkYear(2025, listOf(d2, d1)), SkYear(2024, listOf(lights)), SkYear(null, listOf(undated))),
            made = 1_766_000_000_000L,
            sessions = listOf(
                SkSession("Astro/2024-03-04 Orion", "Orion", LocalDate.of(2024, 3, 4), AstroState.STACKED, listOf(SkGroup("Stacked", listOf(9L)), SkGroup("Lights", listOf(10L, 11L)))),
                SkSession("Astro/Moon", "Moon", null, AstroState.TAKEN, emptyList()),
            ),
        )
        val f = File.createTempFile("albums", ".bin").apply { deleteOnExit() }
        KeptAlbums.write(f, a)
        assertEquals(a, KeptAlbums.read(f))
    }

    @Test
    fun `a damaged file gives nothing`() {
        val f = File.createTempFile("albums", ".bin").apply { deleteOnExit() }
        f.writeText("not albums")
        assertNull(KeptAlbums.read(f))
    }
}
