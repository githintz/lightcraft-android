package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln

/*
 * HDR sets and panoramas found in an album, merged after the user says yes (ROADMAP › Ecosystem
 * ideas 8; STORAGE.md › "Merge records").
 *
 * Shutterkeep finds the sets ([MergeFinder]) in albums where it is turned on ([MergeAlbum]) and
 * writes each as a merge record; LightCraft makes a small preview of each, and after the user's
 * "Merge" the full-size file. Every device writes its own record of a set
 * (`lcmerge.<key>.<device>`, [DriveSync.mergeRecordId]); [MergeState.of] combines them: the newest
 * decision (the user's) and the newest work (the merging app's) each win on their own.
 */

/** What a merge makes: an HDR photo from a bracket, or a panorama (of brackets when [MergeSet.bracket] ≥ 2). */
enum class MergeKind(val tag: String) {
    HDR("hdr"),
    PANORAMA("pano");

    companion object {
        fun of(tag: String?): MergeKind? = entries.firstOrNull { it.tag == tag }
    }
}

/** A photo's capture facts, as its EXIF gives them, for [MergeFinder]. */
data class MergeShot(
    val id: String,
    val name: String,
    /** Camera local time read as UTC (ms), whole seconds. */
    val taken: Long,
    /** Shutter time (s). */
    val exposure: Double?,
    val fNumber: Double?,
    val iso: Int?,
    val focalMm: Double?,
    val lens: String?,
    val camera: String? = null,
    /** The camera says that it was bracketing exposures; null: it says nothing about it. */
    val bracketed: Boolean? = null,
    /** Exposure compensation (EV), which holds a Nikon's bracketing step too. */
    val bias: Double? = null,
) {
    /** Light let in, in stops (higher: brighter picture of the same scene); null without a shutter time. */
    val ev: Double? get() {
        val s = exposure?.takeIf { it.isFinite() && it > 0 } ?: return null
        val n = fNumber?.takeIf { it.isFinite() && it > 0 } ?: 1.0
        val i = (iso?.takeIf { it > 0 } ?: 100).toDouble()
        return ln(s * i / (n * n)) / ln(2.0)
    }
}

/** A set found: its photos in capture order. */
data class FoundSet(val kind: MergeKind, val photos: List<String>, val bracket: Int = 0) {
    val key: String get() = MergeSet.keyOf(kind, photos)
}

/**
 * Finds bracket sets (photos each starting within about a second of the previous one's end that
 * [MergeFinder.isBracket]) and runs that may be panoramas (a few seconds apart at one focal length
 * and lens and much the same exposure). Repeating brackets at several positions are an HDR
 * panorama. Whether the camera swept across a scene is for the preview merge to say
 * ([PanoramaCheck]): a set that isn't one is never shown.
 */
object MergeFinder {
    /** The most photos in one bracket (the cameras' own limit). */
    const val MAX_BRACKET = 9
    /** The most photos stitched together (LightCraft refuses far more). */
    const val MAX_PANORAMA = 30
    /** The longest gap between two photos of a panorama (s). */
    const val PANORAMA_GAP_S = 6
    /** The fewest photos taken as a panorama: two shots of one scene are too common to ask about. */
    const val MIN_PANORAMA = 3

    /** Names of files a merge made (LightCraft's "-HDR", "-Pano", "-HDR-Pano"): never merged again. */
    fun isMergeResult(name: String): Boolean {
        // (a second one of the same photos: "DSC_1-HDR (1).dng")
        val stem = name.substringBeforeLast('.').lowercase().replace(Regex(" \\(\\d+\\)$"), "")
        return stem.endsWith("-hdr") || stem.endsWith("-pano") || stem.endsWith("-hdr-pano")
    }

