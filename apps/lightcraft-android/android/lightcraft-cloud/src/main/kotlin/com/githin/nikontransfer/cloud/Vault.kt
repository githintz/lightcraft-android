package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Argon2id costs: memory in KiB, passes, lanes. */
data class VaultParams(val mCost: Int, val tCost: Int, val lanes: Int) {
    fun check() {
        // (LightCraft allows 1 GB. A phone hasn't that: a vault made to ask for it would only end the app)
        if (mCost !in 8 * 1024..MAX_MEMORY_KIB || tCost !in 1..16 || lanes !in 1..8) {
            throw CloudException.Unsupported("vault key-derivation parameters $this")
        }
    }

    internal fun derive(passphrase: String, salt: ByteArray): ByteArray {
        check()
        val p = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(mCost)
            .withIterations(tCost)
            .withParallelism(lanes)
            .withSalt(salt)
            .build()
        val out = ByteArray(32)
        Argon2BytesGenerator().apply { init(p) }.generateBytes(passphrase.toByteArray(Charsets.UTF_8), out)
        return out
    }

    companion object {
        /** 256 MB: four times what the apps use. */
        const val MAX_MEMORY_KIB = 256 * 1024
        val DEFAULT = VaultParams(64 * 1024, 3, 1)
        val TEST = VaultParams(8 * 1024, 1, 1)
    }
}

/** One storage account as the vault keeps it: its id, kind (`gdrive`, `s3`…), label, and settings with credentials. */
data class AccountSecret(val id: String, val provider: String, val label: String, val config: JsonObject) {
    override fun toString(): String = "AccountSecret(id=$id, provider=$provider, label=$label, …)"

    fun toJson(): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(id))
        put("provider", JsonPrimitive(provider))
        put("label", JsonPrimitive(label))
        put("config", config)
    }
}

/**
 * `vault.enc`: the library's data key and its accounts, sealed with a key derived from the
 * user's passphrase (Argon2id), as LightCraft's `crates/cloud/src/vault.rs`:
 *
 * ```
 * "LCV1" | 1 | 1 | 0 0 | u32 LE m_cost | u32 LE t_cost | u32 LE lanes | salt (16) | nonce (12)
 * | AES-256-GCM(JSON, aad = the 48 bytes before it)
 * ```
 */
