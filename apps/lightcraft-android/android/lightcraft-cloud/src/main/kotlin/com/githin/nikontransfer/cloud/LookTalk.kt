package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * How Shutterkeep asks LightCraft on the same phone for its presets, how a picture looks with them,
 * and photos developed with one (`docs/STORAGE.md` › Looks). Every question and answer is sealed
 * with a key made from the library's: only apps of the same library understand each other, and
 * another app that takes either one's place learns nothing and can't put a picture of its own in.
 * Nothing of it goes over the network. How the bytes travel is the apps' business (Android's
 * content provider).
 */
object LookTalk {
    /** LightCraft's content provider: its package name and this. */
    const val AUTHORITY = ".looks"
    /** The one method it has; what is asked is inside the sealed question. */
    const val METHOD = "ask"
    const val QUESTION = "question"
    const val ANSWER = "answer"
    /** Beside a [Developed.READY] answer: the JPEG, to be read once. */
    const val FILE = "file"
    /** In place of an answer, in the clear: [NOT_LINKED] or [OTHER_LIBRARY]. */
    const val REFUSED = "refused"
    const val NOT_LINKED = "not linked"
    const val OTHER_LIBRARY = "other library"

    private const val ASK = "shutterkeep looks 1 ask"
    private const val TELL = "shutterkeep looks 1 tell"
    private const val NONCE = 12
    private val random = SecureRandom()

    private fun key(dataKey: Key): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(dataKey.bytes, "HmacSHA256"))
        doFinal("shutterkeep looks".encodeToByteArray())
    }

    private fun seal(key: ByteArray, aad: ByteArray, body: String): ByteArray {
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        return nonce + Gcm.seal(key, nonce, aad, body.encodeToByteArray())
    }

    private fun open(key: ByteArray, aad: ByteArray, sealed: ByteArray): String? =
        if (sealed.size < NONCE + Gcm.TAG_LEN) null else Gcm.open(key, sealed.copyOf(NONCE), aad, sealed, NONCE, sealed.size - NONCE)?.decodeToString()

    /** An answer belongs to its question: one kept from before doesn't pass for a new one. */
    private fun told(question: ByteArray) = TELL.encodeToByteArray() + question.copyOf(NONCE)

    fun ask(dataKey: Key, q: LookQuestion): ByteArray = seal(key(dataKey), ASK.encodeToByteArray(), q.toJson().toString())

    /** What [sealed] asks; null: it isn't from an app of this library, or asks what this version doesn't know. */
    fun hear(dataKey: Key, sealed: ByteArray): LookQuestion? = open(key(dataKey), ASK.encodeToByteArray(), sealed)?.let { t -> runCatching { LookQuestion.from(Json.parseToJsonElement(t).jsonObject) }.getOrNull() }

    fun tell(dataKey: Key, question: ByteArray, a: LookAnswer): ByteArray = seal(key(dataKey), told(question), a.toJson().toString())

    /** The answer to [question] in [sealed]; null: it isn't one. */
    fun read(dataKey: Key, question: ByteArray, sealed: ByteArray): LookAnswer? = open(key(dataKey), told(question), sealed)?.let { t -> runCatching { LookAnswer.from(Json.parseToJsonElement(t).jsonObject) }.getOrNull() }

    internal fun JsonObject.text(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    internal fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
    internal fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
    internal fun JsonObject.bool(k: String): Boolean = (this[k] as? JsonPrimitive)?.booleanOrNull ?: false
    internal fun JsonObject.list(k: String): List<JsonObject> = (this[k] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    internal fun JsonObject.bytes(k: String): ByteArray? = text(k)?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }
    internal fun base64(b: ByteArray): String = java.util.Base64.getEncoder().encodeToString(b)
}

/** A preset LightCraft has, without its settings. */
data class LookName(val id: String, val name: String, val group: String, val favorite: Boolean = false, /** One of LightCraft's own, not the user's. */ val own: Boolean = false)

/** A photo to develop: [photo] and [at] of its [ClientPhoto], from library file [entry], or from [other] (the JPEG of its pair) when LightCraft can't read that. */
data class LookJob(val photo: String, val at: Long, val print: String, val entry: String, val other: String? = null)