    /**
     * The sets in [shots]. Photos of one scene at slightly different exposures are everywhere (a portrait session, light
     * that changes), so that only what [isBracket] is taken for an HDR set. [refused]: keys of HDR panoramas that turned
     * out to be none; their brackets are sets of their own.
     */
    fun find(shots: Collection<MergeShot>, hdr: Boolean = true, panoramas: Boolean = true, refused: Set<String> = emptySet()): List<FoundSet> {
        val out = ArrayList<FoundSet>()
        val all = shots.filter { !isMergeResult(it.name) }.distinctBy { it.id }.sortedWith(ORDER)
        for ((_, sorted) in all.groupBy { it.camera }) {
            val used = HashSet<String>()
            // shots each begun within about a second of the end of the one before
            val runs = ArrayList<MutableList<MergeShot>>()
            for (s in sorted) {
                if (s.ev == null) continue
                val r = runs.lastOrNull()
                val last = r?.last()
                if (last != null && (s.taken - last.taken) / 1000.0 <= ceil(last.exposure!!) + 1.0) r.add(s) else runs.add(mutableListOf(s))
            }
            for (r in runs) {
                val period = period(r.map { it.ev!! })
                if (panoramas && period in 2..MAX_BRACKET && r.size <= MAX_PANORAMA * period && r.chunked(period).all { isBracket(it) }) {
                    val set = FoundSet(MergeKind.PANORAMA, r.map { it.id }, bracket = period)
                    if (set.key !in refused) {
                        out += set
                        used += set.photos
                        continue
                    }
                }
                for (b in brackets(r)) {
                    used += b.map { it.id }
                    if (hdr) out += FoundSet(MergeKind.HDR, b.map { it.id })
                }
            }
            if (!panoramas) continue
            var run = ArrayList<MergeShot>()
            fun close() {
                if (run.size in MIN_PANORAMA..MAX_PANORAMA && !burst(run)) out += FoundSet(MergeKind.PANORAMA, run.map { it.id })
                run = ArrayList()
            }
            for (s in sorted) {
                if (s.id in used) continue
                val first = run.firstOrNull()
                val last = run.lastOrNull()
                val fits = first != null && last != null &&
                    (s.taken - last.taken) / 1000.0 <= PANORAMA_GAP_S &&
                    sameFocal(first.focalMm, s.focalMm) && (first.lens ?: "") == (s.lens ?: "") &&
                    (first.ev == null || s.ev == null || abs(first.ev!! - s.ev!!) <= 1.0)
                if (!fits) close()
                run.add(s)
            }
            close()
        }
        val place = all.withIndex().associate { it.value.id to it.index }
        return out.sortedBy { place[it.photos.first()] }
    }

    /** More than two shots a second: nobody turns the camera by a good part of the picture between them. */
    private fun burst(run: List<MergeShot>) = run.size > 2 * ((run.last().taken - run.first().taken) / 1000 + 1)

    /** The brackets in a run of shots: the longest first, then from the start; shots before, between and after them are left. */
    private fun brackets(run: List<MergeShot>): List<List<MergeShot>> {
        val free = BooleanArray(run.size) { true }
        val out = ArrayList<List<MergeShot>>()
        for (size in minOf(MAX_BRACKET, run.size) downTo 2) {
            var i = 0
            while (i + size <= run.size) {
                val some = run.subList(i, i + size)
                if ((i until i + size).all { free[it] } && isBracket(some)) {
                    out += some.toList()
                    for (k in i until i + size) free[k] = false
                    i += size
                } else i++
            }
        }
        return out.sortedBy { run.indexOf(it.first()) }
    }

    /**
     * Whether [shots] are one bracket the photographer took: different exposures that the camera says were bracketed, or
     * that lie apart by even steps of exposure compensation (a stop or more in all), or, when that isn't told, by even
     * steps of about a stop or more made with the shutter alone.
     */
    fun isBracket(shots: List<MergeShot>): Boolean {
        if (shots.size !in 2..MAX_BRACKET) return false
        val evs = shots.map { it.ev ?: return false }
        if (evs.max() - evs.min() < 0.5 || evs.sorted().zipWithNext { a, b -> b - a }.min() < 0.25) return false
        if (shots.any { it.bracketed == true }) return shots.all { it.bracketed == true }
        val bias = shots.mapNotNull { it.bias }.takeIf { it.size == shots.size }
        if (bias != null && bias.max() - bias.min() > 0.2) return bias.max() - bias.min() >= 0.99 && even(bias, least = 0.3)
        return shots.size >= 3 && even(evs, least = 0.9) && shots.map { it.fNumber to it.iso }.distinct().size == 1
    }

    private fun even(of: List<Double>, least: Double): Boolean {
        val steps = of.sorted().zipWithNext { a, b -> b - a }
        return steps.min() >= least && steps.max() - steps.min() <= 0.2
    }

    /** Darker and brighter in turn, as brackets go and light that changes by itself hardly does. */
    private fun zigzag(evs: List<Double>) = evs != evs.sorted() && evs != evs.sortedDescending()

    /** Shots one after another that could be one bracket: one alone, or several of different exposures. */
    data class Group(val shots: List<MergeShot>, /** Another photo of this camera was taken after them. */ val closed: Boolean) {
        /** The camera was bracketing: more shots may belong to it. */
        val bracketed: Boolean get() = shots.any { it.bracketed == true }

        /** Surely a bracket the photographer took, so that it may be merged without asking: [isBracket], and its order or what the camera wrote says so too. */
        val sure: Boolean get() = isBracket(shots) &&
            (shots.all { it.bracketed == true } || shots.mapNotNull { it.bias }.let { it.size == shots.size && it.max() - it.min() > 0.2 } || zigzag(shots.map { it.ev!! }))
    }