class Vault(
    val dataKey: Key,
    val accounts: List<AccountSecret>,
    /**
     * Ids of accounts the library's manager (Shutterkeep) removed, so a copy of the vault that
     * still lists one (an app that saved its older copy) doesn't bring it back in [mergedWith].
     * Kept in the sealed JSON as `removed`, which LightCraft's vault ignores (its `Sealed` takes
     * no notice of fields it doesn't know) and leaves out when it seals its own copy.
     */
    val removed: List<String> = emptyList(),
    /**
     * The apps and devices Shutterkeep linked to the library ([Links]): each one's key opens its
     * own link file, a copy of this vault without the links. Kept in the sealed JSON as `links`;
     * an unlinked one's id goes into [removed].
     */
    val links: List<LinkSecret> = emptyList(),
    /** Which versions of the apps may open and change the library ([LibraryLevel]); `requires` in the sealed JSON. */
    val requires: Requires = Requires(),
    /** What a newer version put into the sealed JSON that this one doesn't know: kept, and saved with the rest. */
    val more: JsonObject = JsonObject(emptyMap()),
    /**
     * How many times the library's manager changed the vault: of two copies, the one with the
     * higher number is the newer. `rev` in the sealed JSON, and in each link file; 0 in copies
     * made before it was counted, and in those of apps that don't know it (LightCraft's).
     */
    val rev: Long = 0,
) {
    override fun toString(): String = "Vault(accounts=$accounts, removed=$removed, links=${links.map { it.id }}, requires=$requires)"

    /** Whether this app's library code may change the library ([LibraryLevel.canWrite]). */
    val writable: Boolean get() = LibraryLevel.canWrite(requires)

    /** The same data key: the same library. */
    fun sameLibrary(other: Vault): Boolean = other.dataKey.toHex() == dataKey.toHex()

    /** Which library this is, for telling two apart: worked out from its key, and says nothing about it. */
    val libraryId: String
        get() = hex(
            javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(dataKey.bytes, "HmacSHA256")) }
                .doFinal("shutterkeep library id v1".toByteArray(Charsets.US_ASCII)).copyOf(8),
        )

    /** Whether [other] is a copy the manager made before this one (both say so; a copy without a number doesn't). */
    fun newerThan(other: Vault): Boolean = other.rev in 1 until rev

    /** The same accounts (and settings), removed ones, links, levels and number. */
    fun sameAs(other: Vault): Boolean =
        sameLibrary(other) && other.accounts == accounts && other.removed.toSet() == removed.toSet() && other.links.toSet() == links.toSet() &&
            other.requires == requires && other.more == more && other.rev == rev

    /**
     * A library opened with [other] needn't be opened again for this one: the same library, accounts
     * and levels. (Linked apps, and which accounts were removed before, make no difference to it.)
     */
    fun opensAs(other: Vault): Boolean = sameLibrary(other) && other.accounts == accounts && other.requires == requires

    /**
     * This vault (the manager's) with what [other], another copy of the same library's vault,
     * adds: its accounts that neither copy removed, and for the accounts both list, the other's
     * settings and credentials (an app that renewed a sign-in saves that copy). The labels and
     * the order stay this one's; the levels are the higher of the two. A copy this one is
     * [newerThan] adds no sign-ins: its own are the old ones. Throws
     * [CloudException.Denied] for another library's vault.
     */
    fun mergedWith(other: Vault): Vault {
        if (!sameLibrary(other)) throw CloudException.Denied("that vault belongs to another library")
        val gone = LinkedHashSet(removed).apply { addAll(other.removed) }
        val theirs = if (newerThan(other)) emptyMap() else other.accounts.associateBy { it.id }
        val kept = accounts.filter { it.id !in gone }.map { a -> theirs[a.id]?.let { t -> a.copy(provider = t.provider, config = t.config) } ?: a }
        val ids = kept.map { it.id }.toSet()
        val added = other.accounts.filter { it.id !in gone && it.id !in ids }
        val linked = links.map { it.id }.toSet()
        val allLinks = (links + other.links.filter { it.id !in linked }).filter { it.id !in gone }
        return Vault(dataKey, kept + added, gone.toList(), allLinks, requires.max(other.requires), JsonObject(other.more + more), maxOf(rev, other.rev))
    }

    /** With [secret] added (or, by id, replaced). */
    @StorageManagerApi
    fun withAccount(secret: AccountSecret): Vault {
        val i = accounts.indexOfFirst { it.id == secret.id }
        val list = if (i < 0) accounts + secret else accounts.toMutableList().also { it[i] = secret }
        return Vault(dataKey, list, removed - secret.id, links, requires, more, rev + 1)
    }

    /** Without the account [id], which is remembered as removed. */
    @StorageManagerApi
    fun withoutAccount(id: String): Vault = Vault(dataKey, accounts.filter { it.id != id }, if (id in removed) removed else removed + id, links, requires, more, rev + 1)

    /** With the linked app [link] added. */
    @StorageManagerApi
    fun withLink(link: LinkSecret): Vault = Vault(dataKey, accounts, removed - link.id, links.filter { it.id != link.id } + link, requires, more, rev + 1)

    /** Without the linked app [id], which is remembered as removed. */
    @StorageManagerApi
    fun withoutLink(id: String): Vault = Vault(dataKey, accounts, if (id in removed) removed else removed + id, links.filter { it.id != id }, requires, more, rev + 1)

    /**
     * Requiring at least [levels] of the apps (never lower than now): for a version of the
     * manager that stores the library in a way older apps would damage ([LibraryLevel]).
     */
    @StorageManagerApi
    fun requiring(levels: Requires): Vault = Vault(dataKey, accounts, removed, links, requires.max(levels), more, rev + 1)

    /** The vault as a linked app gets it: everything but the links (and [more], which may be as private). */
    fun withoutLinks(): Vault = Vault(dataKey, accounts, removed, emptyList(), requires, rev = rev)

    /** The sealed JSON: the format, data key, accounts, `removed`, and `links` unless [withLinks] is false. */
    internal fun body(withLinks: Boolean = true): JsonObject = buildJsonObject {
        if (withLinks) for ((k, v) in more) put(k, v)
        put("format", JsonPrimitive(FORMAT))
        put("data_key", JsonPrimitive(dataKey.toHex()))
        put("accounts", JsonArray(accounts.map { it.toJson() }))
        if (removed.isNotEmpty()) put("removed", JsonArray(removed.map(::JsonPrimitive)))
        if (withLinks && links.isNotEmpty()) put("links", JsonArray(links.map { it.toJson() }))
        if (!requires.isBase) put("requires", requires.toJson())
        if (rev > 0) put("rev", JsonPrimitive(rev))
    }

    fun seal(passphrase: String, params: VaultParams = VaultParams.DEFAULT, rng: Random = Random.SECURE): ByteArray {
        if (passphrase.isEmpty()) throw CloudException.Unsupported("an empty passphrase")
        val salt = ByteArray(16).also(rng::fill)
        val nonce = ByteArray(12).also(rng::fill)
        val kek = params.derive(passphrase, salt)
        val json = body().toString().toByteArray(Charsets.UTF_8)
        val head = ByteBuffer.allocate(HEAD_LEN).order(ByteOrder.LITTLE_ENDIAN)
        head.put(MAGIC).put(byteArrayOf(1, 1, 0, 0)).putInt(params.mCost).putInt(params.tCost).putInt(params.lanes).put(salt).put(nonce)
        val aad = head.array()
        val out = aad + Gcm.seal(kek, nonce, aad, json)
        if (out.size > MAX_VAULT) throw CloudException.TooLarge(out.size.toLong(), MAX_VAULT.toLong())
        return out
    }

    companion object {
        val MAGIC = "LCV1".toByteArray(Charsets.US_ASCII)
        private const val HEAD_LEN = 4 + 4 + 12 + 16 + 12
        const val MAX_VAULT = 1024 * 1024
        const val FORMAT = "lightcraft-vault"

        /** A damaged copy's number can't be so high that no later one is newer. */
        private const val MAX_REV = 1L shl 40
        private val KNOWN = setOf("format", "data_key", "accounts", "removed", "links", "requires", "rev")

        /** The vault's key-derivation costs, read before the (slow) derivation. */
        fun params(data: ByteArray): VaultParams {
            if (data.size < HEAD_LEN) throw CloudException.Corrupt("vault: too short")
            val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            return VaultParams(b.getInt(8), b.getInt(12), b.getInt(16))
        }

        fun open(data: ByteArray, passphrase: String): Vault {
            fun corrupt(why: String): Nothing = throw CloudException.Corrupt("vault: $why")
            if (data.size > MAX_VAULT) throw CloudException.TooLarge(data.size.toLong(), MAX_VAULT.toLong())
            if (data.size < HEAD_LEN) corrupt("too short")
            if (!data.copyOfRange(0, 4).contentEquals(MAGIC)) corrupt("not a LightCraft vault")
            if (!data.copyOfRange(4, 8).contentEquals(byteArrayOf(1, 1, 0, 0))) throw CloudException.Unsupported("vault version")
            val params = params(data)
            val head = data.copyOfRange(0, HEAD_LEN)
            val kek = params.derive(passphrase, data.copyOfRange(20, 36))
            val json = Gcm.open(kek, data.copyOfRange(36, 48), head, data, HEAD_LEN, data.size - HEAD_LEN)
                ?: throw CloudException.WrongPassphrase()
            return fromBody(json, "vault")
        }

        /** A vault from its sealed JSON ([body]); [what] names it in errors. */
        internal fun fromBody(json: ByteArray, what: String): Vault {
            fun corrupt(why: String): Nothing = throw CloudException.Corrupt("$what: $why")
            val sealed = runCatching { Json.parseToJsonElement(json.toString(Charsets.UTF_8)).jsonObject }.getOrElse { corrupt("not JSON") }
            if (sealed["format"]?.jsonPrimitive?.content != FORMAT) corrupt("unknown format")
            // before anything else is read: a newer library may hold what this code would misread
            val requires = Requires.fromJson(sealed["requires"])
            LibraryLevel.checkRead(requires)
            val key = sealed["data_key"]?.jsonPrimitive?.content?.let(::unhex)?.takeIf { it.size == 32 } ?: corrupt("data key")
            val accounts = runCatching {
                sealed["accounts"]!!.jsonArray.map { a ->
                    val o = a.jsonObject
                    AccountSecret(
                        id = o["id"]!!.jsonPrimitive.content,
                        provider = o["provider"]!!.jsonPrimitive.content,
                        label = o["label"]!!.jsonPrimitive.content,
                        config = o["config"]?.jsonObject ?: JsonObject(emptyMap()),
                    )
                }
            }.getOrElse { corrupt("accounts") }
            val removed = runCatching { sealed["removed"]?.jsonArray?.map { it.jsonPrimitive.content } }.getOrNull().orEmpty()
            val links = runCatching { sealed["links"]?.jsonArray?.map { LinkSecret.fromJson(it.jsonObject) } }.getOrElse { corrupt("links") }.orEmpty()
            return Vault(Key(key), accounts, removed, links, requires, JsonObject(sealed - KNOWN), (sealed["rev"] as? JsonPrimitive)?.longOrNull?.coerceIn(0, MAX_REV) ?: 0)
        }
    }
}
