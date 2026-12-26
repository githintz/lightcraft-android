package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.nio.ByteBuffer
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * An app or device linked to the library by its storage manager (Shutterkeep): [key] opens its
 * link file ([Links]). Kept in the vault's `links` (only the manager sees them).
 */
data class LinkSecret(val id: String, val label: String, val key: Key, val created: Long) {
    override fun toString(): String = "LinkSecret(id=$id, label=$label, …)"

    fun toJson(): JsonObject = buildJsonObject {
        put("id", JsonPrimitive(id))
        put("label", JsonPrimitive(label))
        put("key", JsonPrimitive(key.toHex()))
        put("created", JsonPrimitive(created))
    }

    companion object {
        fun fromJson(o: JsonObject): LinkSecret {
            val id = o["id"]!!.jsonPrimitive.content
            if (!Links.ID.matches(id)) throw CloudException.Corrupt("link id")
            val key = unhex(o["key"]!!.jsonPrimitive.content)?.takeIf { it.size == 32 } ?: throw CloudException.Corrupt("link key")
            return LinkSecret(id, o["label"]?.jsonPrimitive?.content ?: id, Key(key), o["created"]?.jsonPrimitive?.longOrNull ?: 0)
        }
    }
}

/**
 * Link files: how an app linked to the library opens it without the passphrase.
 *
 * For each link in the vault, Shutterkeep stores `links/<id>.enc` on every account: the vault
 * without its links ([Vault.withoutLinks]), the same JSON as `vault.enc`'s, sealed with a key made
 * from the link's key:
 *
 * ```
 * "SKL1" | 1 0 0 0 | nonce (12) | AES-256-GCM(file key, nonce, aad = the first 20 bytes ‖ link id, JSON)
 * file key = HMAC-SHA256(link key, "shutterkeep link file v1")
 * ```
 *
 * The link's key is one the device chose itself: it sent it to Shutterkeep when it answered the code
 * Shutterkeep showed ([LinkInvite]), and the file is only written once the user confirmed that
 * device. Shutterkeep writes every link file again whenever it writes the vault, and deletes an
 * unlinked one's file from every account; when one can't be reached, the others get a short
 * `links/<id>.end` meanwhile ([end]), so the app stops all the same. LightCraft leaves these files
 * alone (it only deletes blobs).
 */
object Links {
    const val PREFIX = "links/"
    val ID = Regex("lnk-[0-9a-f]{12}")
    private val MAGIC = "SKL1".toByteArray(Charsets.US_ASCII)
    private const val HEAD_LEN = 4 + 4 + 12
    private val INFO = "shutterkeep link file v1".toByteArray(Charsets.US_ASCII)
    private val END_MAGIC = "SKE1".toByteArray(Charsets.US_ASCII)
    private val END_INFO = "shutterkeep link end v1".toByteArray(Charsets.US_ASCII)

    /** A new link named [label] (what it is, e.g. "Shutterlink on Pixel 9"). */
    fun create(label: String, now: Long, rng: Random = Random.SECURE): LinkSecret =
        LinkSecret("lnk-" + hex(ByteArray(6).also(rng::fill)), label, Key(ByteArray(32).also(rng::fill)), now)

    fun objectName(id: String): ObjectName {
        if (!ID.matches(id)) throw CloudException.InvalidName("link id $id")
        return ObjectName.parse("$PREFIX$id.enc")
    }

    /** Everything about link [id] on an account: its file, its end, and what a device and Shutterkeep say to each other while linking. */
    internal fun prefixOf(id: String): String = objectName(id).value.removeSuffix("enc")

    fun endName(id: String): ObjectName = ObjectName.parse(prefixOf(id) + "end")