    /**
     * [shots] as the camera took them, in order, cut into [Group]s: at a pause, and where an exposure
     * comes again, which begins the next bracket (or is a burst at one exposure: groups of one). Shots
     * of several cameras are told apart.
     */
    fun groups(shots: Collection<MergeShot>): List<Group> {
        val out = ArrayList<Pair<MutableList<MergeShot>, Boolean>>()
        for ((_, own) in shots.filter { !isMergeResult(it.name) }.distinctBy { it.id }.groupBy { it.camera }) {
            val mine = ArrayList<MutableList<MergeShot>>()
            for (s in own.sortedWith(ORDER)) {
                val now = mine.lastOrNull()
                val last = now?.last()
                val fits = last?.exposure != null && last.ev != null && s.ev != null && now.size < MAX_BRACKET && (s.taken - last.taken) / 1000.0 <= ceil(last.exposure) + 1.0 &&
                    now.none { abs(it.ev!! - s.ev!!) < 0.2 }
                if (fits) now!!.add(s) else mine.add(mutableListOf(s))
            }
            mine.mapIndexedTo(out) { i, g -> g to (i < mine.size - 1) }
        }
        return out.map { (g, closed) -> Group(g, closed) }.sortedWith(compareBy(ORDER) { it.shots.first() })
    }

    /** The one of a bracket nearest the middle of its exposures. */
    fun middle(shots: List<MergeShot>): MergeShot? = shots.sortedBy { it.ev ?: 0.0 }.let { it.getOrNull((it.size - 1) / 2) }

    /** In the order they were taken. */
    val ORDER: Comparator<MergeShot> = compareBy<MergeShot>({ it.taken / 1000 }, { natural(it.name) }, { it.name })

    private fun sameFocal(a: Double?, b: Double?): Boolean =
        if (a == null || b == null) a == b else abs(a - b) <= 0.03 * maxOf(a, b)

    /** The bracket size of a repeating exposure sequence (as LightCraft's `detect_bracket`); 0 when none. */
    fun period(ev: List<Double>): Int {
        val n = ev.size
        for (b in 2..n / 2) {
            if (n % b != 0) continue
            if ((0 until n).all { k -> abs(ev[k] - ev[k % b]) < 0.2 } && (1 until b).any { k -> abs(ev[k] - ev[0]) > 0.5 }) return b
        }
        return 0
    }

    /** A sort key giving natural order of file names ("DSC_9.NEF" before "DSC_10.NEF"). */
    private fun natural(name: String): String = name.lowercase().replace(Regex("\\d+")) { it.value.padStart(12, '0') }
}

/**
 * Whether photos that stitch were taken as a panorama, as LightCraft's engine judges them with the preview
 * (`sweep` in its answer): photos of one background align too, whatever they show. For suggestions only.
 */
object PanoramaCheck {
    /** The rules of today. Raise it when they change: panoramas suggested by older ones and not answered are looked at again. */
    const val RULES = 1

    /** What the engine says of a preview: [rules] it went by (0: it doesn't know them), and why it is none. */
    data class Verdict(val rules: Int, val why: String?)

