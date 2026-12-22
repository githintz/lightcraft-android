package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File

/**
 * Grid thumbnails of files whose copies are on accounts that are rationed to read (OpenDrive's
 * daily download allowance), kept on other accounts so a phone or tablet shows the grid without
 * reading the originals (`docs/STORAGE.md` → Thumbnail packs).
 *
 * A pack is a hidden entry `thumbs.p.<random>`: the thumbnails' JPEG bytes one after another,
 * stored encrypted like any file. Each device keeps its own index `thumbs.i.<device>` (the packs
 * it wrote and where each thumbnail is in them), so two devices never write over each other's;
 * readers take the union. A thumbnail's key is its file's content id, the same on every device.
 * Neither kind of entry shows in any view (they aren't `drive.` entries); rebalancing leaves them
 * where they were put and the backup doesn't copy them ([Fleet.keptWhereItIs]).
 */
object ThumbPacks {
    const val PREFIX = "thumbs."
    const val PACK_PREFIX = "thumbs.p."
    const val INDEX_PREFIX = "thumbs.i."
    const val SMALL_PACK_PREFIX = "thumbs.sp."
    const val SMALL_INDEX_PREFIX = "thumbs.si."

    /** Long edge of a small picture: the whole library's, fetched at once so every grid tile has one. */
    const val SMALL_EDGE = 160

    /**
     * The two sizes kept in packs: [GRID], the grid picture (≤ 512 px); [SMALL], a small one of
     * every photo (≤ [SMALL_EDGE] px, a few KB) that an app fetches for the whole library at once.
     * Each has its own packs and indexes; an app that knows only [GRID] never sees [SMALL]'s.
     */
    enum class Tier(val packPrefix: String, val indexPrefix: String, val maxPerPack: Int) {
        GRID(PACK_PREFIX, INDEX_PREFIX, MAX_PER_PACK),
        SMALL(SMALL_PACK_PREFIX, SMALL_INDEX_PREFIX, MAX_SMALL_PER_PACK);

        fun indexId(device: String) = indexPrefix + device
    }

    /** At most this many thumbnails, and bytes, in a pack. */
    const val MAX_PER_PACK = 400
    const val MAX_SMALL_PER_PACK = 2000
    const val MAX_PACK_BYTES = 16L shl 20

    /** A thumbnail larger than this isn't packed (a grid tile is far smaller). */
    const val MAX_THUMB = 512 shl 10

    /** An index read back is at most this big. */
    const val MAX_INDEX = 64L shl 20

    fun isThumbs(id: String) = id.startsWith(PREFIX)

    fun indexId(device: String) = INDEX_PREFIX + device

    /** Where a thumbnail is: its pack, and its bytes' place in the pack's content. */
    data class Spot(val pack: String, val offset: Long, val length: Int)

    /** One device's index: pack → its thumbnails (key → place in the pack). */
    class Index(val packs: Map<String, Map<String, Pair<Long, Int>>> = emptyMap()) {
        val size: Int get() = packs.values.sumOf { it.size }

        fun plus(pack: String, items: Map<String, Pair<Long, Int>>) = Index(packs + (pack to items))

        /** Without [gone] packs (no longer in the library). */
        fun without(gone: Set<String>) = if (gone.none { it in packs }) this else Index(packs - gone)

        fun spots(): Map<String, Spot> {
            val out = HashMap<String, Spot>(size * 2)
            for ((p, items) in packs) for ((k, v) in items) out[k] = Spot(p, v.first, v.second)
            return out
        }

        fun toJson(): ByteArray = buildJsonObject {
            put("v", JsonPrimitive(1))
            put(
                "packs",
                JsonArray(
                    packs.map { (p, items) ->
                        buildJsonObject {
                            put("id", JsonPrimitive(p))
                            put("items", JsonArray(items.map { (k, v) -> JsonArray(listOf(JsonPrimitive(k), JsonPrimitive(v.first), JsonPrimitive(v.second))) }))
                        }
                    },
                ),
            )
        }.toString().toByteArray(Charsets.UTF_8)

