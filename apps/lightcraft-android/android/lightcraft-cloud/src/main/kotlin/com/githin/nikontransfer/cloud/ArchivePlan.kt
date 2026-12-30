package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.LocalDate

/*
 * A second copy of the archive (`docs/STORAGE.md` › A second copy of the archive): the files the
 * library reads in place are copied to a main account, a part each day, by the owner's server or
 * their phone ([ArchiveCopy]). What the owner chose is an [ArchivePlan], how it goes an
 * [ArchiveWork]; both are small records in the library (`lcarchive.*`), one per device.
 */

/** Who copies. */
enum class ArchiveBy(val tag: String) {
    SERVER("server"), PHONE("phone");

    companion object {
        fun of(s: String?) = entries.firstOrNull { it.tag == s }
    }
}

/** What the owner chose in Shutterkeep. The one changed last counts, whichever device wrote it. */
data class ArchivePlan(
    val on: Boolean = true,
    val by: ArchiveBy = ArchiveBy.SERVER,
    /** [ArchiveBy.PHONE]: the device id of the one that copies (another with Shutterkeep on it leaves it alone). */
    val phone: String? = null,
    /** What the archive's service lets one download a day, as the owner knows it; null: no limit. A tenth is left for looking at photos. */
    val perDay: Long? = null,
    /** Photos in trips before the others. */
    val tripsFirst: Boolean = false,
    val videos: Boolean = true,
    val paused: Boolean = false,
    /** When this was chosen (ms). */
    val at: Long = 0,
    /** Files that couldn't be copied before this moment are tried again now, not tomorrow. */
    val again: Long = 0,
    /** What a newer version put into it: kept. */
    val more: JsonObject = JsonObject(emptyMap()),
) {
    /** Whether the device [id], being a [kind], is the one to copy. */
    fun asks(kind: ArchiveBy, id: String): Boolean = on && by == kind && (kind == ArchiveBy.SERVER || phone == null || phone == id)

    /** What may be copied in a day. */
    val share: Long get() = perDay?.let { it - it / 10 } ?: Long.MAX_VALUE
}

enum class ArchiveState(val tag: String) {
    /** The owner's server is set up for it, and has nothing to do yet. */
    READY("ready"),
    COPYING("copying"),
    /** Today's part is done, or the service said it is enough for today: goes on at [ArchiveWork.until]. */
    TOMORROW("tomorrow"),
    PAUSED("paused"),
    /** Every file has its second copy, except the ones in [ArchiveWork.troubles]. */
    DONE("done"),
    /** No account has room for the rest. */
    FULL("full"),
    /** Something didn't work ([ArchiveWork.error]); it is tried again by itself. */
    STOPPED("stopped");

    companion object {
        fun of(s: String?) = entries.firstOrNull { it.tag == s }
    }
}

enum class ArchiveTroubleKind(val tag: String) {
    /** The service answered with an error. */
    UNREADABLE("unreadable"),
    /** The library lists it and the service doesn't have it. */
    GONE("gone"),
    /** It changed while it was copied, or didn't arrive as it was sent: the copy was thrown away. */
    CHANGED("changed"),
    /** No account takes a file that large. */
    TOO_LARGE("too large");

    companion object {
        fun of(s: String?) = entries.firstOrNull { it.tag == s }
    }
}

/** A file without its second copy: [days] is on how many days it was tried, [at] when last. */
data class ArchiveTrouble(val id: String, val kind: ArchiveTroubleKind, val days: Int, val at: Long)

/** How the copying goes, as the device doing it last said. */
data class ArchiveWork(
    val state: ArchiveState,
    /** When it said so. */
    val at: Long,
    /** [ArchiveState.TOMORROW]: when it goes on. */
    val until: Long = 0,
    /** The service's day ([ArchiveDay]) and what was downloaded in it. */
    val day: Long = 0,
    val today: Long = 0,
    /** Bytes a second while it copies. */
    val speed: Long = 0,
    /** The service stopped sending after so much in a day, noted at [foundAt]: kept to until the owner changes the plan. */
    val found: Long? = null,
    val foundAt: Long = 0,
    val error: String? = null,
    /** No room: how much of the archive is left without a copy. */
    val left: Long = 0,
    /** The newest [MOST_TROUBLES] of [troubleCount]. */
    val troubles: List<ArchiveTrouble> = emptyList(),
    val troubleCount: Int = troubles.size,
    /** The server's job for this, started as [MergeServer.start] is; null: a phone. */
    val job: String? = null,
    val device: String = "",
    val deviceName: String = "",
) {
    /**
     * The server said this and should have been heard of since: it goes on at [until], or it was
     * copying ([now], and what the plan asks for is still to be done). It is started four times a day.
     */
    fun overdue(now: Long): Boolean = when (state) {
        ArchiveState.TOMORROW -> now - maxOf(until, at) > STARTS_MS
        ArchiveState.COPYING, ArchiveState.STOPPED -> now - at > STARTS_MS
        else -> false
    }

    companion object {
        /** The server's starts are six hours apart; an hour more to read the library and say something. */
        const val STARTS_MS = 7L * 3600 * 1000
        const val MOST_TROUBLES = 500
    }
}

