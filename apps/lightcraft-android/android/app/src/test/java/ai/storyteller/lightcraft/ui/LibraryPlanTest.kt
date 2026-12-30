package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.shutterkeep.AstroState
import ai.storyteller.lightcraft.shutterkeep.PhotoStacks
import ai.storyteller.lightcraft.shutterkeep.SkAlbums
import ai.storyteller.lightcraft.shutterkeep.SkDay
import ai.storyteller.lightcraft.shutterkeep.SkGroup
import ai.storyteller.lightcraft.shutterkeep.SkSession
import ai.storyteller.lightcraft.shutterkeep.SkTrip
import ai.storyteller.lightcraft.shutterkeep.SkYear
import ai.storyteller.lightcraft.shutterkeep.StackMerge
import ai.storyteller.lightcraft.shutterkeep.StackPair
import java.time.LocalDate
import java.util.Locale
import kotlin.system.measureTimeMillis
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What the library shows of its photos: filters, headings, rows, the pinch, the date handle and the search. */
class LibraryPlanTest {
    private val before = Locale.getDefault()

    @Before fun english() = Locale.setDefault(Locale.UK)

    @After fun back() = Locale.setDefault(before)

    private val today = LocalDate.of(2026, 12, 26)

    private fun photo(id: Int, captured: String?, flag: PhotoFlag = PhotoFlag.UNFLAGGED, stars: Int = 0, edited: Boolean = false, raw: Boolean = true, name: String = "DSC_$id.NEF", modified: String? = null, camera: String = "NIKON Z 8") = PhotoInfo(
        id.toULong(), name, if (raw) "NEF" else "JPEG", raw, 6000u, 4000u, captured, stars.toUByte(), flag, edited, 0u, "", camera, "", 1.5, "2026-12-26T10:00:00", modified,
    )

    private val list = listOf(
        photo(1, "2026-12-26T18:00:00", PhotoFlag.PICK),
        photo(2, "2026-12-26T09:30:00", stars = 4, edited = true, modified = "2026-12-26T20:00:00"),
        photo(3, "2026-12-25T12:00:00", PhotoFlag.PICK, edited = true, modified = "2026-12-26T21:00:00"),
        photo(4, "2026-11-30T12:00:00", PhotoFlag.REJECT),
        photo(5, "2025-06-14T12:00:00", raw = false, name = "Beach.jpg", camera = "NIKON Z 6"),
        photo(6, null),
    )

    @Test
    fun `an album in no trip has its own name first, then its day and how many photos`() {
        val feb = LocalDate.of(2022, 2, 5)
        val named = SkDay("a", SkAlbums.dayText(feb) + " · Basketball", feb, emptyList())
        assertEquals("Basketball" to "5 Feb 2022 · 1,804", LibraryPlan.looseTitle(named, today) to LibraryPlan.looseLine(named, 1804, today))
        val plain = SkDay("b", SkAlbums.dayText(feb), feb, emptyList())
        assertEquals("5 Feb 2022" to "1 photo", LibraryPlan.looseTitle(plain, today) to LibraryPlan.looseLine(plain, 1, today))
        val undated = SkDay("c", "Aran Islands", null, emptyList())
        assertEquals("Aran Islands" to "2 photos", LibraryPlan.looseTitle(undated, today) to LibraryPlan.looseLine(undated, 2, today))
        val now = LocalDate.of(2026, 12, 18)
        assertEquals("18 Dec", LibraryPlan.looseTitle(SkDay("d", SkAlbums.dayText(now), now, emptyList()), today))
    }

