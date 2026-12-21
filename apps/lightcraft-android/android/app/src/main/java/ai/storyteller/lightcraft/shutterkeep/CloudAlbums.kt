package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.Album
import com.githin.nikontransfer.cloud.AlbumFolders
import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.MediaLibrary
import com.githin.nikontransfer.cloud.TripGrowth
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The Shutterkeep library's trips and day albums as LightCraft's albums menu shows them: trips
 * (Shutterkeep's album folders, `meta.folders`) and every day album by year. A day album is a
 * folder of real files; LightCraft only groups its photos (already in its own library) by it.
 */
data class SkDay(
    /** The library album (drive folder) id. */
    val album: String,
    /** "13 Jun · Venice", or the folder's name when it isn't a day folder. */
    val label: String,
    val day: LocalDate?,
    /** LightCraft's ids of the album's photos. */
    val photos: List<Long>,
)

data class SkTrip(
    val id: String,
    val name: String,
    /** Its days, first day first. */
    val days: List<SkDay>,
    /** New day albums join it ("Adding days"). */
    val growing: Boolean,
) {
    val photoCount: Int get() = days.sumOf { it.photos.size }
    val first: LocalDate? get() = days.mapNotNull { it.day }.minOrNull()
    val last: LocalDate? get() = days.mapNotNull { it.day }.maxOrNull()
    val cover: Long? get() = days.firstNotNullOfOrNull { it.photos.firstOrNull() }
    val photos: List<Long> get() = days.flatMap { it.photos }
}

data class SkYear(
    /** null: albums with no date. */
    val year: Int?,
    /** Newest first. */
    val days: List<SkDay>,
) {
    val photoCount: Int get() = days.sumOf { it.photos.size }
}

data class SkAlbums(
    /** The trip new photos join first, then by last day, newest first. */
    val trips: List<SkTrip>,
    /** Newest year first; undated albums last. */
    val years: List<SkYear>,
    /** When it was made (ms). */
    val made: Long,
) {
    fun trip(id: String): SkTrip? = trips.firstOrNull { it.id == id }
    fun day(album: String): SkDay? = years.firstNotNullOfOrNull { y -> y.days.firstOrNull { it.album == album } }

    /** The trips [album] is in. */
    fun tripsOf(album: String): List<SkTrip> = trips.filter { t -> t.days.any { it.album == album } }

    /** Day albums by day, newest first (for picking a trip's days). */
    val allDays: List<SkDay> by lazy { years.flatMap { it.days }.filter { it.day != null }.sortedByDescending { it.day } }

    companion object {
        val EMPTY = SkAlbums(emptyList(), emptyList(), 0)

        private val dayFormat = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())

        /**
         * From the library's photos ([media]: photos and raw files), its trips ([folders]) and the
         * LightCraft photo of each library entry ([photoOf]; null: not in LightCraft). Albums that
         * hold edited versions only, and albums with no photo in LightCraft, aren't listed.
         */
        fun build(media: MediaLibrary, folders: AlbumFolders, photoOf: (String) -> Long?, now: Long = System.currentTimeMillis()): SkAlbums {
            val byAlbum = HashMap<String, MutableList<MediaItem>>()
            for (item in media.items) if (CloudPlanner.shows(item)) byAlbum.getOrPut(item.album) { ArrayList() } += item
            val days = HashMap<String, SkDay>()
            for (a in media.albums) {
                val items = byAlbum[a.id] ?: continue
                val photos = items.sortedWith(compareBy<MediaItem> { it.date ?: Long.MAX_VALUE }.thenBy { it.name }).mapNotNull { photoOf(it.id) }
                if (photos.isEmpty()) continue
                val day = TripGrowth.dayOf(a, items)
                days[a.id] = SkDay(a.id, label(a, day), day, photos)
            }
            val growing = folders.growing()?.id
            val trips = folders.live().map { f ->
                SkTrip(f.id, f.name, f.albums.mapNotNull { days[it] }.sortedWith(compareBy<SkDay> { it.day ?: LocalDate.MAX }.thenBy { it.label }), f.id == growing)
            }.sortedWith(compareByDescending<SkTrip> { it.growing }.thenByDescending { it.last ?: LocalDate.MIN }.thenBy { it.name.lowercase() })
            val years = days.values.groupBy { it.day?.year }.map { (y, list) ->
                SkYear(y, list.sortedWith(compareByDescending<SkDay> { it.day ?: LocalDate.MIN }.thenBy { it.label }))
            }.sortedWith(compareBy<SkYear> { it.year == null }.thenByDescending { it.year ?: 0 })
            return SkAlbums(trips, years, now)
        }

        /** "13 Jun · Venice" for a day folder `2025-06-13 Venice`; else "Andromeda 3 › Lights" from its folders. */
        internal fun label(a: Album, day: LocalDate?): String {
            val named = TripGrowth.dayOfName(a.name)
            if (named != null) {
                val rest = a.name.substringAfter(' ', "").trim()
                return named.format(dayFormat) + if (rest.isNotEmpty()) " · $rest" else ""
            }
            val parts = a.path.split('/').filter { it.isNotBlank() }
            val parent = parts.dropLast(1).lastOrNull()
            return when {
                parent != null && TripGrowth.dayOfName(parent) == null && !parent.matches(Regex("\\d{4}")) -> "$parent › ${a.name}"
                day != null && a.name.isBlank() -> day.format(dayFormat)
                else -> a.name.ifBlank { day?.format(dayFormat) ?: "Photos" }
            }
        }

        /** "12 to 16 Jun", "30 Jun to 2 Jul", "28 Dec 2025 to 2 Jan 2026". */
        fun span(first: LocalDate?, last: LocalDate?): String {
            if (first == null || last == null) return ""
            if (first == last) return first.format(dayFormat)
            val short = DateTimeFormatter.ofPattern("d", Locale.getDefault())
            return when {
                first.year != last.year -> first.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault())) + " to " + last.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault()))
                first.month == last.month -> first.format(short) + " to " + last.format(dayFormat)
                else -> first.format(dayFormat) + " to " + last.format(dayFormat)
            }
        }
    }
}
