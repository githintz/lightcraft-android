package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.Album
import com.githin.nikontransfer.cloud.AlbumFolders
import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.MediaKind
import com.githin.nikontransfer.cloud.MediaLibrary
import com.githin.nikontransfer.cloud.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class CloudAlbumsTest {
    private fun ms(day: String, hour: Int = 10) = LocalDate.parse(day).atTime(hour, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun album(id: String, path: String) = Album(id, path.substringAfterLast('/'), path, MediaSource.DRIVE, 0, 0, "")

    private fun item(id: String, album: Album, day: String? = null, name: String = "$id.NEF") =
        MediaItem(id, name, MediaKind.of(name), MediaSource.DRIVE, 1000, "c-$id", album.id, album.path + "/" + name, null, false, 1, taken = day?.let { ms(it) })

    private val d12 = album("a12", "Photos/2025/2025-06-12 Venice")
    private val d13 = album("a13", "Photos/2025/2025-06-13")
    private val d13e = album("a13e", "Photos/2025/2025-06-13/Edited")
    private val y24 = album("a24", "Photos/2024/2024-12-31 New Year")
    private val astro = album("lights", "Astro/2024/Andromeda 3/Lights")

    private val media = MediaLibrary.of(
        listOf(
            item("p1", d12), item("p2", d12),
            item("p3", d13),
            item("e3", d13e, name = "p3.jpg"),
            item("p4", y24),
            item("p5", astro, day = "2024-08-10"),
            item("p6", d13, name = "p6.MP4"),
        ),
        listOf(d12, d13, d13e, y24, astro),
        1,
    )
    private val photoOf = mapOf("p1" to 1L, "p2" to 2L, "p3" to 3L, "e3" to 30L, "p4" to 4L, "p5" to 5L)

    @Test
    fun `day albums are listed by year, newest first, with their photos in LightCraft`() {
        val a = SkAlbums.build(media, AlbumFolders(), photoOf::get, now = 0)
        assertEquals(listOf(2025, 2024), a.years.map { it.year })
        assertEquals(listOf("13 Jun", "12 Jun · Venice"), a.years[0].days.map { it.label })
        assertEquals(listOf(1L, 2L), a.years[0].days[1].photos)
        // an Edited folder holds versions, not a day album; a video isn't a LightCraft photo
        assertNull(a.day("a13e"))
        assertEquals(listOf(3L), a.day("a13")!!.photos)
        // Astro sessions have a page of their own
        assertNull(a.day("lights"))
        assertEquals(setOf(5L), a.astro)
    }

    @Test
    fun `albums in no trip are listed newest first, undated ones last, without Astro sessions`() {
        val aran = album("aran", "Photos/Undated/Aran Islands")
        val london = album("london", "Photos/Undated/London 27112023")
        val york = album("york", "Photos/Undated/New york")
        val all = MediaLibrary.of(
            media.items + listOf(item("q1", aran), item("q2", london, day = "2023-11-27"), item("q3", york, name = "q3.MP4")),
            media.albums + listOf(aran, london, york), 1,
        )
        val f = AlbumFolders()
        val a = SkAlbums.build(all, f, (photoOf + mapOf("q1" to 6L, "q2" to 7L, "q3" to 8L))::get, now = 0)
        // (an album of videos only has nothing LightCraft shows)
        assertEquals(listOf("a13", "a12", "a24", "london", "aran"), a.loose.map { it.album })
        assertEquals(listOf("", "Venice", "New Year", "London 27112023", "Aran Islands"), a.loose.map { it.name })
        assertEquals(listOf("Andromeda 3"), a.sessions.map { it.name })
        f.create("Venice 2025", listOf("a13", "a12"), now = 1)
        assertEquals(listOf("a24", "london", "aran"), SkAlbums.build(all, f, (photoOf + mapOf("q1" to 6L, "q2" to 7L))::get, now = 0).loose.map { it.album })
    }

    @Test
    fun `Astro sessions are found from their folders as Shutterkeep finds them`() {
        val s = "Astro/2024-03-04 Orion"
        val folders = listOf(
            "$s/Lights", "$s/Lights/Rejected", "$s/Darks", "$s/Stacked", "$s/Edited", s,
            "Photos/Astrophotography/2023/2023-08-12 Perseids/Lights 2", "astro/Milky Way/Processing", "Astro", "Astro/2024-05-01 Moon/Edited",
            "Photos/2024/2024-03-04 Astro evening", "Astronomy club/2024-01-01",
        ).mapIndexed { i, p -> album("f$i", p) }
        val items = folders.mapIndexed { i, f -> item("i$i", f, name = if (f.name == "Edited") "i$i.jpg" else "i$i.NEF") }
        val m = MediaLibrary.of(items, folders.map { it.copy(count = 1) }, 1)
        val a = SkAlbums.build(m, AlbumFolders(), { it.drop(1).toLong() + 100 }, now = 0)
        assertEquals(listOf("Orion", "Perseids", "In no session", "Milky Way"), a.sessions.map { it.name })
        val orion = a.sessions[0]
        assertEquals(LocalDate.parse("2024-03-04"), orion.day)
        // the stacked picture first, the calibration frames and the left out subs last; `Edited` files aren't LightCraft's to show, but say how far it got
        assertEquals(listOf("Stacked", "In the session folder", "Lights", "Darks", "Lights, rejected"), orion.groups.map { it.name })
        assertEquals(AstroState.EDITED, orion.state)
        assertEquals(103L, orion.cover)
        assertEquals(AstroState.TAKEN, a.sessions[1].state)
        assertEquals(AstroState.PROCESSING, a.sessions.last().state)
        // folders only named like it are albums as any other
        assertEquals(setOf("f10", "f11"), a.years.flatMap { it.days }.map { it.album }.toSet())
        assertTrue(a.astro.none { it == 110L || it == 111L } && 108L in a.astro)
        // a trip that was given one of a session's folders keeps it
        val f = AlbumFolders().apply { create("Night", listOf("f0"), now = 1) }
        assertEquals(1, SkAlbums.build(m, f, { it.drop(1).toLong() + 100 }, now = 0).trips.single().photoCount)
    }

    @Test
    fun `an album with none of its photos in LightCraft isn't listed`() {
        val a = SkAlbums.build(media, AlbumFolders(), { id -> if (id == "p4") null else photoOf[id] }, now = 0)
        assertNull(a.day("a24"))
    }

    @Test
    fun `trips hold their days in date order, the one adding days first`() {
        val f = AlbumFolders()
        val venice = f.create("Venice 2025", listOf("a13", "a12"), now = 1)
        val ny = f.create("New Year", listOf("a24"), now = 2, addsNewDays = true, joinFrom = "2024-12-31")
        val a = SkAlbums.build(media, f, photoOf::get, now = 0)
        assertEquals(listOf(ny, venice), a.trips.map { it.id })
        val v = a.trip(venice)!!
        assertEquals(listOf("a12", "a13"), v.days.map { it.album })
        assertEquals(3, v.photoCount)
        assertEquals(1L, v.cover)
        assertTrue(a.trip(ny)!!.growing)
        assertFalse(v.growing)
        assertEquals(listOf(venice), a.tripsOf("a12").map { it.id })
    }

    @Test
    fun `a trip's dates read plainly`() {
        assertEquals("12 to 16 Jun", SkAlbums.span(LocalDate.parse("2025-06-12"), LocalDate.parse("2025-06-16")))
        assertEquals("30 Jun to 2 Jul", SkAlbums.span(LocalDate.parse("2025-06-30"), LocalDate.parse("2025-07-02")))
        assertEquals("14 Sep", SkAlbums.span(LocalDate.parse("2025-09-14"), LocalDate.parse("2025-09-14")))
    }
}
