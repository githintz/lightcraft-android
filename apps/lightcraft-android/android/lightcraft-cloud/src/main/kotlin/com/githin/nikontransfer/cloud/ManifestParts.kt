package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The manifest in parts (library level 2, [LibraryLevel]): a large library's manifest is split
 * into a few hundred small parts, so a save sends only the parts that changed, and reading one
 * needs memory for one part at a time.
 *
 * - A part, `manifest/part-<id>.enc`: encrypted gzip of
 *   `{"format": "lightcraft-cloud-manifest-part", "version": 1, "records": {…}}`, the records
 *   as in a snapshot. Its id is the HMAC-SHA256 (keyed with the data key) of that JSON, in hex,
 *   so equal parts from two devices have one name and are stored once.
 * - An index, `manifest/index-<clock>.json.enc`: encrypted
 *   `{"format": "lightcraft-cloud-manifest-index", "version": 1, "clock": …, "parts": [{"id": …, "records": n}, …]}`.
 *   It is one device's whole manifest, as a snapshot is. Readers merge the newest indexes.
 *
 * Records go to a part by their parent folder, so a day's uploads change one or two parts. The
 * number of parts grows with the library (about [PER_PART] records each, a power of two).
 */
class ManifestParts(private val dataKey: Key, private val store: PartStore, private val rng: Random = Random.SECURE) {
    private var shards = 0
    private var seen = -1L
    private val shardOf = HashMap<String, Int>()
    private var members: Array<MutableSet<String>> = emptyArray()
    private var ids: Array<Part?> = emptyArray()
    private var last: Manifest? = null
    private val merged = HashSet<String>()
    private var mergedFor: Manifest? = null

    /** Goes up each time [noteMerged] learns a key: whether there is more to save ([LocalManifest.saveMerged]). */
    @Volatile var mergedVersion = 0L
        private set

    /** One part as listed in an index. */
    data class Part(val id: String, val records: Int)

    /**
     * The parts that make up [manifest] now, each kept in [store] (encrypted). Only the parts
     * with a record changed since the last call are written again.
     */
    fun parts(manifest: Manifest): List<Part> = partsNow(manifest).second

    /** [parts], and the manifest's clock at that very moment (none of their records is newer). */
    @Synchronized
    fun partsNow(manifest: Manifest): Pair<Long, List<Part>> {
        var clock = 0L
        if (manifest !== last) {
            last = manifest
            shards = 0
        }
        val dirty = HashSet<Int>()
        val copies = manifest.withRecords { records ->
            clock = manifest.clock
            val n = shardCount(records.size)
            if (n != shards) {
                shards = n
                seen = -1
                shardOf.clear()
                members = Array(n) { HashSet() }
                ids = arrayOfNulls(n)
            }
            for ((id, r) in records) {
                if (r.changed <= seen) continue
                val to = shardFor(r.parent.value, n)
                val from = shardOf.put(id, to)
                if (from != null && from != to) {
                    members[from].remove(id)
                    dirty += from
                }
                members[to].add(id)
                dirty += to
            }
            seen = manifest.changeCount
            // copies, so the JSON is built outside the manifest's lock
            dirty.associateWith { s -> members[s].sorted().map { it to records.getValue(it).copy() } }
        }
        for ((s, recs) in copies) {
            if (recs.isEmpty()) {
                ids[s] = null
                continue
            }
            val json = partJson(recs)
            val id = partId(json)
            if (!store.has(id)) store.put(id, BlobCrypto.encrypt(dataKey, gzip(json), rng))
            ids[s] = Part(id, recs.size)
        }
        return clock to ids.filterNotNull().also { list -> noteMerged(manifest, list.map { it.id }) }
    }

    /**
     * Whether [key] (a part id, or [indexKey]/[snapshotKey]) is already folded into [into]: a
     * manifest only grows by merging, so what it took in once needs no second read. Kept per
     * manifest (another one starts empty), and saved with the phone's copy ([LocalManifest]).
     */
    @Synchronized
    fun wasMerged(into: Manifest?, key: String): Boolean = into != null && mergedFor === into && key in merged

    /** Note that [keys] are folded into [into] (see [wasMerged]). */
    @Synchronized
    fun noteMerged(into: Manifest, keys: Collection<String>) {
        if (mergedFor !== into) {
            mergedFor = into
            merged.clear()
        }
        if (merged.addAll(keys)) mergedVersion++
    }