/**
 * The service's days, for counting what was downloaded in one. OpenDrive's begins at noon in
 * California (20:00 UTC in winter; an hour early in summer, which only waits longer); any other
 * is taken to begin at midnight UTC.
 */
class ArchiveDay(private val startsAt: Long) {
    fun of(ms: Long): Long = Math.floorDiv(ms - startsAt, DAY)
    fun endOf(ms: Long): Long = (of(ms) + 1) * DAY + startsAt

    companion object {
        const val DAY = 24L * 3600 * 1000
        val OPENDRIVE = ArchiveDay(20L * 3600 * 1000)
        val UTC = ArchiveDay(0)

        /** The days of the service [p] is on. */
        fun of(p: Provider?): ArchiveDay = if (p?.dailyAllowance == DownloadMeter.OPENDRIVE_DAILY) OPENDRIVE else UTC
    }
}

/** Both records together: the plan that counts and the word of whoever copies by it. */
class ArchiveStatus(
    val plan: ArchivePlan?,
    /** Of the device that copies by [plan]: the server, or the phone that said something last. */
    val work: ArchiveWork?,
    /** What the owner's server said last, whoever copies: it knows how to when this is there. */
    val server: ArchiveWork?,
)

/** The records as they are read: [entries] of the library's index, each fetched with [read] once per change. */
class ArchiveRecords(private val entries: () -> List<Entry>, private val read: (Entry) -> ByteArray) {
    private val kept = HashMap<String, Pair<ContentId, Any?>>()

    @Synchronized
    internal fun all(): List<Any> {
        val entries = entries()
        kept.keys.retainAll(entries.mapTo(HashSet()) { it.id })
        return entries.mapNotNull { e ->
            val content = e.content ?: return@mapNotNull null
            kept[e.id]?.takeIf { it.first == content }?.let { return@mapNotNull it.second }
            val r = runCatching { ArchiveBook.decode(read(e)) }.getOrElse { if (it is CloudException.NotFound) null else throw it }
            kept[e.id] = content to r
            r
        }
    }

    fun status(): ArchiveStatus {
        val all = all()
        val plan = all.filterIsInstance<ArchivePlan>().maxByOrNull { it.at }
        val works = all.filterIsInstance<ArchiveWork>()
        val server = works.filter { it.job != null }.maxByOrNull { it.at }
        return ArchiveStatus(plan, if (plan?.by == ArchiveBy.PHONE) works.filter { it.job == null && (plan.phone == null || it.device == plan.phone) }.maxByOrNull { it.at } else server, server)
    }

}

/** Reading and writing the records in the library open in [sync]. */
class ArchiveBook(private val sync: DriveSync, private val deviceName: String) {
    private val records = ArchiveRecords({ sync.archiveRecords() }) { sync.readArchiveRecord(it.id) }

    fun status(): ArchiveStatus = records.status()

    /** What this device last said. */
    fun own(): ArchiveWork? = records.all().filterIsInstance<ArchiveWork>().firstOrNull { it.device == sync.fleet.device }

    fun write(plan: ArchivePlan) = sync.writeArchiveRecord("plan", encode(plan))
    fun write(work: ArchiveWork) = sync.writeArchiveRecord("work", encode(work.copy(device = sync.fleet.device, deviceName = deviceName)))

