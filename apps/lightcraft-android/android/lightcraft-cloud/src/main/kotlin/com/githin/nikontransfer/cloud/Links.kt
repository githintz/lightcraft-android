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
 * The app gets the link's key and one account to find the file on in a [LinkCode]. Shutterkeep
 * writes every link file again whenever it writes the vault, and deletes an unlinked one's file
 * from every account. LightCraft leaves these files alone (it only deletes blobs).
 */
object Links {
    const val PREFIX = "links/"
    val ID = Regex("lnk-[0-9a-f]{12}")
    private val MAGIC = "SKL1".toByteArray(Charsets.US_ASCII)
    private const val HEAD_LEN = 4 + 4 + 12
    private val INFO = "shutterkeep link file v1".toByteArray(Charsets.US_ASCII)

    /** A new link named [label] (what it is, e.g. "Shutterlink on Pixel 9"). */
    fun create(label: String, now: Long, rng: Random = Random.SECURE): LinkSecret =
        LinkSecret("lnk-" + hex(ByteArray(6).also(rng::fill)), label, Key(ByteArray(32).also(rng::fill)), now)

    fun objectName(id: String): ObjectName {
        if (!ID.matches(id)) throw CloudException.InvalidName("link id $id")
        return ObjectName.parse("$PREFIX$id.enc")
    }

    private fun fileKey(key: Key): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key.bytes, "HmacSHA256")) }.doFinal(INFO)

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
     * [sealAll]) written, and the files of links not among them deleted.
     */
    @StorageManagerApi
    fun publish(provider: Provider, files: Map<String, ByteArray>) {
        for ((id, data) in files) provider.put(objectName(id), ByteArraySource(data))
        val keep = files.keys.map(::objectName).toSet()
        for (l in provider.list(PREFIX)) if (l.name.value.startsWith(PREFIX) && l.name !in keep) provider.delete(l.remote)
    }
}

/**
 * What Shutterkeep hands an app it links: the link, and one of the library's accounts to find
 * its link file on (the rest are in the file). Shown as a QR code and as text
 * (`shutterkeep-link:1:` and base64url of the JSON). Anyone holding it can open the library.
 */
data class LinkCode(val linkId: String, val key: Key, val account: AccountSecret) {
    override fun toString(): String = "LinkCode($linkId, ${account.id}, …)"

    fun encode(): String {
        val json = buildJsonObject {
            put("link", JsonPrimitive(linkId))
            put("key", JsonPrimitive(key.toHex()))
            put("account", account.toJson())
        }.toString()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    companion object {
        const val PREFIX = "shutterkeep-link:1:"

        /**
         * A code as Shutterkeep shows it (spaces and line breaks allowed); [CloudException.InvalidName]
         * when it isn't one, [CloudException.NeedsUpdate] for a code a newer Shutterkeep made.
         */
        fun parse(text: String): LinkCode {
            fun bad(): Nothing = throw CloudException.InvalidName("that isn't a Shutterkeep link code")
            val t = text.filterNot { it.isWhitespace() }
            Regex("shutterkeep-link:(\\d{1,6}):").find(t)?.let { m ->
                if (m.groupValues[1] != "1") throw CloudException.NeedsUpdate("That link code was made by a newer version of Shutterkeep. Update this app, then link it again.")
            }
            val i = t.indexOf(PREFIX).takeIf { it >= 0 } ?: bad()
            val body = runCatching { Base64.getUrlDecoder().decode(t.substring(i + PREFIX.length)) }.getOrElse { bad() }
            if (body.size > 16 * 1024) bad()
            return runCatching {
                val o = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
                val id = o["link"]!!.jsonPrimitive.content.also { if (!Links.ID.matches(it)) bad() }
                val key = unhex(o["key"]!!.jsonPrimitive.content)?.takeIf { it.size == 32 } ?: bad()
                val a = o["account"]!!.jsonObject
                LinkCode(
                    id, Key(key),
                    AccountSecret(a["id"]!!.jsonPrimitive.content, a["provider"]!!.jsonPrimitive.content, a["label"]!!.jsonPrimitive.content, a["config"]?.jsonObject ?: JsonObject(emptyMap())),
                )
            }.getOrElse { bad() }
        }

        /** The code for [link], finding the library on [account]. */
        fun of(link: LinkSecret, account: AccountSecret) = LinkCode(link.id, link.key, account)
    }
}

/** A linked app's side: joining with a [LinkCode], and picking up the manager's changes. */
object LinkedLibrary {
    /**
     * The library [code] opens, read from its account ([providerFor] opens it), and the link
     * file's bytes (keep them, with the code, to open the library later). Throws
     * [CloudException.NotFound] when the account holds no such link (unlinked, or another library).
     */
    fun join(code: LinkCode, providerFor: (AccountSecret) -> Provider?): Pair<Vault, ByteArray> {
        val p = providerFor(code.account) ?: throw CloudException.Unsupported("${code.account.provider} accounts can't be used here")
        val bytes = Links.read(p, code.linkId)
            ?: throw CloudException.NotFound("that code's link isn't on ${code.account.label}: it was unlinked in Shutterkeep, or the code is for another library")
        return Links.open(bytes, code.linkId, code.key) to bytes
    }

    sealed class Refresh {
        /** Keep what the app has. */
        object Same : Refresh()

        /** The manager changed the library: use [vault] (sealed as [bytes]) from now on. */
        class Newer(val vault: Vault, val bytes: ByteArray) : Refresh()

        /** Every account that could be read holds no link file for it any more: unlinked in Shutterkeep. */
        object Unlinked : Refresh()
    }

    /**
     * The link file of [linkId] as the library's [accounts] hold it, against [mine] (the app's
     * copy): the copy most accounts hold when more hold it than hold [mine] ([VaultCopies.majority]);
     * [Refresh.Unlinked] when at least one account was read and none holds it any more.
     * Throws [CloudException.NeedsUpdate] when that copy was written by a newer Shutterkeep than
     * this app understands.
     */
    fun refresh(accounts: List<Account>, linkId: String, key: Key, mine: ByteArray, onError: (String, CloudException) -> Unit = { _, _ -> }): Refresh {
        val held = ArrayList<ByteArray>()
        var read = 0
        for (a in accounts) {
            try {
                Links.read(a.provider, linkId)?.let(held::add)
                read++
            } catch (e: CloudException) {
                onError(a.id, e)
            }
        }
        if (read > 0 && held.isEmpty()) return Refresh.Unlinked
        val top = VaultCopies.majority(held, mine) ?: return Refresh.Same
        val vault = try {
            Links.open(top, linkId, key)
        } catch (e: CloudException.NeedsUpdate) {
            throw e // written by a newer Shutterkeep: this app must stop, not carry on with its own copy
        } catch (e: CloudException) {
            return Refresh.Same // damaged: keep the app's
        }
        return Refresh.Newer(vault, top)
    }
}
