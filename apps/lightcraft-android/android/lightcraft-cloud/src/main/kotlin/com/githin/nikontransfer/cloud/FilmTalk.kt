package com.githin.nikontransfer.cloud

import com.githin.nikontransfer.cloud.LookTalk.bool
import com.githin.nikontransfer.cloud.LookTalk.int
import com.githin.nikontransfer.cloud.LookTalk.list
import com.githin.nikontransfer.cloud.LookTalk.long
import com.githin.nikontransfer.cloud.LookTalk.text
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * How Shutterkeep asks FilmCraft on the same phone for its looks, how a video looks with them, and
 * videos made with one for a client (`docs/STORAGE.md` › Videos for clients). Sealed as [LookTalk] is;
 * how the bytes travel, the names of its parts and what is said in the clear are the same.
 */
object FilmTalk {
    /** FilmCraft's content provider: its package name and this. */
    const val AUTHORITY = ".films"

    private val sealed = SealedTalk("films")

    fun ask(dataKey: Key, q: FilmQuestion): ByteArray = sealed.ask(dataKey, q.toJson())

    /** What [question] asks; null: it isn't from an app of this library, or asks what this version doesn't know. */
    fun hear(dataKey: Key, question: ByteArray): FilmQuestion? = sealed.hear(dataKey, question)?.let { o -> runCatching { FilmQuestion.from(o) }.getOrNull() }

    fun tell(dataKey: Key, question: ByteArray, a: FilmAnswer): ByteArray = sealed.tell(dataKey, question, a.toJson())

    fun read(dataKey: Key, question: ByteArray, answer: ByteArray): FilmAnswer? = sealed.read(dataKey, question, answer)?.let { o -> runCatching { FilmAnswer.from(o) }.getOrNull() }
}

/**
 * A look of FilmCraft's. The [id] of one the user added is made from its `.cube` file, which stays in
 * FilmCraft: the same file added on another phone is the same look, and a changed one another.
 */
data class FilmLook(val id: String, val name: String, /** In percent, 0 to 100. */ val strength: Int = 100) {
    internal fun toJson() = buildJsonObject {
        put("id", id)
        put("name", name)
        put("strength", strength)
    }

    companion object {
        /** The natural colours FilmCraft gives every video, and nothing more. */
        const val NATURAL = "natural"

        internal fun from(o: JsonObject): FilmLook? = FilmLook(o.text("id") ?: return null, o.text("name") ?: return null, (o.int("strength") ?: 100).coerceIn(0, 100))
    }
}

/** A look as FilmCraft lists it. */
data class FilmLookName(val id: String, val name: String, /** One the user added. */ val mine: Boolean = false, /** Made for N-Log. */ val forLog: Boolean = false)

/** A video of the library with all it takes to read it: FilmCraft may not have heard of it yet. */
data class FilmVideo(val entry: String, val name: String, val content: String, val size: Long, /** Accounts it is kept on, and under which key there. */ val copies: List<Pair<String, String>>) {
    internal fun toJson() = buildJsonObject {
        put("entry", entry)
        put("name", name)
        put("content", content)
        put("size", size)
        put("copies", buildJsonArray { for ((account, key) in copies) add(buildJsonArray { add(JsonPrimitive(account)); add(JsonPrimitive(key)) }) })
    }

    companion object {
        internal fun from(o: JsonObject): FilmVideo? = FilmVideo(
            o.text("entry") ?: return null, o.text("name") ?: return null, o.text("content") ?: return null, o.long("size")?.takeIf { it > 0 } ?: return null,
            (o["copies"] as? JsonArray).orEmpty().mapNotNull { c -> (c as? JsonArray)?.map { (it as? JsonPrimitive)?.content ?: "" }?.takeIf { it.size == 2 }?.let { it[0] to it[1] } }.ifEmpty { return null },
        )
    }
}

/** One version of a video to make: [film] and [at] of its [ClientFilm], from [file], which is its RAW video or ([raw] false) its ordinary file. */
data class FilmJob(val film: String, val at: Long, val print: String, val raw: Boolean, val file: FilmVideo, /** Only while the phone charges. */ val charging: Boolean = false)

/** How the videos known by a [ClientVideo.print] are made. */
data class FilmRecipe(val look: FilmLook, /** The short side at most. */ val size: Int, val best: Boolean, val sound: Boolean)

sealed interface FilmQuestion {
    /** The looks there are. */
    data object Names : FilmQuestion

    /** One picture of the video [file] with each of [looks], at most [edge] px. */
    data class Try(val file: FilmVideo, val looks: List<FilmLook>, val edge: Int, val mobile: Boolean = false) : FilmQuestion

    /** All videos to make now, in this order, in place of those asked for before (none: stop). [mobile]: they may be read over mobile data. */
    data class Make(val jobs: List<FilmJob>, val recipes: Map<String, FilmRecipe>, val mobile: Boolean = false) : FilmQuestion

    /** The video made for these parts of a [FilmJob]. */
    data class Get(val film: String, val at: Long, val print: String, val raw: Boolean) : FilmQuestion

