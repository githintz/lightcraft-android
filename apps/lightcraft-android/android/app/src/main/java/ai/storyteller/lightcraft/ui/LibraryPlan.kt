package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.shutterkeep.PhotoStacks
import ai.storyteller.lightcraft.shutterkeep.AstroPlace
import ai.storyteller.lightcraft.shutterkeep.SkAlbums
import ai.storyteller.lightcraft.shutterkeep.SkSession
import ai.storyteller.lightcraft.shutterkeep.SkDay
import ai.storyteller.lightcraft.shutterkeep.SkTrip
import ai.storyteller.lightcraft.shutterkeep.SkYear
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt

/** What a tile says of itself: its own marks, or for a stack those of any photo in it. */
data class TileMarks(val pick: Boolean, val reject: Boolean, val edited: Boolean, val stars: Int)

/** The marks of [p]'s tile, [inside] the photos stacked under it: picked, starred or edited when any of them is. */
fun marksOf(p: PhotoInfo, inside: List<PhotoInfo> = emptyList()): TileMarks {
    val pick = p.flag == PhotoFlag.PICK || inside.any { it.flag == PhotoFlag.PICK }
    return TileMarks(
        pick = pick,
        reject = !pick && p.flag == PhotoFlag.REJECT,
        edited = p.edited || inside.any { it.edited },
        stars = maxOf(p.rating.toInt(), inside.maxOfOrNull { it.rating.toInt() } ?: 0),
    )
}

/** The chips over the photos: the filters used most, one at a time. */
enum class QuickFilter(val label: String) { PICKS("Picks"), TO_EDIT("To edit"), EDITED("Edited"), HDR("HDR"), STARRED("Starred") }

/** Which chip this filter is (null: none, or more than one chip says). */
val LibraryFilter.quick: QuickFilter?
    get() = QuickFilter.entries.firstOrNull { LibraryFilter(text = text).with(it) == this }

/** This filter as chip [q] alone sets it (the words of a search stay); null: no filter. */
fun LibraryFilter.with(q: QuickFilter?): LibraryFilter = LibraryFilter(text = text).let {
    when (q) {
        QuickFilter.PICKS -> it.copy(flag = "pick")
        QuickFilter.TO_EDIT -> it.copy(flag = "pick", edited = false)
        QuickFilter.EDITED -> it.copy(edited = true)
        QuickFilter.HDR -> it.copy(kind = "hdr")
        QuickFilter.STARRED -> it.copy(rating = 1)
        null -> it
    }
}

private val videoFormats = setOf("MP4", "MOV", "M4V", "AVI", "MKV", "WEBM")
fun isVideo(p: PhotoInfo): Boolean = p.format.uppercase() in videoFormats

/** Whether a tile passes the choices LightCraft looks at itself (the rest, words and people, the engine does). [badge]: "HDR ⧉ 3", "RAW+JPG". */
fun LibraryFilter.passes(p: PhotoInfo, marks: TileMarks, badge: String?): Boolean {
    if (rating > 0) {
        val fits = when (ratingOp) {
            "exactly" -> marks.stars == rating
            "atMost" -> marks.stars <= rating
            else -> marks.stars >= rating
        }
        if (!fits) return false
    }
    when (flag) {
        "pick" -> if (!marks.pick) return false
        "reject" -> if (!marks.reject) return false
        "none" -> if (marks.pick || marks.reject) return false
    }
    if (edited != null && marks.edited != edited) return false
    val fits = when (kind) {
        null -> true
        "raw" -> p.raw || badge?.startsWith("RAW+") == true
        "video" -> isVideo(p)
        "hdr" -> badge?.startsWith("HDR") == true
        "panorama" -> badge?.startsWith("PANORAMA") == true
        else -> !p.raw && !isVideo(p) || badge?.startsWith("RAW+") == true
    }
    if (!fits) return false
    if (from != null || until != null) {
        val day = p.captured?.take(10)?.takeIf(::isDay) ?: return false
        if (from != null && day < from || until != null && day > until) return false
    }
    return true
}