    /** What [wasMerged] knows for [into] (a copy). */
    @Synchronized
    fun mergedKeys(into: Manifest): Set<String> = if (mergedFor === into) HashSet(merged) else emptySet()

    /** Forget the noted keys of [into] that are not in [keep] (gone from every account), so the list stays small. */
    @Synchronized
    fun retainMerged(into: Manifest, keep: Set<String>) {
        if (mergedFor !== into) return
        val mine = ids.mapNotNullTo(HashSet()) { it?.id }
        merged.retainAll { it in keep || it in mine }
    }

    /**
     * Take [list] (the index [manifest] was just loaded from, whole) as its parts as they stand, so
     * the next [parts] makes again only the parts changed since: without this the first save after
     * opening builds every part again (seconds with tens of thousands of files). Left as it was
     * when the records don't split into exactly those parts.
     */
    @Synchronized
    fun prime(manifest: Manifest, list: List<Part>) {
        manifest.withRecords { records ->
            val n = shardCount(records.size)
            val mem = Array<MutableSet<String>>(n) { HashSet() }
            val of = HashMap<String, Int>(records.size * 2)
            for ((id, r) in records) {
                val s = shardFor(r.parent.value, n)
                mem[s].add(id)
                of[id] = s
            }
            val used = (0 until n).filter { mem[it].isNotEmpty() }
            if (used.size != list.size || used.indices.any { mem[used[it]].size != list[it].records }) return@withRecords
            shards = n
            members = mem
            shardOf.clear()
            shardOf.putAll(of)
            ids = arrayOfNulls(n)
            used.forEachIndexed { i, s -> ids[s] = list[i] }
            seen = manifest.changeCount
            last = manifest
        }
    }

    /** Forget what was written, so the next [parts] builds every part again (another manifest). */
    @Synchronized
    fun reset() {
        shards = 0
        seen = -1
    }

    /** Keep only [keep]'s parts in [store], and any written in the last [PartStore.RECENT_MS] (another copy of the app may be saving). */
    fun retainOnly(keep: Set<String>) = store.retain(keep)

    /** The encrypted part [id] from [store]. */
    fun stored(id: String): ByteArray? = store.get(id)

    /** Keep [id]'s encrypted bytes (read from an account) in [store], after checking them. */
    fun keep(id: String, cipher: ByteArray) {
        open(id, cipher)
        store.put(id, cipher)
    }

    /** Fold part [id] ([cipher], encrypted) into [into]. */
    fun mergeInto(into: Manifest, id: String, cipher: ByteArray, clock: Long) {
        into.mergeRecordsJson(clock, open(id, cipher))
        noteMerged(into, listOf(id))
    }

    /** The records of part [id], checked against its id. */
    private fun open(id: String, cipher: ByteArray): JsonObject {
        val json = gunzip(BlobCrypto.decrypt(dataKey, cipher, MAX_PART), MAX_PART)
        if (partId(json) != id) throw CloudException.Corrupt("manifest part $id holds another part")
        val root = runCatching { Json.parseToJsonElement(json.toString(Charsets.UTF_8)).jsonObject }
            .getOrElse { throw CloudException.Corrupt("manifest part: ${it.message}") }
        if (root["format"]?.jsonPrimitive?.content != PART_FORMAT) throw CloudException.Corrupt("not a manifest part")
        val version = root["version"]?.jsonPrimitive?.longOrNull ?: throw CloudException.Corrupt("manifest part without a version")
        if (version > VERSION) throw CloudException.Unsupported("manifest part version $version (newer app)")
        return root["records"]?.jsonObject ?: throw CloudException.Corrupt("manifest part without records")
    }

