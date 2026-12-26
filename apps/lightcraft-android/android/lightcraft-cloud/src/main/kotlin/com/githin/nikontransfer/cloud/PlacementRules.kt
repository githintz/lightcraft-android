package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** How new files are spread over the main accounts. */
enum class SplitMode(val json: String) {
    /** By room, speed and preference, as LightCraft. */
    AUTOMATIC("automatic"),
    /** Each main account takes its share of the library (90 % here, 10 % there). */
    SHARE("share"),
    /** The first account in the order until it is full (or its limit reached), then the next. */
    ORDER("order");

    companion object {
        fun of(s: String?) = entries.firstOrNull { it.json == s } ?: AUTOMATIC
    }
}

/** What an account is for. */
enum class AccountRole(val json: String) {
    /** Takes new files and is read first. */
    MAIN("main"),
    /** Never takes a file's first copy; the background backup gives it a copy of every file, and it is read only when no main account has the file. */
    BACKUP("backup");

    companion object {
        fun of(s: String?) = entries.firstOrNull { it.json == s } ?: MAIN
    }
}

/**
 * One account's rule. [share] is a fraction (0.9), [order] counts from 1, [maxFileSize] and
 * [dailyDownload] (the service's daily download allowance, [DownloadMeter]) in bytes.
 */
data class AccountRule(
    val role: AccountRole = AccountRole.MAIN,
    val share: Double? = null,
    val order: Int? = null,
    val maxFileSize: Long? = null,
    val dailyDownload: Long? = null,
    /** What a newer version put into it: kept. */
    val more: JsonObject = JsonObject(emptyMap()),
) {
    fun toJson(): JsonObject = buildJsonObject {
        for ((k, v) in more) put(k, v)
        put("role", JsonPrimitive(role.json))
        share?.let { put("share", JsonPrimitive(it)) }
        order?.let { put("order", JsonPrimitive(it)) }
        maxFileSize?.let { put("maxFileSize", JsonPrimitive(it)) }
        dailyDownload?.let { put("dailyDownload", JsonPrimitive(it)) }
    }

    companion object {
        fun fromJson(e: JsonElement): AccountRule {
            val o = runCatching { e.jsonObject }.getOrNull() ?: return AccountRule()
            fun p(k: String) = o[k]?.let { runCatching { it.jsonPrimitive }.getOrNull() }
            return AccountRule(
                role = AccountRole.of(p("role")?.content),
                share = p("share")?.doubleOrNull?.takeIf { it.isFinite() && it >= 0 }?.coerceAtMost(1.0),
                order = p("order")?.intOrNull?.takeIf { it > 0 },
                maxFileSize = p("maxFileSize")?.longOrNull?.takeIf { it > 0 },
                dailyDownload = p("dailyDownload")?.longOrNull?.takeIf { it > 0 },
                more = JsonObject(o - setOf("role", "share", "order", "maxFileSize", "dailyDownload")),
            )
        }
    }
}

/**
 * Shutterkeep's placement rules, the manifest entry `cloud.placement` (stored on every account
 * like `cloud.settings`, which LightCraft rewrites with only its own fields, so these live apart).
 * LightCraft and older apps ignore it and place files as before; apps with the shared library
 * follow it. Fields this version doesn't know are kept when it is written.
 */
