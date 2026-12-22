package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.MediaKind
import com.githin.nikontransfer.cloud.MediaSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

/** A photo of the Shutterkeep library that LightCraft added to its own library. */
data class CloudRecord(
    /** The library's entry id (`drive.<16 hex>`, `original.<id>`). */
    val entry: String,
    /** The photo's id in LightCraft's library. */
    val photo: Long,
    /** The content id (SHA-256 hex) of the file when it was added. */
    val content: String,
    val name: String,
    /** Its original has been downloaded to the phone (it opened in the editor). */
    val local: Boolean = false,
    /** Deleted in LightCraft: it isn't added again. */
    val removed: Boolean = false,
)

/**
 * The library photos LightCraft added (`filesDir/shutterkeep/photos.json`), kept in memory once
 * read. Written whole through a temporary file, so a crash leaves the old list or the new one.
 */
class CloudRecords(private val file: File) {
    private class Kept(val byEntry: Map<String, CloudRecord>) {
        val byPhoto: Map<Long, CloudRecord> = byEntry.values.associateBy { it.photo }
        val byContent: Map<String, List<CloudRecord>> by lazy { byEntry.values.filter { !it.removed && !it.local }.groupBy { it.content } }
    }

    // read without waiting: every grid tile asks for its record, also while a refresh writes them all
    @Volatile private var kept: Kept? = null

    private fun kept(): Kept = kept ?: synchronized(this) { kept ?: Kept(read()).also { kept = it } }

    fun all(): Map<String, CloudRecord> = kept().byEntry

    fun forPhoto(photo: Long): CloudRecord? = kept().byPhoto[photo]?.takeIf { !it.removed }

    /** The photos with content [content] whose originals aren't on the phone. */
    fun withContent(content: String): List<CloudRecord> = kept().byContent[content].orEmpty()

    /** Add or replace [records] (by entry). */
    @Synchronized
    fun put(records: Collection<CloudRecord>) {
        if (records.isEmpty()) return
        write(all() + records.associateBy { it.entry })
    }

    @Synchronized
    fun remove(entries: Collection<String>) {
        if (entries.isEmpty()) return
        write(all() - entries.toSet())
    }

    @Synchronized
    fun clear() {
        file.delete()
        kept = Kept(emptyMap())
    }

    private fun read(): Map<String, CloudRecord> {
        if (!file.isFile) return emptyMap()
        val root = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull() ?: return emptyMap()
        return root["photos"]?.jsonArray.orEmpty().mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val entry = o["entry"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val photo = o["photo"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            CloudRecord(
                entry,
                photo,
                o["content"]?.jsonPrimitive?.content.orEmpty(),
                o["name"]?.jsonPrimitive?.content.orEmpty(),
                o["local"]?.jsonPrimitive?.booleanOrNull ?: false,
                o["removed"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
        }.associateBy { it.entry }
    }

    private fun write(m: Map<String, CloudRecord>) {
        val photos = m.values.sortedBy { it.photo }.map { r ->
            JsonObject(
                buildMap {
                    put("entry", JsonPrimitive(r.entry))
                    put("photo", JsonPrimitive(r.photo))
                    put("content", JsonPrimitive(r.content))
                    put("name", JsonPrimitive(r.name))
                    if (r.local) put("local", JsonPrimitive(true))
                    if (r.removed) put("removed", JsonPrimitive(true))
                },
            )
        }
        val text = JsonObject(mapOf("format" to JsonPrimitive("lightcraft-shutterkeep-photos"), "version" to JsonPrimitive(1), "photos" to JsonArray(photos))).toString()
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) throw java.io.IOException("can't write $file")
        }
        kept = Kept(m)
    }
}

private val HEX = "0123456789abcdef".toCharArray()

/**
 * The name entry [entry]'s pictures are kept under: the first 16 bytes of its SHA-256, in hex. A
 * refresh asks for every photo of the library several times over: `"%02x".format` made that slow.
 */
fun previewKey(entry: String): String {
    val d = java.security.MessageDigest.getInstance("SHA-256").digest(entry.toByteArray())
    val out = CharArray(32)
    for (i in 0 until 16) {
        out[2 * i] = HEX[(d[i].toInt() shr 4) and 15]
        out[2 * i + 1] = HEX[d[i].toInt() and 15]
    }
    return String(out)
}

/** What a refresh changes in LightCraft's library. */
data class CloudPlan(
    /** New in the library: they join LightCraft's. */
    val add: List<MediaItem> = emptyList(),
    /** Gone from the library (or replaced by other content) and never opened here: they leave LightCraft. */
    val drop: List<CloudRecord> = emptyList(),
    /** Gone from the library but opened here: they stay as ordinary photos, no longer followed. */
    val detach: List<CloudRecord> = emptyList(),
    /** Deleted in LightCraft (no longer in its library): remembered, so they aren't added again. */
    val forget: List<CloudRecord> = emptyList(),
)

object CloudPlanner {
    /** The folder Save to Shutterkeep writes exports to ([Shutterkeep.FOLDER]). */
    const val EXPORTS = "LightCraft"

    /**
     * Whether LightCraft shows [item]: a photo or raw file (LightCraft edits no videos), not in the
     * `LightCraft` folder Save to Shutterkeep writes (exports of photos LightCraft already has).
     */
    fun shows(item: MediaItem): Boolean =
        (item.kind == MediaKind.PHOTO || item.kind == MediaKind.RAW) &&
            !(item.source == MediaSource.DRIVE && item.path.substringBefore('/') == EXPORTS) &&
            !isEditedVersion(item)

    /**
     * Whether [item] is an edited version: a file in an album's `Edited` folder (any letter case, or
     * a folder below one). LightCraft's own exports go there, and an edit is shown on its original,
     * not as a photo of its own.
     */
    fun isEditedVersion(item: MediaItem): Boolean =
        item.source == MediaSource.DRIVE &&
            item.path.split('/').dropLast(1).any { it.trim().equals(DriveSync.EDITED, ignoreCase = true) }

    /**
     * What a refresh does with the library's [items] (already filtered by [shows]), what was added
     * before ([records]), and which of those photos LightCraft's library still has ([inLibrary]).
     */
    /**
     * Whether a refresh has to go through the library's photos again, given the ids of the library
     * entries that changed since the last time ([Manifest.changedSince]): not when only edit
     * records changed (another device's edits: [EditSync] takes those).
     */
    fun needsPlan(changed: Collection<String>): Boolean = changed.any { !it.startsWith(DriveSync.EDIT_PREFIX) }

    /**
     * [edits]: entries that are edited versions ([isEditedVersion]). One added before (when
     * LightCraft still listed them) leaves even if it was opened here: it is an export of a photo
     * LightCraft has.
     */
    fun plan(items: List<MediaItem>, records: Map<String, CloudRecord>, inLibrary: (Long) -> Boolean, edits: Set<String> = emptySet()): CloudPlan {
        val now = items.associateBy { it.id }
        val add = ArrayList<MediaItem>()
        val drop = ArrayList<CloudRecord>()
        val detach = ArrayList<CloudRecord>()
        val forget = ArrayList<CloudRecord>()
        for (r in records.values) {
            if (r.removed) continue
            val item = now[r.entry]
            when {
                !inLibrary(r.photo) -> forget += r
                item == null -> if (r.local && r.entry !in edits) detach += r else drop += r
                item.content != r.content && !r.local -> {
                    drop += r
                    add += item
                }
            }
        }
        for (item in items) if (item.id !in records) add += item
        return CloudPlan(add.distinctBy { it.id }, drop, detach, forget)
    }
}