        companion object {
            /** An index as written by [toJson]; one of a newer version reads as empty (its packs aren't used). */
            fun fromJson(bytes: ByteArray): Index {
                val o = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
                if ((o["v"]?.jsonPrimitive?.intOrNull ?: 0) != 1) return Index()
                val packs = LinkedHashMap<String, Map<String, Pair<Long, Int>>>()
                for (p in o["packs"]?.jsonArray.orEmpty()) {
                    val po = p.jsonObject
                    val id = po["id"]?.jsonPrimitive?.content?.takeIf { it.startsWith(PACK_PREFIX) || it.startsWith(SMALL_PACK_PREFIX) } ?: continue
                    val items = LinkedHashMap<String, Pair<Long, Int>>()
                    for (it in po["items"]?.jsonArray.orEmpty()) {
                        val a = it.jsonArray
                        if (a.size < 3) continue
                        val off = a[1].jsonPrimitive.long
                        val len = a[2].jsonPrimitive.int
                        if (off < 0 || len <= 0 || len > MAX_THUMB) continue
                        items[a[0].jsonPrimitive.content] = off to len
                    }
                    packs[id] = items
                }
                return Index(packs)
            }
        }
    }

    /**
     * [key]'s thumbnail read from its pack [r] ([spots]: every packed thumbnail's place), with the
     * others in the same encrypted segments: they were downloaded anyway. See [Reader.around].
     */
    fun around(r: StoredReader, spots: Map<String, Spot>, key: String): Map<String, ByteArray> {
        val spot = spots[key] ?: return emptyMap()
        if (spot.offset + spot.length > r.size) return emptyMap()
        val out = LinkedHashMap<String, ByteArray>()
        // [key]'s own first: it may span two segments
        out[key] = ByteArray(spot.length).also { r.read(spot.offset, it, 0, spot.length) }
        val segment = (r as? BlobReader)?.segment?.toLong() ?: return out
        // the segments here now: the first (it comes with the pack's header) and the ones [key] is in
        val here = setOf(0L) + (spot.offset / segment..(spot.offset + spot.length - 1) / segment)
        for ((k, s) in spots) {
            if (s.pack != spot.pack || k == key || s.offset + s.length > r.size) continue
            if (s.offset / segment !in here || (s.offset + s.length - 1) / segment !in here) continue
            out[k] = ByteArray(s.length).also { r.read(s.offset, it, 0, s.length) }
        }
        return out
    }

    /**
     * Whether a grid picture is worth keeping in a pack for a file of [size] bytes with these
     * [replicas] (account → key): when every copy is slow or costly to take one from. An account in
     * [rationed] has a daily download allowance; an encrypted file comes in segments of 4 MiB, a
     * plain one gives its picture for a few hundred KB.
     */
    fun worthPacking(replicas: Map<String, String>, size: Long, rationed: Set<String>): Boolean =
        replicas.isNotEmpty() && replicas.all { (account, key) -> account in rationed || (size > SMALL_FILE && !PlainKey.isPlain(key)) }

    /** A file this small is read whole for its picture, packed or not. */
    private const val SMALL_FILE = 1L shl 20

    /**
     * Packed thumbnails as an app reads many at once (LightCraft adding the library's photos):
     * every device's index, read again only when it changed, and the thumbnails of many files by
     * pack, so a pack is read once for all of its thumbnails wanted, not once per thumbnail.
     * Thumbnails are JPEGs turned upright, their longest side at most 512 px.
     *
     * [keptIn]: a folder on the phone for copies of the indexes (encrypted with the library's key),
     * so after a restart [load] knows every pack without downloading megabytes of index again.
     */
    class Reader(private val sync: DriveSync, val tier: Tier = Tier.GRID, private val keptIn: File? = null) {
        private val indexes = HashMap<String, Pair<ContentId, Map<String, Spot>>>()

        /** Every device's index together: a file's content id → where its thumbnail is. */
        @Volatile
        var spots: Map<String, Spot> = emptyMap()
            private set

        /** Read the indexes new or changed since the last call (an index that can't be read is left out); true when any was. */
        fun refresh(): Boolean = read(network = true)

        /** Like [refresh], from the copies kept on the phone alone: nothing is downloaded. */
        fun load(): Boolean = read(network = false)

        private fun keptFile(content: ContentId): File? = keptIn?.let { File(it, tier.indexPrefix + content.hex) }

        private fun index(e: Entry, content: ContentId, network: Boolean): Index? {
            val kept = keptFile(content)
            if (kept != null && kept.isFile) {
                runCatching { Index.fromJson(BlobCrypto.decrypt(sync.fleet.dataKey, kept.readBytes(), MAX_INDEX)) }.getOrNull()?.let { return it }
            }
            if (!network) return null
            val bytes = runCatching { sync.fleet.restore(e) }.getOrNull() ?: return null
            val index = runCatching { Index.fromJson(bytes) }.getOrNull() ?: return null
            if (kept != null) runCatching {
                kept.parentFile?.mkdirs()
                val tmp = File(kept.parentFile, kept.name + ".tmp")
                tmp.writeBytes(BlobCrypto.encrypt(sync.fleet.dataKey, bytes))
                if (!tmp.renameTo(kept)) tmp.delete()
            }
            return index
        }