/** "2026-12-26": cheap enough to ask of every photo of a large library. */
internal fun isDay(s: String): Boolean =
    s.length == 10 && s[4] == '-' && s[7] == '-' && s[0].isDigit() && s[3].isDigit() && s[5].isDigit() && s[6].isDigit() && s[8].isDigit() && s[9].isDigit()

/** How many tiles there are of each kind (a trip's tabs, the number on the Edits tab). */
data class MarkCounts(val all: Int = 0, val picks: Int = 0, val toEdit: Int = 0, val edited: Int = 0, val hdr: Int = 0, val starred: Int = 0) {
    operator fun get(q: QuickFilter?): Int = when (q) {
        null -> all
        QuickFilter.PICKS -> picks
        QuickFilter.TO_EDIT -> toEdit
        QuickFilter.EDITED -> edited
        QuickFilter.HDR -> hdr
        QuickFilter.STARRED -> starred
    }
}

/** Photos under one heading ([title] null: no heading). */
class GridSection(
    val key: String,
    val title: String?,
    val sub: String?,
    val photos: List<PhotoInfo>,
    /** The day it stands for, or a month's first (null: neither), for the date handle. */
    val date: LocalDate? = null,
)

/** What the grid shows of a view: made away from the screen, since a library can hold a hundred thousand photos. */
class LibraryGrid(
    /** Which view it is of ([LibraryView.key]). */
    val of: String,
    val photos: List<PhotoInfo>,
    val sections: List<GridSection>,
    /** What a stack's tile says ("HDR ⧉ 3", "RAW+JPG"), and the tile each photo stacked away is under. */
    val badges: Map<ULong, String>,
    val under: Map<ULong, ULong>,
    /** The marks of stacks (any other tile's are its own photo's). */
    val marks: Map<ULong, TileMarks>,
    /** Of the whole view, whatever the filter. */
    val counts: MarkCounts,
    /** Merges started by hand that aren't there yet, by the tile they have. */
    val pending: Map<ULong, ai.storyteller.lightcraft.shutterkeep.StackPending> = emptyMap(),
) {
    fun marksOf(p: PhotoInfo): TileMarks = marks[p.id] ?: marksOf(p, emptyList())

    companion object {
        val EMPTY = LibraryGrid("", emptyList(), emptyList(), emptyMap(), emptyMap(), emptyMap(), MarkCounts())
    }
}

/** Where the grid's headings are: none, or a new one for each day, month or trip. */
val headingChoices = listOf("none" to "None", "day" to "Days", "month" to "Months", "trip" to "Trips")

/** What the grid shows, how it is ordered. */
data class GridOrder(val sortKey: String = "captureDate", val newestFirst: Boolean = true, val headings: String = "day")

object LibraryPlan {
    /** Which photos are stacked under each tile of [shown]. */
    private fun inside(list: List<PhotoInfo>, shown: PhotoStacks.Shown): Map<ULong, List<PhotoInfo>> {
        if (shown.under.isEmpty()) return emptyMap()
        val m = HashMap<ULong, MutableList<PhotoInfo>>()
        for (p in list) {
            val tile = shown.under[p.id] ?: continue
            m.getOrPut(shown.under[tile] ?: tile) { ArrayList(3) } += p
        }
        return m
    }

