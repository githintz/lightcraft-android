package com.githin.nikontransfer.cloud

import java.security.MessageDigest

/** Where a photo or video comes from. */
enum class MediaSource {
    /** An original in LightCraft's library backup (`original.<photo id>`, read-only). */
    LIBRARY,
    /** A file in the drive (`drive.<16 hex>`): Shutterlink's uploads, files added in the dashboard. */
    DRIVE,
}

/** One photo or video in the library. */
data class MediaItem(
    /** The manifest entry id. */
    val id: String,
    val name: String,
    val kind: MediaKind,
    val source: MediaSource,
    val size: Long,
    /** SHA-256 hex of the content (the cache key: identical files share it). */
    val content: String,
    /** The album it is in ([Album.id]). */
    val album: String,
    /** The original's full path on the computer, or the drive folders and name. */
    val path: String,
    /** When it was added to the drive (ms), for drive items; library originals have none in the manifest. */
    val added: Long?,
    val starred: Boolean,
    val copies: Int,
    /** When it was taken (ms, camera local time read as UTC), once its file was inspected. */
    val taken: Long? = null,
    /**
     * The date its name or folder gives (a day folder `2025-06-12 Venice`, or `IMG_20250612_101500`),
     * for files not inspected yet: a folder of photos taken in where it is has no other date.
     */
    val named: Long? = null,
) {
    /** The date it is sorted and grouped by: taken, else from its name or folder, else added to the drive. */
    val date: Long? get() = taken ?: named ?: added
}

/**
 * A folder of photos: a folder of originals in LightCraft's library (`lib.dir.<16 hex>`, as the
 * dashboard's LightCraft Library ▸ Originals), or a drive folder holding photos.
 */
data class Album(
    val id: String,
    val name: String,
    /** The folder's full path (the computer's, or drive folders joined with "/"). */
    val path: String,
    val source: MediaSource,
    val count: Int,
    val size: Long,
    /** The item shown on its tile. */
    val cover: String,
)

/**
 * The photos and videos of a LightCraft library, read from its manifest and the drive's metadata:
 * the library backup's originals, and media files in the drive that aren't in the trash (or in
 * a trashed folder). Built on the session thread whenever the manifest changes; cheap enough for
 * tens of thousands of entries.
 */