/** What a developed photo is stored as. */
enum class LookFile(val tag: String, val extension: String, val mime: String) {
    JPEG("jpeg", "jpg", "image/jpeg"),
    /** A JPEG with a gain map: brighter highlights on screens that can show them, an ordinary picture elsewhere. */
    HDR("hdr", "jpg", "image/jpeg"),
    /** 16 bits a colour. */
    TIFF("tiff", "tif", "image/tiff");

    companion object {
        fun of(tag: String?): LookFile? = entries.firstOrNull { it.tag == tag }
    }
}

/** How the photos known by a [ClientRolling.lookPrint] (or [ClientRolling.hdrPrint]) are developed. */
data class LookRecipe(
    val look: ClientLook,
    val edge: Int?,
    val quality: Int,
    val file: LookFile = LookFile.JPEG,
    /** On top of LightCraft's Auto settings, as a merged photo opens. */
    val auto: Boolean = false,
    /** It may say where the photo was taken; false: that is left out. (A plain [LookFile.JPEG] is cleaned by whoever asked.) */
    val location: Boolean = true,
) {
    /** As every LightCraft that takes photos to develop understands it. */
    internal val simple: Boolean get() = file == LookFile.JPEG && !auto && location
}

sealed interface LookQuestion {
    /** The presets there are. */
    data object Names : LookQuestion

    /** One preset with its settings. */
    data class Settings(val id: String) : LookQuestion

    /** How [picture] (a small JPEG, upright) looks with each of [ids], at most [edge] px, at [amount] percent. */
    class Try(val picture: ByteArray, val ids: List<String>, val edge: Int, val amount: Int = 100) : LookQuestion

    /** All photos to develop now, in this order, in place of those asked for before (none: stop). [mobile]: their files may be downloaded over mobile data. */
    data class Develop(val jobs: List<LookJob>, val recipes: Map<String, LookRecipe>, val mobile: Boolean = false) : LookQuestion

    /** The photo developed for [photo], [at], [print]. */
    data class Get(val photo: String, val at: Long, val print: String) : LookQuestion

    fun toJson(): JsonObject = buildJsonObject {
        when (val q = this@LookQuestion) {
            Names -> put("what", "names")
            is Settings -> { put("what", "settings"); put("id", q.id) }
            is Try -> {
                put("what", "try")
                put("picture", LookTalk.base64(q.picture))
                put("ids", buildJsonArray { q.ids.forEach { add(JsonPrimitive(it)) } })
                put("edge", q.edge)
                put("amount", q.amount)
            }
            is Develop -> {
                put("what", "develop")
                put("jobs", buildJsonArray {
                    for (j in q.jobs) add(buildJsonObject { put("photo", j.photo); put("at", j.at); put("print", j.print); put("entry", j.entry); j.other?.let { put("other", it) } })
                })
                // (the others apart: an older LightCraft would make something else of them, and so leaves them alone)
                for ((name, simple) in listOf("recipes" to true, "recipesMerged" to false)) put(name, buildJsonArray {
                    for ((print, r) in q.recipes) if (r.simple == simple) add(buildJsonObject {
                        put("print", print)
                        put("look", r.look.toJson())
                        r.edge?.let { put("edge", it) }
                        put("quality", r.quality)
                        if (!simple) {
                            put("file", r.file.tag)
                            put("auto", r.auto)
                            put("location", r.location)
                        }
                    })
                })
                if (q.mobile) put("mobile", true)
            }
            is Get -> { put("what", "get"); put("photo", q.photo); put("at", q.at); put("print", q.print) }
        }
    }

