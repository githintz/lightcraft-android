package ai.storyteller.lightcraft.ui

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** What the grid shows, picked from the title's menu: one of the library's views, or an album. */
data class LibraryView(
    val kind: String,
    val name: String,
    val albumId: ULong? = null,
    /** A Shutterkeep trip or day album: only these photos (all photos otherwise). */
    val photoIds: Set<ULong>? = null,
    /** The Shutterkeep trip shown ([photoIds] its photos, or one day's when [day] is set). */
    val trip: String? = null,
    /** The Shutterkeep day album shown (alone, or a day of [trip]). */
    val day: String? = null,
    /** The Astro session shown ([photoIds] its photos). */
    val session: String? = null,
) {
    /** Tells it from every other view (a trip keeps it when days join it). */
    val key: String get() = listOfNotNull(kind, albumId ?: "", trip ?: "", day ?: "", session).joinToString("/")

    /** All photos: the Photos tab. The others open from the albums. */
    val isLibrary: Boolean get() = kind == "all"

    companion object {
        val ALL = LibraryView("all", "Photos")
        val DELETED = LibraryView("deleted", "Deleted")

        fun album(id: ULong, name: String) = LibraryView("album", name, id)
        fun shutterkeep(name: String, photos: Collection<Long>, trip: String? = null, day: String? = null) =
            LibraryView("shutterkeep", name, photoIds = photos.mapTo(HashSet()) { it.toULong() }, trip = trip, day = day)
        fun session(s: ai.storyteller.lightcraft.shutterkeep.SkSession) =
            LibraryView("shutterkeep", s.name, photoIds = s.photos.mapTo(HashSet()) { it.toULong() }, session = s.id)
    }
}

/** The filter sheet's choices; all unset: every photo of the view. */
data class LibraryFilter(
    /** At least (or exactly, or at most) this many stars; 0: any. */
    val rating: Int = 0,
    /** `atLeast`, `exactly` or `atMost` (the ≥ button steps through them). */
    val ratingOp: String = "atLeast",
    /** `pick`, `none` (unflagged) or `reject`. */
    val flag: String? = null,
    /** `raw`, `image` (JPEG and the like), `video`, `hdr` or `panorama`. */
    val kind: String? = null,
    val camera: String? = null,
    val person: String? = null,
    /** A place name (city, else state, country or location line). */
    val place: String? = null,
    val keyword: String? = null,
    val edited: Boolean? = null,
    /** Taken on or after, and on or before, these days ("2026-12-26"). */
    val from: String? = null,
    val until: String? = null,
    /** The search field's words. */
    val text: String = "",
) {
    /** The sheet's own choices narrow the view (the filter button turns blue; the search shows apart). */
    val narrowed: Boolean
        get() = rating > 0 || flag != null || kind != null || camera != null || person != null || place != null || keyword != null || edited != null || from != null || until != null

    val active: Boolean
        get() = narrowed || text.isNotBlank()
}

/** The sort sheet's keys, as the engine names them, with their labels. */
val sortKeys = listOf(
    "captureDate" to "Capture date",
    "importDate" to "Import date",
    "editDate" to "Modified date",
    "fileName" to "File name",
    "rating" to "Star rating",
)

/** "Segment by" choices: none, or how much of the date starts a new heading. */
val segmentUnits = listOf("none" to "None", "year" to "Year", "month" to "Month", "day" to "Day", "hour" to "Hour")

private val dayFormat: DateTimeFormatter = DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)

/** A day's heading on the phone's own photos: `2025`, `September 2025`, `September 10, 2025` or `September 10, 2025, 2 PM`. */
fun segmentLabel(key: String): String = runCatching {
    when (key.length) {
        4 -> key
        7 -> LocalDate.parse("$key-01").let { "${it.month.getDisplayName(java.time.format.TextStyle.FULL, Locale.getDefault())} ${it.year}" }
        10 -> LocalDate.parse(key).format(dayFormat)
        13 -> LocalDateTime.parse("$key:00:00").let {
            "${it.toLocalDate().format(dayFormat)}, ${it.format(DateTimeFormatter.ofPattern("h a", Locale.getDefault()))}"
        }
        else -> "Unknown date"
    }
}.getOrDefault("Unknown date")

/** One row of the grid: photos [start] until [end] of a section, [height] dp tall. */
data class GridRow(val start: Int, val end: Int, val height: Float)

/**
 * A justified grid's rows: photos side by side at their own shape ([aspects], width over
 * height), each row exactly as wide as [width] (gaps of [gap] between photos) and so at most
 * [target] tall; the last row keeps [target] and starts at the left.
 */
fun justify(aspects: List<Double>, width: Float, target: Float, gap: Float): List<GridRow> {
    val rows = mutableListOf<GridRow>()
    if (width <= 0f || target <= 0f) return rows
    var start = 0
    var sum = 0.0
    for (i in aspects.indices) {
        // a panorama or a sliver shouldn't take over a row
        sum += aspects[i].coerceIn(0.25, 4.0)
        val height = ((width - gap * (i - start)) / sum).toFloat()
        if (height <= target) {
            rows += GridRow(start, i + 1, height)
            start = i + 1
            sum = 0.0
        }
    }
    if (start < aspects.size) rows += GridRow(start, aspects.size, target)
    return rows
}

/** What Local storage shows: the phone's space (bytes) and what LightCraft's library takes. */
class StorageInfo(val deviceTotal: Long, val deviceFree: Long, val libraryBytes: Long, val photos: Int, val libraryPath: String)

/** Picking a Shutterkeep trip's days: an existing [trip]'s, or a new trip's ([trip] null). */
data class TripDaysEdit(val trip: ai.storyteller.lightcraft.shutterkeep.SkTrip?)
