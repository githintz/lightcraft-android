package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.TreeMap

/** When and where an op was made: ordered by clock, then device id. */
data class Stamp(val lamport: Long, val device: String) : Comparable<Stamp> {
    override fun compareTo(other: Stamp): Int {
        val c = java.lang.Long.compareUnsigned(lamport, other.lamport)
        return if (c != 0) c else compareUtf8(device, other.device)
    }

    internal fun toJson(): JsonObject = buildJsonObject {
        put("lamport", JsonPrimitive(lamport))
        put("device", JsonPrimitive(device))
    }

    companion object {
        val ZERO = Stamp(0, "")
        internal fun fromJson(e: JsonElement): Stamp {
            val o = e.jsonObject
            // one string per device, not one per field: a large library has hundreds of thousands of stamps
            return Stamp(o.long("lamport"), o.string("device").intern())
        }
    }
}

enum class EntryKind(val json: String) {
    FILE("file"), FOLDER("folder");

    companion object {
        fun fromJson(s: String): EntryKind = entries.firstOrNull { it.json == s } ?: throw CloudException.Corrupt("unknown entry kind ${s.take(20)}")
    }
}

/** A visible file or folder. [replicas]: account id → the provider's reference for the blob there. */
data class Entry(
    val id: String,
    val kind: EntryKind,
    val name: String,
    val parent: String?,
    val content: ContentId?,
    val size: Long,
    val availability: Availability,
    val trashed: Boolean,
    val replicas: Map<String, String>,
) {
    companion object {
        fun file(id: String, name: String, parent: String?, content: ContentId, size: Long, availability: Availability = Availability.STANDARD) =
            Entry(id, EntryKind.FILE, name, parent, content, size, availability, false, emptyMap())

        fun folder(id: String, name: String, parent: String?) =
            Entry(id, EntryKind.FOLDER, name, parent, null, 0, Availability.STANDARD, false, emptyMap())
    }
}

/** The op kinds of the manifest's log. */
sealed class OpKind {
    abstract val target: String

    data class Create(val entry: Entry) : OpKind() { override val target get() = entry.id }
    data class Rename(val id: String, val name: String) : OpKind() { override val target get() = id }
    data class Move(val id: String, val parent: String?) : OpKind() { override val target get() = id }
    data class SetContent(val id: String, val content: ContentId, val size: Long) : OpKind() { override val target get() = id }
    data class SetAvailability(val id: String, val availability: Availability) : OpKind() { override val target get() = id }
    data class SetTrashed(val id: String, val trashed: Boolean) : OpKind() { override val target get() = id }
    data class AddReplica(val id: String, val account: String, val key: String) : OpKind() { override val target get() = id }
    data class RemoveReplica(val id: String, val account: String) : OpKind() { override val target get() = id }
    data class Delete(val id: String) : OpKind() { override val target get() = id }
}

data class Op(val stamp: Stamp, val kind: OpKind) {
    /** Refuse ids, names or keys a reader can't safely show or store. */
    fun check() {
        Manifest.checkId("device", stamp.device)
        when (val k = kind) {
            is OpKind.Create -> {
                val e = k.entry
                Manifest.checkId("entry", e.id)
                Manifest.checkText("name", e.name, Manifest.MAX_NAME)
                e.parent?.let { Manifest.checkId("parent", it) }
                e.content?.let { Manifest.checkContent(it, e.size) }
                if (e.replicas.size > Manifest.MAX_REPLICAS) throw CloudException.Corrupt("more than ${Manifest.MAX_REPLICAS} replicas")
                for ((a, key) in e.replicas) {
                    Manifest.checkId("account", a)
                    Manifest.checkText("key", key, Manifest.MAX_KEY)
                }
            }
            is OpKind.Rename -> { Manifest.checkId("entry", k.id); Manifest.checkText("name", k.name, Manifest.MAX_NAME) }
            is OpKind.Move -> { Manifest.checkId("entry", k.id); k.parent?.let { Manifest.checkId("parent", it) } }
            is OpKind.AddReplica -> { Manifest.checkId("entry", k.id); Manifest.checkId("account", k.account); Manifest.checkText("key", k.key, Manifest.MAX_KEY) }
            is OpKind.RemoveReplica -> { Manifest.checkId("entry", k.id); Manifest.checkId("account", k.account) }
            is OpKind.SetContent -> { Manifest.checkId("entry", k.id); Manifest.checkContent(k.content, k.size) }
            is OpKind.SetAvailability -> Manifest.checkId("entry", k.id)
            is OpKind.SetTrashed -> Manifest.checkId("entry", k.id)
            is OpKind.Delete -> Manifest.checkId("entry", k.id)
        }
    }
}