data class PlacementRules(
    val mode: SplitMode = SplitMode.AUTOMATIC,
    val accounts: Map<String, AccountRule> = emptyMap(),
    /** Whether a drive folder with no setting of its own (or above it) keeps new files encrypted. */
    val encryptByDefault: Boolean = false,
    /** Drive folders set to encrypted (true) or plain (false); a folder inside one follows it unless set itself. */
    val encryptedFolders: Map<String, Boolean> = emptyMap(),
    /** Plain folders taken into the library where they are ([DriveSync.adoptPlain]), scanned again now and then. */
    val sources: List<PlainSource> = emptyList(),
    /**
     * Drive folders whose files read in place ([sources]) also get a backup copy on another
     * account ([DriveSync.backUp]); a folder inside one counts too. Other files read in place have
     * none: an archive isn't copied about unless asked.
     */
    val backupFolders: Set<String> = emptySet(),
    /**
     * Whether [archivedFolders] are archived: their files keep one copy only, the one on the
     * archive ([Fleet.archived]). On unless turned off.
     */
    val archiveSubs: Boolean = true,
    /**
     * Drive folders whose files keep one copy only: a file read in place keeps the copy where it
     * is, any other file its copy on a backup account; the rest are removed at the next rebalance
     * ([DriveSync.archive]). A folder inside one counts too. Shutterkeep sets them (an astro
     * session's subs once it is stacked).
     */
    val archivedFolders: Set<String> = emptySet(),
    private val unknown: Map<String, JsonElement> = emptyMap(),
) {
    fun withSource(source: PlainSource, keep: Boolean): PlacementRules =
        copy(sources = sources.filter { it != source } + if (keep) listOf(source) else emptyList())

    fun rule(id: String): AccountRule = accounts[id] ?: AccountRule()

    /** With [folders] added to (or, [keep] false, taken out of) [backupFolders]. */
    fun withBackupFolders(folders: Collection<String>, keep: Boolean): PlacementRules =
        copy(backupFolders = if (keep) backupFolders + folders else backupFolders - folders.toSet())

    /**
     * Whether files in the drive folder [folder] (null: the top) are kept encrypted: the nearest
     * setting of it or a folder above it ([parentOf]), else [encryptByDefault].
     */
    fun encrypts(folder: String?, parentOf: (String) -> String?): Boolean {
        var cur = folder
        var depth = 0
        while (cur != null && depth++ < Manifest.MAX_DEPTH) {
            encryptedFolders[cur]?.let { return it }
            cur = parentOf(cur)
        }
        return encryptByDefault
    }

    /** With the archived folders set to [folders] (and archiving on or off, [on]). */
    fun withArchive(on: Boolean = archiveSubs, folders: Set<String> = archivedFolders): PlacementRules =
        copy(archiveSubs = on, archivedFolders = folders)

    fun withEncryption(folder: String, encrypted: Boolean?): PlacementRules =
        copy(encryptedFolders = LinkedHashMap(encryptedFolders).apply { if (encrypted == null) remove(folder) else put(folder, encrypted) })

    fun withRule(id: String, rule: AccountRule?): PlacementRules =
        copy(accounts = LinkedHashMap(accounts).apply { if (rule == null) remove(id) else put(id, rule) })

    fun toJson(): ByteArray = JsonObject(LinkedHashMap(unknown).apply {
        put("version", JsonPrimitive(VERSION))
        put("mode", JsonPrimitive(mode.json))
        put("accounts", JsonObject(accounts.mapValues { it.value.toJson() }))
        put("encryption", buildJsonObject {
            put("default", JsonPrimitive(encryptByDefault))
            put("folders", JsonObject(encryptedFolders.mapValues { JsonPrimitive(it.value) }))
        })
        if (sources.isNotEmpty()) put("sources", kotlinx.serialization.json.JsonArray(sources.map { it.toJson() }))
        if (backupFolders.isNotEmpty()) put("backupFolders", kotlinx.serialization.json.JsonArray(backupFolders.sorted().map { JsonPrimitive(it) }))
        if (!archiveSubs || archivedFolders.isNotEmpty()) put("archive", buildJsonObject {
            put("on", JsonPrimitive(archiveSubs))
            put("folders", kotlinx.serialization.json.JsonArray(archivedFolders.sorted().map { JsonPrimitive(it) }))
        })
    }).toString().toByteArray(Charsets.UTF_8)

    companion object {
        const val ID = "cloud.placement"
        const val NAME = "placement rules"
        const val VERSION = 1

        fun fromJson(data: ByteArray): PlacementRules {
            val o = runCatching { Json.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject }
                .getOrElse { throw CloudException.Corrupt("the placement rules aren't JSON") }
            val accounts = runCatching { o["accounts"]?.jsonObject }.getOrNull().orEmpty().mapValues { AccountRule.fromJson(it.value) }
            val enc = runCatching { o["encryption"]?.jsonObject }.getOrNull()
            val folders = runCatching { enc?.get("folders")?.jsonObject }.getOrNull().orEmpty()
                .mapNotNull { (k, v) -> runCatching { v.jsonPrimitive.booleanOrNull }.getOrNull()?.let { k to it } }.toMap()
            return PlacementRules(
                mode = SplitMode.of(runCatching { o["mode"]?.jsonPrimitive?.content }.getOrNull()),
                accounts = accounts,
                encryptByDefault = runCatching { enc?.get("default")?.jsonPrimitive?.booleanOrNull }.getOrNull() ?: false,
                encryptedFolders = folders,
                sources = runCatching { o["sources"]?.jsonArray }.getOrNull().orEmpty().mapNotNull { PlainSource.fromJson(it) },
                backupFolders = runCatching { o["backupFolders"]?.jsonArray }.getOrNull().orEmpty()
                    .mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }.toSet(),
                archiveSubs = runCatching { o["archive"]?.jsonObject?.get("on")?.jsonPrimitive?.booleanOrNull }.getOrNull() ?: true,
                archivedFolders = runCatching { o["archive"]?.jsonObject?.get("folders")?.jsonArray }.getOrNull().orEmpty()
                    .mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }.toSet(),
                unknown = o.filterKeys { it !in setOf("version", "mode", "accounts", "encryption", "sources", "backupFolders", "archive") },
            )
        }
    }
}

/** A plain folder taken into the library where it is: account [account], folder [path] from its top. */
data class PlainSource(val account: String, val path: List<String>) {
    val label: String get() = path.joinToString("/")

    fun toJson(): JsonObject = buildJsonObject {
        put("account", JsonPrimitive(account))
        put("path", JsonPrimitive(label))
    }

    companion object {
        fun fromJson(e: JsonElement): PlainSource? = runCatching {
            val o = e.jsonObject
            val path = o["path"]!!.jsonPrimitive.content.split('/').filter { it.isNotEmpty() }
            PlainPath.check(path)
            PlainSource(o["account"]!!.jsonPrimitive.content, path).takeIf { path.isNotEmpty() }
        }.getOrNull()
    }
}
