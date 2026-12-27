package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64

/**
 * A file that a film project uses, by its [name] in the project. It is one of: a file of the
 * library ([entry]); a file kept with the project ([kept]: a picture, a song, a voice); or one
 * that is only on the device [on], at [where] there. A file on a device may be in the library too:
 * then the others use it from there.
 */
data class FilmFile(
    val name: String,
    val size: Long,
    /** Its content id (hex); null while nobody but the device [on] can say. */
    val content: String? = null,
    /** The library entry it is, and the name it has there. */
    val entry: String? = null,
    val entryName: String? = null,
    val on: String? = null,
    /** What the user calls the device [on]. */
    val onName: String? = null,
    val where: String? = null,
) {
    /** It is kept with the project ([DriveSync.filmFiles]). */
    val kept: Boolean get() = content != null && entry == null

    internal fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("size", size)
        content?.let { put("content", it) }
        entry?.let { put("entry", it) }
        entryName?.let { put("entryName", it) }
        on?.let { put("on", it) }
        onName?.let { put("onName", it) }
        where?.let { put("where", it) }
    }

    internal companion object {
        fun from(o: JsonObject): FilmFile? {
            val name = o.str("name")?.takeIf { it.isNotEmpty() && '/' !in it && '\\' !in it && it != "." && it != ".." && it.none(Char::isISOControl) } ?: return null
            return FilmFile(name, o.num("size")?.takeIf { it >= 0 } ?: return null, o.str("content")?.takeIf(HEX64::matches), o.str("entry"), o.str("entryName"), o.str("on"), o.str("onName"), o.str("where"))
        }
    }
}

/**
 * One version of a FilmCraft project (`docs/STORAGE.md` › Film projects). Each device keeps the
 * version it made last in a record of its own; [before] names the versions it was made from, so
 * that every device can tell a newer one from one made at the same time ([FilmBook]).
 */
data class FilmProject(
    /** 32 hex digits, the same on every device. */
    val key: String,
    /** This version's own name, made up when it is made ([newState]). */
    val state: String,
    /** The versions it was made from, the latest first. */
    val before: List<String>,
    val name: String,
    val created: Long,
    /** When the user last changed it (ms). */
    val edited: Long,
    /** Length in FilmCraft's ticks. */
    val duration: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    /** Last exported (0: never), and how: "4K". */
    val exported: Long = 0,
    val exportedAs: String = "",
    /** What the user calls the device that made this version. */
    val by: String = "",
    /** The project's own file, packed (gzip) and kept with it; null only when [deleted]. */
    val doc: FilmFile? = null,
    val files: List<FilmFile> = emptyList(),
    /** A small JPEG of its first picture. */
    val poster: ByteArray? = null,
    val deleted: Boolean = false,
) {
    /** The content ids of what the library keeps for it. */
    val keeps: Set<String> get() = (files.filter { it.kept } + listOfNotNull(doc)).mapNotNullTo(LinkedHashSet()) { it.content }

    fun encode(): ByteArray = buildJsonObject {
        put("format", FORMAT)
        put("version", VERSION)
        put("key", key)
        put("state", state)
        put("before", buildJsonArray { before.take(MAX_BEFORE).forEach { add(it) } })
        put("name", name)
        put("created", created)
        put("edited", edited)
        put("duration", duration)
        put("width", width)
        put("height", height)
        if (exported > 0) { put("exported", exported); put("exportedAs", exportedAs) }
        put("by", by)
        if (deleted) put("deleted", true)
        doc?.let { put("doc", it.toJson()) }
        put("files", buildJsonArray { files.forEach { add(it.toJson()) } })
        poster?.takeIf { it.size <= MAX_POSTER }?.let { put("poster", Base64.getEncoder().encodeToString(it)) }
    }.toString().encodeToByteArray()

    override fun equals(other: Any?): Boolean = other is FilmProject && encode().contentEquals(other.encode())
    override fun hashCode(): Int = state.hashCode()

    companion object {
        const val FORMAT = "filmcraft-project"
        const val VERSION = 1
        const val MAX_BEFORE = 200
        const val MAX_POSTER = 200 shl 10
        private val KEY = Regex("[0-9a-f]{32}")
        private val STATE = Regex("[0-9a-f]{16}")

        fun isKey(key: String): Boolean = KEY.matches(key)

        /** A name for a new version. */
        fun newState(): String = hex(ByteArray(8).also(java.security.SecureRandom()::nextBytes))

        /** A record as stored; null when it isn't one this version reads. */
        fun decode(bytes: ByteArray): FilmProject? = runCatching {
            val o = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            if (o.str("format") != FORMAT || o["version"]?.jsonPrimitive?.intOrNull != VERSION) return null
            val deleted = o["deleted"]?.jsonPrimitive?.booleanOrNull == true
            val doc = o["doc"]?.jsonObject?.let { FilmFile.from(it) }?.takeIf { it.kept }
            if (doc == null && !deleted) return null
            FilmProject(
                key = o.str("key")?.takeIf(::isKey) ?: return null,
                state = o.str("state")?.takeIf(STATE::matches) ?: return null,
                before = o["before"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(STATE::matches) }.take(MAX_BEFORE),
                name = o.str("name").orEmpty().ifBlank { "Untitled" }.take(200),
                created = o.num("created") ?: 0,
                edited = o.num("edited") ?: 0,
                duration = o.num("duration")?.coerceAtLeast(0) ?: 0,
                width = o["width"]?.jsonPrimitive?.intOrNull ?: 0,
                height = o["height"]?.jsonPrimitive?.intOrNull ?: 0,
                exported = o.num("exported") ?: 0,
                exportedAs = o.str("exportedAs").orEmpty(),
                by = o.str("by").orEmpty(),
                doc = doc,
                files = o["files"]?.jsonArray.orEmpty().mapNotNull { FilmFile.from(it.jsonObject) }.distinctBy { it.name },
                poster = o.str("poster")?.takeIf { it.length <= MAX_POSTER * 2 }?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() },
                deleted = deleted,
            )
        }.getOrNull()
    }
}