/** A field and the stamp of the op that last set it (last writer wins; equal stamps: the larger value). */
internal class Lww<T>(var at: Stamp, var value: T) {
    /** Whether it changed. */
    fun set(stamp: Stamp, v: T, cmp: Comparator<T>): Boolean {
        val c = stamp.compareTo(at)
        val d = if (c == 0) cmp.compare(v, value) else 0
        if (c > 0 || d > 0) {
            at = stamp
            value = v
            return true
        }
        if (c == 0 && d == 0) {
            // the same: the other copy's own objects from now on, so two copies of a large library
            // on one device hold their names and ids once
            at = stamp
            value = v
        }
        return false
    }

    fun copy(): Lww<T> = Lww(at, value)
}

private val BOOL: Comparator<Boolean> = Comparator { a, b -> a.compareTo(b) }
private val KIND: Comparator<EntryKind> = Comparator { a, b -> a.ordinal.compareTo(b.ordinal) }
private val TEXT: Comparator<String> = Comparator(::compareUtf8)
private val AVAIL: Comparator<Availability> = Comparator { a, b -> a.ordinal.compareTo(b.ordinal) }
private val OPT_TEXT: Comparator<String?> = Comparator { a, b ->
    when {
        a == null && b == null -> 0
        a == null -> -1
        b == null -> 1
        else -> compareUtf8(a, b)
    }
}
private val OPT_CONTENT: Comparator<Pair<ContentId, Long>?> = Comparator { a, b ->
    when {
        a == null && b == null -> 0
        a == null -> -1
        b == null -> 1
        else -> a.first.compareTo(b.first).takeIf { it != 0 } ?: java.lang.Long.compareUnsigned(a.second, b.second)
    }
}

/** Every field of one entry, each with the stamp that last set it. */
internal class Record {
    val exists = Lww(Stamp.ZERO, false)
    val kind = Lww(Stamp.ZERO, EntryKind.FILE)
    val name = Lww(Stamp.ZERO, "")
    val parent = Lww<String?>(Stamp.ZERO, null)
    val content = Lww<Pair<ContentId, Long>?>(Stamp.ZERO, null)
    val availability = Lww(Stamp.ZERO, Availability.STANDARD)
    val trashed = Lww(Stamp.ZERO, false)
    val replicas = TreeMap<String, Lww<String?>>()

    /** The manifest's change count when this record last changed ([Manifest.changeCount]). */
    var changed: Long = 0

    val visible get() = exists.value

    fun entry(id: String) = Entry(
        id = id,
        kind = kind.value,
        name = name.value,
        parent = parent.value,
        content = content.value?.first,
        size = content.value?.second ?: 0,
        availability = availability.value,
        trashed = trashed.value,
        replicas = replicas.entries.mapNotNull { (a, r) -> r.value?.let { a to it } }.toMap(),
    )

    fun setReplica(at: Stamp, account: String, key: String?): Boolean {
        if (account !in replicas && replicas.size >= Manifest.MAX_REPLICAS) throw CloudException.Corrupt("more than ${Manifest.MAX_REPLICAS} replicas")
        var added = false
        val l = replicas.getOrPut(account) { added = true; Lww(Stamp.ZERO, null) }
        return l.set(at, key, OPT_TEXT) || added
    }

    /** Fold in another copy of this record; whether anything changed. */
    fun merge(o: Record): Boolean {
        var c = exists.set(o.exists.at, o.exists.value, BOOL)
        c = kind.set(o.kind.at, o.kind.value, KIND) || c
        c = name.set(o.name.at, o.name.value, TEXT) || c
        c = parent.set(o.parent.at, o.parent.value, OPT_TEXT) || c
        c = content.set(o.content.at, o.content.value, OPT_CONTENT) || c
        c = availability.set(o.availability.at, o.availability.value, AVAIL) || c
        c = trashed.set(o.trashed.at, o.trashed.value, BOOL) || c
        for ((a, r) in o.replicas) c = setReplica(r.at, a, r.value) || c
        return c
    }