    /** The grid of [view]: [list] (the library's photos, or the album's, in their order) narrowed to it, stacked, filtered and under headings. */
    fun make(view: LibraryView, list: List<PhotoInfo>, stacks: PhotoStacks, filter: LibraryFilter, order: GridOrder, albums: SkAlbums?, today: LocalDate = LocalDate.now()): LibraryGrid {
        val astro = albums?.astro.orEmpty()
        val own = view.photoIds?.let { ids -> list.filter { it.id in ids } }
            // (Astro sessions have a tab of their own)
            ?: if (view.isLibrary && astro.isNotEmpty()) list.filter { it.id.toLong() !in astro } else list
        // (Deleted lists every file: each is restored or deleted for itself)
        val shown = (if (view.kind == "deleted") PhotoStacks.NONE else stacks).arrange(own, order.sortKey == "captureDate")
        val inside = inside(own, shown)
        val marks = HashMap<ULong, TileMarks>(inside.size * 2)
        val items = ArrayList<PhotoInfo>(shown.items.size)
        var picks = 0
        var toEdit = 0
        var edited = 0
        var hdr = 0
        var starred = 0
        for (p in shown.items) {
            val m = inside[p.id]?.let { marksOf(p, it) }?.also { marks[p.id] = it } ?: marksOf(p)
            val badge = shown.badges[p.id]
            if (m.pick) picks++
            if (m.pick && !m.edited) toEdit++
            if (m.edited) edited++
            if (m.stars > 0) starred++
            if (badge?.startsWith("HDR") == true) hdr++
            if (filter.passes(p, m, badge)) items += p
        }
        val trip = view.trip?.let { albums?.trip(it) }
        val session = view.session?.let { albums?.session(it) }
        val sections = when {
            session != null -> sessionSections(session, items, shown.under)
            trip != null -> tripSections(trip, items, shown.under, order)
            else -> sections(items, order, albums, today)
        }
        return LibraryGrid(view.key, sections.flatMap { it.photos }, sections, shown.badges, shown.under, marks, MarkCounts(shown.items.size, picks, toEdit, edited, hdr, starred), shown.pending)
    }

    /** A trip's days, each "Day 2 · Fri 25 December" with what its day album says besides the date. */
    private fun tripSections(trip: SkTrip, items: List<PhotoInfo>, under: Map<ULong, ULong>, order: GridOrder): List<GridSection> {
        val dayOf = HashMap<ULong, Int>(items.size * 2)
        trip.days.forEachIndexed { i, d ->
            d.photos.forEach { id ->
                dayOf.putIfAbsent(id.toULong(), i)
                // (a stack stands on the day of its photos)
                under[id.toULong()]?.let { dayOf.putIfAbsent(it, i) }
            }
        }
        val byDay = items.groupBy { dayOf[it.id] ?: trip.days.size }
        val days = byDay.keys.sorted().let { if (order.newestFirst) it.reversed() else it }
        return days.map { i ->
            val list = byDay.getValue(i)
            val d = trip.days.getOrNull(i)
            GridSection("trip:${d?.album}", if (d == null) "Other photos" else "Day ${i + 1} · " + dayName(d), photoCount(list.size), list, d?.day)
        }
    }

    /** Under Library on its Albums page: "12 trips · 140 other albums". */
    fun albumsLine(a: SkAlbums?): String {
        if (a == null) return "Albums"
        fun n(k: Int, one: String, many: String) = if (k == 1) "1 $one" else "%,d $many".format(k)
        return when {
            a.trips.isEmpty() -> n(a.loose.size, "album", "albums")
            a.loose.isEmpty() -> n(a.trips.size, "trip", "trips")
            else -> n(a.trips.size, "trip", "trips") + " · " + n(a.loose.size, "other album", "other albums")
        }
    }

    /** A session's folders: "Stacked", "Lights"… */
    private fun sessionSections(session: SkSession, items: List<PhotoInfo>, under: Map<ULong, ULong>): List<GridSection> {
        val groupOf = HashMap<ULong, Int>(items.size * 2)
        session.groups.forEachIndexed { i, g ->
            g.photos.forEach { id ->
                groupOf.putIfAbsent(id.toULong(), i)
                under[id.toULong()]?.let { groupOf.putIfAbsent(it, i) }
            }
        }
        return items.groupBy { groupOf[it.id] ?: session.groups.size }.toSortedMap().map { (i, list) ->
            val name = session.groups.getOrNull(i)?.name
            GridSection("astro:$name", name ?: "Other photos", photoCount(list.size), list)
        }
    }

    /** Under a session's name: "4 Mar 2024", and "Stacked 2 · Lights 120" ([counts]: what each folder shows). */
    fun sessionDay(s: SkSession, today: LocalDate = LocalDate.now()): String? = s.day?.let { shortDay(it, today) }