    fun partId(json: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(dataKey.bytes, "HmacSHA256"))
        mac.update(PART_FORMAT.toByteArray(Charsets.UTF_8))
        mac.update(0)
        return hex(mac.doFinal(json))
    }

    /** An index naming [parts] (the whole manifest at [clock]), encrypted. */
    fun index(clock: Long, parts: List<Part>): ByteArray = BlobCrypto.encrypt(dataKey, indexJson(clock, parts), rng)

    /** The parts the encrypted index saved under the number [clock] names; one that was saved under another isn't it. */
    fun readIndex(cipher: ByteArray, clock: Long): List<Part> {
        val (own, parts) = readIndex(cipher)
        if (own != clock) throw CloudException.Corrupt("a manifest index under another's name")
        return parts
    }

    /** The parts an encrypted index names, and its clock. */
    fun readIndex(cipher: ByteArray): Pair<Long, List<Part>> = parseIndex(BlobCrypto.decrypt(dataKey, cipher, MAX_INDEX))

    companion object {
        const val PART_FORMAT = "lightcraft-cloud-manifest-part"
        const val INDEX_FORMAT = "lightcraft-cloud-manifest-index"
        const val VERSION = 1
        /** Records in a part, on average. */
        const val PER_PART = 400
        const val MAX_PARTS = 4096
        /** Largest part read back, unpacked. */
        const val MAX_PART = 64L * 1024 * 1024
        const val MAX_INDEX = 4L * 1024 * 1024

        /** [wasMerged]'s key for the index saved at [clock] (an index's name carries its clock, and it is never rewritten). */
        fun indexKey(clock: Long) = "i:" + java.lang.Long.toUnsignedString(clock)

        /** [wasMerged]'s key for the snapshot saved at [clock]. */
        fun snapshotKey(clock: Long) = "s:" + java.lang.Long.toUnsignedString(clock)

        fun shardCount(records: Int): Int {
            var n = 1
            while (n < MAX_PARTS && n.toLong() * PER_PART < records) n *= 2
            return n
        }

        /** The part a record goes to: by its parent folder, so a folder's records stay together. */
        fun shardFor(parent: String?, n: Int): Int {
            val h = (parent ?: "").hashCode() * -0x61c88647
            return (h xor (h ushr 16)) and (n - 1)
        }

        internal fun partJson(records: List<Pair<String, Record>>): ByteArray = buildJsonObject {
            put("format", JsonPrimitive(PART_FORMAT))
            put("version", JsonPrimitive(VERSION))
            put("records", JsonObject(records.associate { (id, r) -> id to r.toJson() }))
        }.toString().toByteArray(Charsets.UTF_8)

        internal fun indexJson(clock: Long, parts: List<Part>): ByteArray = buildJsonObject {
            put("format", JsonPrimitive(INDEX_FORMAT))
            put("version", JsonPrimitive(VERSION))
            put("clock", JsonPrimitive(java.lang.Long.toUnsignedString(clock)))
            put("parts", JsonArray(parts.map { p -> buildJsonObject { put("id", JsonPrimitive(p.id)); put("records", JsonPrimitive(p.records)) } }))
        }.toString().toByteArray(Charsets.UTF_8)

        internal fun parseIndex(json: ByteArray): Pair<Long, List<Part>> {
            val root = runCatching { Json.parseToJsonElement(json.toString(Charsets.UTF_8)).jsonObject }
                .getOrElse { throw CloudException.Corrupt("manifest index: ${it.message}") }
            if (root["format"]?.jsonPrimitive?.content != INDEX_FORMAT) throw CloudException.Corrupt("not a manifest index")
            val version = root["version"]?.jsonPrimitive?.longOrNull ?: throw CloudException.Corrupt("manifest index without a version")
            if (version > VERSION) throw CloudException.Unsupported("manifest index version $version (newer app)")
            val clock = root["clock"]?.jsonPrimitive?.content?.let(::parseUnsigned) ?: throw CloudException.Corrupt("manifest index without a clock")
            val parts = (root["parts"]?.jsonArray ?: throw CloudException.Corrupt("manifest index without parts")).map { e ->
                val o = e.jsonObject
                val id = o["id"]?.jsonPrimitive?.content ?: throw CloudException.Corrupt("manifest index part without an id")
                if (!isPartId(id)) throw CloudException.Corrupt("bad manifest part id ${id.take(70)}")
                Part(id, o["records"]?.jsonPrimitive?.intOrNull ?: 0)
            }
            if (parts.size > MAX_PARTS) throw CloudException.Corrupt("more than $MAX_PARTS manifest parts")
            return clock to parts
        }

        fun isPartId(s: String) = s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }

        internal fun gzip(data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(data.size / 4 + 64)
            GZIPOutputStream(out).use { it.write(data) }
            return out.toByteArray()
        }

        internal fun gunzip(data: ByteArray, max: Long): ByteArray {
            val out = ByteArrayOutputStream(minOf(data.size * 4L, max, 1L shl 20).toInt())
            GZIPInputStream(ByteArrayInputStream(data)).use { inp ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    if (out.size() + n > max) throw CloudException.TooLarge(out.size().toLong() + n, max)
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        }
    }
}

