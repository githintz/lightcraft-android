package com.githin.nikontransfer.cloud

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.mapSerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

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
            // (equal ones: the other's object, so two copies on one device hold it once)
            if (mine != null && mine != m && mine.modified >= m.modified && (mine.trashedAt ?: 0) >= (m.trashedAt ?: 0)) continue
            if (mine !== m) items[id] = m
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

    /** A copy that shares the items themselves (they never change). */
    fun copy(): DriveMeta = DriveMeta(java.util.TreeMap(items))

    /** Written straight to text: with tens of thousands of items a tree of JSON objects would take many times the room. */
    fun toJson(): ByteArray {
        val out = StringBuilder(64 + items.size * 130)
        out.append("{\"items\":{")
        var first = true
        for ((id, m) in if (items is java.util.TreeMap<String, ItemMeta>) items else items.toSortedMap()) {
            if (!first) out.append(',')
            first = false
            out.append(JsonPrimitive(id).toString()).append(":{\"added\":").append(m.added).append(",\"modified\":").append(m.modified)
                .append(",\"starred\":").append(m.starred).append(",\"trashedAt\":").append(m.trashedAt).append('}')
        }
        return out.append("}}").toString().toByteArray(Charsets.UTF_8)
    }

    /** Keep it in [dir], a device's own folder, encrypted with the library's [key]. */
    fun saveLocal(dir: File, key: Key) = saveLocal(dir, key, toJson())

    companion object {
        const val ID = "meta.drive"
        const val FILE = "drive.json"

        /** The device's own copy. (Until December 2026 it was [FILE] there, not encrypted.) */
        const val LOCAL_FILE = "drive-meta.enc"

        /** [json] (as [toJson] writes it) kept as the device's copy; one of the old kind goes. */
        fun saveLocal(dir: File, key: Key, json: ByteArray) {
            BlobCrypto.encryptTo(File(dir, LOCAL_FILE), key, json)
            File(dir, FILE).delete()
        }

        /** The device's own copy, of the new kind or the old one; null when there is none, or none that can be read. */
        fun loadLocal(dir: File, key: Key): DriveMeta? {
            File(dir, LOCAL_FILE).takeIf { it.isFile }?.let { f ->
                runCatching { fromJson(BlobCrypto.decrypt(key, f.readBytes(), MAX_LOCAL)) }.getOrNull()?.let { return it }
            }
            return File(dir, FILE).takeIf { it.isFile }?.let { f -> runCatching { fromJson(f.readBytes()) }.getOrNull() }
        }

        private const val MAX_LOCAL = 512L shl 20

        fun fromJson(data: ByteArray): DriveMeta = try {
            DriveMeta(ItemsReader.read(data))
        } catch (e: IllegalArgumentException) {
            // not quite as apps write it: item by item, leaving out what can't be read
            fromTree(data)
        }

        internal fun fromTree(data: ByteArray): DriveMeta {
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

/** Reads `drive.json` item by item, never holding a tree of the whole file. */
@OptIn(ExperimentalSerializationApi::class)
private object ItemsReader {
    private val json = Json { ignoreUnknownKeys = true }

    private object Item : DeserializationStrategy<ItemMeta> {
        override val descriptor = buildClassSerialDescriptor("ItemMeta") {
            element("added", Long.serializer().descriptor, isOptional = true)
            element("modified", Long.serializer().descriptor, isOptional = true)
            element("starred", Boolean.serializer().descriptor, isOptional = true)
            element("trashedAt", Long.serializer().nullable.descriptor, isOptional = true)
        }

        override fun deserialize(decoder: Decoder): ItemMeta = decoder.decodeStructure(descriptor) {
            var added = 0L
            var modified = 0L
            var starred = false
            var trashedAt: Long? = null
            while (true) {
                when (decodeElementIndex(descriptor)) {
                    0 -> added = decodeLongElement(descriptor, 0)
                    1 -> modified = decodeLongElement(descriptor, 1)
                    2 -> starred = decodeBooleanElement(descriptor, 2)
                    3 -> trashedAt = decodeNullableSerializableElement(descriptor, 3, Long.serializer().nullable)
                    else -> break
                }
            }
            ItemMeta(added, modified, starred, trashedAt)
        }
    }

    private class Items(val into: MutableMap<String, ItemMeta>) : DeserializationStrategy<Unit> {
        override val descriptor = mapSerialDescriptor(String.serializer().descriptor, Item.descriptor)
        override fun deserialize(decoder: Decoder) = decoder.decodeStructure(descriptor) {
            while (true) {
                val i = decodeElementIndex(descriptor)
                if (i == CompositeDecoder.DECODE_DONE) break
                val id = decodeStringElement(descriptor, i)
                into[id] = decodeSerializableElement(descriptor, decodeElementIndex(descriptor), Item)
            }
        }
    }

    private class Root(into: MutableMap<String, ItemMeta>) : DeserializationStrategy<Unit> {
        private val items = Items(into)
        override val descriptor = buildClassSerialDescriptor("DriveMeta") { element("items", items.descriptor, isOptional = true) }
        override fun deserialize(decoder: Decoder) = decoder.decodeStructure(descriptor) {
            while (decodeElementIndex(descriptor) == 0) decodeSerializableElement(descriptor, 0, items)
        }
    }

    fun read(data: ByteArray): MutableMap<String, ItemMeta> =
        java.util.TreeMap<String, ItemMeta>().also { json.decodeFromStream(Root(it), data.inputStream()) }
}
