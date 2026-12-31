package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A plain border around a copy, as LightCraft's export draws it (its `export/border.rs`): the photo
 * keeps its size and the file grows around it.
 */
data class CopyBorder(
    /** One of [RATIOS]: the photo's own shape, the same margin on every side, or width to height. */
    val ratio: String = ORIGINAL,
    /** In percent, 1 to 100. */
    val thickness: Int = 10,
    /** `0xRRGGBB`. */
    val color: Int = 0xFFFFFF,
) {
    /** The margins around a [w] × [h] photo in pixels: at the left and right, and at the top and bottom. */
    fun margins(w: Int, h: Int): Pair<Int, Int> {
        val t = thickness.coerceIn(0, 100) / 100.0
        if (ratio == EVEN) return (max(w, h) * t / 2).roundToInt().let { it to it }
        val (a, b) = shape(ratio) ?: (max(w, 1).toDouble() to max(h, 1).toDouble())
        val scale = max(w / a, h / b)
        fun side(frame: Double, own: Int) = ((frame * (1 + t) - own) / 2).roundToInt().coerceAtLeast(0)
        return side(a * scale, w) to side(b * scale, h)
    }

    companion object {
        const val ORIGINAL = "original"
        const val EVEN = "even"
        val RATIOS = listOf(ORIGINAL, EVEN, "1:1", "2:3", "3:2", "4:5", "5:4", "9:16", "2:1")

        private fun shape(ratio: String): Pair<Double, Double>? =
            ratio.split(':').mapNotNull { it.toDoubleOrNull()?.takeIf { n -> n > 0 } }.takeIf { it.size == 2 }?.let { it[0] to it[1] }
    }
}

/** A watermark on a copy: a line of text, or a picture ([logo]); placed and sized as LightCraft's export does it (its `export/watermark.rs`). */
data class CopyMark(
    val text: String = "",
    /** A picture kept in the library ([DriveSync.logos]), by its name; null: [text]. */
    val logo: String? = null,
    /** One of [PLACES]. */
    val place: String = "bottomRight",
    /** The text's height in thousandths of the photo's short side. */
    val size: Int = 35,
    /** The picture's width in thousandths of the photo's width. */
    val width: Int = 200,
    /** In percent. */
    val opacity: Int = 70,
    /** The text's colour, `0xRRGGBB`. */
    val color: Int = 0xFFFFFF,
) {
    val empty: Boolean get() = logo == null && text.isBlank()

    companion object {
        val PLACES = listOf("topLeft", "top", "topRight", "left", "center", "right", "bottomLeft", "bottom", "bottomRight")

        /** The margin to the photo's edges, as a part of its short side. */
        const val INSET = 0.025f

        const val TEXT_MOST = 120

        /** Where something [w] × [h] large goes on a [width] × [height] photo: its left and top. */
        fun at(place: String, width: Int, height: Int, w: Float, h: Float): Pair<Float, Float> {
            val inset = minOf(width, height) * INSET
            val n = PLACES.indexOf(place).let { if (it < 0) PLACES.lastIndex else it }
            fun along(third: Int, all: Int, own: Float) = when (third) { 0 -> inset; 1 -> (all - own) / 2; else -> all - inset - own }
            return along(n % 3, width, w) to along(n / 3, height, h)
        }
    }
}

/** What is drawn on a copy and around it. */
data class CopyFinish(val border: CopyBorder? = null, val mark: CopyMark? = null) {
    val empty: Boolean get() = border == null && (mark == null || mark.empty)

    internal fun toJson() = buildJsonObject {
        border?.let { b -> put("border", buildJsonObject { put("ratio", b.ratio); put("thickness", b.thickness); put("color", b.color) }) }
        mark?.let { m ->
            put("watermark", buildJsonObject {
                if (m.logo == null) put("text", m.text) else put("logo", m.logo)
                put("place", m.place)
                put("size", m.size)
                put("width", m.width)
                put("opacity", m.opacity)
                put("color", m.color)
            })
        }
    }

    companion object {
        /** Null: nothing in it that this version can draw. */
        internal fun from(o: JsonObject): CopyFinish? {
            fun JsonObject.num(k: String, or: Int) = (this[k] as? JsonPrimitive)?.intOrNull ?: or
            fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val border = (o["border"] as? JsonObject)?.let { b ->
                CopyBorder(b.str("ratio")?.takeIf { it in CopyBorder.RATIOS } ?: CopyBorder.ORIGINAL, b.num("thickness", 10).coerceIn(1, 100), b.num("color", 0xFFFFFF) and 0xFFFFFF)
            }
            val mark = (o["watermark"] as? JsonObject)?.let { m ->
                CopyMark(
                    m.str("text").orEmpty().take(CopyMark.TEXT_MOST), m.str("logo")?.takeIf(DriveSync.Companion::isLogoName), m.str("place")?.takeIf { it in CopyMark.PLACES } ?: "bottomRight",
                    m.num("size", 35).coerceIn(5, 500), m.num("width", 200).coerceIn(10, 1000), m.num("opacity", 70).coerceIn(1, 100), m.num("color", 0xFFFFFF) and 0xFFFFFF,
                )
            }
            return CopyFinish(border, mark).takeIf { !it.empty }
        }
    }
}

