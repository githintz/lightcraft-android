package ai.storyteller.lightcraft.variants

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * A photo's edit variants (ROADMAP › "Edits like Lightroom"): different edits of one photo kept
 * side by side. The one being edited, [current], is the photo's develop settings; each other one is
 * kept as a named version of the photo called [versionName] (so it is in the catalog, with undo).
 * [main] is the variant shown in place of the photo in Shutterkeep and exported first; when none
 * was chosen, the one being edited. [mainAt]: when it was chosen, here or in Shutterkeep (ms).
 */
data class Variants(val names: List<String>, val current: String, val main: String? = null, val mainAt: Long = 0) {
    val mainName: String get() = main?.takeIf { it in names } ?: current

    /** A, B, C… by order of making. */
    fun letter(name: String): String = letterOf(names.indexOf(name).coerceAtLeast(0))

    fun label(name: String): String = "${letter(name)} · $name"

    /** A name not in use yet for a new variant ("Variant B"). */
    fun nextName(): String {
        var i = names.size
        while (true) {
            val n = "Variant ${letterOf(i)}"
            if (n !in names) return n
            i++
        }
    }

    fun encode(): String = JsonObject(
        buildMap {
            put("names", JsonArray(names.map(::JsonPrimitive)))
            put("current", JsonPrimitive(current))
            main?.let { put("main", JsonPrimitive(it)) }
            if (mainAt > 0) put("mainAt", JsonPrimitive(mainAt))
        },
    ).toString()

    /** Variant [name] (as written in any case) made the main one in Shutterkeep at [at]; null: nothing to change here. */
    fun chosen(name: String, at: Long): Variants? {
        val n = names.firstOrNull { it.equals(name, ignoreCase = true) } ?: return null
        return if (at <= mainAt || n == main) null else copy(main = n, mainAt = at)
    }

    companion object {
        /** A photo's one edit before any variant is made. */
        const val FIRST = "Edit"

        /** The named version of the photo holding variant [name]'s settings. */
        const val VERSION_PREFIX = "Variant · "

        fun versionName(name: String) = VERSION_PREFIX + name

        /** The variant a version holds, or null when it isn't a variant's. */
        fun variantOf(versionName: String, auto: Boolean): String? =
            if (!auto && versionName.startsWith(VERSION_PREFIX)) versionName.removePrefix(VERSION_PREFIX).ifBlank { null } else null

        /** Before any variant is made. */
        val single = Variants(listOf(FIRST), FIRST)

        fun letterOf(i: Int): String = if (i < 26) ('A' + i).toString() else "${'A' + i / 26 - 1}${'A' + i % 26}"

        fun decode(text: String?): Variants? = runCatching {
            val o = Json.parseToJsonElement(text ?: return null).jsonObject
            val names = (o["names"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { n -> n.isNotBlank() } }.distinct()
            fun text(key: String) = (o[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val current = text("current")?.takeIf { it in names } ?: names.firstOrNull() ?: return null
            Variants(names, current, text("main")?.takeIf { it in names }, (o["mainAt"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0)
        }.getOrNull()

        /** A name typed by the user, made fit for a file name too (Shutterkeep saves "DSC_1234 (Name).jpg"). */
        fun cleanName(name: String): String =
            name.replace(Regex("[\\\\/:*?\"<>|()\\u0000-\\u001f]"), " ").replace(Regex("\\s+"), " ").trim().take(40)
    }
}

/** Each photo's [Variants], kept on the phone (by catalog photo id). Photos with one edit have none. */
object VariantStore {
    private const val PREFS = "variants"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Photo [photo]'s variants; [Variants.single] when none were made. */
    fun get(context: Context, photo: Long): Variants = Variants.decode(prefs(context).getString(photo.toString(), null)) ?: Variants.single

    /** Whether variants were made for photo [photo]. */
    fun has(context: Context, photo: Long): Boolean = prefs(context).contains(photo.toString())

    fun put(context: Context, photo: Long, variants: Variants) {
        val p = prefs(context).edit()
        if (variants.names.size <= 1 && variants.main == null && variants.current == Variants.FIRST) p.remove(photo.toString())
        else p.putString(photo.toString(), variants.encode())
        p.apply()
    }

    fun clear(context: Context) = prefs(context).edit().clear().apply()
}