    fun toJson(): JsonObject = buildJsonObject {
        when (val q = this@FilmQuestion) {
            Names -> put("what", "names")
            is Try -> {
                put("what", "try")
                put("file", q.file.toJson())
                put("looks", buildJsonArray { q.looks.forEach { add(it.toJson()) } })
                put("edge", q.edge)
                if (q.mobile) put("mobile", true)
            }
            is Make -> {
                put("what", "make")
                put("jobs", buildJsonArray {
                    for (j in q.jobs) add(buildJsonObject {
                        put("film", j.film); put("at", j.at); put("print", j.print); put("raw", j.raw); put("file", j.file.toJson())
                        if (j.charging) put("charging", true)
                    })
                })
                put("recipes", buildJsonArray {
                    for ((print, r) in q.recipes) add(buildJsonObject { put("print", print); put("look", r.look.toJson()); put("size", r.size); put("best", r.best); put("sound", r.sound) })
                })
                if (q.mobile) put("mobile", true)
            }
            is Get -> { put("what", "get"); put("film", q.film); put("at", q.at); put("print", q.print); put("raw", q.raw) }
        }
    }

    companion object {
        fun from(o: JsonObject): FilmQuestion? = when (o.text("what")) {
            "names" -> Names
            "try" -> Try((o["file"] as? JsonObject)?.let(FilmVideo::from) ?: return null, o.list("looks").mapNotNull(FilmLook::from), (o.int("edge") ?: 320).coerceIn(16, 1280), o.bool("mobile"))
            "make" -> Make(
                o.list("jobs").mapNotNull { j ->
                    FilmJob(
                        j.text("film") ?: return@mapNotNull null, j.long("at") ?: 0, j.text("print") ?: return@mapNotNull null, j.bool("raw"),
                        (j["file"] as? JsonObject)?.let(FilmVideo::from) ?: return@mapNotNull null, j.bool("charging"),
                    )
                },
                o.list("recipes").mapNotNull { r ->
                    (r.text("print") ?: return@mapNotNull null) to FilmRecipe((r["look"] as? JsonObject)?.let(FilmLook::from) ?: return@mapNotNull null, (r.int("size") ?: ClientVideo.HD).coerceIn(240, 4320), r.bool("best"), r.bool("sound"))
                }.toMap(),
                o.bool("mobile"),
            )
            "get" -> Get(o.text("film") ?: return null, o.long("at") ?: 0, o.text("print") ?: return null, o.bool("raw"))
            else -> null
        }
    }
}

sealed interface FilmAnswer {
    /** [raw]: this FilmCraft can read RAW videos; without, only the small copies beside them are used. [awake]: Android lets it finish long work with the screen off. */
    data class Names(val looks: List<FilmLookName>, val raw: Boolean, val awake: Boolean = false) : FilmAnswer

    /** The pictures, JPEGs in the order asked for; empty: that one couldn't be made. */
    class Tried(val pictures: List<ByteArray>) : FilmAnswer

    /** Taken on. */
    data object Fine : FilmAnswer

    /** How far a video is. [sha]: of the file handed over beside the answer (hex SHA-256), [size] its length. */
    data class Made(val state: String, val progress: Double = 0.0, /** What it waits for, for the user. */ val waiting: String? = null, val size: Long = 0, val sha: String? = null, val error: String? = null) : FilmAnswer {
        companion object {
            const val READY = "ready"
            const val WORKING = "working"
            /** On the list, not begun. */
            const val WAITING = "waiting"
            const val FAILED = "failed"
            /** This phone can't make it, another might: the look isn't here ([error]). */
            const val NOT_HERE = "not here"
            /** It isn't on FilmCraft's list: ask for it again. */
            const val UNKNOWN = "unknown"
        }
    }

    /** It didn't work: [why] for the user. */
    data class Sorry(val why: String) : FilmAnswer

    fun toJson(): JsonObject = buildJsonObject {
        when (val a = this@FilmAnswer) {
            is Names -> {
                put("is", "names")
                put("looks", buildJsonArray { for (l in a.looks) add(buildJsonObject { put("id", l.id); put("name", l.name); if (l.mine) put("mine", true); if (l.forLog) put("forLog", true) }) })
                if (a.raw) put("raw", true)
                if (a.awake) put("awake", true)
            }
            is Tried -> { put("is", "tried"); put("pictures", buildJsonArray { a.pictures.forEach { add(JsonPrimitive(LookTalk.base64(it))) } }) }
            Fine -> put("is", "fine")
            is Made -> {
                put("is", "made")
                put("state", a.state)
                if (a.progress > 0) put("progress", a.progress)
                a.waiting?.let { put("waiting", it) }
                if (a.size > 0) put("size", a.size)
                a.sha?.let { put("sha", it) }
                a.error?.let { put("error", it) }
            }
            is Sorry -> { put("is", "sorry"); put("why", a.why) }
        }
    }

    companion object {
        fun from(o: JsonObject): FilmAnswer? = when (o.text("is")) {
            "names" -> Names(o.list("looks").mapNotNull { l -> FilmLookName(l.text("id") ?: return@mapNotNull null, l.text("name") ?: return@mapNotNull null, l.bool("mine"), l.bool("forLog")) }, o.bool("raw"), o.bool("awake"))
            "tried" -> Tried((o["pictures"] as? JsonArray).orEmpty().map { p -> (p as? JsonPrimitive)?.let { runCatching { java.util.Base64.getDecoder().decode(it.content) }.getOrNull() } ?: ByteArray(0) })
            "fine" -> Fine
            "made" -> Made(o.text("state") ?: return null, (o["progress"] as? JsonPrimitive)?.doubleOrNull?.coerceIn(0.0, 1.0) ?: 0.0, o.text("waiting"), o.long("size") ?: 0, o.text("sha"), o.text("error"))
            "sorry" -> Sorry(o.text("why") ?: "It didn't work")
            else -> null
        }
    }
}