    fun sessionLine(s: SkSession, counts: List<Int>): String =
        if (s.groups.size == 1 && s.groups[0].name == AstroPlace.LOOSE) photoCount(counts[0])
        else s.groups.zip(counts).joinToString(" · ") { (g, n) -> "${g.name} %,d".format(n) }

    /** "Sat 26 December", and "· Venice" when its folder says more. */
    fun dayName(d: SkDay): String {
        val date = d.day ?: return d.label
        val rest = d.name
        return date.format(DateTimeFormatter.ofPattern("EEE d MMMM", Locale.getDefault())) + if (rest.isNotEmpty()) " · $rest" else ""
    }

    /** The year the Days page shows: the [chosen] one (null: albums with no date), else the newest. */
    fun daysYear(years: List<SkYear>, chosen: Int?): SkYear = years.firstOrNull { it.year == chosen } ?: years.first()

    /** An album in no trip, as a picture with two lines: "Basketball", or its day when it has no name. */
    fun looseTitle(d: SkDay, today: LocalDate = LocalDate.now()): String = d.name.ifEmpty { d.day?.let { shortDay(it, today) } ?: d.label }

    /** Under its picture: its day (unless that is its title, or it has none), and how many photos. */
    fun looseLines(d: SkDay, count: Int, today: LocalDate = LocalDate.now()): List<String> =
        listOfNotNull(d.day?.takeIf { d.name.isNotEmpty() }?.let { shortDay(it, today) }, photoCount(count))

    /** "11 to 14 Jul 2024", without the year when it is this one; empty without days. */
    fun tripSpan(t: SkTrip, today: LocalDate = LocalDate.now()): String {
        val span = SkAlbums.span(t.first, t.last)
        val year = t.last?.year?.takeIf { it != today.year && t.first?.year == it }
        return if (span.isEmpty() || year == null) span else "$span $year"
    }

    /** Under a trip's picture: "11 to 14 Jul 2024" and "3 albums · 79 photos". */
    fun tripLines(t: SkTrip, count: Int, today: LocalDate = LocalDate.now()): List<String> =
        listOf(tripSpan(t, today), (if (t.days.size == 1) "1 album" else "${t.days.size} albums") + " · " + photoCount(count)).filter { it.isNotEmpty() }

    /** "5 Feb 2022 · 804", "804 photos" when the title is its day already or it has none. */
    fun looseLine(d: SkDay, count: Int, today: LocalDate = LocalDate.now()): String =
        if (d.day == null || d.name.isEmpty()) photoCount(count) else shortDay(d.day, today) + " · " + "%,d".format(count)

    private fun shortDay(day: LocalDate, today: LocalDate) =
        day.format(DateTimeFormatter.ofPattern(if (day.year == today.year) "d MMM" else "d MMM yyyy", Locale.getDefault()))

    /** The date the order goes by (ISO 8601), or null when it goes by something else. */
    private fun sortDate(p: PhotoInfo, sortKey: String): String? = when (sortKey) {
        "captureDate" -> p.captured.orEmpty()
        "importDate" -> p.imported
        "editDate" -> p.modified ?: p.imported
        else -> null
    }

    private fun sections(items: List<PhotoInfo>, order: GridOrder, albums: SkAlbums?, today: LocalDate): List<GridSection> {
        if (items.isEmpty()) return emptyList()
        val taken = order.sortKey == "captureDate"
        if (order.headings == "none" || sortDate(items.first(), order.sortKey) == null) return listOf(GridSection("", null, null, items))
        // the trip each day belongs to, for "9 photos · Venice" and for headings by trip
        val tripOf = HashMap<String, SkTrip>()
        if (taken) albums?.trips?.forEach { t -> t.days.forEach { d -> d.day?.let { tripOf.putIfAbsent(it.toString(), t) } } }
        val out = ArrayList<GridSection>()
        val seen = HashMap<String, Int>()
        var key: String? = null
        var run = ArrayList<PhotoInfo>()
        fun flush() {
            val k = key ?: return
            // the same heading again further down (photos without a date between others): a key of its own
            val n = seen.merge(k, 1, Int::plus)!!
            out += section(k, run, tripOf, today, taken, if (n > 1) "$k#$n" else k)
        }
        for (p in items) {
            val day = sortDate(p, order.sortKey)!!.take(10).takeIf(::isDay)
            val k = when {
                day == null -> ""
                order.headings == "month" -> day.take(7)
                order.headings == "trip" -> tripOf[day]?.let { "t:" + it.id } ?: day.take(7)
                else -> day
            }
            if (k != key) {
                flush()
                key = k
                run = ArrayList()
            }
            run += p
        }
        flush()
        return out
    }