/** Where encrypted manifest parts are kept on this device, by id. */
interface PartStore {
    fun has(id: String): Boolean
    fun get(id: String): ByteArray?
    fun put(id: String, cipher: ByteArray)

    /** Remove every part but [keep] and those stored in the last [RECENT_MS]. */
    fun retain(keep: Set<String>)

    companion object {
        const val RECENT_MS = 10L * 60 * 1000
    }
}

class MemoryPartStore : PartStore {
    private val parts = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    override fun has(id: String) = parts.containsKey(id)
    override fun get(id: String): ByteArray? = parts[id]
    override fun put(id: String, cipher: ByteArray) { parts[id] = cipher }
    override fun retain(keep: Set<String>) { parts.keys.retainAll(keep) }
}

/** Parts as files in [dir], one per part (`<id>.enc`). */
class DirPartStore(private val dir: File) : PartStore {
    private fun file(id: String): File {
        require(ManifestParts.isPartId(id)) { "bad part id" }
        return File(dir, "$id.enc")
    }

    override fun has(id: String) = file(id).isFile
    override fun get(id: String): ByteArray? = file(id).takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }
    override fun put(id: String, cipher: ByteArray) {
        dir.mkdirs()
        DriveSync.writeAtomic(file(id), cipher)
    }

    override fun retain(keep: Set<String>) {
        val old = System.currentTimeMillis() - PartStore.RECENT_MS
        dir.listFiles()?.forEach { f ->
            val id = f.name.removeSuffix(".enc")
            if (f.isFile && (id == f.name || id !in keep) && f.lastModified() < old) f.delete()
        }
    }
}

/**
 * The phone's own copy of the manifest, in parts: `manifest-parts/` and an index
 * `manifest-index.enc`. A change writes only the parts that changed. Reads the older single
 * file (`manifest.enc`) when there is no index yet.
 */
object LocalManifest {
    const val INDEX_FILE = "manifest-index.enc"
    /** The index before the last save, kept with its parts in case the last one can't be read whole. */
    const val PREVIOUS_FILE = "manifest-index.prev.enc"
    const val PARTS_DIR = "manifest-parts"
    /** The parts, indexes and snapshots from the accounts already in the saved copy ([ManifestParts.wasMerged]), so a refresh skips them. */
    const val MERGED_FILE = "manifest-merged.txt"

    private fun sha256(b: ByteArray): String = hex(java.security.MessageDigest.getInstance("SHA-256").digest(b))

    private fun mergedFile(index: ByteArray, keys: Set<String>): ByteArray =
        (listOf(sha256(index)) + keys.sorted()).joinToString("\n").toByteArray(Charsets.UTF_8)

    /**
     * Save only what [manifest] took in ([ManifestParts.wasMerged]) next to the copy already in
     * [dir]: for when the manifest is the same as that copy (nothing changed since it was saved or
     * loaded), so it needn't be saved again.
     */
    fun saveMerged(dir: File, manifest: Manifest, parts: ManifestParts) {
        val index = File(dir, INDEX_FILE).takeIf { it.isFile }?.readBytes() ?: return
        DriveSync.writeAtomic(File(dir, MERGED_FILE), mergedFile(index, parts.mergedKeys(manifest)))
    }

    /** The keys saved with [index] ([MERGED_FILE]'s first line is its hash), else none. */
    private fun mergedKeys(dir: File, index: ByteArray): List<String> {
        val f = File(dir, MERGED_FILE).takeIf { it.isFile } ?: return emptyList()
        val lines = runCatching { f.readText(Charsets.UTF_8).split('\n') }.getOrNull() ?: return emptyList()
        if (lines.firstOrNull() != sha256(index)) return emptyList()
        return lines.drop(1).filter { it.isNotEmpty() }
    }

    fun store(dir: File): PartStore = DirPartStore(File(dir, PARTS_DIR))

