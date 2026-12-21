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
        assertEquals("Andromeda 3 › Lights", a.day("lights")!!.label)
        assertEquals(LocalDate.parse("2024-08-10"), a.day("lights")!!.day)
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