    @Test
    fun `the photos of Astro sessions are on their own pages only`() {
        val s = SkSession("Astro/Orion", "Orion", LocalDate.of(2026, 11, 30), AstroState.STACKED, listOf(SkGroup("Stacked", listOf(3L)), SkGroup("Lights", listOf(4L, 1L))))
        val a = SkAlbums(emptyList(), emptyList(), 0, listOf(s))
        fun grid(v: LibraryView) = LibraryPlan.make(v, list, PhotoStacks.NONE, LibraryFilter(), GridOrder(), a, today)
        val all = grid(LibraryView.ALL)
        assertEquals(listOf(2, 5, 6), all.photos.map { it.id.toInt() })
        assertEquals(3, all.counts.all)
        val own = grid(LibraryView.session(s))
        assertEquals(listOf("Stacked" to listOf(3), "Lights" to listOf(1, 4)), own.sections.map { x -> x.title to x.photos.map { it.id.toInt() } })
        // an album made here may hold any photo
        assertEquals(6, grid(LibraryView.album(9u, "Best")).photos.size)
        // their picks aren't counted as waiting, their edits are among the latest
        val d = LibraryPlan.desk(list, PhotoStacks.NONE, emptySet(), null, a.astro)
        assertEquals(listOf(3, 0, 1), listOf(d.counts.all, d.counts.toEdit, d.counts.edited))
        assertEquals(listOf(3, 2), d.lately.map { it.id.toInt() })
        assertEquals("30 Nov" to "Stacked 1 · Lights 2", LibraryPlan.sessionDay(s, today) to LibraryPlan.sessionLine(s, listOf(1, 2)))
        assertEquals("1 trip · 2 other albums", LibraryPlan.albumsLine(SkAlbums(listOf(SkTrip("t", "T", emptyList(), false)), listOf(SkYear(2026, listOf(SkDay("a", "A", today, emptyList()), SkDay("b", "B", today, emptyList())))), 0)))
    }

    @Test
    fun `a trip and an album say under their pictures what is in them`() {
        val a = LocalDate.of(2024, 7, 11); val b = LocalDate.of(2024, 7, 14)
        val zurich = SkTrip("t", "Zurich", listOf(SkDay("a", "x", a, emptyList()), SkDay("b", "x", b, emptyList())), false)
        assertEquals(listOf("11 to 14 Jul 2024", "2 albums · 1,079 photos"), LibraryPlan.tripLines(zurich, 1079, today))
        assertEquals(listOf("11 to 14 Jul", "2 albums · 1 photo"), LibraryPlan.tripLines(zurich, 1, LocalDate.of(2024, 12, 1)))
        assertEquals(listOf("0 albums · 0 photos"), LibraryPlan.tripLines(SkTrip("e", "New", emptyList(), true), 0, today))
        assertEquals(listOf("11 Jul 2024", "5 photos"), LibraryPlan.looseLines(SkDay("a", SkAlbums.dayText(a) + " · Festival", a, emptyList()), 5, today))
        assertEquals(listOf("5 photos"), LibraryPlan.looseLines(SkDay("a", SkAlbums.dayText(a), a, emptyList()), 5, today))
        assertEquals(listOf("5 photos"), LibraryPlan.looseLines(SkDay("u", "Aran Islands", null, emptyList()), 5, today))
    }

    @Test
    fun `days open at the newest year, not at the albums with no date`() {
        val years = listOf(SkYear(2026, emptyList()), SkYear(2025, emptyList()), SkYear(null, emptyList()))
        assertEquals(2026, LibraryPlan.daysYear(years, 0).year)
        assertEquals(2025, LibraryPlan.daysYear(years, 2025).year)
        assertNull(LibraryPlan.daysYear(years, null).year)
        assertEquals(2026, LibraryPlan.daysYear(years, 2019).year)
    }

    @Test
    fun `a day keeps the name of its folder, also when the name has no date in front`() {
        val nov = LocalDate.of(2023, 11, 27)
        assertEquals("Mon 27 November · London 27112023", LibraryPlan.dayName(SkDay("a", "London 27112023", nov, emptyList())))
        assertEquals("Mon 27 November · Harbour · night", LibraryPlan.dayName(SkDay("b", SkAlbums.dayText(nov) + " · Harbour · night", nov, emptyList())))
        assertEquals("Mon 27 November", LibraryPlan.dayName(SkDay("c", SkAlbums.dayText(nov), nov, emptyList())))
    }

    private fun day(iso: String, vararg photos: Int, more: String = "") = LocalDate.parse(iso).let { SkDay("a$iso", SkAlbums.dayText(it) + more, it, photos.map(Int::toLong)) }
    private val alps = SkTrip("t1", "Winter in the Alps", listOf(day("2026-12-25", 3, more = " · Zermatt"), day("2026-12-26", 1, 2)), true)
    private val beach = SkTrip("t2", "Lisbon", listOf(day("2025-06-14", 5)), false)
    private val albums = SkAlbums(listOf(alps, beach), listOf(SkYear(2026, alps.days.reversed()), SkYear(2025, beach.days)), 1)

