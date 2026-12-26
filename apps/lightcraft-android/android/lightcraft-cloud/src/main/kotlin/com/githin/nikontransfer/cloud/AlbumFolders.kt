package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * A folder of albums, such as a trip ("Venice 2025"): a name and the albums ([Album.id])
 * it groups. Nothing is moved: the albums stay where they are, and an album can be in several
 * folders. A deleted folder is kept as a tombstone ([deleted]) so a device that hasn't seen the
 * delete doesn't bring it back.
 */
data class AlbumFolder(
    val id: String,
    val name: String,
    /** The albums in it, in the order they were added. */
    val albums: List<String>,
    /** The photo shown on its tile (a media item id); null: the newest photo of its albums. */
    val cover: String? = null,
    val created: Long,
    /** When it was last changed, on whichever device (ms): the later change wins. */
    val modified: Long,
    val deleted: Boolean = false,
    /**
     * The trip going on now: new day albums dated after its last day join it ([TripGrowth]), until
     * a few days pass with none. One folder at a time has it (turning it on turns it off elsewhere).
     */
    val addsNewDays: Boolean = false,
    /**
     * While [addsNewDays]: day albums from this day on (`YYYY-MM-DD`) join it, even when it has no
     * day yet or its last day is long past (a trip started, or picked up again, from Shutterlink).
     */
    val joinFrom: String? = null,
    /** What a newer version put into it: kept. */
    val more: JsonObject = JsonObject(emptyMap()),
)

/**
 * What was written about one astro session ([AstroSession.id]) and the subs marked to leave out of
 * the stack (media item ids). Marking changes nothing on the drive: moving the marked subs into a
 * `Rejected` folder is a separate step the user takes.
 */
data class AstroNote(
    val session: String,
    val notes: String,
    val marked: Set<String>,
    /** When it was last changed, on whichever device (ms): the later change wins. */
    val modified: Long,
)

/** A photo's culling flag ([CullMark.flag]). */
enum class CullFlag(val key: String) {
    NONE("none"), PICK("pick"), REJECT("reject");

    companion object {
        fun of(key: String?): CullFlag = entries.firstOrNull { it.key == key } ?: NONE
    }
}

/**
 * How a photo was marked while culling: Pick or Reject, a rating (0: none, 1–5 stars) and
 * [keep] ("not blurry, don't suggest it again"). Nothing on the drive changes: a Reject is only a
 * mark until the person deletes the rejects. Kept by media item id ([MediaItem.id]); a cleared
 * mark stays as a tombstone (all defaults) so a device that hasn't seen the change doesn't bring
 * the old mark back.
 */
data class CullMark(
    val item: String,
    val flag: CullFlag = CullFlag.NONE,
    val rating: Int = 0,
    val keep: Boolean = false,
    /** When it was last changed, on whichever device (ms): the later change wins. */
    val modified: Long = 0,
) {
    val isEmpty: Boolean get() = flag == CullFlag.NONE && rating == 0 && !keep
}

/**
 * The edit of photo [item] chosen as its main one: the one its tile shows and a client gets. It is
 * the saved file [file] or LightCraft's variant [variant] (which wins when both are given, since a
 * variant saved again is another file); neither: LightCraft's own edit, whatever it is. A photo
 * without a choice shows LightCraft's main variant, else its newest edit.
 */
data class MainEdit(
    val item: String,
    val file: String?,
    val variant: String?,
    /** When it was chosen, on whichever device (ms): the later choice wins, also over one made in LightCraft ([EditLook.mainAt]). */
    val modified: Long,
)

/**
 * The library's album folders: the manifest entry `meta.folders`, stored like `meta.drive` (every
 * account, encrypted with the data key). Shutterkeep makes and edits them; Shutterlink only picks
 * the trip new photos join and starts one ([setAddsNewDays], [create]), saved with [TripFolders].
 *
 * Copies merge folder by folder: the later [AlbumFolder.modified] wins whole, a delete winning a
 * tie. So two devices that change different folders offline both keep their change; two that
 * change the same folder keep the later one.
 */
