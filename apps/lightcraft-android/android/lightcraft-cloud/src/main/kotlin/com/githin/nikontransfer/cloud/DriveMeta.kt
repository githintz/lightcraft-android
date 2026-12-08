package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** What the manifest doesn't record about a drive item (times in ms since 1970). */
data class ItemMeta(val added: Long = 0, val modified: Long = 0, val starred: Boolean = false, val trashedAt: Long? = null)

/**
 * Dates and stars of drive items: LightCraft's `drive.json`, also stored on every account as the
 * manifest entry `meta.drive`. Copies merge item by item, the later `modified` winning.
 */
class DriveMeta(val items: MutableMap<String, ItemMeta> = sortedMapOf()) {
    fun merge(other: DriveMeta) {
        for ((id, m) in other.items) {
            val mine = items[id]
            if (mine != null && mine.modified >= m.modified && (mine.trashedAt ?: 0) >= (m.trashedAt ?: 0)) continue
            items[id] = m
        }
    }

    /**
     * Take in [other] as the newer copy of this device's own edits (the phone's writer for its
     * view): its item wins unless ours has a strictly later `modified`. Unlike [merge], a star or a
     * restore, which leave `modified` as it was, isn't lost to the copy made before it.
     */
    fun adopt(other: DriveMeta) {
        for ((id, m) in other.items) {
            val mine = items[id]
            if (mine != null && mine.modified > m.modified) continue
            items[id] = m
        }
    }

    fun toJson(): ByteArray = buildJsonObject {
        put("items", JsonObject(items.toSortedMap().mapValues { (_, m) ->
            buildJsonObject {
                put("added", JsonPrimitive(m.added))
                put("modified", JsonPrimitive(m.modified))
                put("starred", JsonPrimitive(m.starred))
                put("trashedAt", m.trashedAt?.let(::JsonPrimitive) ?: JsonNull)
            }
        }))
    }.toString().toByteArray(Charsets.UTF_8)

    companion object {
        const val ID = "meta.drive"
        const val FILE = "drive.json"

        fun fromJson(data: ByteArray): DriveMeta {
            val root = Json.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject
            val out = DriveMeta()
            for ((id, e) in root["items"]?.jsonObject ?: JsonObject(emptyMap())) {
                val o = runCatching { e.jsonObject }.getOrNull() ?: continue
                out.items[id] = ItemMeta(
                    added = o["added"]?.jsonPrimitive?.longOrNull ?: 0,
                    modified = o["modified"]?.jsonPrimitive?.longOrNull ?: 0,
                    starred = o["starred"]?.jsonPrimitive?.booleanOrNull ?: false,
                    trashedAt = o["trashedAt"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.longOrNull,
                )
            }
            return out
        }
    }
}

/** LightCraft's `cloud.settings` entry, the part Shutterlink uses: each account's settings. */
object CloudSettingsEntry {
    const val ID = "cloud.settings"

    /** The name LightCraft gives it. */
    const val NAME = "cloud settings"

    fun accounts(data: ByteArray): Map<String, AccountSettings> = runCatching {
        val o = Json.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject
        o["accounts"]?.jsonObject?.mapValues { AccountSettings.fromJson(it.value) }.orEmpty()
    }.getOrDefault(emptyMap())

    /**
     * [data] (null: none yet) with the settings of the accounts in [changes] set, or taken out
     * for a null value. Everything else in it (LightCraft's copies, smart previews, client ids,
     * device) is kept as it is. Throws [CloudException.Corrupt] when [data] isn't the entry.
     */
    fun withAccounts(data: ByteArray?, changes: Map<String, AccountSettings?>): ByteArray {
        val o = if (data == null) JsonObject(emptyMap()) else runCatching { Json.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject }
            .getOrElse { throw CloudException.Corrupt("the cloud settings aren't JSON") }
        val accounts = LinkedHashMap(runCatching { o["accounts"]?.jsonObject }.getOrNull().orEmpty())
        for ((id, s) in changes) if (s == null) accounts.remove(id) else accounts[id] = s.toJson()
        return JsonObject(LinkedHashMap(o).apply { put("accounts", JsonObject(accounts)) }).toString().toByteArray(Charsets.UTF_8)
    }
}