    private fun make(filter: LibraryFilter = LibraryFilter(), order: GridOrder = GridOrder(), stacks: PhotoStacks = PhotoStacks.NONE, view: LibraryView = LibraryView.ALL, of: List<PhotoInfo> = list) =
        LibraryPlan.make(view, of, stacks, filter, order, albums, today)

    private fun LibraryGrid.ids() = photos.map { it.id.toInt() }

    @Test
    fun daysHaveTheirNamesAndTrips() {
        val s = make().sections
        assertEquals(listOf("Today", "Yesterday", "Monday 30 November", "Saturday 14 June 2025", "No date"), s.map { it.title })
        assertEquals(listOf("Sat 26 Dec · 2 photos · Winter in the Alps", "Fri 25 Dec · 1 photo · Winter in the Alps", "1 photo", "1 photo · Lisbon", "1 photo"), s.map { it.sub })
        assertEquals(s.size, s.map { it.key }.toSet().size)
    }

    @Test
    fun headingsByMonthTripOrNone() {
        assertEquals(listOf("December 2026", "November 2026", "June 2025", "No date"), make(order = GridOrder(headings = "month")).sections.map { it.title })
        assertEquals(listOf("Winter in the Alps", "November 2026", "Lisbon", "No date"), make(order = GridOrder(headings = "trip")).sections.map { it.title })
        assertNull(make(order = GridOrder(headings = "none")).sections.single().title)
        // sorted by name: days would say nothing
        assertNull(make(order = GridOrder("fileName")).sections.single().title)
        assertTrue(make(of = emptyList()).sections.isEmpty())
    }

    @Test
    fun aHeadingThatComesAgainHasAKeyOfItsOwn() {
        val s = make(of = listOf(photo(1, null), photo(2, "2026-12-26T18:00:00"), photo(3, null))).sections
        assertEquals(listOf("No date", "Today", "No date"), s.map { it.title })
        assertEquals(3, s.map { it.key }.toSet().size)
    }

    @Test
    fun chipsAndTheirCounts() {
        val c = make().counts
        assertEquals(MarkCounts(all = 6, picks = 2, toEdit = 1, edited = 2, hdr = 0, starred = 1), c)
        for ((q, ids) in listOf(QuickFilter.PICKS to listOf(1, 3), QuickFilter.TO_EDIT to listOf(1), QuickFilter.EDITED to listOf(2, 3), QuickFilter.HDR to emptyList(), QuickFilter.STARRED to listOf(2))) {
            val g = make(LibraryFilter().with(q))
            assertEquals(q.label, ids, g.ids())
            assertEquals("the counts stay the whole view's", c, g.counts)
            assertEquals(q, LibraryFilter().with(q).quick)
        }
        assertNull(LibraryFilter().quick)
        assertNull(LibraryFilter(flag = "pick", rating = 3).quick)
        assertEquals("beach", LibraryFilter(text = "beach", flag = "pick").with(null).text)
    }

    @Test
    fun filtersByMarkTypeAndDay() {
        assertEquals(listOf(4), make(LibraryFilter(flag = "reject")).ids())
        assertEquals(listOf(2, 5, 6), make(LibraryFilter(flag = "none")).ids())
        assertEquals(listOf(5), make(LibraryFilter(kind = "image")).ids())
        assertEquals(listOf(1, 2, 3, 4, 6), make(LibraryFilter(kind = "raw")).ids())
        assertEquals(listOf(3, 4), make(LibraryFilter(from = "2026-11-01", until = "2026-12-25")).ids())
        assertEquals(listOf(1, 2), make(LibraryFilter(from = "2026-12-26")).ids())
    }

    @Test
    fun aStackHasTheMarksOfItsPhotos() {
        // 2 is made of 3 and 4; 5 the RAW of the JPEG 6
        val photos = listOf(photo(2, "2026-12-26T12:00:00"), photo(3, "2026-12-26T11:59:59", PhotoFlag.PICK, stars = 3), photo(4, "2026-12-26T11:59:58", PhotoFlag.REJECT), photo(5, "2026-12-26T11:00:00"), photo(6, "2026-12-26T11:00:00", raw = false, edited = true))
        val stacks = PhotoStacks(listOf(StackPair(5, 6)), listOf(StackMerge(2, listOf(3, 4), true, 2, "LightCraft", "")))
        val g = make(stacks = stacks, of = photos)
        // (the pair shows the file that was edited)
        assertEquals(listOf(2, 6), g.ids())
        assertEquals(TileMarks(pick = true, reject = false, edited = false, stars = 3), g.marksOf(g.photos[0]))
        assertTrue(g.marksOf(g.photos[1]).edited)
        assertEquals(MarkCounts(all = 2, picks = 1, toEdit = 1, edited = 1, hdr = 1, starred = 1), g.counts)
        assertEquals(listOf(2), make(LibraryFilter(kind = "hdr"), stacks = stacks, of = photos).ids())
        for (kind in listOf("raw", "image")) assertTrue("the pair is a RAW and a JPEG", 6 in make(LibraryFilter(kind = kind), stacks = stacks, of = photos).ids())
    }