    fun copy(): Record = Record().also { it.merge(this) }

    fun toJson(): JsonObject {
        fun <T> lww(l: Lww<T>, v: (T) -> JsonElement) = buildJsonObject {
            put("at", l.at.toJson())
            put("value", v(l.value))
        }
        return buildJsonObject {
            put("exists", lww(exists) { JsonPrimitive(it) })
            put("kind", lww(kind) { JsonPrimitive(it.json) })
            put("name", lww(name) { JsonPrimitive(it) })
            put("parent", lww(parent) { if (it == null) JsonNull else JsonPrimitive(it) })
            put("content", lww(content) { if (it == null) JsonNull else JsonArray(listOf(JsonPrimitive(it.first.hex), JsonPrimitive(it.second))) })
            put("availability", lww(availability) { JsonPrimitive(it.json) })
            put("trashed", lww(trashed) { JsonPrimitive(it) })
            put("replicas", JsonObject(replicas.mapValues { (_, r) -> lww(r) { if (it == null) JsonNull else JsonPrimitive(it) } }))
        }
    }

    companion object {
        fun fromJson(e: JsonElement): Record {
            val o = e.jsonObject
            // most fields were set by the same op: they share its stamp
            var last = Stamp.ZERO
            fun stamp(e: JsonElement): Stamp = Stamp.fromJson(e).let { s -> if (s == last) last else s.also { last = it } }
            fun lwwAt(f: String): Pair<Stamp, JsonElement> {
                val l = o[f]?.jsonObject ?: throw CloudException.Corrupt("manifest record without $f")
                return stamp(l["at"] ?: throw CloudException.Corrupt("no stamp")) to (l["value"] ?: JsonNull)
            }
            val r = Record()
            lwwAt("exists").let { (at, v) -> r.exists.at = at; r.exists.value = v.jsonPrimitive.booleanOrNull ?: throw CloudException.Corrupt("exists") }
            lwwAt("kind").let { (at, v) -> r.kind.at = at; r.kind.value = EntryKind.fromJson(v.jsonPrimitive.content) }
            lwwAt("name").let { (at, v) -> r.name.at = at; r.name.value = v.jsonPrimitive.content }
            lwwAt("parent").let { (at, v) -> r.parent.at = at; r.parent.value = v.optString()?.intern() }
            lwwAt("content").let { (at, v) ->
                r.content.at = at
                r.content.value = if (v is JsonNull) null else v.jsonArray.let { a ->
                    ContentId.parse(a[0].jsonPrimitive.content) to (a[1].jsonPrimitive.longOrNull ?: parseUnsigned(a[1].jsonPrimitive.content))
                }
            }
            lwwAt("availability").let { (at, v) -> r.availability.at = at; r.availability.value = Availability.fromJson(v.jsonPrimitive.content) }
            lwwAt("trashed").let { (at, v) -> r.trashed.at = at; r.trashed.value = v.jsonPrimitive.booleanOrNull ?: throw CloudException.Corrupt("trashed") }
            val reps = o["replicas"]?.jsonObject ?: throw CloudException.Corrupt("manifest record without replicas")
            for ((a, l) in reps) {
                val lo = l.jsonObject
                r.replicas[a.intern()] = Lww(stamp(lo["at"]!!), (lo["value"] ?: JsonNull).optString())
            }
            return r
        }
    }
}

/**
 * The manifest: which files and folders exist, their names, places and content, and which
 * accounts hold each blob. Every field keeps the stamp of the op that last set it, so applying
 * ops (or merging copies) in any order gives the same result. As LightCraft's
 * `crates/cloud/src/manifest.rs`; snapshots are `{"format": "lightcraft-cloud-manifest", "version": 1, "manifest": …}`.
 *
 * Thread-safe: an upload records its ops while the user renames or moves things on another thread.
 */
class Manifest {
    /** Highest Lamport clock seen. */
    @Volatile
    var clock: Long = 0
        private set
    internal val records = TreeMap<String, Record>()

    fun copy(): Manifest = Manifest().also { it.merge(this) }

    @Synchronized
    fun nextStamp(device: String): Stamp {
        clock += 1
        return Stamp(clock, device)
    }