    fun of(info: JsonObject): Verdict {
        val sweep = info["sweep"] as? JsonObject ?: return Verdict(0, null)
        return Verdict(RULES, when ((sweep["fault"] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
            null -> null
            "tooFew" -> "Too few of the photos fit together"
            "notWider" -> "The photos don't overlap into a wider picture"
            "nothingNew" -> "The photos show the same scene again"
            "notSteady" -> "The camera didn't sweep across the scene"
            "moved" -> "Something large moved between the photos"
            else -> "The photos don't fit together as a panorama"
        })
    }
}

/** Whether, and how, sets are looked for in an album (or, for [DEFAULTS], in albums made from [since] on). */
data class MergeAlbum(
    val album: String,
    val hdr: Boolean,
    val panoramas: Boolean,
    /** Full-size merges: only while charging (else at any time). */
    val whileCharging: Boolean = true,
    /** [DEFAULTS] only: albums whose first photo was taken on or after this (ms) are covered. */
    val since: Long = 0,
    val modified: Long,
    val device: String,
) {
    val on: Boolean get() = hdr || panoramas

    companion object {
        /** The album key of the settings for new albums. */
        const val DEFAULTS = "*new*"
    }
}

/** One device's record of a set, or of an album's settings. */
data class MergeRecord(
    val key: String,
    val device: String,
    val deviceName: String,
    val album: MergeAlbum? = null,
    val set: MergeSet? = null,
    /** The owner's own server, or their switch for it (apps before 2026-12-25 skip this type). */
    val server: MergeServer? = null,
) {
    fun encode(): ByteArray = buildJsonObject {
        put("format", FORMAT)
        put("version", VERSION)
        put("key", key)
        put("device", device)
        put("deviceName", deviceName)
        album?.let { a ->
            put("type", "album")
            put("album", a.album)
            put("hdr", a.hdr)
            put("panoramas", a.panoramas)
            put("whileCharging", a.whileCharging)
            if (a.since > 0) put("since", a.since)
            put("modified", a.modified)
        }
        server?.let { s ->
            put("type", "server")
            s.start?.let { g ->
                put("project", g.project)
                put("region", g.region)
                put("job", g.job)
                put("account", g.account)
                put("startKey", Base64.getEncoder().encodeToString(g.key))
                put("setAt", s.setAt)
                if (s.seenAt > 0) put("seenAt", s.seenAt)
                s.awake?.let { put("awake", it) }
                if (s.sets) put("sets", true)
                if (s.hand) put("hand", true)
                if (s.rules > 0) put("rules", s.rules)
            }
            if (s.useAt > 0) {
                put("use", s.use)
                put("useAt", s.useAt)
            }
        }
        set?.let { s ->
            put("type", "set")
            put("kind", s.kind.tag)
            put("album", s.album)
            put("photos", buildJsonArray { s.photos.forEach { add(JsonPrimitive(it)) } })
            if (s.bracket >= 2) put("bracket", s.bracket)
            put("foundAt", s.foundAt)
            s.decision?.let { put("decision", it.tag) }
            if (s.decisionAt > 0) put("decisionAt", s.decisionAt)
            if (s.leaveOut.isNotEmpty()) put("leaveOut", buildJsonArray { s.leaveOut.forEach { add(JsonPrimitive(it)) } })
            s.shape?.let { put("shape", it) }
            if (s.again) put("again", true)
            s.movement?.let { put("deghost", it) }
            s.edges?.let { put("edges", it) }
            if (s.replaces.isNotEmpty()) put("replaces", buildJsonArray { s.replaces.forEach { add(JsonPrimitive(it)) } })
            if (s.onPhone) put("onPhone", true)
            s.auto?.let { put("auto", buildJsonObject { put("deghost", it.deghost); if (it.server) put("server", true) }) }
            s.work?.let { put("work", it.tag) }
            if (s.workAt > 0) put("workAt", s.workAt)
            if (s.workUntil > 0 && s.work == MergeWork.MERGING) put("workUntil", s.workUntil)
            s.progress?.let { put("progress", it) }
            s.error?.let { put("error", it) }
            s.preview?.let { put("preview", Base64.getEncoder().encodeToString(it)) }
            if (s.previewOf.isNotEmpty()) put("previewOf", buildJsonArray { s.previewOf.forEach { add(JsonPrimitive(it)) } })
            s.note?.let { put("note", it) }
            if (s.checked > 0) put("checked", s.checked)
            s.result?.let { put("result", it) }
            s.picture?.let { put("picture", it) }
        }
    }.toString().encodeToByteArray()

    companion object {
        const val FORMAT = "shutterkeep-merge"
        const val VERSION = 1

        fun decode(bytes: ByteArray): MergeRecord? = runCatching {
            val o = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            if (o.text("format") != FORMAT || o["version"]?.jsonPrimitive?.intOrNull != VERSION) return null
            val key = o.text("key") ?: return null
            val device = o.text("device") ?: return null
            val name = o.text("deviceName") ?: "another device"
            when (o.text("type")) {
                "album" -> MergeRecord(
                    key, device, name,
                    album = MergeAlbum(
                        album = o.text("album") ?: return null,
                        hdr = o.bool("hdr") ?: false,
                        panoramas = o.bool("panoramas") ?: false,
                        whileCharging = o.bool("whileCharging") ?: true,
                        since = o.long("since") ?: 0,
                        modified = o.long("modified") ?: 0,
                        device = device,
                    ),
                )
                "set" -> MergeRecord(
                    key, device, name,
                    set = MergeSet(
                        kind = MergeKind.of(o.text("kind")) ?: return null,
                        album = o.text("album") ?: return null,
                        photos = o.texts("photos").takeIf { it.size >= 2 } ?: return null,
                        bracket = o["bracket"]?.jsonPrimitive?.intOrNull ?: 0,
                        foundAt = o.long("foundAt") ?: 0,
                        decision = MergeDecision.of(o.text("decision")),
                        decisionAt = o.long("decisionAt") ?: 0,
                        leaveOut = o.texts("leaveOut"),
                        shape = o.text("shape"),
                        again = (o["again"] as? JsonPrimitive)?.booleanOrNull ?: false,
                        movement = o.text("deghost")?.takeIf { it in AutoMerge.ALL },
                        edges = o.text("edges")?.takeIf { it in MergeSet.EDGES },
                        replaces = o.texts("replaces"),
                        onPhone = o.bool("onPhone") ?: false,
                        auto = (o["auto"] as? JsonObject)?.let { AutoMerge(it.text("deghost") ?: AutoMerge.LOW, it.bool("server") ?: false) },
                        work = MergeWork.of(o.text("work")),
                        workAt = o.long("workAt") ?: 0,
                        workUntil = o.long("workUntil") ?: 0,
                        progress = o["progress"]?.jsonPrimitive?.doubleOrNull,
                        error = o.text("error"),
                        preview = o.text("preview")?.let { runCatching { Base64.getMimeDecoder().decode(it) }.getOrNull() },
                        previewOf = o.texts("previewOf"),
                        note = o.text("note"),
                        checked = (o.long("checked") ?: 0).toInt(),
                        result = o.text("result"),
                        picture = o.text("picture"),
                        workDevice = device,
                        workDeviceName = name,
                    ),
                )
                "server" -> MergeRecord(
                    key, device, name,
                    server = MergeServer(
                        start = o.text("job")?.let { job ->
                            ServerStart(o.text("project") ?: return null, o.text("region") ?: return null, job, o.text("account") ?: return null, Base64.getDecoder().decode(o.text("startKey") ?: return null))
                        },
                        setAt = o.long("setAt") ?: 0,
                        seenAt = o.long("seenAt") ?: 0,
                        awake = o.long("awake"),
                        sets = o.bool("sets") ?: false,
                        hand = o.bool("hand") ?: false,
                        rules = (o.long("rules") ?: 0).toInt(),
                        use = o.bool("use") ?: true,
                        useAt = o.long("useAt") ?: 0,
                        device = device,
                    ),
                )
                else -> null
            }
        }.getOrNull()

        private fun JsonObject.text(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
        private fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.longOrNull
        private fun JsonObject.texts(k: String): List<String> =
            (this[k] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
    }
}

/** What the user said about a set. */
enum class MergeDecision(val tag: String) {
    MERGE("merge"),
    SKIP("skip");

    companion object {
        fun of(tag: String?): MergeDecision? = entries.firstOrNull { it.tag == tag }
    }
}

/** How far the merging app got with a set. */
enum class MergeWork(val tag: String) {
    /** Found; no preview yet. */
    FOUND("found"),
    /** A preview is ready to show. */
    PREVIEWED("previewed"),
    /** The photos don't merge (no overlap, not wider than one photo, unreadable): never shown. */
    NO_MATCH("nomatch"),
    /** The full-size merge is running ([MergeSet.progress]). */
    MERGING("merging"),
    /** Merged: [MergeSet.result] holds the merged file. */
    DONE("done"),
    /** The full-size merge failed ([MergeSet.error]); tapping Merge again tries again. */
    FAILED("failed");

    companion object {
        fun of(tag: String?): MergeWork? = entries.firstOrNull { it.tag == tag }
    }
}

/**
 * A bracket of a rolling client album ([ClientRolling.hdr]): merged without a question, so it doesn't wait for
 * the charger. Part of its decision: an answer of the user's takes its place.
 */
data class AutoMerge(
    /** How much of what moved between the shots is removed: [NONE], [LOW] or [HIGH]. */
    val deghost: String = LOW,
    /** Left to the owner's server first; false: made on a phone. */
    val server: Boolean = false,
) {
    companion object {
        const val NONE = "none"
        const val LOW = "low"
        const val HIGH = "high"
        val ALL = listOf(NONE, LOW, HIGH)
    }
}

/**
 * A set as one record holds it. Decision fields ([decision], [decisionAt], [leaveOut], [shape], [again], [auto],
 * [movement], [edges], [replaces], [onPhone]) are the user's ([decidedAs]); work fields ([work] … [picture]) are the merging app's.
 */
data class MergeSet(
    val kind: MergeKind,
    /** The album's folder entry. */
    val album: String,
    /** The photos found, in capture order. */
    val photos: List<String>,
    /** HDR panoramas: photos per bracket (0: none). */
    val bracket: Int = 0,
    val foundAt: Long = 0,
    val decision: MergeDecision? = null,
    val decisionAt: Long = 0,
    /** Photos the user left out. */
    val leaveOut: List<String> = emptyList(),
    /** Panoramas: "auto", "cylindrical" (Wide) or "perspective" (Flat). */
    val shape: String? = null,
    /** Merged already, and asked for once more at [decisionAt] (its files are in the trash). */
    val again: Boolean = false,
    /** Decided by a rolling client album; null: by the user, or not at all. */
    val auto: AutoMerge? = null,
    /** How much of what moved is removed, when the user chose it ([AutoMerge.ALL]). */
    val movement: String? = null,
    /** Panoramas: what becomes of the uneven edges, when the user chose it ([EDGES]). */
    val edges: String? = null,
    /** Files of merges this one takes the place of: they stay until its own are saved, then go to the trash ([HandMerges.finish]). */
    val replaces: List<String> = emptyList(),
    /** Asked for on a phone, to be made there now: not left to the owner's server, and not for the charger. */
    val onPhone: Boolean = false,
    val work: MergeWork? = null,
    val workAt: Long = 0,
    /** While [MergeWork.MERGING]: until when other devices leave this set to the one merging it ([freed]). */
    val workUntil: Long = 0,
    /** 0–1 while [MergeWork.MERGING]. */
    val progress: Double? = null,
    val error: String? = null,
    /** A JPEG (≤ 1024 px) of the merge, made from small copies of the photos. */
    val preview: ByteArray? = null,
    /** The photos the preview was made from (it is made again when the user leaves one out). */
    val previewOf: List<String> = emptyList(),
    /** What the merging app says about it ("about 160° wide", "−2 to +2 EV"). */
    val note: String? = null,
    /** The merged file (a DNG) once [MergeWork.DONE]. */
    val result: String? = null,
    /** A JPEG of the merged file, in the album's `Edited` folder (shown in its place). */
    val picture: String? = null,
    /** Which device's record the work fields came from. */
    val workDevice: String = "",
    val workDeviceName: String = "",
    /** The key of the set that has one of these photos already ([MergeState.of]); null: none. Never written. */
    val coveredBy: String? = null,
    /** Panoramas: by which rules ([PanoramaCheck.RULES]) the merging app found that it is one; 0: only that it stitches. */
    val checked: Int = 0,
) {
    /** The photos to merge: those found, less those left out. */
    val used: List<String> get() = photos.filter { it !in leaveOut }

    /** How much of what moved is removed from it, as LightCraft calls it. */
    val deghost: String get() = (movement ?: auto?.deghost)?.takeIf { it in AutoMerge.ALL } ?: AutoMerge.LOW

    /** Its choices are more than an app or server from before merging by hand knows. */
    val chosen: Boolean get() = movement != null && movement != AutoMerge.LOW || edges != null && edges != CROP

    /** This set with the decision of [o] (null: none). */
    fun decidedAs(o: MergeSet?): MergeSet = copy(
        decision = o?.decision, decisionAt = o?.decisionAt ?: 0, leaveOut = o?.leaveOut ?: emptyList(), shape = o?.shape, again = o?.again ?: false,
        auto = o?.auto, movement = o?.movement, edges = o?.edges, replaces = o?.replaces ?: emptyList(), onPhone = o?.onPhone ?: false,
    )

    /** No preview of [used] yet: none made, dropped since, or made of other photos; or a panorama nobody answered that older rules let through. */
    val needsPreview: Boolean get() = work == null || work == MergeWork.FOUND ||
        work == MergeWork.PREVIEWED && kind == MergeKind.PANORAMA && decisionAt == 0L && checked < PanoramaCheck.RULES ||
        work == MergeWork.PREVIEWED && (preview == null || previewOf.isNotEmpty() && previewOf != used)

    override fun equals(other: Any?): Boolean = other is MergeSet && kind == other.kind && album == other.album && photos == other.photos &&
        bracket == other.bracket && decision == other.decision && decisionAt == other.decisionAt && leaveOut == other.leaveOut &&
        shape == other.shape && again == other.again && auto == other.auto && movement == other.movement && edges == other.edges &&
        replaces == other.replaces && onPhone == other.onPhone && coveredBy == other.coveredBy && work == other.work && workAt == other.workAt && workUntil == other.workUntil && progress == other.progress && error == other.error &&
        (preview?.contentEquals(other.preview ?: ByteArray(0)) ?: (other.preview == null)) && previewOf == other.previewOf &&
        note == other.note && result == other.result && picture == other.picture && checked == other.checked

    override fun hashCode(): Int = arrayOf<Any?>(kind, album, photos, decision, decisionAt, work, workAt, result).contentHashCode()

    companion object {
        /** How the name of a computer running the worker begins in [workDeviceName]. */
        const val WORKER = "Shutterkeep worker"

        /** Cut to a clean rectangle; what is missing filled in; left as they are. */
        const val CROP = "crop"
        const val FILL = "fill"
        const val LEAVE = "leave"
        val EDGES = listOf(CROP, FILL, LEAVE)

        /** A set's key: its kind and photos. */
        fun keyOf(kind: MergeKind, photos: List<String>): String =
            "s" + hex(sha256((kind.tag + "\n" + photos.sorted().joinToString("\n")).toByteArray(Charsets.UTF_8))).take(16)

        /** An album's settings key. */
        fun albumKey(album: String): String =
            if (album == MergeAlbum.DEFAULTS) "defaults" else "a" + hex(sha256(album.toByteArray(Charsets.UTF_8))).take(16)
    }
}

/** Every device's records combined: each set as it stands, and each album's settings. */
class MergeState(
    val sets: Map<String, MergeSet>,
    val albums: Map<String, MergeAlbum>,
    /** The owner's own server for merges, if one was set up. */
    val server: MergeServer? = null,
) {
    /** The settings that apply to [album] (its own, else the defaults for albums from [MergeAlbum.since]); null: off. */
    fun settingsFor(album: String, firstTaken: Long?): MergeAlbum? {
        albums[album]?.let { return it.takeIf { a -> a.on } }
        val d = albums[MergeAlbum.DEFAULTS]?.takeIf { it.on } ?: return null
        return d.takeIf { firstTaken != null && firstTaken >= d.since }
    }

    /** The sets of [album]. */
    fun setsOf(album: String): List<Pair<String, MergeSet>> = sets.filter { it.value.album == album }.toList()

    /** Sets to ask about: previewed, no decision yet. */
    fun asking(album: String): List<Pair<String, MergeSet>> =
        setsOf(album).filter { (_, s) -> s.decision == null && s.coveredBy == null && s.work == MergeWork.PREVIEWED && !s.needsPreview }

    companion object {
        val EMPTY = MergeState(emptyMap(), emptyMap())

        fun of(records: Collection<MergeRecord>): MergeState {
            val albums = HashMap<String, MergeAlbum>()
            for (r in records) {
                val a = r.album ?: continue
                val had = albums[a.album]
                if (had == null || a.modified > had.modified || (a.modified == had.modified && a.device > had.device)) albums[a.album] = a
            }
            val sets = HashMap<String, MergeSet>()
            for ((key, rs) in records.filter { it.set != null }.groupBy { it.key }) {
                val all = rs.map { it.set!! }
                val base = all.maxBy { it.foundAt }
                // (the user's own answer wins over a rolling album's of the same time)
                val decided = all.filter { it.decisionAt > 0 }.maxWithOrNull(compareBy<MergeSet>({ it.decisionAt }, { it.auto == null }, { it.workDevice }))
                // "found" is no work: a device that finds the set again never undoes a preview or a merge
                val worked = all.filter { it.workAt > 0 }
                    .maxWithOrNull(compareBy<MergeSet>({ it.work != null && it.work != MergeWork.FOUND }, { it.workAt }, { it.workDevice }))
                var s = base
                if (decided != null) s = s.decidedAs(decided)
                if (worked != null) s = s.copy(
                    work = worked.work, workAt = worked.workAt, workUntil = worked.workUntil, progress = worked.progress, error = worked.error, preview = worked.preview,
                    previewOf = worked.previewOf, note = worked.note, result = worked.result, picture = worked.picture, checked = worked.checked,
                    workDevice = worked.workDevice, workDeviceName = worked.workDeviceName,
                )
                // asked for once more since it was made: to be made, as if it hadn't been
                if (s.again && s.work == MergeWork.DONE && s.decisionAt > s.workAt) s = s.copy(work = MergeWork.PREVIEWED, progress = null, error = null, result = null, picture = null)
                sets[key] = s
            }
            cover(sets)
            // the server set up last, and the owner's newest switch
            val servers = records.mapNotNull { it.server }
            val switch = servers.maxByOrNull { it.useAt }
            val server = servers.filter { it.start != null }.maxByOrNull { it.setAt }?.copy(use = switch?.use ?: true, useAt = switch?.useAt ?: 0)
            return MergeState(sets, albums, server)
        }

        /**
         * One photo is in one HDR at most, and in one panorama at most: of sets that share photos the
         * one the user answered counts before one a rolling album decided, then the newest answer, then
         * the key. The others are covered ([MergeSet.coveredBy]): not asked about, not begun, and there
         * again when that one is undone.
         */
        private fun cover(sets: MutableMap<String, MergeSet>) {
            val has = HashMap<Pair<MergeKind, String>, String>()
            for ((key, s) in sets.filterValues { it.decision == MergeDecision.MERGE }.toList().sortedWith(compareBy({ it.second.auto != null }, { -it.second.decisionAt }, { it.first }))) {
                val by = s.used.firstNotNullOfOrNull { has[s.kind to it] }
                if (by != null) sets[key] = s.copy(coveredBy = by) else s.used.forEach { has[s.kind to it] = key }
            }
            if (has.isEmpty()) return
            for ((key, s) in sets.filterValues { it.decision == null }.toList()) {
                s.used.firstNotNullOfOrNull { has[s.kind to it] }?.let { sets[key] = s.copy(coveredBy = it) }
            }
        }
    }
}

/** How long a set is left to the device that began its full-size merge, when its record doesn't say. */
const val MERGE_LEASE_MS = 6L * 3600 * 1000

/**
 * The set as [device] may work on it at [now]: a full-size merge that another device began and
 * hasn't finished in its time ([MergeSet.workUntil]) waits to be made again, by whoever comes first.
 */
fun MergeSet.freed(device: String, now: Long): MergeSet {
    if (work != MergeWork.MERGING || workDevice == device) return this
    val until = if (workUntil > 0) workUntil else workAt + MERGE_LEASE_MS
    return if (now < until) this else copy(work = MergeWork.PREVIEWED, workUntil = 0, progress = null)
}

/** What the merging app should do next with a set; null: nothing. */
fun MergeSet.nextStep(settings: MergeAlbum?, charging: Boolean): MergeStep? = when {
    // its photos are another set's
    coveredBy != null -> null
    decision == MergeDecision.SKIP -> if (preview != null && work != MergeWork.DONE) MergeStep.FORGET_PREVIEW else null
    decision == MergeDecision.MERGE && work != MergeWork.DONE && work != MergeWork.MERGING &&
        (work != MergeWork.FAILED || decisionAt > workAt) -> if (settings?.whileCharging == false || charging) MergeStep.MERGE else null
    // a preview to make: found, the user left a photo out since, or it was dropped with a "Not this one" taken back
    decision == null && settings?.on == true && needsPreview -> MergeStep.PREVIEW
    else -> null
}

enum class MergeStep { PREVIEW, MERGE, FORGET_PREVIEW }

/**
 * Merge records read and written through a library session: the records already read are kept (by
 * content), so a refresh reads only the ones another device changed. [deviceName] names this phone
 * in its records ("Merged on Pixel 8"). With a folder [keep], what was read is kept there too
 * (encrypted with the library's key), so an app that was closed doesn't read every record again:
 * each holds a preview, and a library has hundreds of them.
 */
class MergeBook(internal val sync: DriveSync, private val deviceName: String, private val keep: File? = null) {
    private val kept = ConcurrentHashMap<String, Pair<ContentId, MergeRecord?>>()

    val device: String get() = sync.fleet.device

    /** Every device's merge records (a record that can't be read is left out until it changes). */
    @Synchronized
    fun records(): List<MergeRecord> {
        val entries = sync.mergeRecords()
        val ids = entries.mapTo(HashSet()) { it.id }
        (kept.keys - ids).forEach { kept.remove(it); file(it)?.delete() }
        // those that changed are read several at once: one by one, each takes the time of a request
        LocalManifest.parallel(entries.filter { it.content != null && kept[it.id]?.first != it.content }, READS) { read(it) }
        return entries.mapNotNull(::read)
    }

    private fun read(e: Entry): MergeRecord? {
        val content = e.content ?: return null
        val had = kept[e.id]
        if (had != null && had.first == content) return had.second
        val data = onPhone(e.id, content) ?: try {
            sync.readMergeRecord(e.id).also { keep(e.id, it) }
        } catch (x: CloudException.NotFound) {
            null
        }
        val r = data?.let(MergeRecord::decode)
        kept[e.id] = content to r
        return r
    }

    private fun file(id: String): File? = keep?.let { File(it, hex(sha256(id.toByteArray(Charsets.UTF_8))).take(32) + ".enc") }

    /** Record [id] as kept on the phone, when it still holds [content]. */
    private fun onPhone(id: String, content: ContentId): ByteArray? = file(id)?.takeIf { it.isFile }?.let { f ->
        runCatching { BlobCrypto.decrypt(sync.fleet.dataKey, f.readBytes(), DriveSync.EDIT_MAX.toLong()) }.getOrNull()?.takeIf { ContentId.of(it) == content }
    }

    private fun keep(id: String, data: ByteArray) {
        val f = file(id) ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeBytes(BlobCrypto.encrypt(sync.fleet.dataKey, data))
            if (!tmp.renameTo(f)) tmp.delete()
        }
    }

    fun state(): MergeState = MergeState.of(records())

    /** The owner's own server, if one was set up: read without the sets' records. */
    @Synchronized
    fun server(): MergeServer? = MergeState.of(sync.mergeRecords().filter { DriveSync.mergeKeyOf(it.id) == MergeServer.KEY }.mapNotNull(::read)).server

    /** This device's own record of [key]. */
    fun own(key: String): MergeRecord? = records().firstOrNull { it.key == key && it.device == device }

    /** This device's record of [key], for its work on it: the set as it stands with only this device's own decision in it (another's answer is never copied). Null: there is no such set. */
    fun working(key: String): MergeSet? = state().sets[key]?.decidedAs(own(key)?.set)

    /** Save [set] as this device's record of [key]. */
    fun writeSet(key: String, set: MergeSet) = write(MergeRecord(key, device, deviceName, set = set.copy(workDevice = device, workDeviceName = deviceName)))

    /** Save [album]'s settings as this device's record. */
    fun writeAlbum(album: MergeAlbum) = write(MergeRecord(MergeSet.albumKey(album.album), device, deviceName, album = album.copy(device = device)))

    /** Save [server] (the server's own record, or the owner's switch) as this device's record. */
    fun writeServer(server: MergeServer) = write(MergeRecord(MergeServer.KEY, device, deviceName, server = server.copy(device = device)))

    private fun write(r: MergeRecord) {
        val data = r.encode()
        val id = DriveSync.mergeRecordId(r.key, device)
        sync.writeMergeRecord(id, data)
        // (as it was written: not read back from the accounts)
        keep(id, data)
        kept[id] = ContentId.of(data) to MergeRecord.decode(data)
    }

    private companion object {
        /** Records read at once. */
        const val READS = 8
    }
}