    private fun section(key: String, photos: List<PhotoInfo>, tripOf: Map<String, SkTrip>, today: LocalDate, taken: Boolean, id: String): GridSection {
        val n = photoCount(photos.size)
        if (key.isEmpty()) return GridSection("day:$id", "No date", n, photos)
        if (key.startsWith("t:")) {
            val day = photos.first().captured!!.take(10)
            val t = tripOf.getValue(day)
            return GridSection(id, t.name, listOf(SkAlbums.span(t.first, t.last), n).filter { it.isNotEmpty() }.joinToString(" · "), photos, runCatching { LocalDate.parse(day) }.getOrNull())
        }
        val date = runCatching { LocalDate.parse(if (key.length == 7) "$key-01" else key) }.getOrNull() ?: return GridSection("day:$id", "No date", n, photos)
        if (key.length == 7) return GridSection("day:$id", monthName(date), n, photos, date)
        val near = when (date) {
            today -> "Today"
            today.minusDays(1) -> "Yesterday"
            else -> null
        }
        val full = longDay(date, today)
        val sub = listOfNotNull(near?.let { date.format(DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault())) }, n, if (taken) tripOf[key]?.name else null).joinToString(" · ")
        return GridSection("day:$id", near ?: full, sub, photos, date)
    }

    fun monthName(date: LocalDate): String = date.month.getDisplayName(TextStyle.FULL, Locale.getDefault()) + " " + date.year

    /** "Saturday 26 December", with its year when that isn't this one. */
    fun longDay(date: LocalDate, today: LocalDate): String =
        date.format(DateTimeFormatter.ofPattern(if (date.year == today.year) "EEEE d MMMM" else "EEEE d MMMM yyyy", Locale.getDefault()))

    fun photoCount(n: Int): String = "%,d".format(n) + if (n == 1) " photo" else " photos"

    /** What the Edits tab shows of the whole library. */
    class Desk(
        val counts: MarkCounts = MarkCounts(),
        /** Picks without an edit, newest first, and the latest edits: the first few of each. */
        val toEdit: List<PhotoInfo> = emptyList(),
        val lately: List<PhotoInfo> = emptyList(),
        /** Edits of library photos that no file was saved of. */
        val unfiled: List<PhotoInfo> = emptyList(),
        val cameras: List<Pair<String, Int>> = emptyList(),
        val badges: Map<ULong, String> = emptyMap(),
    )

    /** The desk of [all] photos; [linked]: those of the Shutterkeep library, [filed]: those with a saved edit (null: not known yet); [astro]: those of Astro sessions, whose picks wait on their own pages and whose edits show here like any. */
    fun desk(all: List<PhotoInfo>, stacks: PhotoStacks, linked: Set<Long>, filed: Set<Long>?, astro: Set<Long> = emptySet()): Desk {
        val shown = stacks.arrange(all, true)
        val inside = inside(all, shown)
        var c = MarkCounts(all = shown.items.size)
        val todo = ArrayList<PhotoInfo>()
        val done = ArrayList<PhotoInfo>()
        var apart = 0
        var edited = 0
        for (p in shown.items) {
            val m = marksOf(p, inside[p.id].orEmpty())
            if (p.id.toLong() in astro) {
                apart++
                if (m.edited) done += p
                continue
            }
            if (m.edited) edited++
            if (m.pick) c = c.copy(picks = c.picks + 1)
            if (m.pick && !m.edited) todo += p
            if (m.edited) done += p
            if (m.stars > 0) c = c.copy(starred = c.starred + 1)
            if (shown.badges[p.id]?.startsWith("HDR") == true) c = c.copy(hdr = c.hdr + 1)
        }
        c = c.copy(all = c.all - apart, toEdit = todo.size, edited = edited)
        val byEdit = done.sortedByDescending { it.modified ?: it.imported }
        val unfiled = if (filed == null) emptyList() else byEdit.filter { it.edited && it.id.toLong() in linked && it.id.toLong() !in filed }
        val cameras = all.groupingBy { it.camera }.eachCount().filterKeys { it.isNotBlank() }.toList().sortedByDescending { it.second }
        return Desk(c, todo.sortedByDescending { it.captured.orEmpty() }.take(DESK), byEdit.take(DESK), unfiled, cameras, shown.badges)
    }

    private const val DESK = 60
}