    @Test
    fun theDeskOfEdits() {
        val d = LibraryPlan.desk(list, PhotoStacks.NONE, linked = setOf(1, 2, 3), filed = setOf(3))
        assertEquals(listOf(1), d.toEdit.map { it.id.toInt() })
        assertEquals("latest edit first", listOf(3, 2), d.lately.map { it.id.toInt() })
        assertEquals(listOf(2), d.unfiled.map { it.id.toInt() })
        assertEquals(listOf("NIKON Z 8" to 5, "NIKON Z 6" to 1), d.cameras)
        assertTrue("not known yet: nothing is said", LibraryPlan.desk(list, PhotoStacks.NONE, setOf(1, 2, 3), null).unfiled.isEmpty())
        assertTrue(LibraryPlan.desk(list, PhotoStacks.NONE, emptySet(), emptySet()).unfiled.isEmpty())
    }

    // ------------------------------------------------------------------ rows

    private fun sections(vararg counts: Int) = counts.mapIndexed { s, n -> GridSection("s$s", "S$s", null, List(n) { photo(s * 1000 + it, null) }) }

    @Test
    fun rowsKnowTheirPhotosAndPhotosTheirRows() {
        // two items of the page, then heading + 3 rows, heading (folded), heading + 1 row
        val r = GridRows(sections(7, 5, 2), setOf("s1"), before = 2, columns = 3, cell = 100f, width = 304f, gap = 2f, ownShape = false)
        assertEquals(2 + 4 + 1 + 2, r.items)
        assertEquals(14, r.photos)
        assertNull(r.place(1))
        assertNull("a heading", r.place(2))
        assertEquals(0 to 2, r.place(5))
        assertEquals(GridRow(6, 7, 100f), r.row(0, 2))
        assertNull("the folded one's heading", r.place(6))
        assertEquals(2 to 0, r.place(8))
        assertEquals(4, r.photoAt(4, 150f))
        assertEquals("beside the last photo: the last", 6, r.photoAt(5, 290f))
        assertEquals(13, r.photoAt(8, 150f))
        for (n in 0 until 14) {
            val (item, tall) = r.itemOfPhoto(n)
            if (n in 7..11) assertEquals("folded: its heading", 6 to 0f, item to tall)
            else {
                val (s, row) = r.place(item)!!
                val first = if (s == 0) 0 else 12
                assertTrue(n - first in r.row(s, row).let { it.start until it.end })
            }
        }
        assertEquals(12, r.firstPhotoAt(7))
        assertEquals(0, r.firstPhotoAt(0))
    }

    @Test
    fun noPhotosNoRows() {
        val r = GridRows(emptyList(), emptySet(), 1, 3, 100f, 304f, 2f, false)
        assertEquals(1, r.items)
        assertNull(r.photoAt(1, 0f))
        assertEquals(0, r.firstPhotoAt(5))
    }

    @Test
    fun aHundredThousandPhotosTakeNoTime() {
        val start = LocalDate.of(2010, 1, 1)
        val many = List(100_000) { photo(it, "${start.plusDays((100_000 - it) / 40L)}T12:00:00") }
        make(of = many)
        val g: LibraryGrid
        val made = measureTimeMillis { g = make(of = many) }
        assertTrue("made in $made ms", made < 3_000)
        val sized = measureTimeMillis { repeat(20) { n -> GridRows(g.sections, emptySet(), 0, 1 + n % 6, 100f, 720f, 2f, false).itemOfPhoto(77_777) } }
        assertTrue("20 sizes in $sized ms", sized < 1_000)
    }

    // ------------------------------------------------------------------ pinching

