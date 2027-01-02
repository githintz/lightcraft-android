package ai.storyteller.lightcraft.shutterkeep

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.security.MessageDigest

/**
 * What an edit record carries of a photo: LightCraft's develop settings (JSON, whole), its
 * rating, flag (`none`, `pick`, `reject`) and colour label. Never pixels.
 */
data class EditFields(
    val develop: String,
    val rating: Int,
    val flag: String,
    val label: String?,
    val edited: Boolean,
    /** The photo's edit variants, in order (the one in [develop] among them); empty: none made. */
    val variants: List<VariantRecord> = emptyList(),
    /** The variant whose settings are [develop]. */
    val variant: String? = null,
    /** The variant shown in place of the photo (null: [variant]). */
    val main: String? = null,
    /** When [main] was chosen (ms; 0: not known). */
    val mainAt: Long = 0,
) {
    /**
     * Nothing but Pick/Reject and stars: those are in the library's own marks ([CullSync]), so a photo
     * never edited needs no record of its own for them (a few hundred marked in Shutterkeep came back
     * as a few hundred files, one by one).
     */
    val onlyMarks: Boolean get() = !edited && label == null && variants.isEmpty() && variant == null && main == null

    /** These settings with the library's later [mark] of the photo (an edit record may be older than its marks). */
    fun marked(mark: Mark?, recordAt: Long): EditFields = if (mark != null && mark.modified > recordAt) copy(rating = mark.rating, flag = mark.flag) else this

    /**
     * What changes when the user changes the photo. A photo never edited counts by its rating, flag
     * and label only, so settings LightCraft gives it itself (an import's, once its original
     * arrives) are never sent as an edit.
     */
    fun signature(): String {
        val develop = if (edited) develop else ""
        val parts = mutableListOf(develop, rating.toString(), flag, label.orEmpty())
        // only when there are variants, so records sent before them aren't all sent again
        if (variants.isNotEmpty() || variant != null || main != null) {
            parts += listOf(variant.orEmpty(), main.orEmpty()) + variants.flatMap { listOf(it.name, it.created, it.develop) }
        }
        val text = parts.joinToString("\u0000")
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
    }

    /** Nothing a user did: never edited, no stars, no flag, no label. */
    val untouched: Boolean get() = !edited && rating == 0 && flag == "none" && label == null
}

/** One edit variant of a photo: its [name], when it was made, its whole develop settings (JSON) and its look (a base64 JPEG; the main one's is the record's). */
data class VariantRecord(val name: String, val created: String, val develop: String, val thumbnail: String? = null)

/**
 * One device's edit of one library photo, as stored in the library's entry
 * `lcedit.<photo>.<device>` (DriveSync.editRecordId): LIGHTCRAFT_ANDROID_PLAN.md, phase 2 step 2.
 */
