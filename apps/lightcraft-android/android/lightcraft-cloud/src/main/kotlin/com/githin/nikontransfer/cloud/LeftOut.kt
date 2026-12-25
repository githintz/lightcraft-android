package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Files read in place ([PlacementRules.sources]) that were deleted from the library but stay on
 * the drive (the manifest entry `meta.leftout`): the next reading of their folder passes them over
 * instead of taking them in again. By a short hash of where each file is, with its size: another
 * file put there later is a new one. Copies merge item by item, the later change winning.
 */
class LeftOut {
    private data class Item(val size: Long, val at: Long, val out: Boolean)

    private val items = java.util.TreeMap<String, Item>()

    /** Whether the file at [ref] on [account], [size] bytes, was deleted from the library only. */
    @Synchronized
    fun has(account: String, ref: String, size: Long): Boolean = items[key(account, ref)]?.let { it.out && it.size == size } == true

    /** Whether the folder [path] on [account] went with its files: not made again while nothing new is in it. */
    @Synchronized
    fun hasFolder(account: String, path: List<String>): Boolean = items[folderKey(account, path)]?.out == true

    @Synchronized
    fun add(account: String, ref: String, size: Long, now: Long) {
        items[key(account, ref)] = Item(size, now, true)
    }

    @Synchronized
    fun addFolder(account: String, path: List<String>, now: Long) {
        val k = folderKey(account, path)
        if (items[k]?.out != true) items[k] = Item(FOLDER, now, true)
    }

    /** Files left out now. */
    @get:Synchronized
    val count: Int get() = items.values.count { it.out && it.size != FOLDER }

    /** Forget them all: the next reading takes them in again. Whether there were any. */
    @Synchronized
    fun clear(now: Long): Boolean {
        val out = items.entries.filter { it.value.out }
        for (e in out) e.setValue(e.value.copy(at = maxOf(now, e.value.at + 1), out = false))
        return out.isNotEmpty()
    }

    /** Fold in another copy; whether anything changed. */
    fun merge(other: LeftOut): Boolean {
        val theirs = synchronized(other) { other.items.toMap() }
        return synchronized(this) {
            var changed = false
            for ((k, o) in theirs) {
                val mine = items[k]
                if (mine != null && (mine.at > o.at || (mine.at == o.at && (mine == o || !mine.out)))) continue
                items[k] = o
                changed = true
            }
            changed
        }
    }

    @Synchronized
    fun toJson(): ByteArray = buildJsonObject {
        put("version", JsonPrimitive(VERSION))
        put("files", JsonObject(items.mapValues { (_, i) -> JsonArray(listOf(JsonPrimitive(i.size), JsonPrimitive(i.at), JsonPrimitive(i.out))) }))
    }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        const val ID = "meta.leftout"
        const val NAME = "files left out"
        const val VERSION = 1
        private const val FOLDER = -1L

        private fun key(account: String, ref: String) = hex(sha256("left out\u0000$account\u0000$ref".toByteArray(Charsets.UTF_8))).take(16)
        private fun folderKey(account: String, path: List<String>) = key(account, "/" + path.joinToString("/") + "/")

        fun fromJson(data: ByteArray): LeftOut {
            val files = runCatching { Json.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject["files"]!!.jsonObject }
                .getOrElse { throw CloudException.Corrupt("the list of files left out can't be read") }
            val out = LeftOut()
            for ((k, e) in files) runCatching {
                val a = e.jsonArray
                out.items[k] = Item(a[0].jsonPrimitive.longOrNull!!, a[1].jsonPrimitive.longOrNull!!, a[2].jsonPrimitive.booleanOrNull!!)
            }
            return out
        }
    }
}