    companion object {
        private const val FORMAT = "shutterkeep-archive"
        private const val VERSION = 1
        private val PLAN_KEYS = setOf("format", "version", "type", "on", "by", "phone", "perDay", "tripsFirst", "videos", "paused", "at", "again")

        fun encode(p: ArchivePlan): ByteArray = buildJsonObject {
            for ((k, v) in p.more) put(k, v)
            put("format", FORMAT); put("version", VERSION); put("type", "plan")
            put("on", p.on); put("by", p.by.tag)
            p.phone?.let { put("phone", it) }
            p.perDay?.let { put("perDay", it) }
            put("tripsFirst", p.tripsFirst); put("videos", p.videos); put("paused", p.paused); put("at", p.at)
            if (p.again > 0) put("again", p.again)
        }.toString().toByteArray()

        fun encode(w: ArchiveWork): ByteArray = buildJsonObject {
            put("format", FORMAT); put("version", VERSION); put("type", "work")
            put("state", w.state.tag); put("at", w.at)
            if (w.until > 0) put("until", w.until)
            put("day", w.day); put("today", w.today); put("speed", w.speed)
            w.found?.let { put("found", it); put("foundAt", w.foundAt) }
            w.error?.let { put("error", it) }
            if (w.left > 0) put("left", w.left)
            if (w.troubles.isNotEmpty()) put("troubles", buildJsonArray {
                for (t in w.troubles.sortedByDescending { it.at }.take(ArchiveWork.MOST_TROUBLES)) add(buildJsonObject { put("id", t.id); put("kind", t.kind.tag); put("days", t.days); put("at", t.at) })
            })
            put("troubleCount", w.troubleCount)
            w.job?.let { put("job", it) }
            put("device", w.device); put("deviceName", w.deviceName)
        }.toString().toByteArray()

        /** An [ArchivePlan] or an [ArchiveWork]; null for anything this version can't read. */
        fun decode(bytes: ByteArray): Any? = runCatching {
            val o = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            fun p(k: String) = o[k]?.let { runCatching { it.jsonPrimitive }.getOrNull() }
            fun long(k: String) = p(k)?.longOrNull
            if (p("format")?.contentOrNull != FORMAT || p("version")?.intOrNull != VERSION) return null
            when (p("type")?.contentOrNull) {
                "plan" -> ArchivePlan(
                    on = p("on")?.booleanOrNull ?: return null,
                    by = ArchiveBy.of(p("by")?.contentOrNull) ?: return null,
                    phone = p("phone")?.contentOrNull,
                    perDay = long("perDay")?.takeIf { it > 0 },
                    tripsFirst = p("tripsFirst")?.booleanOrNull ?: false,
                    videos = p("videos")?.booleanOrNull ?: true,
                    paused = p("paused")?.booleanOrNull ?: false,
                    at = long("at") ?: 0,
                    again = long("again") ?: 0,
                    more = JsonObject(o - PLAN_KEYS),
                )
                "work" -> ArchiveWork(
                    state = ArchiveState.of(p("state")?.contentOrNull) ?: return null,
                    at = long("at") ?: 0,
                    until = long("until") ?: 0,
                    day = long("day") ?: 0,
                    today = (long("today") ?: 0).coerceAtLeast(0),
                    speed = (p("speed")?.doubleOrNull ?: 0.0).toLong().coerceAtLeast(0),
                    found = long("found")?.takeIf { it > 0 },
                    foundAt = long("foundAt") ?: 0,
                    error = p("error")?.contentOrNull?.take(300),
                    left = long("left") ?: 0,
                    troubles = runCatching { o["troubles"] as? JsonArray }.getOrNull().orEmpty().take(ArchiveWork.MOST_TROUBLES).mapNotNull { t ->
                        runCatching {
                            val x = t.jsonObject
                            ArchiveTrouble(
                                x.getValue("id").jsonPrimitive.content, ArchiveTroubleKind.of(x["kind"]?.jsonPrimitive?.contentOrNull)!!,
                                x["days"]?.jsonPrimitive?.intOrNull ?: 1, x["at"]?.jsonPrimitive?.longOrNull ?: 0,
                            )
                        }.getOrNull()
                    },
                    troubleCount = p("troubleCount")?.intOrNull ?: 0,
                    // (it ends up in an address)
                    job = p("job")?.contentOrNull?.takeIf { JOB.matches(it) },
                    device = p("device")?.contentOrNull ?: "",
                    deviceName = p("deviceName")?.contentOrNull?.take(80) ?: "",
                )
                else -> null
            }
        }.getOrNull()

        private val JOB = Regex("[a-z][a-z0-9-]{0,62}")
    }
}

/** Which files belong to the archive, how far their second copies are, and the order they are copied in. */
class ArchiveFiles(private val fleet: Fleet) {
    private val manifest = fleet.manifest
    private val dayOfFolder = HashMap<String?, String>()