class AlbumFolders(
    private val folders: MutableMap<String, AlbumFolder> = sortedMapOf(),
    /** Notes and marked subs of astro sessions, kept with the folders (merged the same way, session by session). */
    private val notes: MutableMap<String, AstroNote> = sortedMapOf(),
    /** Culling marks (Pick, Reject, rating, keep), photo by photo, merged the same way. */
    private val marks: MutableMap<String, CullMark> = sortedMapOf(),
    /** Top-level keys a newer version wrote that this one doesn't know: written back as they were. */
    private val extra: MutableMap<String, JsonElement> = sortedMapOf(),
    /** The main edit chosen for a photo, photo by photo, merged the same way. */
    private val mains: MutableMap<String, MainEdit> = sortedMapOf(),
) {
    /** Every folder, tombstones included. */
    fun all(): List<AlbumFolder> = synchronized(this) { folders.values.toList() }

    /** The folders not deleted, by name. */
    fun live(): List<AlbumFolder> = all().filter { !it.deleted }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })

    fun get(id: String): AlbumFolder? = synchronized(this) { folders[id] }?.takeIf { !it.deleted }

    /** The folders [album] is in. */
    fun containing(album: String): List<AlbumFolder> = live().filter { album in it.albums }

    /** Fold in another copy (another device's, the accounts'). Returns whether anything changed. */
    fun merge(other: AlbumFolders): Boolean = synchronized(this) {
        var changed = false
        for (f in other.all()) {
            val mine = folders[f.id]
            if (mine == null || wins(f, mine)) {
                folders[f.id] = f
                changed = true
            }
        }
        // a newer version's keys: kept (the copy that has them wins; this version can't merge them)
        for ((k, v) in other.extraKeys()) if (extra[k] != v) {
            extra[k] = v
            changed = true
        }
        for (m in other.cullMarks().values) {
            val mine = marks[m.item]
            if (mine == null || m.modified > mine.modified || (m.modified == mine.modified && m.toString() > mine.toString())) {
                marks[m.item] = m
                changed = true
            }
        }
        for (m in other.mainEdits().values) {
            val mine = mains[m.item]
            if (mine == null || m.modified > mine.modified || (m.modified == mine.modified && m.toString() > mine.toString())) {
                mains[m.item] = m
                changed = true
            }
        }
        for (n in other.astroNotes().values) {
            val mine = notes[n.session]
            if (mine == null || n.modified > mine.modified || (n.modified == mine.modified && n.toString() > mine.toString())) {
                notes[n.session] = n
                changed = true
            }
        }
        changed
    }

    fun copy(): AlbumFolders = synchronized(this) { AlbumFolders(folders.toSortedMap(), notes.toSortedMap(), marks.toSortedMap(), extra.toSortedMap(), mains.toSortedMap()) }

    private fun extraKeys(): Map<String, JsonElement> = synchronized(this) { HashMap(extra) }

    // ---- culling marks

    /** Every culling mark, cleared ones (tombstones) included. */
    fun cullMarks(): Map<String, CullMark> = synchronized(this) { HashMap(marks) }

    /** [item]'s mark, if it has one that isn't cleared. */
    fun cullMark(item: String): CullMark? = synchronized(this) { marks[item] }?.takeUnless { it.isEmpty }

    /** Flag [items] Pick, Reject or neither. */
    fun setFlag(items: Collection<String>, flag: CullFlag, now: Long) = items.forEach { id -> changeMark(id, now) { it.copy(flag = flag) } }

    /** Rate [item] 1–5 stars (0: no rating). */
    fun setRating(item: String, rating: Int, now: Long) {
        require(rating in 0..5) { "a rating is 0 to 5" }
        changeMark(item, now) { it.copy(rating = rating) }
    }

    /** Mark [items] as fine ("not blurry, not too dark: don't suggest them again"), or not. */
    fun setKeep(items: Collection<String>, keep: Boolean, now: Long) = items.forEach { id -> changeMark(id, now) { it.copy(keep = keep) } }

    private fun changeMark(item: String, now: Long, f: (CullMark) -> CullMark) = synchronized(this) {
        val cur = marks[item] ?: CullMark(item)
        val next = f(cur)
        if (next.flag == cur.flag && next.rating == cur.rating && next.keep == cur.keep) return@synchronized
        marks[item] = next.copy(modified = maxOf(now, cur.modified + 1))
    }

    // ---- the main edit of a photo

    /** Every main edit chosen, by photo. */
    fun mainEdits(): Map<String, MainEdit> = synchronized(this) { HashMap(mains) }

    /** Make the saved file [file], or LightCraft's variant [variant], photo [item]'s main edit ([MainEdit]). */
    fun setMainEdit(item: String, file: String?, variant: String?, now: Long) = synchronized(this) {
        mains[item] = MainEdit(item, file, variant, maxOf(now, (mains[item]?.modified ?: 0) + 1))
    }

    // ---- astro sessions' notes and marked subs

    fun astroNotes(): Map<String, AstroNote> = synchronized(this) { HashMap(notes) }

    /** Set what is written about [session] (blank clears it). */
    fun setAstroNotes(session: String, text: String, now: Long) = changeNote(session, now) { it.copy(notes = text.trim().take(MAX_NOTES)) }

    /** Mark [items] of [session] to leave out of the stack, or ([on] false) unmark them. */
    fun mark(session: String, items: Collection<String>, on: Boolean, now: Long) =
        changeNote(session, now) { it.copy(marked = if (on) it.marked + items else it.marked - items.toSet()) }

    private fun changeNote(session: String, now: Long, f: (AstroNote) -> AstroNote) = synchronized(this) {
        val cur = notes[session] ?: AstroNote(session, "", emptySet(), 0)
        val next = f(cur)
        if (next.notes == cur.notes && next.marked == cur.marked) return@synchronized
        notes[session] = next.copy(modified = maxOf(now, cur.modified + 1))
    }

    // ---- changes (each stamps the folder's `modified` with [now])

    /** A new folder called [name] holding [albums]; its id. */
    fun create(
        name: String,
        albums: List<String>,
        now: Long,
        rng: Random = Random.SECURE,
        addsNewDays: Boolean = false,
        joinFrom: String? = null,
    ): String {
        val clean = cleanName(name)
        val id = "fold-" + ByteArray(8).also(rng::fill).joinToString("") { "%02x".format(it) }
        if (addsNewDays) stopAddingNewDays(except = null, now = now)
        put(AlbumFolder(id, clean, albums.distinct(), null, now, now, addsNewDays = addsNewDays, joinFrom = joinFrom?.takeIf { addsNewDays }))
        return id
    }

    /**
     * Whether new day albums join the folder ([AlbumFolder.addsNewDays]); on turns it off in the
     * others. [joinFrom]: day albums from that day on join it ([AlbumFolder.joinFrom]).
     */
    fun setAddsNewDays(id: String, on: Boolean, now: Long, joinFrom: String? = null) {
        if (on) stopAddingNewDays(except = id, now = now)
        change(id, now) { it.copy(addsNewDays = on, joinFrom = if (on) joinFrom ?: it.joinFrom else null) }
    }

    /** The folder new day albums join now, if any (the later change, when two devices each turned one on). */
    fun growing(): AlbumFolder? = live().filter { it.addsNewDays }.maxWithOrNull(compareBy<AlbumFolder> { it.modified }.thenBy { it.id })

    private fun stopAddingNewDays(except: String?, now: Long) {
        for (f in live()) if (f.addsNewDays && f.id != except) change(f.id, now) { it.copy(addsNewDays = false, joinFrom = null) }
    }

    fun rename(id: String, name: String, now: Long) = change(id, now) { it.copy(name = cleanName(name)) }

    /** Add [albums] to the folder (those already in it stay where they are). */
    fun add(id: String, albums: List<String>, now: Long) = change(id, now) { it.copy(albums = (it.albums + albums).distinct()) }

    /** Take [albums] out of the folder (the albums themselves aren't touched). */
    fun remove(id: String, albums: Collection<String>, now: Long) = change(id, now) { f ->
        val gone = albums.toSet()
        f.copy(albums = f.albums.filter { it !in gone })
    }

    /** Show [item] on the folder's tile (null: the newest photo). */
    fun setCover(id: String, item: String?, now: Long) = change(id, now) { it.copy(cover = item) }

    /** Delete the folder: only the grouping goes, never an album or a photo. */
    fun delete(id: String, now: Long) = change(id, now) { it.copy(albums = emptyList(), cover = null, deleted = true, addsNewDays = false, joinFrom = null) }

    private fun change(id: String, now: Long, f: (AlbumFolder) -> AlbumFolder) {
        val cur = get(id) ?: throw CloudException.NotFound("that folder is gone")
        // later than the change it replaces, even if this phone's clock is behind
        put(f(cur).copy(modified = maxOf(now, cur.modified + 1)))
    }

    private fun put(f: AlbumFolder) = synchronized(this) { folders[f.id] = f }

    fun toJson(): ByteArray = buildJsonObject {
        put("format", JsonPrimitive(FORMAT))
        put("version", JsonPrimitive(VERSION))
        put("folders", JsonObject(all().associate { f ->
            f.id to buildJsonObject {
                for ((k, v) in f.more) put(k, v)
                put("name", JsonPrimitive(f.name))
                put("albums", JsonArray(f.albums.map(::JsonPrimitive)))
                put("cover", f.cover?.let(::JsonPrimitive) ?: JsonNull)
                put("created", JsonPrimitive(f.created))
                put("modified", JsonPrimitive(f.modified))
                put("deleted", JsonPrimitive(f.deleted))
                if (f.addsNewDays) put("addsNewDays", JsonPrimitive(true))
                f.joinFrom?.let { put("joinFrom", JsonPrimitive(it)) }
            }
        }.toSortedMap()))
        val c = cullMarks()
        if (c.isNotEmpty()) put("cull", JsonObject(c.mapValues { (_, m) ->
            buildJsonObject {
                if (m.flag != CullFlag.NONE) put("f", JsonPrimitive(m.flag.key))
                if (m.rating != 0) put("r", JsonPrimitive(m.rating))
                if (m.keep) put("k", JsonPrimitive(true))
                put("m", JsonPrimitive(m.modified))
            }
        }.toSortedMap()))
        val e = mainEdits()
        if (e.isNotEmpty()) put("mainEdits", JsonObject(e.mapValues { (_, x) ->
            buildJsonObject {
                x.file?.let { put("f", JsonPrimitive(it)) }
                x.variant?.let { put("v", JsonPrimitive(it)) }
                put("m", JsonPrimitive(x.modified))
            }
        }.toSortedMap()))
        for ((k, v) in extraKeys()) if (k !in KNOWN) put(k, v)
        val n = astroNotes()
        if (n.isNotEmpty()) put("astro", JsonObject(n.mapValues { (_, a) ->
            buildJsonObject {
                put("notes", JsonPrimitive(a.notes))
                put("marked", JsonArray(a.marked.sorted().map(::JsonPrimitive)))
                put("modified", JsonPrimitive(a.modified))
            }
        }.toSortedMap()))
    }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        const val ID = "meta.folders"
        const val NAME = "album folders"
        const val FORMAT = "shutterkeep-album-folders"
        const val VERSION = 1
        const val MAX_NAME = 100
        const val MAX_NOTES = 4000

        /** The top-level keys this version reads and writes itself. */
        private val KNOWN = setOf("format", "version", "folders", "astro", "cull", "mainEdits")

        /** The most the phone reads back of its own copy. */
        const val MAX_BYTES = 16L shl 20

        /** [name] trimmed; throws [CloudException.InvalidName] when empty or too long. */
        fun cleanName(name: String): String {
            val n = name.trim().replace(Regex("\\s+"), " ")
            if (n.isEmpty()) throw CloudException.InvalidName("a folder needs a name")
            if (n.length > MAX_NAME) throw CloudException.InvalidName("that name is too long (at most $MAX_NAME characters)")
            return n
        }

        /** Whether [a] replaces [b] (the same folder's two copies). */
        fun wins(a: AlbumFolder, b: AlbumFolder): Boolean = when {
            a.modified != b.modified -> a.modified > b.modified
            a.deleted != b.deleted -> a.deleted
            else -> a.toString() > b.toString() // the same everywhere, whichever copy came first
        }

        /**
         * Read a copy. One written by a newer version (another `version`) or another format is
         * refused with [CloudException.Corrupt], so it is never written over by this one.
         */
        fun fromJson(data: ByteArray): AlbumFolders {
            val root = runCatching { Json.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject }
                .getOrElse { throw CloudException.Corrupt("the album folders aren't JSON") }
            if (root["format"]?.jsonPrimitive?.contentOrNull != FORMAT) throw CloudException.Corrupt("not album folders")
            val version = root["version"]?.jsonPrimitive?.intOrNull
            if (version != VERSION) throw CloudException.Corrupt("album folders of version $version (this version reads $VERSION)")
            val out = sortedMapOf<String, AlbumFolder>()
            for ((id, e) in runCatching { root["folders"]?.jsonObject }.getOrNull().orEmpty()) {
                val o = runCatching { e.jsonObject }.getOrNull() ?: continue
                val name = o["name"]?.jsonPrimitive?.contentOrNull ?: continue
                out[id] = AlbumFolder(
                    id = id,
                    name = name,
                    albums = runCatching { o["albums"]!!.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull } }.getOrDefault(emptyList()),
                    cover = o["cover"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull,
                    created = o["created"]?.jsonPrimitive?.longOrNull ?: 0,
                    modified = o["modified"]?.jsonPrimitive?.longOrNull ?: 0,
                    deleted = o["deleted"]?.jsonPrimitive?.booleanOrNull ?: false,
                    addsNewDays = o["addsNewDays"]?.jsonPrimitive?.booleanOrNull ?: false,
                    joinFrom = o["joinFrom"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
                        ?.takeIf { runCatching { java.time.LocalDate.parse(it) }.isSuccess },
                    more = JsonObject(o - setOf("name", "albums", "cover", "created", "modified", "deleted", "addsNewDays", "joinFrom")),
                )
            }
            val notes = sortedMapOf<String, AstroNote>()
            for ((id, e) in runCatching { root["astro"]?.jsonObject }.getOrNull().orEmpty()) {
                val o = runCatching { e.jsonObject }.getOrNull() ?: continue
                notes[id] = AstroNote(
                    session = id,
                    notes = o["notes"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    marked = runCatching { o["marked"]!!.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }.toSet() }.getOrDefault(emptySet()),
                    modified = o["modified"]?.jsonPrimitive?.longOrNull ?: 0,
                )
            }
            val marks = sortedMapOf<String, CullMark>()
            for ((id, e) in runCatching { root["cull"]?.jsonObject }.getOrNull().orEmpty()) {
                val o = runCatching { e.jsonObject }.getOrNull() ?: continue
                marks[id] = CullMark(
                    item = id,
                    flag = CullFlag.of(o["f"]?.jsonPrimitive?.contentOrNull),
                    rating = (o["r"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, 5),
                    keep = o["k"]?.jsonPrimitive?.booleanOrNull ?: false,
                    modified = o["m"]?.jsonPrimitive?.longOrNull ?: 0,
                )
            }
            val mains = sortedMapOf<String, MainEdit>()
            for ((id, e) in runCatching { root["mainEdits"]?.jsonObject }.getOrNull().orEmpty()) {
                val o = runCatching { e.jsonObject }.getOrNull() ?: continue
                mains[id] = MainEdit(id, o["f"]?.jsonPrimitive?.contentOrNull, o["v"]?.jsonPrimitive?.contentOrNull, o["m"]?.jsonPrimitive?.longOrNull ?: 0)
            }
            return AlbumFolders(out, notes, marks, root.filterKeys { it !in KNOWN }.toSortedMap(), mains)
        }
    }
}