class MediaLibrary private constructor(
    val items: List<MediaItem>,
    val albums: List<Album>,
    /** Manifest clock it was built from. */
    val version: Long,
) {
    private val byId = items.associateBy { it.id }

    fun item(id: String): MediaItem? = byId[id]

    fun inAlbum(album: String): List<MediaItem> = items.filter { it.album == album }

    /** Items whose name or folder path contains [query] (ignoring case). */
    fun search(query: String): List<MediaItem> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return items.filter { it.name.lowercase().contains(q) || it.path.lowercase().contains(q) }
    }

    companion object {
        const val ORIGINAL_PREFIX = "original."
        const val DRIVE_PREFIX = "drive."

        val EMPTY = MediaLibrary(emptyList(), emptyList(), 0)

        /** A library built before (kept on the phone to show at once), as [build] gave it. */
        fun of(items: List<MediaItem>, albums: List<Album>, version: Long): MediaLibrary = MediaLibrary(items, albums, version)

        /** LightCraft's id for a folder of originals (`drive::library_dir_id`): `lib.dir.` + 16 hex of SHA-256(path). */
        fun libraryDirId(dir: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest(dir.toByteArray(Charsets.UTF_8))
            return "lib.dir." + d.joinToString("") { "%02x".format(it) }.take(16)
        }

        /**
         * The visual media of [manifest]; [kinds] picks which kinds count (photos and videos by default).
         * [byId]: its visible entries ([Manifest.entriesById]), when they are at hand. The items that
         * are as in [before] (the list built last) are taken from it, so listing a large library
         * again after a small change makes few new objects.
         */
        fun build(
            manifest: Manifest,
            meta: DriveMeta,
            taken: (content: String) -> Long? = { null },
            kinds: Set<MediaKind> = MediaKind.entries.filter { it.isVisual }.toSet(),
            byId: Map<String, Entry> = manifest.entriesById(),
            before: MediaLibrary = EMPTY,
        ): MediaLibrary {
            val entries = byId.values
            val items = ArrayList<MediaItem>()
            val folderDates = HashMap<String, Long?>()

            // a folder's answers are worked out once: tens of thousands of files share a few thousand folders
            val folderTrashed = HashMap<String, Boolean>()
            fun trashedFrom(folder: String?, depth: Int = 0): Boolean {
                val p = folder ?: return false
                if (depth >= Manifest.MAX_DEPTH) return false
                folderTrashed[p]?.let { return it }
                val pe = byId[p]
                val t = pe != null && (pe.trashed || trashedFrom(manifest.effectiveParent(p), depth + 1))
                folderTrashed[p] = t
                return t
            }
            val folderPaths = HashMap<String, List<String>>()
            fun folderPath(folder: String): List<String> = folderPaths.getOrPut(folder) { manifest.path(folder) }

            // a file's path is its folder's and its name: looked at first, and only written out when it changed
            val folderTexts = HashMap<String, String>()
            fun pathOf(parent: String?, name: String, old: String?): String {
                if (parent == null) return if (old == name) old else name
                val folder = folderTexts.getOrPut(parent) { folderPath(parent).joinToString("") { "$it/" } }
                if (old != null && old.length == folder.length + name.length && old.startsWith(folder) && old.endsWith(name)) return old
                return folder + name
            }

            for (e in entries) {
                if (e.kind != EntryKind.FILE || e.trashed) continue
                val content = e.content ?: continue
                when {
                    e.id.startsWith(ORIGINAL_PREFIX) -> {
                        val name = baseName(e.name)
                        val kind = MediaKind.of(name)
                        if (kind !in kinds) continue
                        items += MediaItem(e.id, name, kind, MediaSource.LIBRARY, e.size, content.hex, libraryDirId(dirName(e.name)), e.name, null, false, e.replicas.size, taken(content.hex))
                    }
                    e.id.startsWith(DRIVE_PREFIX) -> {
                        val kind = MediaKind.of(e.name)
                        if (kind !in kinds) continue
                        val parent = manifest.effectiveParent(e.id)
                        if (trashedFrom(parent)) continue
                        val m = meta.items[e.id]
                        val album = parent ?: ROOT_ALBUM
                        val old = before.item(e.id)
                        val path = pathOf(parent, e.name, old?.path)
                        val t = taken(content.hex)
                        val named = if (t != null) null else NamedDate.ofName(e.name) ?: folderDates.getOrPut(album) { NamedDate.ofFolders(if (parent == null) manifest.path(album) else folderPath(parent)) }
                        val added = m?.added?.takeIf { it > 0 }
                        val starred = m?.starred == true
                        items += if (old != null && old.path === path && old.name == e.name && old.kind == kind && old.source == MediaSource.DRIVE && old.size == e.size && old.content == content.hex &&
                            old.album == album && old.added == added && old.starred == starred && old.copies == e.replicas.size && old.taken == t && old.named == named
                        ) old else MediaItem(e.id, e.name, kind, MediaSource.DRIVE, e.size, content.hex, album, path, added, starred, e.replicas.size, t, named)
                    }
                }
            }
            // newest first where a date is known (a day folder's photos share its day: then when added),
            // then by name (camera names count up)
            // (written out: comparing through selectors makes objects for every one of millions of comparisons)
            items.sortWith { a, b ->
                val date = (b.date ?: 0L).compareTo(a.date ?: 0L)
                if (date != 0) return@sortWith date
                val added = (b.added ?: 0L).compareTo(a.added ?: 0L)
                if (added != 0) added else b.path.compareTo(a.path)
            }

            val albums = items.groupBy { it.album }.map { (id, list) ->
                val first = list.first()
                val (name, path) = when {
                    first.source == MediaSource.LIBRARY -> dirName(first.path).let { d -> (baseName(d).ifEmpty { d.ifEmpty { "Originals" } }) to d }
                    id == ROOT_ALBUM -> "My Drive" to ""
                    else -> {
                        val folderPath = folderPath(id)
                        (folderPath.lastOrNull() ?: "Folder") to folderPath.joinToString("/")
                    }
                }
                Album(id, name, path, first.source, list.size, list.sumOf { it.size }, first.id)
            }.sortedWith(compareBy<Album> { it.source }.thenBy { it.path.lowercase() })
            return MediaLibrary(items, albums, manifest.clock)
        }

        /** The album of drive media at the top of the drive (not in any folder). */
        const val ROOT_ALBUM = "root"

        /** Drive items (not the library's own entries). */
        fun isDriveEntry(e: Entry) = e.id.startsWith(DRIVE_PREFIX)
    }
}

/**
 * Dates read from names, for files whose own date isn't known yet: day folders as
 * `PHOTO_ARCHIVE_LAYOUT.md` and Shutterlink make them (`2025-06-12`, `2025-06-12 Venice`), and
 * camera or phone file names with the date in them (`IMG_20250612_101500.jpg`, `PXL_20250612…`).
 * In ms, the day (and time) read as UTC, as [MediaItem.taken].
 */
object NamedDate {
    private val DAY = Regex("""^((?:19|20)\d\d)-(\d\d)-(\d\d)(?:$|[ _.(-])""")
    private val IN_NAME = Regex("""(?:^|[^0-9])((?:19|20)\d\d)(\d\d)(\d\d)(?:[_-]?(\d\d)(\d\d)(\d\d)?\d{0,3})?(?![0-9])""")

    /** The day of the nearest day folder in [path] (the folder names from the top), or null. */
    fun ofFolders(path: List<String>): Long? {
        for (name in path.asReversed()) DAY.find(name)?.let { m -> return at(m.groupValues[1], m.groupValues[2], m.groupValues[3]) }
        return null
    }

    /** The date (and time, when there) in a file name, or null. */
    fun ofName(name: String): Long? {
        val m = IN_NAME.find(name) ?: return null
        val g = m.groupValues
        val day = at(g[1], g[2], g[3]) ?: return null
        if (g[4].isEmpty() || g[5].isEmpty()) return day
        val h = g[4].toInt(); val min = g[5].toInt(); val sec = g[6].ifEmpty { "0" }.toInt()
        if (h > 23 || min > 59 || sec > 59) return day
        return day + ((h * 60L + min) * 60 + sec) * 1000
    }

    private fun at(y: String, m: String, d: String): Long? {
        val year = y.toInt(); val month = m.toInt(); val day = d.toInt()
        if (month !in 1..12 || day !in 1..31) return null
        return runCatching { java.time.LocalDate.of(year, month, day).toEpochDay() * 86_400_000L }.getOrNull()
    }
}