/** How many photos are side by side at each step of the size, largest first (on a phone held upright). */
object PhotoSteps {
    val ACROSS = listOf(1, 2, 3, 4, 5, 7)
    const val DEFAULT = 2

    /** Columns at [step] in a grid [width] dp wide: a wider window gets more, not only larger, photos. */
    fun columns(step: Int, width: Float): Int {
        val across = ACROSS[step.coerceIn(0, ACROSS.lastIndex)]
        // a phone's width is what the steps are named for; from there a tile may grow by a seventh
        if (width < 560f) return across
        return (width / (360f / across * 1.14f)).roundToInt().coerceAtLeast(across)
    }
}

/**
 * Two fingers on the photos: each time they are a good quarter further apart (or closer) than at the
 * last step, the photos take one step, while the fingers still move.
 */
class PinchSteps {
    private var since = 1f

    /** The fingers' distance changed by [zoom]; +1: one step larger, −1: one smaller, 0: not yet. */
    fun moved(zoom: Float): Int {
        since *= zoom
        return when {
            since >= OUT -> {
                since = 1f
                1
            }
            since <= 1 / OUT -> {
                since = 1f
                -1
            }
            else -> 0
        }
    }

    private companion object {
        const val OUT = 1.28f
    }
}

/** The library's layout, by the window's width: split screen and folding phones are covered by themselves. */
enum class LibraryLayout {
    /** Tabs along the bottom. */
    PHONE,

    /** Tabs at the side. */
    RAIL,

    /** Tabs at the side, trips and albums beside the photos, sheets at the side. */
    PANES;

    companion object {
        fun of(width: Float): LibraryLayout = when {
            width < 600f -> PHONE
            width < 840f -> RAIL
            else -> PANES
        }
    }
}

/**
 * Where everything is in the grid's list: a heading (when a section has a title) and rows of photos
 * for each section, after [before] items of the page's own. Made on every change of size, so a
 * square grid's rows are only counted, not listed: a hundred thousand photos take no time.
 */