        private fun read(network: Boolean): Boolean = synchronized(this) {
            val current = sync.manifest.entries().filter { it.id.startsWith(tier.indexPrefix) && !it.trashed && it.content != null }.toList()
            var changed = indexes.keys.retainAll(current.mapTo(HashSet()) { it.id })
            for (e in current) {
                val content = e.content ?: continue
                if (indexes[e.id]?.first == content) continue
                val index = index(e, content, network) ?: continue
                indexes[e.id] = content to index.spots()
                changed = true
            }
            // the copies of indexes since replaced go
            if (network && changed) {
                val current = current.mapNotNullTo(HashSet()) { e -> e.content?.let { tier.indexPrefix + it.hex } }
                keptIn?.listFiles()?.filter { it.name.startsWith(tier.indexPrefix) && it.name !in current }?.forEach { it.delete() }
            }
            if (changed || spots.isEmpty()) spots = HashMap<String, Spot>().also { m -> for ((_, s) in indexes.values) m.putAll(s) }
            changed
        }

        /** Of [keys], the ones with a packed thumbnail, by pack (packs still in the library). */
        fun byPack(keys: Collection<String>): Map<String, List<String>> {
            val all = spots
            return keys.filter { it in all }.groupBy { all.getValue(it).pack }.filterKeys { p -> sync.manifest.get(p)?.let { !it.trashed && it.content != null } == true }
        }

        /**
         * The thumbnails of [keys] kept in pack [pack]: key → JPEG bytes. The pack is read whole
         * when much of it is wanted, else each thumbnail with a ranged read. Throws when the pack
         * can't be read now (its account out of reach).
         */
        fun read(pack: String, keys: Collection<String>): Map<String, ByteArray> {
            val all = spots
            val wanted = keys.mapNotNull { k -> all[k]?.takeIf { it.pack == pack }?.let { k to it } }
            if (wanted.isEmpty()) return emptyMap()
            val e = sync.manifest.get(pack)?.takeIf { !it.trashed && it.content != null } ?: throw CloudException.NotFound("$pack is no longer in the library")
            val out = HashMap<String, ByteArray>(wanted.size * 2)
            if (wanted.sumOf { it.second.length.toLong() } * 4 >= e.size) {
                val bytes = sync.fleet.restore(e)
                for ((k, s) in wanted) if (s.offset + s.length <= bytes.size) out[k] = bytes.copyOfRange(s.offset.toInt(), (s.offset + s.length).toInt())
            } else {
                val r = sync.fleet.reader(e).second
                for ((k, s) in wanted.sortedBy { it.second.offset }) {
                    if (s.offset + s.length > r.size) continue
                    out[k] = ByteArray(s.length).also { r.read(s.offset, it, 0, s.length) }
                }
            }
            return out
        }

        /**
         * [key]'s thumbnail with every other one that arrives with it. A pack is stored encrypted
         * in segments of 4 MiB and is read a segment at a time, so one thumbnail costs as much as
         * the hundreds beside it (packed together, they are mostly the photos next to it in the
         * grid): keep them all. Empty when [key] isn't packed; throws when the pack can't be read now.
         */
        fun around(key: String): Map<String, ByteArray> {
            val all = spots
            val spot = all[key] ?: return emptyMap()
            val e = sync.manifest.get(spot.pack)?.takeIf { !it.trashed && it.content != null } ?: return emptyMap()
            return around(sync.fleet.reader(e).second, all, key)
        }
    }

    /** The JPEGs of [thumbs] (key → bytes) one after another, and where each one is. */
    fun pack(thumbs: List<Pair<String, ByteArray>>, maxPerPack: Int = MAX_PER_PACK): Pair<ByteArray, Map<String, Pair<Long, Int>>> {
        val out = java.io.ByteArrayOutputStream()
        val items = LinkedHashMap<String, Pair<Long, Int>>()
        for ((k, b) in thumbs) {
            if (b.isEmpty() || b.size > MAX_THUMB || k in items) continue
            if (items.size >= maxPerPack || out.size() + b.size > MAX_PACK_BYTES) break
            items[k] = out.size().toLong() to b.size
            out.write(b)
        }
        return out.toByteArray() to items
    }
}