    internal fun derived(key: Key, info: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key.bytes, "HmacSHA256")) }.doFinal(info)

    private fun fileKey(key: Key): ByteArray = derived(key, INFO)

    /** [vault] as the linked app [id] gets it, sealed with its [key]. */
    fun seal(vault: Vault, id: String, key: Key, rng: Random = Random.SECURE): ByteArray {
        val nonce = ByteArray(12).also(rng::fill)
        val head = ByteBuffer.allocate(HEAD_LEN).put(MAGIC).put(byteArrayOf(1, 0, 0, 0)).put(nonce).array()
        val json = vault.withoutLinks().body(withLinks = false).toString().toByteArray(Charsets.UTF_8)
        val out = head + Gcm.seal(fileKey(key), nonce, head + id.toByteArray(Charsets.US_ASCII), json)
        if (out.size > Vault.MAX_VAULT) throw CloudException.TooLarge(out.size.toLong(), Vault.MAX_VAULT.toLong())
        return out
    }

    /** The link file [data] of the link [id] opened with its [key]. [CloudException.Denied] for another key. */
    fun open(data: ByteArray, id: String, key: Key): Vault {
        if (data.size > Vault.MAX_VAULT) throw CloudException.TooLarge(data.size.toLong(), Vault.MAX_VAULT.toLong())
        if (data.size < HEAD_LEN + Gcm.TAG_LEN || !data.copyOfRange(0, 4).contentEquals(MAGIC)) throw CloudException.Corrupt("not a link file")
        if (!data.copyOfRange(4, 8).contentEquals(byteArrayOf(1, 0, 0, 0))) {
            throw CloudException.NeedsUpdate("This app's link to the library was written by a newer version of Shutterkeep. Update this app.")
        }
        val head = data.copyOfRange(0, HEAD_LEN)
        val json = Gcm.open(fileKey(key), data.copyOfRange(8, 20), head + id.toByteArray(Charsets.US_ASCII), data, HEAD_LEN, data.size - HEAD_LEN)
            ?: throw CloudException.Denied("that link code doesn't open this library's link file")
        return Vault.fromBody(json, "link file")
    }

    /** The link file of [id] on [provider]; null when it holds none. Throws [CloudException] when it can't be read. */
    fun read(provider: Provider, id: String): ByteArray? {
        val name = objectName(id)
        val listed = provider.list(name.value).firstOrNull { it.name == name } ?: return null
        return provider.get(listed.remote, Vault.MAX_VAULT.toLong())
    }

    /**
     * Each link's file for [vault], sealed once: write the same bytes to every account
     * ([publish]), so the apps see the copy most accounts hold.
     */
    @StorageManagerApi
    fun sealAll(vault: Vault, rng: Random = Random.SECURE): Map<String, ByteArray> {
        LibraryLevel.checkWrite(vault.requires)
        return vault.links.associate { it.id to seal(vault, it.id, it.key, rng) }
    }

    /**
     * For the manager, after writing the vault to [provider]: the link files [files] (from
     * [sealAll]) written, and the files of links not among them deleted, with what is left of
     * linkings that came to nothing. [linking]: links being made right now, whose answers stay.
     */
    @StorageManagerApi
    fun publish(provider: Provider, files: Map<String, ByteArray>, linking: Set<String> = emptySet()) {
        for ((id, data) in files) provider.put(objectName(id), ByteArraySource(data))
        val keep = files.keys.map(::objectName).toSet()
        val open = linking.filter { it !in files }.map(::prefixOf)
        for (l in provider.list(PREFIX)) {
            val name = l.name.value
            if (!name.startsWith(PREFIX) || l.name in keep || name.endsWith(".end") || open.any(name::startsWith)) continue
            provider.delete(l.remote)
        }
    }

    /** Proof, for the app linked with [key], that Shutterkeep unlinked it: `links/<id>.end`, only while an account that still has its file can't be reached. */
    @StorageManagerApi
    fun end(id: String, key: Key, rng: Random = Random.SECURE): ByteArray {
        val nonce = ByteArray(12).also(rng::fill)
        val head = END_MAGIC + byteArrayOf(1, 0, 0, 0) + nonce
        return head + Gcm.seal(derived(key, END_INFO), nonce, head + id.toByteArray(Charsets.US_ASCII), "unlinked".toByteArray(Charsets.US_ASCII))
    }

    internal fun isEnd(data: ByteArray, id: String, key: Key): Boolean {
        if (data.size < HEAD_LEN + Gcm.TAG_LEN || data.size > 256 || !data.copyOfRange(0, 4).contentEquals(END_MAGIC)) return false
        return Gcm.open(derived(key, END_INFO), data.copyOfRange(8, 20), data.copyOfRange(0, HEAD_LEN) + id.toByteArray(Charsets.US_ASCII), data, HEAD_LEN, data.size - HEAD_LEN) != null
    }

    /** Take the unlinked [id]'s file off [provider], and leave [end] there meanwhile (null: nothing). */
    @StorageManagerApi
    fun close(provider: Provider, id: String, end: ByteArray?) {
        if (end != null) provider.put(endName(id), ByteArraySource(end))
        val names = setOfNotNull(objectName(id), endName(id).takeIf { end == null })
        for (l in provider.list(prefixOf(id))) if (l.name in names) provider.delete(l.remote)
    }
}

