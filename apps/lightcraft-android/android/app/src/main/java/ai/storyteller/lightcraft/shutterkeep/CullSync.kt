package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.engine.Engine
import android.content.Context
import android.util.Log
import com.githin.nikontransfer.cloud.AlbumFolders
import com.githin.nikontransfer.cloud.CullFlag
import com.githin.nikontransfer.cloud.CullMark
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A photo's Pick/Reject (`none`, `pick`, `reject`) and stars, and when they were set (ms). */
data class Mark(val flag: String, val rating: Int, val modified: Long) {
    fun sameAs(flag: String, rating: Int) = this.flag == flag && this.rating == rating
}

/**
 * What [CullSync] keeps on the phone (`filesDir/shutterkeep/cull.json`): for each library photo,
 * the Pick/Reject and stars both sides last agreed on ([agreed]), and the ones changed here that
 * wait to be saved to the library ([out]). Pure, so it can be tested without a phone.
 */
class CullState(private val file: File?) {
    val agreed = HashMap<String, Mark>()
    val out = HashMap<String, Mark>()
    /** Nothing was kept yet: LightCraft's own marks haven't been offered to the library. */
    var fresh = true
        private set

    init {
        val text = file?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }
        if (text != null) {
            fresh = false
            runCatching {
                val root = Json.parseToJsonElement(text).jsonObject
                for ((key, map) in listOf("agreed" to agreed, "out" to out)) {
                    root[key]?.jsonObject?.forEach { (entry, v) ->
                        val a = v.jsonArray
                        map[entry] = Mark(a[0].jsonPrimitive.content, a[1].jsonPrimitive.int, a[2].jsonPrimitive.long)
                    }
                }
            }
        }
    }

    /** Photo [entry] was marked [flag]/[rating] here at [now]: queued unless the library already has it. */
    fun noteLocal(entry: String, flag: String, rating: Int, now: Long): Boolean {
        val a = agreed[entry]
        if (a?.sameAs(flag, rating) ?: (flag == "none" && rating == 0)) {
            return out.remove(entry) != null
        }
        if (out[entry]?.sameAs(flag, rating) == true) return false
        out[entry] = Mark(flag, rating, now)
        return true
    }

    /**
     * Put the waiting marks into [folders] (the library's, just read), except where the library has
     * a later change (that one wins and comes to LightCraft with [incoming]). Returns whether
     * [folders] changed; [sent] afterwards, once it is saved.
     */
    fun putInto(folders: AlbumFolders): Boolean {
        val marks = folders.cullMarks()
        var changed = false
        for ((entry, m) in out) {
            val cur = marks[entry]
            if (cur != null && cur.modified >= m.modified) continue
            if (cur != null && cur.flag.key == m.flag && cur.rating == m.rating) continue
            folders.setFlag(listOf(entry), CullFlag.of(m.flag), m.modified)
            folders.setRating(entry, m.rating, m.modified)
            changed = true
        }
        return changed
    }

    /** The waiting marks were saved (or a later one in the library replaced them). */
    fun sent(folders: AlbumFolders) {
        val marks = folders.cullMarks()
        for ((entry, m) in out) {
            val cur = marks[entry]
            when {
                cur == null || cur.modified < m.modified -> agreed[entry] = m
                // saved: the library stamps it at least as late as it was made here
                cur.flag.key == m.flag && cur.rating == m.rating -> agreed[entry] = Mark(m.flag, m.rating, cur.modified)
                // otherwise a later change in the library replaced it: [incoming] brings that one here
            }
        }
        out.clear()
    }

    /**
     * The library's marks that changed since they were last agreed, for photos LightCraft has
     * ([photoOf]); not one changed here and still waiting (it is saved first). A RAW and its JPEG
     * ([partner]: the pair's other file) are marked as one: Shutterkeep marks the JPEG, the later
     * mark of either goes for both.
     */
    fun incoming(marks: Map<String, CullMark>, photoOf: (String) -> Long?, partner: (String) -> String? = { null }): List<Pair<CullMark, Long>> =
        marks.values.flatMap { m ->
            val other = partner(m.item)
            val theirs = other?.let { marks[it] }
            if (theirs != null && (theirs.modified > m.modified || (theirs.modified == m.modified && other < m.item))) return@flatMap emptyList()
            if (m.item in out || (other != null && other in out)) return@flatMap emptyList()
            listOfNotNull(m.item, other).mapNotNull { entry ->
                val photo = photoOf(entry) ?: return@mapNotNull null
                val a = agreed[entry]
                if (a != null && (a.modified >= m.modified || (entry != m.item && a.sameAs(m.flag.key, m.rating)))) return@mapNotNull null
                if (a == null && m.flag == CullFlag.NONE && m.rating == 0) return@mapNotNull null
                m.copy(item = entry) to photo
            }
        }

    fun took(m: CullMark) {
        agreed[m.item] = Mark(m.flag.key, m.rating.coerceIn(0, 5), m.modified)
    }

    fun forget(entries: Collection<String>) {
        entries.forEach { agreed.remove(it); out.remove(it) }
    }

    fun save() {
        val f = file ?: return
        fresh = false
        fun obj(m: Map<String, Mark>) = JsonObject(m.mapValues { (_, v) -> JsonArray(listOf(JsonPrimitive(v.flag), JsonPrimitive(v.rating), JsonPrimitive(v.modified))) })
        val text = JsonObject(mapOf("agreed" to obj(agreed), "out" to obj(out))).toString()
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }
}