    /** Raise the clock (so the next snapshot gets a name no other copy used). */
    @Synchronized
    fun advanceClock(to: Long) {
        if (java.lang.Long.compareUnsigned(to, clock) > 0) clock = to
    }

    /** Visible entries by the folder they show in, built when first asked after a change. */
    private var folders: HashMap<String?, MutableList<String>>? = null

    @Synchronized
    fun apply(op: Op) {
        op.check()
        folders = null
        if (java.lang.Long.compareUnsigned(op.stamp.lamport, clock) > 0) clock = op.stamp.lamport
        val at = op.stamp
        val r = records.getOrPut(op.kind.target) { Record() }
        r.changed = ++changeCount
        when (val k = op.kind) {
            is OpKind.Create -> {
                val e = k.entry
                r.exists.set(at, true, BOOL)
                r.kind.set(at, e.kind, KIND)
                r.name.set(at, e.name, TEXT)
                r.parent.set(at, e.parent, OPT_TEXT)
                r.content.set(at, e.content?.let { it to e.size }, OPT_CONTENT)
                r.availability.set(at, e.availability, AVAIL)
                r.trashed.set(at, e.trashed, BOOL)
                for ((a, key) in e.replicas) r.setReplica(at, a, key)
            }
            is OpKind.Rename -> r.name.set(at, k.name, TEXT)
            is OpKind.Move -> r.parent.set(at, k.parent, OPT_TEXT)
            is OpKind.SetContent -> r.content.set(at, k.content to k.size, OPT_CONTENT)
            is OpKind.SetAvailability -> r.availability.set(at, k.availability, AVAIL)
            is OpKind.SetTrashed -> r.trashed.set(at, k.trashed, BOOL)
            is OpKind.AddReplica -> r.setReplica(at, k.account, k.key)
            is OpKind.RemoveReplica -> r.setReplica(at, k.account, null)
            is OpKind.Delete -> r.exists.set(at, false, BOOL)
        }
    }

    /** Make an op stamped for [device] and apply it. */
    @Synchronized
    fun record(device: String, kind: OpKind): Op = Op(nextStamp(device), kind).also(::apply)

    /** The copies folded in before, each with its [changeCount] then: only what it changed since is looked at the next time. */
    private val taken = java.util.WeakHashMap<Manifest, Long>()

    /** Fold in another copy (another device's, or the accounts'): as if both copies' ops were applied. */
    fun merge(other: Manifest) {
        if (other === this) return
        val since = synchronized(taken) { taken[other] } ?: -1L
        val upTo = other.changeCount
        var after: String? = null
        // some records at a time: copied under the other's lock only, then folded in under ours
        // (a change made to the other meanwhile is seen now or the next time)
        while (true) {
            val (otherClock, some, more) = other.changedAfter(after, since)
            synchronized(this) { mergeRecords(otherClock, some) }
            after = more ?: break
        }
        synchronized(taken) { taken[other] = upTo }
    }

    /** Copies of up to [MERGE_STEP] records changed since [since], with ids after [after]; and the id to go on from, null at the end. */
    @Synchronized
    private fun changedAfter(after: String?, since: Long): Triple<Long, List<Pair<String, Record>>, String?> {
        val out = ArrayList<Pair<String, Record>>()
        for ((id, r) in if (after == null) records else records.tailMap(after, false)) {
            if (r.changed <= since) continue
            out += id to r.copy()
            if (out.size >= MERGE_STEP) return Triple(clock, out, id)
        }
        return Triple(clock, out, null)
    }

    private fun mergeRecords(otherClock: Long, otherRecords: Iterable<Pair<String, Record>>) {
        if (java.lang.Long.compareUnsigned(otherClock, clock) > 0) clock = otherClock
        for ((id, r) in otherRecords) {
            val mine = records[id]
            if (mine == null) {
                r.changed = ++changeCount
                records[id] = r
                folders = null
            } else if (mine.merge(r)) {
                mine.changed = ++changeCount
                folders = null
            }
        }
    }

    /**
     * Counts the changes: each record keeps the count of its last change ([Record.changed]), so
     * [ManifestParts] re-writes only the parts that changed since it last looked.
     */
    @Volatile
    var changeCount: Long = 0
        private set

