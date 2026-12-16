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

    /** At most this many thumbnails, and bytes, in a pack. */
    const val MAX_PER_PACK = 400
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
                    val id = po["id"]?.jsonPrimitive?.content?.takeIf { it.startsWith(PACK_PREFIX) } ?: continue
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

    /** The JPEGs of [thumbs] (key → bytes) one after another, and where each one is. */
    fun pack(thumbs: List<Pair<String, ByteArray>>): Pair<ByteArray, Map<String, Pair<Long, Int>>> {
        val out = java.io.ByteArrayOutputStream()
        val items = LinkedHashMap<String, Pair<Long, Int>>()
        for ((k, b) in thumbs) {
            if (b.isEmpty() || b.size > MAX_THUMB || k in items) continue
            if (items.size >= MAX_PER_PACK || out.size() + b.size > MAX_PACK_BYTES) break
            items[k] = out.size().toLong() to b.size
            out.write(b)
        }
        return out.toByteArray() to items
    }
}