data class EditRecord(
    /** The library entry of the photo. */
    val photo: String,
    /** The content id (SHA-256 hex) of the original it was made on: one that differs is ignored. */
    val content: String,
    val device: String,
    /** The device's name, for the history step ("From Pixel 8"). */
    val deviceName: String,
    /** When the edit was made (ms): the later one wins. */
    val modified: Long,
    val fields: EditFields,
    /** The engine version that made it. */
    val engine: String,
    /** A JPEG of the edited look (base64), for devices without the original; null: none. */
    val thumbnail: String? = null,
) {
    fun encode(): ByteArray = JsonObject(
        buildMap {
            put("format", JsonPrimitive(FORMAT))
            put("version", JsonPrimitive(VERSION))
            put("photo", JsonPrimitive(photo))
            put("content", JsonPrimitive(content))
            put("device", JsonPrimitive(device))
            put("deviceName", JsonPrimitive(deviceName))
            put("modified", JsonPrimitive(modified))
            put("engine", JsonPrimitive(engine))
            put("develop", Json.parseToJsonElement(fields.develop))
            put("edited", JsonPrimitive(fields.edited))
            put("rating", JsonPrimitive(fields.rating))
            put("flag", JsonPrimitive(fields.flag))
            put("label", fields.label?.let(::JsonPrimitive) ?: JsonNull)
            thumbnail?.let { put("thumbnail", JsonPrimitive(it)) }
            // variants (optional: a record without them is read as one edit, as before)
            fields.variant?.let { put("variant", JsonPrimitive(it)) }
            fields.main?.let { put("main", JsonPrimitive(it)) }
            if (fields.mainAt > 0) put("mainAt", JsonPrimitive(fields.mainAt))
            if (fields.variants.isNotEmpty()) {
                put(
                    "variants",
                    JsonArray(
                        fields.variants.map { v ->
                            JsonObject(mapOf("name" to JsonPrimitive(v.name), "created" to JsonPrimitive(v.created), "develop" to Json.parseToJsonElement(v.develop)) + listOfNotNull(v.thumbnail?.let { "thumbnail" to JsonPrimitive(it) }))
                        },
                    ),
                )
            }
        },
    ).toString().toByteArray()

    /** Newer than [other]: by time, then by device id (so every device picks the same one). */
    fun newerThan(other: EditRecord): Boolean = modified > other.modified || (modified == other.modified && device > other.device)

    companion object {
        const val FORMAT = "lightcraft-edit"
        const val VERSION = 1

        /** A record as stored; null when it isn't one this version can read (a newer format, damage). */
        fun decode(bytes: ByteArray): EditRecord? = runCatching {
            val o = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            if (o.text("format") != FORMAT || (o["version"]?.jsonPrimitive?.intOrNull ?: return null) != VERSION) return null
            val develop = o["develop"] as? JsonObject ?: return null
            val flag = o.text("flag") ?: "none"
            if (flag !in setOf("none", "pick", "reject")) return null
            EditRecord(
                photo = o.text("photo") ?: return null,
                content = o.text("content") ?: return null,
                device = o.text("device") ?: return null,
                deviceName = o.text("deviceName") ?: "another device",
                modified = o["modified"]?.jsonPrimitive?.longOrNull ?: return null,
                fields = EditFields(
                    develop = develop.toString(),
                    rating = (o["rating"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, 5),
                    flag = flag,
                    label = o.text("label")?.takeIf { it.isNotEmpty() },
                    edited = o["edited"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true,
                    variants = (o["variants"] as? JsonArray).orEmpty().mapNotNull { v ->
                        val vo = v as? JsonObject ?: return@mapNotNull null
                        val name = vo.text("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val settings = vo["develop"] as? JsonObject ?: return@mapNotNull null
                        VariantRecord(name, vo.text("created").orEmpty(), settings.toString(), vo.text("thumbnail"))
                    }.distinctBy { it.name },
                    variant = o.text("variant")?.takeIf { it.isNotBlank() },
                    main = o.text("main")?.takeIf { it.isNotBlank() },
                    mainAt = o["mainAt"]?.jsonPrimitive?.longOrNull ?: 0,
                ),
                engine = o.text("engine") ?: "",
                thumbnail = o.text("thumbnail"),
            )
        }.getOrNull()

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

/** What this device knows of a library photo's edit: the one in effect here, and since when. */
data class EditState(
    /** [EditFields.signature] of the photo's edit here, as last queued or taken from another device. */
    val signature: String,
    /** When that edit was made (ms); 0: never edited. */
    val modified: Long,
    /** When the edit last sent or taken was made: what an edit queued here and not sent yet replaced. */
    val base: Long = modified,
)

/**
 * This device's side of the edit records (`filesDir/shutterkeep/edits.json`): each library
 * photo's [EditState], by entry, and the content id of each record last read, so only records
 * that changed are fetched. Changes are kept in memory and written whole (through a temporary
 * file) by [flush]: with a large library the file is several MB, and writing it for every photo
 * kept the phone busy and warm for hours.
 */
class EditStates(private val file: File) {
    private var photos: MutableMap<String, EditState>? = null
    private var seen: MutableMap<String, String> = HashMap()
    private var dirty = false

    @Synchronized
    fun get(entry: String): EditState? = load()[entry]

    @Synchronized
    fun put(entry: String, state: EditState) {
        load()[entry] = state
        dirty = true
    }

    @Synchronized
    fun forget(entries: Collection<String>) {
        if (entries.isEmpty()) return
        if (load().keys.removeAll(entries.toSet())) {
            dirty = true
            flush()
        }
    }

    /** The content id of record [id] last read (null: never). */
    @Synchronized
    fun seen(id: String): String? {
        load()
        return seen[id]
    }

    @Synchronized
    fun markSeen(id: String, content: String) {
        load()
        if (seen.put(id, content) != content) dirty = true
    }

    /** Write what changed since the last time (once at the end of a run, not per photo). */
    @Synchronized
    fun flush() {
        if (!dirty) return
        write()
        dirty = false
    }

    @Synchronized
    fun clear() {
        file.delete()
        photos = HashMap()
        seen = HashMap()
        dirty = false
    }

    private fun load(): MutableMap<String, EditState> {
        photos?.let { return it }
        val m = HashMap<String, EditState>()
        val s = HashMap<String, String>()
        runCatching {
            if (!file.isFile) return@runCatching
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            (root["photos"] as? JsonObject)?.forEach { (entry, v) ->
                val o = v as? JsonObject ?: return@forEach
                val sig = (o["signature"] as? JsonPrimitive)?.content ?: return@forEach
                val modified = o["modified"]?.jsonPrimitive?.longOrNull ?: 0
                m[entry] = EditState(sig, modified, o["base"]?.jsonPrimitive?.longOrNull ?: modified)
            }
            (root["seen"] as? JsonObject)?.forEach { (id, v) -> (v as? JsonPrimitive)?.content?.let { s[id] = it } }
        }
        photos = m
        seen = s
        return m
    }

    private fun write() {
        val root = JsonObject(
            mapOf(
                "format" to JsonPrimitive("lightcraft-shutterkeep-edits"),
                "version" to JsonPrimitive(1),
                "photos" to JsonObject(load().mapValues { (_, st) -> JsonObject(mapOf("signature" to JsonPrimitive(st.signature), "modified" to JsonPrimitive(st.modified), "base" to JsonPrimitive(st.base))) }),
                "seen" to JsonObject(seen.mapValues { JsonPrimitive(it.value) as JsonElement }),
            ),
        )
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }
}

/** What to do with a library photo's edit records. */
sealed class EditStep {
    /** Nothing: what is here is as new as anything recorded. */
    data object Keep : EditStep()

    /** Take [record]'s edit (what is here stays a step back in the photo's history). */
    data class Take(val record: EditRecord) : EditStep()

    /**
     * Both changed: this device's unsent edit is newer. [record]'s edit goes into the history, then
     * this device's again on top, and this device's is sent.
     */
    data class KeepOurs(val record: EditRecord) : EditStep()
}

object EditPlanner {
    /**
     * For a photo whose original has content id [content], with [state] here (null: none yet),
     * [pending] when this device has an edit of it queued and not sent ([EditState.modified]),
     * and records of other devices read since the last time, [records]: what to do.
     */
    fun decide(content: String, state: EditState?, pending: Boolean, records: List<EditRecord>): EditStep {
        val newest = records.filter { it.content == content }.reduceOrNull { a, b -> if (b.newerThan(a)) b else a } ?: return EditStep.Keep
        if (state == null) return EditStep.Take(newest)
        // older than the edit this device had (before any change of its own not sent yet): it lost already
        if (newest.modified <= (if (pending) state.base else state.modified)) return EditStep.Keep
        if (!pending) return if (newest.fields.signature() == state.signature) EditStep.Keep else EditStep.Take(newest)
        return if (newest.modified > state.modified) EditStep.Take(newest) else EditStep.KeepOurs(newest)
    }
}
