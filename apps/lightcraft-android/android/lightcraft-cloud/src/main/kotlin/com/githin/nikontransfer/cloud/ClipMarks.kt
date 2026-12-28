package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File

/**
 * What the user said of a video in FilmCraft: its best part, [from] to [to] (ms from its start;
 * both null: none, or taken away again), [at] when (ms), and whether it was [used] in a film.
 */
data class ClipMark(val from: Long? = null, val to: Long? = null, val at: Long = 0, val used: Boolean = false) {
    /** This and what another device says of the same video: the later word on the best part counts; used stays used. */
    operator fun plus(o: ClipMark): ClipMark {
        val last = if (compareValuesBy(this, o, { it.at }, { it.from ?: -1 }, { it.to ?: -1 }) >= 0) this else o
        return last.copy(used = used || o.used)
    }
}

/**
 * Best parts of videos, the same on every device (`docs/STORAGE.md` › Best parts of videos). Each
 * device keeps what was said on it in one record of its own.
 */
object ClipMarks {
    const val FORMAT = "filmcraft-clips"
    const val VERSION = 1

    /** As many as one device's record holds; the ones said last stay. */
    const val MOST = 10_000

    /** A video goes by its name and size: they stay when it is copied from the phone into the library, or moved there. */
    fun key(name: String, size: Long): String = "$name|$size"

    fun encode(marks: Map<String, ClipMark>): ByteArray = buildJsonObject {
        put("format", FORMAT)
        put("version", VERSION)
        val kept = if (marks.size <= MOST) marks.entries else marks.entries.sortedByDescending { it.value.at }.take(MOST)
        // (in one order, so that the same marks are the same record)
        put("clips", buildJsonObject {
            for ((k, m) in kept.sortedBy { it.key }) put(k, buildJsonObject {
                if (m.from != null && m.to != null) { put("from", m.from); put("to", m.to) }
                if (m.at > 0) put("at", m.at)
                if (m.used) put("used", true)
            })
        })
    }.toString().encodeToByteArray()

    /** A record as stored; null when it isn't one this version reads. */
    fun decode(bytes: ByteArray): Map<String, ClipMark>? = runCatching {
        val o = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        if ((o["format"] as? JsonPrimitive)?.contentOrNull != FORMAT || o["version"]?.jsonPrimitive?.intOrNull != VERSION) return null
        o["clips"]!!.jsonObject.entries.asSequence().take(MOST).mapNotNull { (k, v) ->
            val c = v as? JsonObject ?: return@mapNotNull null
            fun num(n: String) = (c[n] as? JsonPrimitive)?.longOrNull
            val from = num("from")
            val to = num("to")
            val part = from != null && to != null && from >= 0 && to > from
            k to ClipMark(from.takeIf { part }, to.takeIf { part }, num("at") ?: 0, (c["used"] as? JsonPrimitive)?.booleanOrNull == true)
        }.toMap()
    }.getOrNull()

    fun merge(all: Iterable<Map<String, ClipMark>>): Map<String, ClipMark> {
        val out = HashMap<String, ClipMark>()
        for (marks in all) for ((k, m) in marks) out[k] = out[k]?.plus(m) ?: m
        return out
    }

    /**
     * What every device says, this one too. Each record is downloaded once and kept in [dir]; one
     * that can't be had now is left out (its marks come with a later look).
     */
    fun read(sync: DriveSync, dir: File): Map<String, ClipMark> {
        dir.mkdirs()
        val keep = HashSet<String>()
        val all = sync.clipRecords().mapNotNull { e ->
            val name = e.content!!.hex
            keep += name
            val file = File(dir, name)
            val bytes = file.takeIf { it.isFile }?.readBytes() ?: try {
                sync.readClipRecord(e.id).also { b ->
                    val tmp = File(dir, "$name.tmp")
                    tmp.writeBytes(b)
                    tmp.renameTo(file)
                }
            } catch (_: CloudException) {
                return@mapNotNull null
            }
            decode(bytes)
        }
        dir.listFiles()?.forEach { if (it.name !in keep) it.delete() }
        return merge(all)
    }
}