    companion object {
        fun from(o: JsonObject): LookQuestion? = with(LookTalk) {
            when (o.text("what")) {
                "names" -> Names
                "settings" -> Settings(o.text("id") ?: return null)
                "try" -> Try(o.bytes("picture") ?: return null, (o["ids"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }, (o.int("edge") ?: 256).coerceIn(16, 512), (o.int("amount") ?: 100).coerceIn(0, 200))
                "develop" -> Develop(
                    o.list("jobs").mapNotNull { j -> LookJob(j.text("photo") ?: return@mapNotNull null, j.long("at") ?: 0, j.text("print") ?: return@mapNotNull null, j.text("entry") ?: return@mapNotNull null, j.text("other")) },
                    (o.list("recipes") + o.list("recipesMerged")).mapNotNull { r ->
                        val look = (r["look"] as? JsonObject)?.let(ClientLook::from) ?: return@mapNotNull null
                        val file = r.text("file").let { t -> if (t == null) LookFile.JPEG else LookFile.of(t) ?: return@mapNotNull null }
                        (r.text("print") ?: return@mapNotNull null) to
                            LookRecipe(look, r.int("edge")?.takeIf { it > 0 }, (r.int("quality") ?: 92).coerceIn(1, 100), file, r.bool("auto"), (r["location"] as? JsonPrimitive)?.booleanOrNull ?: true)
                    }.toMap(),
                    o.bool("mobile"),
                )
                "get" -> Get(o.text("photo") ?: return null, o.long("at") ?: 0, o.text("print") ?: return null)
                else -> null
            }
        }
    }
}

sealed interface LookAnswer {
    /** [more]: the user has so many presets besides (only the first are listed). [can]: what this LightCraft knows besides developing with a preset ([MERGED]). */
    data class Names(val looks: List<LookName>, val more: Int = 0, val can: Set<String> = emptySet()) : LookAnswer
    data class Settings(val look: ClientLook) : LookAnswer
    class Tried(val pictures: Map<String, ByteArray>) : LookAnswer

    /** Taken on. [can]: as in [Names]. */
    data class Fine(val can: Set<String> = emptySet()) : LookAnswer

    /** Whether the photo is there. [sha]: of the JPEG handed over beside the answer (hex SHA-256), [size] its length. */
    data class Developed(val state: String, val size: Long = 0, val sha: String? = null, val error: String? = null) : LookAnswer {
        companion object {
            const val READY = "ready"
            const val WORKING = "working"
            const val FAILED = "failed"
            /** It isn't on LightCraft's list (it was cleared, or LightCraft installed anew): ask for it again. */
            const val UNKNOWN = "unknown"
        }
    }

    /** It didn't work: [why] for the user. */
    data class Sorry(val why: String) : LookAnswer

    fun toJson(): JsonObject = buildJsonObject {
        when (val a = this@LookAnswer) {
            is Names -> {
                put("is", "names")
                put("looks", buildJsonArray {
                    for (l in a.looks) add(buildJsonObject { put("id", l.id); put("name", l.name); put("group", l.group); if (l.favorite) put("favorite", true); if (l.own) put("own", true) })
                })
                if (a.more > 0) put("more", a.more)
                if (a.can.isNotEmpty()) put("can", buildJsonArray { a.can.forEach { add(JsonPrimitive(it)) } })
            }
            is Settings -> { put("is", "settings"); put("look", a.look.toJson()) }
            is Tried -> { put("is", "tried"); put("pictures", buildJsonArray { for ((id, b) in a.pictures) add(buildJsonObject { put("id", id); put("jpeg", LookTalk.base64(b)) }) }) }
            is Fine -> { put("is", "fine"); if (a.can.isNotEmpty()) put("can", buildJsonArray { a.can.forEach { add(JsonPrimitive(it)) } }) }
            is Developed -> { put("is", "developed"); put("state", a.state); if (a.size > 0) put("size", a.size); a.sha?.let { put("sha", it) }; a.error?.let { put("error", it) } }
            is Sorry -> { put("is", "sorry"); put("why", a.why) }
        }
    }

    companion object {
        /** Merges the brackets of rolling albums ([AutoMerge]), and develops merged photos as their recipes say. */
        const val MERGED = "merged"

        fun from(o: JsonObject): LookAnswer? = with(LookTalk) {
            fun can() = (o["can"] as? JsonArray).orEmpty().mapNotNullTo(HashSet()) { (it as? JsonPrimitive)?.content }
            when (o.text("is")) {
                "names" -> Names(o.list("looks").mapNotNull { l -> LookName(l.text("id") ?: return@mapNotNull null, l.text("name") ?: return@mapNotNull null, l.text("group").orEmpty(), l.bool("favorite"), l.bool("own")) }, o.int("more") ?: 0, can())
                "settings" -> Settings((o["look"] as? JsonObject)?.let(ClientLook::from) ?: return null)
                "tried" -> Tried(o.list("pictures").mapNotNull { p -> (p.text("id") ?: return@mapNotNull null) to (p.bytes("jpeg") ?: return@mapNotNull null) }.toMap())
                "fine" -> Fine(can())
                "developed" -> Developed(o.text("state") ?: return null, o.long("size") ?: 0, o.text("sha"), o.text("error"))
                "sorry" -> Sorry(o.text("why") ?: "It didn't work")
                else -> null
            }
        }
    }
}