    /** Save [manifest] in [dir] with [parts] (whose store is [store] of [dir]). */
    fun save(dir: File, manifest: Manifest, parts: ManifestParts) {
        dir.mkdirs()
        // what the manifest took in so far, noted before its parts are made: all of it is in them
        val merged = parts.mergedKeys(manifest)
        var (clock, list) = parts.partsNow(manifest)
        if (list.any { parts.stored(it.id) == null }) {
            parts.reset()
            parts.partsNow(manifest).let { clock = it.first; list = it.second }
        }
        val index = File(dir, INDEX_FILE)
        val previous = index.takeIf { it.isFile }?.readBytes()
        previous?.let { DriveSync.writeAtomic(File(dir, PREVIOUS_FILE), it) }
        val indexBytes = parts.index(clock, list)
        DriveSync.writeAtomic(index, indexBytes)
        // after the index: the keys belong to the copy just saved (named by its hash), so a copy
        // left from before is never taken to hold what only a later one has
        DriveSync.writeAtomic(File(dir, MERGED_FILE), mergedFile(indexBytes, merged))
        File(dir, DriveSync.MANIFEST_FILE).delete()
        val keep = list.mapTo(HashSet()) { it.id }
        previous?.let { runCatching { parts.readIndex(it).second.mapTo(keep) { p -> p.id } } }
        parts.retainOnly(keep)
    }

    /**
     * The manifest saved in [dir], or null. The last index when every part of it is there, else
     * the one before; failing both, every part of either that can be read (and the older
     * single-file copy, `manifest.enc`, if still there).
     */
    /** Run [each] over [items] on up to one thread per core (in turn when there are few). */
    internal fun <T> parallel(items: List<T>, each: (T) -> Unit) =
        parallel(items, minOf(Runtime.getRuntime().availableProcessors(), items.size / 2).coerceAtMost(8), each)

    /** Run [each] over [items] on up to [threads] threads. After a failure no more are begun; the first is thrown once those going are done. */
    internal fun <T> parallel(items: List<T>, threads: Int, each: (T) -> Unit) {
        if (minOf(threads, items.size) <= 1) { items.forEach(each); return }
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(threads, items.size))
        val failed = java.util.concurrent.atomic.AtomicBoolean()
        try {
            val all = pool.invokeAll(items.map { item ->
                java.util.concurrent.Callable {
                    if (!failed.get()) try { each(item) } catch (e: Throwable) { failed.set(true); throw e }
                }
            })
            all.forEach { it.get() }
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        } finally {
            pool.shutdown()
        }
    }

    fun load(dir: File, dataKey: Key, parts: ManifestParts): Manifest? {
        fun read(f: File, into: Manifest): Boolean? {
            if (!f.isFile) return null
            val (clock, list) = runCatching { parts.readIndex(f.readBytes()) }.getOrNull() ?: return false
            into.advanceClock(clock)
            // the parts are opened (decrypted, unpacked, parsed) on every core at once: with tens
            // of thousands of files one after another takes seconds on a phone
            val whole = java.util.concurrent.atomic.AtomicBoolean(true)
            parallel(list) { p ->
                val cipher = parts.stored(p.id)
                if (cipher == null || runCatching { parts.mergeInto(into, p.id, cipher, clock) }.isFailure) whole.set(false)
            }
            return whole.get()
        }
        val last = Manifest()
        val lastWhole = read(File(dir, INDEX_FILE), last)
        if (lastWhole == true) {
            runCatching {
                val bytes = File(dir, INDEX_FILE).readBytes()
                parts.noteMerged(last, mergedKeys(dir, bytes))
                parts.prime(last, parts.readIndex(bytes).second)
            }
            return last
        }
        val prev = Manifest()
        val prevWhole = read(File(dir, PREVIOUS_FILE), prev)
        if (prevWhole == true && lastWhole == null) return prev
        val single = File(dir, DriveSync.MANIFEST_FILE).takeIf { it.isFile }?.let { f ->
            runCatching { Manifest.fromSnapshot(BlobCrypto.decrypt(dataKey, f.readBytes(), Manifest.MAX_SNAPSHOT)) }.getOrNull()
        }
        if (lastWhole == null && prevWhole == null) return single
        // pieces of both: merging keeps whatever either holds
        last.merge(prev)
        single?.let(last::merge)
        return last
    }
}