    /** Run [block] on the records, under this manifest's lock. */
    @Synchronized
    internal fun <T> withRecords(block: (Map<String, Record>) -> T): T = block(records)

    /** Fold in one part of a manifest ([ManifestParts]): records as in a snapshot's `records`. */
    internal fun mergeRecordsJson(clock: Long, recordsJson: JsonObject) {
        val parsed = recordsJson.entries.map { (id, rec) -> id to parseRecord(id, rec) }
        synchronized(this) { mergeRecords(clock, parsed) }
    }

    /** The ids of the records changed after change number [count] ([changeCount]). */
    @Synchronized
    fun changedSince(count: Long): List<String> = records.entries.filter { it.value.changed > count }.map { it.key }

    /** How many records it holds, deleted entries included. */
    @Synchronized
    fun recordCount(): Int = records.size

    @Synchronized
    fun get(id: String): Entry? = records[id]?.takeIf { it.visible }?.entry(id)

    /** The visible entries as of now (a copy: safe to go through while others change the manifest). */
    @Synchronized
    fun entries(): Sequence<Entry> = records.entries.filter { it.value.visible }.map { it.value.entry(it.key) }.asSequence()

    /** The visible entries whose id starts with [prefix] (a kind of record the library keeps for itself), without going through the others. */
    @Synchronized
    fun entriesUnder(prefix: String): List<Entry> =
        records.subMap(prefix, prefix + '\uffff').entries.filter { it.value.visible }.map { it.value.entry(it.key) }

    /**
     * The visible entries by id. Those not changed since change number [since] ([changeCount]) are
     * the ones in [before], so listing a large library again after a small change makes few new objects.
     */
    @Synchronized
    fun entriesById(before: Map<String, Entry> = emptyMap(), since: Long = -1): Map<String, Entry> {
        val out = LinkedHashMap<String, Entry>(maxOf(16, records.size * 4 / 3 + 1))
        for ((id, r) in records) if (r.visible) out[id] = (if (r.changed <= since) before[id] else null) ?: r.entry(id)
        return out
    }

    /** The folder an entry shows in: its parent when that is a visible folder outside a cycle, else the top (null). */
    @Synchronized
    fun effectiveParent(id: String): String? {
        fun folder(i: String) = records[i]?.takeIf { it.visible && it.kind.value == EntryKind.FOLDER }
        val mine = records[id] ?: return null
        val first = mine.parent.value ?: return null
        folder(first) ?: return null
        // (only a folder can be above itself)
        if (mine.kind.value != EntryKind.FOLDER) return first
        var cur = first
        // a circle further up, which [id] isn't part of, is one [mark] comes round again in (Brent's way: nothing to remember)
        var mark = first
        var steps = 0
        var upTo = 8
        repeat(MAX_CLIMB) {
            if (cur == id) return null
            cur = folder(cur)?.parent?.value ?: return first
            if (cur == mark) return if (cur == id) null else first
            if (++steps == upTo) {
                steps = 0
                upTo *= 2
                mark = cur
            }
        }
        // deeper than any library: at the top, where it can be found
        return null
    }

    /** Visible entries directly in [parent] (null = the top), by name then id. */
    @Synchronized
    fun children(parent: String?): List<Entry> {
        val index = folders ?: HashMap<String?, MutableList<String>>().also { idx ->
            for ((id, r) in records) if (r.visible) idx.getOrPut(effectiveParent(id)) { ArrayList() } += id
            folders = idx
        }
        return index[parent].orEmpty().mapNotNull { id -> records[id]?.takeIf { it.visible }?.entry(id) }
            .sortedWith { a, b -> compareUtf8(a.name, b.name).takeIf { it != 0 } ?: a.id.compareTo(b.id) }
    }

    /** Names from the top level down to [id]. */
    @Synchronized
    fun path(id: String): List<String> {
        val names = ArrayList<String>()
        var cur: String? = id
        while (cur != null && names.size < MAX_DEPTH) {
            val e = get(cur) ?: break
            names += e.name
            cur = effectiveParent(cur)
        }
        return names.asReversed()
    }

    /** The snapshot and the clock it was taken at, as one. */
    @Synchronized
    fun snapshotNow(): Pair<Long, ByteArray> = clock to toSnapshot()

