package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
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

/** One account's rule. [share] is a fraction (0.9), [order] counts from 1, [maxFileSize] in bytes. */
data class AccountRule(
    val role: AccountRole = AccountRole.MAIN,
    val share: Double? = null,
    val order: Int? = null,
    val maxFileSize: Long? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("role", JsonPrimitive(role.json))
        share?.let { put("share", JsonPrimitive(it)) }
        order?.let { put("order", JsonPrimitive(it)) }
        maxFileSize?.let { put("maxFileSize", JsonPrimitive(it)) }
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
    private val unknown: Map<String, JsonElement> = emptyMap(),
) {
    fun rule(id: String): AccountRule = accounts[id] ?: AccountRule()

    fun withRule(id: String, rule: AccountRule?): PlacementRules =
        copy(accounts = LinkedHashMap(accounts).apply { if (rule == null) remove(id) else put(id, rule) })

    fun toJson(): ByteArray = JsonObject(LinkedHashMap(unknown).apply {
        put("version", JsonPrimitive(VERSION))
        put("mode", JsonPrimitive(mode.json))
        put("accounts", JsonObject(accounts.mapValues { it.value.toJson() }))
    }).toString().toByteArray(Charsets.UTF_8)

    companion object {
        const val ID = "cloud.placement"
        const val NAME = "placement rules"
        const val VERSION = 1

        fun fromJson(data: ByteArray): PlacementRules {
            val o = runCatching { Json.parseToJsonElement(data.toString(Charsets.UTF_8)).jsonObject }
                .getOrElse { throw CloudException.Corrupt("the placement rules aren't JSON") }
            val accounts = runCatching { o["accounts"]?.jsonObject }.getOrNull().orEmpty().mapValues { AccountRule.fromJson(it.value) }
            return PlacementRules(
                mode = SplitMode.of(runCatching { o["mode"]?.jsonPrimitive?.content }.getOrNull()),
                accounts = accounts,
                unknown = o.filterKeys { it !in setOf("version", "mode", "accounts") },
            )
        }
    }
}