/** What a device should do with a project, given what the library has of it ([FilmBook.step]). */
enum class FilmStep {
    /** Both have the same. */
    NOTHING,
    /** This device's version is the newer one: store it. */
    SEND,
    /** The library's is the newer one: take it. */
    TAKE,
    /** Changed here and on another device: keep this device's as a project of its own, and take the library's. */
    TAKE_AND_KEEP_MINE,
    /** Deleted on another device, and not changed here since: it goes here too. */
    REMOVE,
}

/**
 * The film projects of the library: every device's record, each downloaded once and kept in [dir],
 * and which version of a project counts.
 */
class FilmBook(private val dir: File) {
    private var records: Map<String, FilmProject> = emptyMap()

    /** Projects with a record that couldn't be read just now: nothing should be decided about them. */
    var unread: Set<String> = emptySet()
        private set

    /** Read what changed. */
    fun read(sync: DriveSync) {
        dir.mkdirs()
        val now = HashMap<String, FilmProject>()
        val missing = HashSet<String>()
        val keep = HashSet<String>()
        for (e in sync.filmRecords()) {
            val name = e.content!!.hex
            keep += name
            val file = File(dir, name)
            val bytes = file.takeIf { it.isFile }?.readBytes() ?: try {
                sync.readFilmRecord(e.id).also { b ->
                    val tmp = File(dir, "$name.tmp")
                    tmp.writeBytes(b)
                    tmp.renameTo(file)
                }
            } catch (_: CloudException) {
                DriveSync.filmKeyOf(e.id)?.let(missing::add)
                continue
            }
            // (one a newer FilmCraft wrote: left alone)
            val p = FilmProject.decode(bytes)
            if (p == null || p.key != DriveSync.filmKeyOf(e.id)) DriveSync.filmKeyOf(e.id)?.let(missing::add) else now[e.id] = p
        }
        dir.listFiles()?.forEach { if (it.name !in keep) it.delete() }
        records = now
        unread = missing
    }

    /** The version of each project that counts, the deleted ones too. */
    fun current(): Map<String, FilmProject> = records.values.groupBy { it.key }.mapValues { (_, all) -> current(all)!! }

    /** The files kept with [mine]'s project that a version that counts names, once [mine] is stored as record [id]. */
    fun needed(mine: FilmProject, id: String): Set<String> =
        heads(records.filter { (k, p) -> k != id && p.key == mine.key }.values + mine).flatMapTo(HashSet()) { it.keeps }

    companion object {
        /** The versions no other one was made from. */
        fun heads(versions: Collection<FilmProject>): List<FilmProject> {
            val old = versions.flatMapTo(HashSet()) { it.before }
            return versions.filter { it.state !in old }.ifEmpty { versions.toList() }.distinctBy { it.state }
        }

        /** Of versions made at the same time the one changed last counts; one that was changed counts before one that was deleted. */
        fun current(versions: Collection<FilmProject>): FilmProject? =
            heads(versions).maxWithOrNull(compareBy({ !it.deleted }, { it.edited }, { it.state }))

        /**
         * What to do with a project this device last had as version [base], made from [before]
         * (null: never exchanged), and [changed] since, when [current] is the one that counts in the library.
         */
        fun step(base: String?, before: List<String>, changed: Boolean, current: FilmProject?): FilmStep = when {
            current == null -> FilmStep.SEND
            current.state == base -> if (changed) FilmStep.SEND else FilmStep.NOTHING
            base != null && base in current.before -> when {
                current.deleted -> if (changed) FilmStep.SEND else FilmStep.REMOVE
                changed -> FilmStep.TAKE_AND_KEEP_MINE
                else -> FilmStep.TAKE
            }
            // what was stored from here got lost on the way
            current.state in before -> FilmStep.SEND
            current.deleted -> FilmStep.SEND
            else -> FilmStep.TAKE_AND_KEEP_MINE
        }
    }
}

private val HEX64 = Regex("[0-9a-f]{64}")
private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.num(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
