package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Base64

/**
 * What apps other than LightCraft read of LightCraft's edit records (`lcedit.<photo>.<device>`,
 * [DriveSync.editRecords]): enough to show a photo's edit in place of its original. The record's
 * format is LightCraft Android's (`shutterkeep/CloudEdits.kt`); only its optional keys are read
 * here, and nothing is written.
 *
 * [thumbnail]: a JPEG (≤512 px) of the photo's main edit. [variant]: the name of the variant whose
 * settings the record holds (null: the photo has no variants); [main]: the variant shown as the
 * photo's edit (null: [variant]); [variants]: every variant's name, in order; [pictures]: their
 * JPEGs, where the record has them; [mainAt]: when [main] was chosen (0: not known).
 */
class EditLook(
    val photo: String,
    val content: String,
    val device: String,
    val deviceName: String,
    val modified: Long,
    val edited: Boolean,
    val thumbnail: ByteArray?,
    val variant: String?,
    val main: String?,
    val variants: List<String>,
    /** Changes when the main edit's settings do (not with stars, flags or another variant). */
    val fingerprint: String = "",
    val pictures: Map<String, ByteArray> = emptyMap(),
    /** As [fingerprint], for each variant. */
    val fingerprints: Map<String, String> = emptyMap(),
    val mainAt: Long = 0,
) {
    /** The name of the variant shown as the photo's edit; null when it has none. */
    val mainName: String? get() = main ?: variant

    /** Newer than [other]: by time, then by device id (as LightCraft decides). */
    fun newerThan(other: EditLook): Boolean = modified > other.modified || (modified == other.modified && device > other.device)

    companion object {
        const val FORMAT = "lightcraft-edit"
        const val VERSION = 1

        /** A record as stored; null when it isn't one this version reads. */
        fun decode(bytes: ByteArray): EditLook? = runCatching {
            val o = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            if (o.text("format") != FORMAT || o["version"]?.jsonPrimitive?.intOrNull != VERSION) return null
            val names = (o["variants"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.text("name")?.takeIf(String::isNotBlank) }
            val main = o.text("main")?.takeIf(String::isNotBlank)
            val variant = o.text("variant")?.takeIf(String::isNotBlank)
            val each = (o["variants"] as? JsonArray).orEmpty().mapNotNull { v -> (v as? JsonObject)?.let { x -> x.text("name")?.takeIf(String::isNotBlank)?.let { it to x } } }.toMap()
            // (the variant being edited: the record's own settings)
            fun settings(name: String?) = if (name == null || name == variant) o["develop"] else each[name]?.get("develop")
            val shown = main ?: variant
            EditLook(
                photo = o.text("photo") ?: return null,
                content = o.text("content") ?: return null,
                device = o.text("device") ?: return null,
                deviceName = o.text("deviceName") ?: "another device",
                modified = o["modified"]?.jsonPrimitive?.longOrNull ?: return null,
                edited = o["edited"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true,
                thumbnail = o.text("thumbnail")?.let(::picture),
                variant = variant,
                main = main,
                variants = names,
                fingerprint = print(shown, settings(shown)),
                pictures = each.mapNotNull { (name, v) -> v.text("thumbnail")?.let(::picture)?.let { name to it } }.toMap(),
                fingerprints = names.associateWith { print(it, settings(it)) },
                mainAt = o["mainAt"]?.jsonPrimitive?.longOrNull ?: 0,
            )
        }.getOrNull()

        /** Of one photo's records, the newest (null: none). */
        fun newest(looks: Collection<EditLook>): EditLook? = looks.reduceOrNull { a, b -> if (b.newerThan(a)) b else a }

        /**
         * The file name a variant's export takes in the album's `Edited` folder: the original's name
         * with the variant's in brackets, "DSC_1234 (Warm).jpg".
         */
        fun exportName(original: String, variant: String, extension: String): String {
            val stem = original.substringBeforeLast('.').ifBlank { original }
            val clean = variant.replace(Regex("[\\\\/:*?\"<>|()\\u0000-\\u001f]"), " ").replace(Regex("\\s+"), " ").trim().take(60)
            return if (clean.isEmpty()) "$stem.$extension" else "$stem ($clean).$extension"
        }

        /**
         * The variant an export in `Edited` was made from, by its [name], for the original [original]:
         * "DSC_1234 (Warm).jpg" → "Warm"; null for "DSC_1234.jpg" and numbered copies ("DSC_1234 (2).jpg").
         */
        fun variantOf(name: String, original: String): String? {
            val stem = original.substringBeforeLast('.')
            val base = name.substringBeforeLast('.')
            if (!base.startsWith("$stem (", ignoreCase = true) || !base.endsWith(")")) return null
            val inner = base.substring(stem.length + 2, base.length - 1).trim()
            return inner.takeIf { it.isNotEmpty() && it.toIntOrNull() == null }
        }

        /** (A picture of at most 512 px is some 100 KB; one far larger isn't one, and a record may hold many.) */
        private fun picture(base64: String): ByteArray? =
            if (base64.length > MAX_PICTURE) null else runCatching { Base64.getMimeDecoder().decode(base64) }.getOrNull()

        private const val MAX_PICTURE = 1 shl 20

        private fun print(name: String?, settings: Any?) = hex(sha256((name.orEmpty() + "\n" + settings.toString()).toByteArray(Charsets.UTF_8))).take(16)

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}