/** How the file of a copy is made: its size, its quality, what is drawn on it, and whether it says where the photo was taken. */
data class CopyFile(
    /** The photo's longest side in pixels (a border comes on top); null: as large as it is. */
    val edge: Int? = null,
    /** JPEG quality, 1 to 100; null: the camera's own JPEG where nothing has to be done to it, else a good one. */
    val quality: Int? = null,
    /** "PREVIEW" written across it. */
    val preview: Boolean = false,
    val keepLocation: Boolean = false,
    val finish: CopyFinish? = null,
)

/** Settings for copies kept under a name. */
data class ExportPreset(
    val id: String,
    val name: String,
    val file: CopyFile,
    /** When it was last changed (ms), or deleted ([gone]). */
    val at: Long,
    val gone: Boolean = false,
)

/**
 * Export presets, the same on every device (`docs/STORAGE.md` › Export presets). Each device keeps
 * all it knows of them in one record of its own (`lcexport.<device>`); the later word on a preset
 * counts. What was chosen is copied to where it is used, so a preset changed later changes no album.
 */
object ExportPresets {
    const val FORMAT = "shutterkeep-exports"
    const val VERSION = 1
    const val MOST = 200
    const val NAME_MOST = 60

    fun encode(presets: Collection<ExportPreset>): ByteArray = buildJsonObject {
        put("format", FORMAT)
        put("version", VERSION)
        // (in one order, so that the same presets are the same record; the oldest deleted ones go first)
        val kept = presets.sortedWith(compareBy({ it.gone }, { -it.at }, { it.id })).take(MOST).sortedBy { it.id }
        put("presets", buildJsonArray {
            for (p in kept) add(buildJsonObject {
                put("id", p.id)
                put("at", p.at)
                if (p.gone) {
                    put("gone", true)
                    return@buildJsonObject
                }
                put("name", p.name)
                p.file.edge?.let { put("edge", it) }
                p.file.quality?.let { put("quality", it) }
                if (p.file.preview) put("preview", true)
                if (p.file.keepLocation) put("keepLocation", true)
                p.file.finish?.let { put("finish", it.toJson()) }
            })
        })
    }.toString().encodeToByteArray()

    /** A record as stored; null when it isn't one this version reads. */
    fun decode(bytes: ByteArray): List<ExportPreset>? = runCatching {
        val o = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        if ((o["format"] as? JsonPrimitive)?.contentOrNull != FORMAT || o["version"]?.jsonPrimitive?.intOrNull != VERSION) return null
        o["presets"]!!.jsonArray.asSequence().take(MOST).mapNotNull { v ->
            val p = v as? JsonObject ?: return@mapNotNull null
            fun num(k: String) = (p[k] as? JsonPrimitive)?.longOrNull
            fun flag(k: String) = (p[k] as? JsonPrimitive)?.booleanOrNull == true
            fun str(k: String) = (p[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val id = str("id")?.takeIf { it.length in 1..64 } ?: return@mapNotNull null
            if (flag("gone")) return@mapNotNull ExportPreset(id, "", CopyFile(), num("at") ?: 0, gone = true)
            ExportPreset(
                id, str("name")?.trim()?.take(NAME_MOST)?.ifEmpty { null } ?: return@mapNotNull null,
                CopyFile(
                    num("edge")?.takeIf { it in 1..100_000 }?.toInt(), num("quality")?.takeIf { it in 1..100 }?.toInt(), flag("preview"), flag("keepLocation"),
                    (p["finish"] as? JsonObject)?.let(CopyFinish::from),
                ),
                num("at") ?: 0,
            )
        }.toList()
    }.getOrNull()

    /** All devices' presets as one list by id, deleted ones too. */
    fun merge(all: Iterable<Collection<ExportPreset>>): Map<String, ExportPreset> {
        val out = HashMap<String, ExportPreset>()
        for (presets in all) for (p in presets) out[p.id] = out[p.id]?.let { maxOf(it, p, compareBy({ x -> x.at }, { x -> x.gone }, { x -> x.toString() })) } ?: p
        return out
    }

    /** Those to show, by name. */
    fun listed(all: Map<String, ExportPreset>): List<ExportPreset> = all.values.filter { !it.gone }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, ExportPreset::name).thenBy { it.id })

    /** What [records] ([DriveSync.exportRecords]) hold together, each had with [load]. It throws what [load] does: nobody may write a record without what is in one that can't be read now. */
    fun read(records: Collection<Entry>, load: (Entry) -> ByteArray): Map<String, ExportPreset> = merge(records.mapNotNull { decode(load(it)) })
}
