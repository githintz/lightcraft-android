package com.githin.nikontransfer.cloud

import java.time.LocalDate

/**
 * The library's trips as a linked app (Shutterlink) uses them: which trip new photos join, the
 * recent trips to pick from, starting a new one. Trips are Shutterkeep's album folders
 * ([AlbumFolders], the manifest entry `meta.folders`); the app never renames, empties or deletes
 * one, and each day's photos stay in their own day album, which the trip groups ([TripGrowth]).
 */
object TripFolders {
    /** One trip as the app shows it: its days so far ([first]..[last], null: none yet). */
    data class Trip(
        val id: String,
        val name: String,
        val first: LocalDate?,
        val last: LocalDate?,
        /** New day albums join it now. */
        val growing: Boolean,
        /** How many days it has photos of. */
        val days: Int = 0,
        /**
         * While [growing]: the day this stretch of it began, for "day 3" (its first day, or the day
         * it was picked up again after a break).
         */
        val since: LocalDate? = null,
    ) {
        /** Which day of the trip [today] is (1: its first), while it is [growing]. */
        fun dayNumber(today: LocalDate): Int? = since?.takeIf { growing && !it.isAfter(today) }?.let { (today.toEpochDay() - it.toEpochDay() + 1).toInt() }
    }

    /** What the person asked for. */
    sealed interface Change {
        /** New photos go into trip [id], from [today] on. */
        data class Pick(val id: String) : Change
        /**
         * A new trip called [name], taking the days from [from] on; with [addNewDays], the days to
         * come too (it becomes the trip new photos join), else only those up to today.
         */
        data class Start(val name: String, val from: LocalDate, val addNewDays: Boolean = true) : Change
        /** New photos go into their day albums only. */
        data object NoTrip : Change
    }

    /** The trips, as the accounts last saved them (none yet: empty). */
    fun read(sync: DriveSync): AlbumFolders {
        val e = sync.fleet.manifest.get(AlbumFolders.ID)?.takeIf { !it.trashed && it.content != null } ?: return AlbumFolders()
        return try {
            AlbumFolders.fromJson(sync.fleet.restore(e))
        } catch (x: CloudException.Corrupt) {
            // written by a newer Shutterkeep: never written over by this one
            throw CloudException.NeedsUpdate("a newer version of Shutterkeep changed the trips: update this app")
        }
    }

    /** The library's photos, for the trips' days. */
    fun media(sync: DriveSync): MediaLibrary = MediaLibrary.build(sync.fleet.manifest, sync.meta)

    /**
     * The trips to show: the one new photos join first, then the others by their last day, newest
     * first, at most [max].
     */
    fun trips(folders: AlbumFolders, media: MediaLibrary, max: Int = 8): List<Trip> {
        val byId = media.albums.associateBy { it.id }
        val byAlbum = media.items.groupBy { it.album }
        val itemsOf = { id: String -> byAlbum[id].orEmpty() }
        val growing = folders.growing()?.id
        val all = folders.live().map { f ->
            val from = f.joinFrom?.let { runCatching { LocalDate.parse(it) }.getOrNull() }.takeIf { f.addsNewDays }
            val days = f.albums.mapNotNull { id -> byId[id]?.let { TripGrowth.dayOf(it, itemsOf(id)) } }.toSortedSet()
            val first = days.firstOrNull()
            val last = days.lastOrNull()
            // picked up again after a break: the new stretch counts from then
            val resumed = from != null && last != null && from.toEpochDay() - last.toEpochDay() > TripGrowth.GAP_DAYS
            val since = if (resumed) from else listOfNotNull(first, from).minOrNull()
            Trip(f.id, f.name, listOfNotNull(first, from).minOrNull(), last, f.id == growing, days.size, since.takeIf { f.id == growing })
        }
        return all.sortedWith(compareByDescending<Trip> { it.growing }.thenByDescending { it.last ?: it.first ?: LocalDate.MIN }.thenBy { it.name }).take(max)
    }

    /** Do [change] in [folders] (in memory); [media]: the library's photos, for a trip of past days only. */
    fun apply(folders: AlbumFolders, change: Change, today: LocalDate, now: Long, media: MediaLibrary? = null) {
        when (change) {
            is Change.Pick -> {
                if (folders.get(change.id) == null) throw CloudException.NotFound("that trip is gone")
                folders.setAddsNewDays(change.id, true, now, joinFrom = today.toString())
            }
            is Change.Start -> if (change.addNewDays) {
                folders.create(change.name, emptyList(), now, addsNewDays = true, joinFrom = change.from.toString())
            } else {
                // the days up to today only: the trip going on now (if any) carries on
                val m = media ?: MediaLibrary.of(emptyList(), emptyList(), 0)
                val byAlbum = m.items.groupBy { it.album }
                val inSome = folders.live().flatMap { it.albums }.toSet()
                val days = m.albums.filter { it.id !in inSome }
                    .mapNotNull { a -> TripGrowth.dayOf(a, byAlbum[a.id].orEmpty())?.let { a.id to it } }
                    .filter { (_, d) -> !d.isBefore(change.from) && !d.isAfter(today) }
                    .sortedWith(compareBy<Pair<String, LocalDate>> { it.second }.thenBy { it.first })
                folders.create(change.name, days.map { it.first }, now)
            }
            Change.NoTrip -> folders.growing()?.let { folders.setAddsNewDays(it.id, false, now) }
        }
    }

    /** Put the new day albums into the trip going on now ([TripGrowth]); whether anything changed. */
    fun grow(folders: AlbumFolders, media: MediaLibrary, today: LocalDate, now: Long): Boolean {
        val byAlbum = media.items.groupBy { it.album }
        val plan = TripGrowth.plan(folders.all(), media.albums, { byAlbum[it].orEmpty() }, today)
        val folder = plan.folder
        if (plan.isEmpty || folder == null) return false
        if (plan.add.isNotEmpty()) folders.add(folder, plan.add, now)
        plan.stop.forEach { folders.setAddsNewDays(it, false, now) }
        return true
    }

    /**
     * Save [folders] to every account, after folding in what another device saved meanwhile (the
     * later change to each trip wins). Call after the app's own uploads are saved.
     */
    fun save(sync: DriveSync, folders: AlbumFolders) {
        LibraryLevel.checkWrite(sync.requires)
        sync.pull()
        folders.merge(read(sync))
        val fleet = sync.fleet
        val gone = fleet.storeEverywhere(AlbumFolders.ID, AlbumFolders.NAME, Availability.INSTANT, folders.toJson())
        val missed = fleet.saveManifest()
        // only now that the saved manifest no longer refers to them
        if (missed.isEmpty()) fleet.deleteUnused(gone)
    }

    /**
     * One pass for the app: do [change] (if any), grow the trip going on now, save if anything
     * changed, and return the trips to show.
     */
    fun sync(sync: DriveSync, change: Change?, today: LocalDate = LocalDate.now(), now: Long = System.currentTimeMillis()): List<Trip> {
        val folders = read(sync)
        val media = media(sync)
        var changed = false
        if (change != null) {
            apply(folders, change, today, now, media)
            changed = true
        }
        if (grow(folders, media, today, now)) changed = true
        if (changed) save(sync, folders)
        return trips(folders, media)
    }
}