/**
 * Pick/Reject and stars shared with Shutterkeep's Clean up: they are the library's culling marks
 * (`meta.folders` › `cull`, [AlbumFolders.cullMarks]). A change here is saved there (with the edit
 * records, by [EditWorker], or at the next refresh); one made in Shutterkeep (or another app) comes
 * to LightCraft at each refresh. The later change wins.
 */
object CullSync {
    private const val TAG = "ShutterkeepCull"
    private const val CHUNK = 500

    @Volatile private var stateInstance: CullState? = null

    private fun file(context: Context) = File(Shutterkeep.dir(context), "cull.json")

    private fun state(context: Context): CullState =
        stateInstance ?: synchronized(this) { stateInstance ?: CullState(file(context)).also { stateInstance = it } }

    /** Photo [entry]'s mark as the library has it (null: none known). */
    fun agreed(context: Context, entry: String): Mark? = synchronized(this) { state(context).agreed[entry] }

    fun waiting(context: Context): Int = synchronized(this) { state(context).out.size }

    /** From [EditSync.collect]: photo [entry]'s flag and stars as they are now in LightCraft. */
    fun noteLocal(context: Context, entry: String, flag: String, rating: Int, now: Long) = synchronized(this) {
        val s = state(context)
        if (s.noteLocal(entry, flag, rating, now)) s.save()
    }

    /** The waiting marks put into [folders]; true when [folders] changed and must be saved. */
    fun putInto(context: Context, folders: AlbumFolders): Boolean = synchronized(this) { state(context).putInto(folders) }

    fun sent(context: Context, folders: AlbumFolders) = synchronized(this) {
        val s = state(context)
        s.sent(folders)
        s.save()
    }

    /**
     * Take the library's marks that changed ([folders], as just read) into LightCraft's photos
     * ([photoOf]), except those open in the editor ([busy]); the first time, LightCraft's own flags
     * and stars are offered to the library. Returns how many photos changed here.
     */
    suspend fun take(context: Context, engine: Engine, folders: AlbumFolders, photoOf: Map<String, Long>, busy: Set<Long>, partner: (String) -> String? = { null }): Int {
        val s = state(context)
        if (s.fresh) offerOwn(context, engine, folders, photoOf)
        val todo = synchronized(this) { s.incoming(folders.cullMarks(), photoOf::get, partner) }.filter { it.second !in busy }
        var changed = 0
        for (chunk in todo.chunked(CHUNK)) {
            val now = engine.command { chunk.associate { (_, photo) -> photo to photo(photo.toULong()) } }
            for ((m, photo) in chunk) {
                val info = now[photo] ?: continue
                val rating = m.rating.coerceIn(0, 5)
                val ok = runCatching {
                    engine.command {
                        if (info.rating.toInt() != rating) execute("photo.rate", JSONObject().put("ids", JSONArray().put(photo)).put("rating", rating).toString())
                        if (flagKey(info.flag) != m.flag.key) execute("photo.flag", JSONObject().put("flag", m.flag.key).put("ids", JSONArray().put(photo)).toString())
                    }
                }.onFailure { Log.w(TAG, "mark not taken", it) }.isSuccess
                if (ok) {
                    synchronized(this) { s.took(m) }
                    if (info.rating.toInt() != rating || flagKey(info.flag) != m.flag.key) changed++
                }
            }
        }
        synchronized(this) { s.save() }
        return changed
    }

    /** First time: photos flagged or starred in LightCraft that the library has no mark for go to it. */
    private suspend fun offerOwn(context: Context, engine: Engine, folders: AlbumFolders, photoOf: Map<String, Long>) {
        val marks = folders.cullMarks()
        val s = state(context)
        val now = System.currentTimeMillis()
        for (chunk in photoOf.entries.filter { it.key !in marks }.chunked(CHUNK)) {
            val infos = engine.command { chunk.associate { (entry, photo) -> entry to photo(photo.toULong()) } }
            synchronized(this) {
                for ((entry, info) in infos) {
                    if (info == null || (info.rating.toInt() == 0 && info.flag == PhotoFlag.UNFLAGGED)) continue
                    s.noteLocal(entry, flagKey(info.flag), info.rating.toInt(), now)
                }
            }
        }
        synchronized(this) { s.save() }
    }

    fun forget(context: Context, entries: Collection<String>) = synchronized(this) {
        val s = state(context)
        s.forget(entries)
        s.save()
    }

    /** Unlinked: everything known goes. */
    fun clear(context: Context) = synchronized(this) {
        file(context).delete()
        stateInstance = null
    }

    fun flagKey(f: PhotoFlag): String = when (f) {
        PhotoFlag.PICK -> "pick"
        PhotoFlag.REJECT -> "reject"
        PhotoFlag.UNFLAGGED -> "none"
    }
}