    /** Read in place, and not kept on purpose with that copy only (an astro session's stacked subs). */
    fun isArchive(e: Entry): Boolean = e.kind == EntryKind.FILE && !e.trashed && e.content != null && e.replicas.isNotEmpty() && fleet.inPlace(e) && !fleet.archived(e)

    /** It has a copy besides the one read in place. */
    fun isCopied(e: Entry): Boolean = e.replicas.keys.any { !fleet.inPlace(e, it) }

    /**
     * The day a file is of, as its folders say it (`2025-06-13`, or `2025` alone); empty when they
     * don't. The archive is kept by day, so this needs nothing read.
     */
    fun day(e: Entry): String = dayOfFolder.getOrPut(manifest.effectiveParent(e.id)) {
        val folders = manifest.path(e.id).dropLast(1).asReversed()
        folders.firstNotNullOfOrNull { TripGrowth.dayOfName(it)?.toString() ?: DAY.find(it)?.value?.takeIf { d -> runCatching { LocalDate.parse(d) }.isSuccess } }
            ?: folders.firstNotNullOfOrNull { f -> f.takeIf { YEAR.matches(it) } } ?: ""
    }

    fun year(e: Entry): String = day(e).take(4)

    fun isVideo(e: Entry): Boolean = MediaKind.of(e.name).let { it == MediaKind.VIDEO || it == MediaKind.RAW_VIDEO }

    /** The archive's files still without a second copy that [plan] asks for, in the order to copy them. [trips]: the folders (albums) that are in one. */
    fun waiting(plan: ArchivePlan, trips: Set<String> = emptySet()): List<Entry> {
        val first = if (plan.tripsFirst) trips else emptySet()
        return manifest.entries().filter { isArchive(it) && !isCopied(it) && (plan.videos || !isVideo(it)) }
            .map { e -> Triple(e, if (first.isEmpty() || manifest.effectiveParent(e.id) in first) 0 else 1, day(e)) }.toList()
            // (a RAW and its JPEG are named alike: they go together)
            .sortedWith(compareBy<Triple<Entry, Int, String>> { it.second }.thenByDescending { it.third }.thenBy { it.first.name })
            .map { it.first }
    }

    class Year(val year: String, val files: Int, val bytes: Long, val copied: Int, val copiedBytes: Long)

    /** How far it is, newest year first. */
    class Overview(val years: List<Year>) {
        val files = years.sumOf { it.files }
        val bytes = years.sumOf { it.bytes }
        val copied = years.sumOf { it.copied }
        val copiedBytes = years.sumOf { it.copiedBytes }
        val share: Double get() = if (bytes == 0L) 1.0 else copiedBytes.toDouble() / bytes
    }

    fun overview(): Overview = overviews().first

    /** Of everything, and of the photos alone. */
    fun overviews(): Pair<Overview, Overview> {
        class Sum { var files = 0; var bytes = 0L; var copied = 0; var copiedBytes = 0L }
        val all = HashMap<String, Sum>()
        val photos = HashMap<String, Sum>()
        for (e in manifest.entries()) {
            if (!isArchive(e)) continue
            val year = year(e)
            val copied = isCopied(e)
            for (years in if (isVideo(e)) listOf(all) else listOf(all, photos)) {
                val s = years.getOrPut(year) { Sum() }
                s.files++
                s.bytes += e.size
                if (copied) { s.copied++; s.copiedBytes += e.size }
            }
        }
        fun of(years: Map<String, Sum>) = Overview(years.map { (y, s) -> Year(y, s.files, s.bytes, s.copied, s.copiedBytes) }.sortedByDescending { it.year })
        return of(all) to of(photos)
    }

    private companion object {
        val DAY = Regex("(?:19|20)\\d\\d-\\d\\d-\\d\\d")
        val YEAR = Regex("(?:19|20)\\d\\d")
    }
}

/** When the copying is likely to be finished (ms from now) by the plan's daily part, else by its speed; null: nothing to go by. */
fun ArchivePlan.timeFor(bytes: Long, work: ArchiveWork?): Long? {
    val limit = minOf(share, work?.found?.takeIf { work.foundAt > at } ?: Long.MAX_VALUE)
    val byDay = if (limit == Long.MAX_VALUE) null else (bytes.toDouble() / limit * ArchiveDay.DAY).toLong()
    val bySpeed = work?.speed?.takeIf { it > 0 }?.let { (bytes.toDouble() / it * 1000).toLong() }
    return listOfNotNull(byDay, bySpeed).maxOrNull()
}