class GridRows(
    private val sections: List<GridSection>,
    folded: Set<String>,
    val before: Int,
    val columns: Int,
    /** A square tile's side, or how tall a row of photos at their own shape may be. */
    val cell: Float,
    private val width: Float,
    private val gap: Float,
    ownShape: Boolean,
) {
    private val open = BooleanArray(sections.size) { sections[it].title == null || sections[it].key !in folded }
    private val shaped: List<List<GridRow>>? = if (!ownShape) null else sections.mapIndexed { i, s -> if (open[i]) justify(s.photos.map { it.aspect }, width, cell, gap) else emptyList() }

    /** The item each section begins at, and the number its first photo has among all; one more entry for the end. */
    private val firstItem = IntArray(sections.size + 1)
    private val firstPhoto = IntArray(sections.size + 1)

    init {
        firstItem[0] = before
        for (i in sections.indices) {
            firstItem[i + 1] = firstItem[i] + head(i) + rows(i)
            firstPhoto[i + 1] = firstPhoto[i] + sections[i].photos.size
        }
    }

    val items: Int get() = firstItem.last()
    val photos: Int get() = firstPhoto.last()
    fun itemOf(section: Int): Int = firstItem[section]
    private fun head(i: Int) = if (sections[i].title != null) 1 else 0

    fun rows(section: Int): Int = when {
        !open[section] -> 0
        shaped != null -> shaped[section].size
        else -> (sections[section].photos.size + columns - 1) / columns
    }

    fun row(section: Int, row: Int): GridRow =
        shaped?.get(section)?.get(row) ?: GridRow(row * columns, minOf((row + 1) * columns, sections[section].photos.size), cell)

    /** A row that fills the width with photos at their own shapes (the last of a section keeps its height). */
    fun fills(r: GridRow): Boolean = shaped != null && r.height < cell - 0.01f

    private fun at(of: IntArray, value: Int): Int {
        val i = of.binarySearch(value)
        if (i < 0) return (-i - 2).coerceIn(0, sections.lastIndex.coerceAtLeast(0))
        // (folded and empty sections share a number: the last of them holds it)
        var last = i
        while (last + 1 < sections.size && of[last + 1] == value) last++
        return last.coerceAtMost(sections.lastIndex.coerceAtLeast(0))
    }

    /** The section and row item [item] of the list shows (null: a heading, or one of the page's own items). */
    fun place(item: Int): Pair<Int, Int>? {
        if (item < before || item >= items || sections.isEmpty()) return null
        val s = at(firstItem, item)
        val row = item - firstItem[s] - head(s)
        return if (row < 0) null else s to row
    }

    /** The number, among all photos, of the one [x] dp from the left of the row item [item] shows. */
    fun photoAt(item: Int, x: Float): Int? {
        val (s, i) = place(item) ?: return null
        val r = row(s, i)
        val list = sections[s].photos
        val widths = rowWidths(r, { list[it].aspect }, fills(r), if (shaped != null) null else cell, width, gap)
        return firstPhoto[s] + r.start + cellAt(x, widths, gap)
    }

    /** The item of the list that shows photo number [photo] (its heading, while that is folded), and how tall it is. */
    fun itemOfPhoto(photo: Int): Pair<Int, Float> {
        val s = at(firstPhoto, photo.coerceIn(0, (photos - 1).coerceAtLeast(0)))
        if (rows(s) == 0) return firstItem[s] to 0f
        val within = photo - firstPhoto[s]
        val i = shaped?.get(s)?.indexOfFirst { within < it.end }?.coerceAtLeast(0) ?: (within / columns)
        return firstItem[s] + head(s) + i to row(s, i).height
    }

    /** The first photo at or under item [item]. */
    fun firstPhotoAt(item: Int): Int {
        if (sections.isEmpty() || item < before) return 0
        val s = at(firstItem, item.coerceAtMost(items - 1))
        val row = (item - firstItem[s] - head(s)).coerceAtLeast(0)
        return firstPhoto[s] + if (rows(s) == 0) 0 else row(s, row.coerceAtMost(rows(s) - 1)).start
    }
}

/** A place on the date handle's way: the heading of [date] is item [at] of the list. */
data class ScrollMark(val at: Int, val date: LocalDate) {
    val year: Int get() = date.year
    val month: String get() = LibraryPlan.monthName(date)
}

object DateHandle {
    /** The dated headings of [sections], section i being item [firstItem] (i) of the list. */
    fun marks(sections: List<GridSection>, firstItem: (Int) -> Int): List<ScrollMark> =
        sections.mapIndexedNotNull { i, s -> s.date?.let { ScrollMark(firstItem(i), it) } }

    /** The mark item [at] is under. */
    fun under(marks: List<ScrollMark>, at: Int): ScrollMark? {
        var lo = 0
        var hi = marks.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (marks[mid].at <= at) lo = mid + 1 else hi = mid - 1
        }
        return marks.getOrNull(hi) ?: marks.firstOrNull()
    }

    /** The years to name along the handle's way, each with its place from 0 to 1; those closer than [apart] to the one before are left out. */
    fun years(marks: List<ScrollMark>, total: Int, apart: Float): List<Pair<Int, Float>> {
        if (total <= 0) return emptyList()
        val out = ArrayList<Pair<Int, Float>>()
        var year: Int? = null
        for (m in marks) {
            if (m.year == year) continue
            year = m.year
            val place = m.at / total.toFloat()
            if (out.isEmpty() || place - out.last().second >= apart) out += m.year to place
        }
        return if (out.size < 2) emptyList() else out
    }
}