    @Synchronized
    fun toSnapshot(): ByteArray = buildJsonObject {
        put("format", JsonPrimitive(FORMAT))
        put("version", JsonPrimitive(VERSION))
        put("manifest", buildJsonObject {
            put("clock", JsonPrimitive(clock))
            put("records", JsonObject(records.mapValues { it.value.toJson() }))
        })
    }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        const val FORMAT = "lightcraft-cloud-manifest"
        const val VERSION = 1
        const val MAX_ID = 128
        const val MAX_NAME = 1024
        const val MAX_KEY = 2048
        const val MAX_REPLICAS = 64
        const val MAX_DEPTH = 256
        /** Folders above a folder looked through for a circle. */
        private const val MAX_CLIMB = 4096
        /** Records copied at a time while another copy is folded in ([merge]). */
        private const val MERGE_STEP = 2000
        /** Largest snapshot read back (as LightCraft's backup). */
        const val MAX_SNAPSHOT = 512L * 1024 * 1024

        fun checkId(what: String, s: String) {
            if (s.isEmpty() || s.length > MAX_ID || !s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }) {
                throw CloudException.Corrupt("bad $what id ${s.take(40)}")
            }
        }

        fun checkContent(content: ContentId, size: Long) {
            ContentId.parse(content.hex)
            if (size < 0) throw CloudException.Corrupt("bad size ${java.lang.Long.toUnsignedString(size)}")
        }

        fun checkText(what: String, s: String, max: Int) {
            if (s.isEmpty() || s.toByteArray(Charsets.UTF_8).size > max || s.any { Character.isISOControl(it) }) {
                throw CloudException.Corrupt("bad $what ${s.take(40)}")
            }
        }

        fun fromSnapshot(data: ByteArray, maxLen: Long = MAX_SNAPSHOT): Manifest {
            if (data.size > maxLen) throw CloudException.TooLarge(data.size.toLong(), maxLen)
            val root = runCatching { Json.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject }
                .getOrElse { throw CloudException.Corrupt("manifest snapshot: ${it.message}") }
            if (root["format"]?.jsonPrimitive?.content != FORMAT) throw CloudException.Corrupt("not a manifest snapshot")
            val version = root["version"]?.jsonPrimitive?.longOrNull ?: throw CloudException.Corrupt("manifest snapshot without a version")
            if (version > VERSION) throw CloudException.Unsupported("manifest version $version (newer LightCraft)")
            val m = root["manifest"]?.jsonObject ?: throw CloudException.Corrupt("manifest snapshot without a manifest")
            val out = Manifest()
            out.clock = m["clock"]?.jsonPrimitive?.let { it.longOrNull ?: parseUnsigned(it.content) } ?: 0
            for ((id, rec) in m["records"]?.jsonObject ?: JsonObject(emptyMap())) out.records[id] = parseRecord(id, rec)
            return out
        }

        /** One record of a snapshot or part, checked. */
        internal fun parseRecord(id: String, rec: JsonElement): Record {
            checkId("entry", id)
            val r = runCatching { Record.fromJson(rec) }.getOrElse {
                throw it as? CloudException ?: CloudException.Corrupt("manifest record $id: ${it.message}")
            }
            if (r.visible) checkText("name", r.name.value, MAX_NAME)
            r.parent.value?.let { checkId("parent", it) }
            r.content.value?.let { (content, size) -> checkContent(content, size) }
            if (r.replicas.size > MAX_REPLICAS) throw CloudException.Corrupt("more than $MAX_REPLICAS replicas")
            for ((a, k) in r.replicas) {
                checkId("account", a)
                k.value?.let { checkText("key", it, MAX_KEY) }
            }
            return r
        }
    }
}

private fun JsonElement.optString(): String? = if (this is JsonNull) null else jsonPrimitive.content

internal fun parseUnsigned(s: String): Long = runCatching { java.lang.Long.parseUnsignedLong(s) }.getOrElse { throw CloudException.Corrupt("not a number: ${s.take(30)}") }

internal fun JsonObject.long(k: String): Long =
    this[k]?.jsonPrimitive?.let { it.longOrNull ?: parseUnsigned(it.content) } ?: throw CloudException.Corrupt("missing $k")

internal fun JsonObject.string(k: String): String = this[k]?.jsonPrimitive?.content ?: throw CloudException.Corrupt("missing $k")