/**
 * What a linked app keeps, as text, to open the library with later: the link's [key] (its own) and
 * one of the library's accounts to find the link file on, in case the ones in the file fail. Keep
 * it protected: it opens the library.
 *
 * What Shutterkeep shows to link an app is a [LinkInvite], which opens nothing. Until December 2026
 * it showed one of these: apps linked then keep theirs, with the shown code's key as [previous]
 * when Shutterkeep had yet to switch the file over to the app's own.
 */
data class LinkCode(
    val linkId: String,
    val key: Key,
    val account: AccountSecret,
    val previous: Key? = null,
) {
    override fun toString(): String = "LinkCode($linkId, ${account.id}, …)"

    override fun equals(other: Any?): Boolean = other is LinkCode && other.encode() == encode()

    override fun hashCode(): Int = linkId.hashCode()

    fun encode(): String {
        val json = buildJsonObject {
            put("link", JsonPrimitive(linkId))
            put("key", JsonPrimitive(key.toHex()))
            put("account", account.toJson())
            previous?.let { put("previous", JsonPrimitive(it.toHex())) }
        }.toString()
        return (if (previous != null) PREFIX else PREFIX_V1) + B64.encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    /** The link file [data] opened with [key], or with [previous] while Shutterkeep hasn't switched it over yet. */
    fun open(data: ByteArray): Vault = try {
        Links.open(data, linkId, key)
    } catch (e: CloudException.Denied) {
        previous?.let { Links.open(data, linkId, it) } ?: throw e
    }

    companion object {
        const val PREFIX = "shutterkeep-link:2:"
        const val PREFIX_V1 = "shutterkeep-link:1:"
        private val B64 = Base64.getUrlEncoder().withoutPadding()

        /** What [encode] made; [CloudException.InvalidName] when it isn't one, [CloudException.NeedsUpdate] for a newer app's. */
        fun parse(text: String): LinkCode {
            fun bad(): Nothing = throw CloudException.InvalidName("that isn't a Shutterkeep link code")
            val t = text.filterNot { it.isWhitespace() }
            val m = Regex("shutterkeep-link:(\\d{1,6}):").find(t) ?: bad()
            if (m.groupValues[1] != "1" && m.groupValues[1] != "2") {
                throw CloudException.NeedsUpdate("That link code was made by a newer version of Shutterkeep. Update this app, then link it again.")
            }
            val body = runCatching { Base64.getUrlDecoder().decode(t.substring(m.range.last + 1)) }.getOrElse { bad() }
            if (body.size > 16 * 1024) bad()
            return runCatching {
                val o = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
                val id = o["link"]!!.jsonPrimitive.content.also { if (!Links.ID.matches(it)) bad() }
                fun key(k: String) = o[k]?.let { e -> unhex(e.jsonPrimitive.content)?.takeIf { it.size == 32 }?.let(::Key) ?: bad() }
                val a = o["account"]!!.jsonObject
                LinkCode(
                    id, key("key") ?: bad(),
                    AccountSecret(a["id"]!!.jsonPrimitive.content, a["provider"]!!.jsonPrimitive.content, a["label"]!!.jsonPrimitive.content, a["config"]?.jsonObject ?: JsonObject(emptyMap())),
                    previous = key("previous"),
                )
            }.getOrElse { bad() }
        }

        fun of(link: LinkSecret, account: AccountSecret) = LinkCode(link.id, link.key, account)
    }
}

/** A linked app's side: picking up the manager's changes. (Joining: [LinkInvite], [LinkWait].) */
object LinkedLibrary {
    sealed class Refresh {
        /** Keep what the app has. */
        object Same : Refresh()

        /** The manager changed the library: use [vault] (sealed as [bytes]) from now on. */
        class Newer(val vault: Vault, val bytes: ByteArray) : Refresh()

        /** Every account that could be read holds no link file for it any more: unlinked in Shutterkeep. */
        object Unlinked : Refresh()
    }

    /**
     * The link file of [code]'s link as the library's [accounts] hold it, against [mine] (the app's
     * copy): the newest one ([Vault.rev]) of the same library; among copies that don't say, the one
     * most accounts hold when more hold it than hold [mine] ([VaultCopies.majority]).
     * [Refresh.Unlinked] when at least one account was read and none holds it any more, or one of
     * them says so ([Links.end]). An older copy than [mine], or another library's, is never taken.
     * Throws [CloudException.NeedsUpdate] when the newest was written by a newer Shutterkeep than
     * this app understands.
     */
    fun refresh(accounts: List<Account>, code: LinkCode, mine: ByteArray, onError: (String, CloudException) -> Unit = { _, _ -> }): Refresh =
        refresh(accounts, code.linkId, code.key, mine, onError, code::open)

    /** [refresh] for a link opened with [key] alone. */
    fun refresh(accounts: List<Account>, linkId: String, key: Key, mine: ByteArray, onError: (String, CloudException) -> Unit = { _, _ -> }): Refresh =
        refresh(accounts, linkId, key, mine, onError) { Links.open(it, linkId, key) }

    private fun refresh(accounts: List<Account>, linkId: String, key: Key, mine: ByteArray, onError: (String, CloudException) -> Unit, open: (ByteArray) -> Vault): Refresh {
        val held = ArrayList<ByteArray>()
        var read = 0
        for (a in accounts) {
            try {
                val here = a.provider.list(Links.prefixOf(linkId))
                here.firstOrNull { it.name == Links.endName(linkId) }?.let {
                    if (Links.isEnd(a.provider.get(it.remote, 1024), linkId, key)) return Refresh.Unlinked
                }
                here.firstOrNull { it.name == Links.objectName(linkId) }?.let { held += a.provider.get(it.remote, Vault.MAX_VAULT.toLong()) }
                read++
            } catch (e: CloudException) {
                onError(a.id, e)
            }
        }
        if (read > 0 && held.isEmpty()) return Refresh.Unlinked
        val now = runCatching { open(mine) }.getOrNull()
        // each different copy opened once; a damaged one, or another library's, has no say
        val opened = held.distinctBy { it.toList() }.mapNotNull { bytes ->
            try {
                (open(bytes) to bytes).takeIf { (v, _) -> now == null || v.sameLibrary(now) }
            } catch (e: CloudException.NeedsUpdate) {
                throw e // written by a newer Shutterkeep: this app must stop, not carry on with its own copy
            } catch (e: CloudException) {
                null
            }
        }
        val newest = opened.maxOfOrNull { (v, _) -> v.rev } ?: return Refresh.Same
        val rev = now?.rev ?: -1
        if (newest < rev) return Refresh.Same
        val top = opened.filter { (v, _) -> v.rev == newest }
        val ofTop = held.filter { h -> top.any { (_, b) -> b.contentEquals(h) } }
        val take = if (newest > rev) ofTop.groupingBy { it.toList() }.eachCount().maxBy { it.value }.key.toByteArray()
        else VaultCopies.majority(ofTop, mine) ?: return Refresh.Same
        val (vault, bytes) = top.first { (_, b) -> b.contentEquals(take) }
        return Refresh.Newer(vault, bytes)
    }
}
