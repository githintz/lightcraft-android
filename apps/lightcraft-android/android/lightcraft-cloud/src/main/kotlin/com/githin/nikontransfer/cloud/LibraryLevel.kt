package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull

/**
 * Which versions of the apps may use a library. The apps update at different times, so a newer
 * one may store the library in a way an older one would damage: it then raises the level the
 * library requires, and the older app stops before it writes.
 *
 * A level is a number for what this library code (the shared `lightcraft-cloud`, so every app
 * built with it) understands: [SUPPORTED]. The vault records two in `requires`:
 * - `read`: the lowest level that can open the library at all. An app below it can't open it
 *   ([CloudException.NeedsUpdate]).
 * - `write`: the lowest level that may change it. An app below it can show the library but
 *   refuses every change ([DriveSync] and the manager's writes).
 *
 * No `requires` means level 1 for both: what these apps and LightCraft wrote before levels
 * existed. Only the manager (Shutterkeep) raises the levels, never lowers them; two copies of the
 * vault merge to the higher of each.
 *
 * Levels so far:
 * 1. LightCraft's format draft 0, with the vault's `removed` and `links`, link files `SKL1`
 *    version 1 and link codes `shutterkeep-link:1:`.
 * 2. The manifest in parts ([ManifestParts]): `manifest/index-*` and `manifest/part-*` in place
 *    of `manifest/snapshot-*`. An app at level 1 would read only the old snapshots.
 */
data class Requires(val read: Int = 1, val write: Int = 1) {
    init {
        require(read >= 1 && write >= 1) { "levels start at 1" }
    }

    /** No more than level 1 (nothing written in the vault). */
    val isBase: Boolean get() = read <= 1 && write <= 1

    /** Each level the higher of the two. */
    fun max(other: Requires) = Requires(maxOf(read, other.read), maxOf(write, other.write))

    fun toJson(): JsonObject = buildJsonObject {
        put("read", JsonPrimitive(read))
        put("write", JsonPrimitive(write))
    }

    companion object {
        /** A level this code can't read: from a newer version, so above any it knows. */
        const val UNKNOWN = Int.MAX_VALUE

        /** From the vault's `requires`; a missing level is 1, one that can't be read [UNKNOWN] ("needs an update"). */
        fun fromJson(e: JsonElement?): Requires {
            if (e == null || e is JsonNull) return Requires()
            val o = e as? JsonObject ?: return Requires(UNKNOWN, UNKNOWN)
            fun level(name: String): Int {
                val v = o[name]?.takeIf { it !is JsonNull } ?: return 1
                return (v as? JsonPrimitive)?.intOrNull?.coerceAtLeast(1) ?: UNKNOWN
            }
            return Requires(level("read"), level("write"))
        }
    }
}

object LibraryLevel {
    /** The level this library code understands. */
    const val SUPPORTED = 2

    /** The level at which the manifest is kept in parts ([ManifestParts]) rather than as snapshots. */
    const val PARTS = 2

    /** Records above which Shutterkeep moves a library to [PARTS] (a snapshot this size is a strain on a phone). */
    const val PARTS_ABOVE = 10_000

    /** Whether this code may open a library that [requires] this; [CloudException.NeedsUpdate] when not. */
    fun checkRead(requires: Requires) {
        if (requires.read > SUPPORTED) {
            throw CloudException.NeedsUpdate("This library was set up by a newer version of Shutterkeep. Update this app to open it.")
        }
    }

    fun canWrite(requires: Requires): Boolean = requires.write <= SUPPORTED

    /** Whether this code may change a library that [requires] this; [CloudException.NeedsUpdate] when not. */
    fun checkWrite(requires: Requires) {
        if (!canWrite(requires)) {
            throw CloudException.NeedsUpdate(
                "This library was changed by a newer version of Shutterkeep. This app can still show it; update it to add or change anything.",
            )
        }
    }
}