/** What a search found. */
class LibraryFound(val trips: List<SkTrip>, val days: List<SkDay>, val cameras: List<Pair<String, Int>>, val photos: List<PhotoInfo>, val photoCount: Int) {
    val none: Boolean get() = trips.isEmpty() && days.isEmpty() && cameras.isEmpty() && photos.isEmpty()
}

object LibrarySearch {
    private fun words(q: String) = q.lowercase().split(' ', ',').map { it.trim() }.filter { it.isNotEmpty() }

    /** "sat 14 june 2025 2025-06-14": all the ways a day is written. */
    private fun dayWords(d: LocalDate): String =
        d.format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.getDefault())).lowercase() + " " + d

    private fun String.hasAll(words: List<String>): Boolean {
        // a word begins a word ("alps" finds "Alps", "1" doesn't find "2021"), or is anywhere in a name when it is long
        return words.all { w -> startsWith(w) || contains(" $w") || w.length >= 3 && contains(w) }
    }

    /**
     * Trips by name or date, days by date or what their album is called, cameras, and photos by file
     * name, title or camera ([PHOTOS] of them): every word of [query] has to be in it.
     */
    fun find(query: String, albums: SkAlbums?, photos: List<PhotoInfo>, cameras: List<Pair<String, Int>>): LibraryFound {
        val words = words(query)
        if (words.isEmpty()) return LibraryFound(emptyList(), emptyList(), emptyList(), emptyList(), 0)
        val trips = albums?.trips.orEmpty().filter { t ->
            (t.name.lowercase() + " " + listOfNotNull(t.first, t.last).joinToString(" ", transform = ::dayWords)).hasAll(words)
        }
        val named = trips.flatMapTo(HashSet()) { t -> t.days.map { it.album } }
        val days = albums?.years.orEmpty().flatMap { it.days }.filter { d ->
            // (the days of a trip found by its name are in the trip)
            (d.label.lowercase() + " " + d.day?.let(::dayWords).orEmpty()).hasAll(words) || d.album in named && words.any { w -> w.any(Char::isDigit) } && d.day?.let(::dayWords).orEmpty().hasAll(words)
        }
        val cams = cameras.filter { it.first.lowercase().hasAll(words) }
        val found = ArrayList<PhotoInfo>()
        var n = 0
        for (p in photos) {
            if ((p.fileName + " " + p.title).lowercase().hasAll(words)) {
                n++
                if (found.size < PHOTOS) found += p
            }
        }
        return LibraryFound(trips, days, cams, found, n)
    }

    const val PHOTOS = 30

    /** The photos whose file or title has every word of [words] (none for words most files have, and at most [CALLED]). */
    fun called(words: String, photos: List<PhotoInfo>): Set<ULong> {
        val w = words(words)
        if (w.isEmpty() || w.all { it.length < 3 }) return emptySet()
        val out = LinkedHashSet<ULong>()
        for (p in photos) if ((p.fileName + " " + p.title).lowercase().hasAll(w)) {
            out += p.id
            if (out.size > CALLED) return if (ai.storyteller.lightcraft.search.SearchAsk.isFileName(words)) out else emptySet()
        }
        return out
    }

    private const val CALLED = 500
}

/** The latest searches, newest first, without what one of them says already. */
fun rememberSearch(before: List<String>, query: String): List<String> {
    val q = query.trim()
    if (q.isEmpty()) return before
    return (listOf(q) + before.filter { !it.equals(q, ignoreCase = true) }).take(6)
}

/** "Any time", "This week" and so on, as the days they are ([today] the last): label, first and last day. */
fun takenChoices(today: LocalDate): List<Triple<String, String?, String?>> {
    val monday = today.minusDays((today.dayOfWeek.value - 1).toLong())
    return listOf(
        Triple("Any time", null, null),
        Triple("This week", monday.toString(), null),
        Triple("This month", today.withDayOfMonth(1).toString(), null),
        Triple("This year", today.withDayOfYear(1).toString(), null),
    )
}
