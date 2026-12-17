package com.githin.nikontransfer.cloud

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * The trip going on now grows by itself: while a folder has [AlbumFolder.addsNewDays], each new
 * day album dated after its last day joins it (Shutterlink files each day's photos in a day album,
 * and Shutterkeep or Shutterlink adds that album to the trip when it next reads the library). After
 * [GAP_DAYS] with no new day, the folder stops (the next outing isn't part of the trip).
 *
 * A trip started or picked up again from Shutterlink carries [AlbumFolder.joinFrom]: day albums
 * from that day on join it, though it has no day yet or its last day is long past.
 */
object TripGrowth {
    /** Days without photos after which a trip stops taking new days. */
    const val GAP_DAYS = 3L

    /** A new folder takes new days when its last day is at most this many days before today. */
    const val RECENT_DAYS = 2L

    private val DAY_NAME = Regex("""(\d{4}-\d{2}-\d{2})( .+)?""")

    /** What to change: albums to add to the growing folder, and folders to stop. */
    data class Plan(val folder: String?, val add: List<String>, val stop: List<String>) {
        val isEmpty: Boolean get() = add.isEmpty() && stop.isEmpty()
    }

    /**
     * The day an album is of: named `2025-06-12` (or `2025-06-12 Venice`), else the one day all its
     * photos were taken; null when it spans several days or none is known.
     */
    fun dayOf(album: Album, items: List<MediaItem>): LocalDate? {
        dayOfName(album.name)?.let { return it }
        val days = items.mapNotNull { it.date }.map { Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate() }.toSet()
        return days.singleOrNull()
    }

    /** The day in a day album's name (`2025-06-12`, `2025-06-12 Venice`), if it is one. */
    fun dayOfName(name: String): LocalDate? =
        DAY_NAME.matchEntire(name)?.let { m -> runCatching { LocalDate.parse(m.groupValues[1]) }.getOrNull() }

    /** The last day of [albumIds] that a day is known for. */
    fun lastDay(albumIds: Collection<String>, albums: Map<String, Album>, itemsOf: (String) -> List<MediaItem>): LocalDate? =
        albumIds.mapNotNull { id -> albums[id]?.let { dayOf(it, itemsOf(id)) } }.maxOrNull()

    /** The first day of [albumIds] that a day is known for. */
    fun firstDay(albumIds: Collection<String>, albums: Map<String, Album>, itemsOf: (String) -> List<MediaItem>): LocalDate? =
        albumIds.mapNotNull { id -> albums[id]?.let { dayOf(it, itemsOf(id)) } }.minOrNull()

    /** Whether a new folder of [albumIds] is the trip going on now (its last day within [RECENT_DAYS] of [today]). */
    fun isRecent(albumIds: Collection<String>, albums: Map<String, Album>, itemsOf: (String) -> List<MediaItem>, today: LocalDate): Boolean {
        val last = lastDay(albumIds, albums, itemsOf) ?: return false
        return !last.isAfter(today) && today.toEpochDay() - last.toEpochDay() <= RECENT_DAYS
    }

    fun plan(folders: List<AlbumFolder>, albums: List<Album>, itemsOf: (String) -> List<MediaItem>, today: LocalDate): Plan {
        val growing = folders.filter { !it.deleted && it.addsNewDays }
        if (growing.isEmpty()) return Plan(null, emptyList(), emptyList())
        // one at a time: two devices may each have turned on one; the later change counts
        val trip = growing.maxWith(compareBy<AlbumFolder> { it.modified }.thenBy { it.id })
        val extra = growing.filter { it.id != trip.id }.map { it.id }
        val byId = albums.associateBy { it.id }
        val from = trip.joinFrom?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.takeIf { !it.isAfter(today) }
        val known = lastDay(trip.albums, byId, itemsOf)
        // from [from] on, every day album joins: start just before it
        var last = listOfNotNull(known, from?.minusDays(1)).maxOrNull()
            ?: return Plan(trip.id, emptyList(), extra)
        val inSome = folders.filter { !it.deleted }.flatMap { it.albums }.toSet()
        val add = ArrayList<String>()
        val after = albums.filter { it.id !in inSome }
            .mapNotNull { a -> dayOf(a, itemsOf(a.id))?.let { a.id to it } }
            .filter { (_, d) -> d.isAfter(last) && !d.isAfter(today) }
            .sortedWith(compareBy<Pair<String, LocalDate>> { it.second }.thenBy { it.first })
        for ((id, d) in after) {
            if (d.toEpochDay() - last.toEpochDay() > GAP_DAYS) break
            add += id
            last = d
        }
        val stop = if (today.toEpochDay() - last.toEpochDay() > GAP_DAYS) extra + trip.id else extra
        return Plan(trip.id, add, stop)
    }
}