    @Test
    fun aPinchTakesStepsWhileTheFingersMove() {
        val p = PinchSteps()
        val steps = List(20) { p.moved(1.05f) }
        assertEquals("1.05 twenty times is 2.65 times as far: three steps", 3, steps.count { it == 1 })
        assertTrue(steps.none { it == -1 })
        val back = PinchSteps()
        assertEquals(3, List(20) { back.moved(1 / 1.05f) }.count { it == -1 })
        val still = PinchSteps()
        assertTrue("a trembling hand changes nothing", List(50) { still.moved(if (it % 2 == 0) 1.04f else 1 / 1.04f) }.all { it == 0 })
    }

    @Test
    fun theStepsOnAPhoneAndATablet() {
        assertEquals(listOf(1, 2, 3, 4, 5, 7), PhotoSteps.ACROSS.indices.map { PhotoSteps.columns(it, 360f) })
        for (width in listOf(600f, 776f, 1000f)) {
            val c = PhotoSteps.ACROSS.indices.map { PhotoSteps.columns(it, width) }
            assertEquals("every step is another size at $width: $c", c.size, c.toSet().size)
            assertEquals(c.sorted(), c)
            assertTrue("more photos, not only larger ones", c[PhotoSteps.DEFAULT] > 3)
        }
        assertEquals(1, PhotoSteps.columns(-3, 360f))
        assertEquals(7, PhotoSteps.columns(99, 360f))
    }

    @Test
    fun theLayoutGoesByTheWindow() {
        assertEquals(LibraryLayout.PHONE, LibraryLayout.of(360f))
        assertEquals(LibraryLayout.RAIL, LibraryLayout.of(800f))
        assertEquals(LibraryLayout.PANES, LibraryLayout.of(1120f))
        assertEquals("half of a tablet is a phone", LibraryLayout.PHONE, LibraryLayout.of(560f))
    }

    // ------------------------------------------------------------------ the date handle

    @Test
    fun theHandleKnowsMonthsAndYears() {
        val g = make()
        val rows = GridRows(g.sections, emptySet(), 0, 3, 100f, 304f, 2f, false)
        val marks = DateHandle.marks(g.sections, rows::itemOf)
        assertEquals("photos without a date have no place in time", 4, marks.size)
        assertEquals("December 2026", DateHandle.under(marks, 1)?.month)
        assertEquals("November 2026", DateHandle.under(marks, 5)?.month)
        assertEquals("June 2025", DateHandle.under(marks, 99)?.month)
        assertNull(DateHandle.under(emptyList(), 3))
        assertEquals(listOf(2026, 2025), DateHandle.years(marks, rows.items, 0.1f).map { it.first })
        assertTrue("one year alone says nothing", DateHandle.years(marks.take(3), rows.items, 0.1f).isEmpty())
        assertTrue(DateHandle.years(marks, 0, 0.1f).isEmpty())
    }

    // ------------------------------------------------------------------ searching

    private fun find(q: String) = LibrarySearch.find(q, albums, list, listOf("NIKON Z 8" to 5, "NIKON Z 6" to 1))

    @Test
    fun searchingTripsDaysCamerasAndNames() {
        assertEquals(listOf("t1"), find("alps").trips.map { it.id })
        assertTrue("its days are in the trip", find("alps").days.isEmpty())
        assertEquals(listOf("a2026-12-25"), find("zermatt").days.map { it.album })
        assertEquals(listOf("a2025-06-14"), find("14 june").days.map { it.album })
        assertEquals(listOf("a2025-06-14"), find("2025-06-14").days.map { it.album })
        assertEquals(listOf("NIKON Z 6"), find("z 6").cameras.map { it.first })
        assertEquals(listOf(5), find("beach").photos.map { it.id.toInt() })
        assertTrue(find("nothing like this").none)
        assertTrue(find("  ").none)
    }

    @Test
    fun theLatestSearchesOnce() {
        assertEquals(listOf("Alps", "venice"), rememberSearch(listOf("alps", "venice"), " Alps "))
        assertEquals(6, (1..9).fold(emptyList<String>()) { l, n -> rememberSearch(l, "s$n") }.size)
        assertEquals(listOf("a"), rememberSearch(listOf("a"), "  "))
    }

    @Test
    fun thisWeekBeginsOnMonday() {
        assertEquals(listOf(null, "2026-12-21", "2026-12-01", "2026-01-01"), takenChoices(today).map { it.second })
        assertFalse(takenChoices(today).any { it.third != null })
    }
}
