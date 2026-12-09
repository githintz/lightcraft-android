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
) {
    /** The date it is sorted and grouped by: taken, else added to the drive. */
    val date: Long? get() = taken ?: added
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

        /** LightCraft's id for a folder of originals (`drive::library_dir_id`): `lib.dir.` + 16 hex of SHA-256(path). */
        fun libraryDirId(dir: String): String {
            val d = MessageDigest.getInstance("SHA-256").digest(dir.toByteArray(Charsets.UTF_8))
            return "lib.dir." + d.joinToString("") { "%02x".format(it) }.take(16)
        }

        /** The visual media of [manifest]; [kinds] picks which kinds count (photos and videos by default). */
        fun build(
            manifest: Manifest,
            meta: DriveMeta,
            taken: (content: String) -> Long? = { null },
            kinds: Set<MediaKind> = MediaKind.entries.filter { it.isVisual }.toSet(),
        ): MediaLibrary {
            val entries = manifest.entries().toList()
            val byId = entries.associateBy { it.id }
            val items = ArrayList<MediaItem>()

            fun trashedAbove(id: String): Boolean {
                var cur = manifest.effectiveParent(id)
                repeat(Manifest.MAX_DEPTH) {
                    val p = cur ?: return false
                    val pe = byId[p] ?: return false
                    if (pe.trashed) return true
                    cur = manifest.effectiveParent(p)
                }
                return false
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
                        if (kind !in kinds || trashedAbove(e.id)) continue
                        val m = meta.items[e.id]
                        val parent = manifest.effectiveParent(e.id)
                        val album = parent ?: ROOT_ALBUM
                        val path = manifest.path(e.id).joinToString("/")
                        items += MediaItem(e.id, e.name, kind, MediaSource.DRIVE, e.size, content.hex, album, path, m?.added?.takeIf { it > 0 }, m?.starred == true, e.replicas.size, taken(content.hex))
                    }
                }
            }
            // newest first where a date is known, then by name (camera names count up)
            items.sortWith(compareByDescending<MediaItem> { it.date ?: 0L }.thenByDescending { it.path })

            val albums = items.groupBy { it.album }.map { (id, list) ->
                val first = list.first()
                val (name, path) = when {
                    first.source == MediaSource.LIBRARY -> dirName(first.path).let { d -> (baseName(d).ifEmpty { d.ifEmpty { "Originals" } }) to d }
                    id == ROOT_ALBUM -> "My Drive" to ""
                    else -> {
                        val folderPath = manifest.path(id)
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
