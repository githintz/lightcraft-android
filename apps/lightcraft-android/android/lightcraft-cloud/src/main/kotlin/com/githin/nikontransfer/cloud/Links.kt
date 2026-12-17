package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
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
 * What Shutterkeep hands an app it links, as a QR code and as text (`shutterkeep-link:2:` and
 * base64url of the JSON), and what the app keeps afterwards.
 *
 * Version 2 (audit #1): [account] carries a Google access token that expires within the hour, not
 * the account's sign-in, and [claim] is a public key Shutterkeep made for this one code. The app
 * that joins picks its own link key and sends it, sealed to [claim], in a claim file
 * ([LinkClaims]); Shutterkeep, still showing the code, reads it and seals the link file with that
 * key from then on. The code then opens nothing: its key no longer opens the link file, its token
 * expires, and the claim key was only ever in Shutterkeep's memory.
 *
 * What an app keeps ([LinkedLibrary.Joined.code]) is a code with its own [key], the code's key as
 * [previous] (until Shutterkeep has switched the file over) and the library's account, no [claim].
 * Version 1 codes (a permanent sign-in, no claim) are still read, from apps linked before.
 */
data class LinkCode(
    val linkId: String,
    val key: Key,
    val account: AccountSecret,
    val claim: ByteArray? = null,
    val previous: Key? = null,
) {
    override fun toString(): String = "LinkCode($linkId, ${account.id}, …)"

    override fun equals(other: Any?): Boolean = other is LinkCode && other.encode() == encode()

    override fun hashCode(): Int = linkId.hashCode()

    fun encode(): String {
        val v2 = claim != null || previous != null
        val json = buildJsonObject {
            put("link", JsonPrimitive(linkId))
            put("key", JsonPrimitive(key.toHex()))
            put("account", account.toJson())
            claim?.let { put("claim", JsonPrimitive(B64.encodeToString(it))) }
            previous?.let { put("previous", JsonPrimitive(it.toHex())) }
        }.toString()
        return (if (v2) PREFIX else PREFIX_V1) + B64.encodeToString(json.toByteArray(Charsets.UTF_8))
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

        /**
         * A code as Shutterkeep shows it (spaces and line breaks allowed); [CloudException.InvalidName]
         * when it isn't one, [CloudException.NeedsUpdate] for a code a newer Shutterkeep made.
         */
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
                    claim = o["claim"]?.let { Base64.getUrlDecoder().decode(it.jsonPrimitive.content).also { k -> if (k.size > LinkClaims.MAX_PUBLIC) bad() } },
                    previous = key("previous"),
                )
            }.getOrElse { bad() }
        }

        /** A version 1 code for [link] on [account] (its permanent sign-in). Only for tests and old links. */
        fun of(link: LinkSecret, account: AccountSecret) = LinkCode(link.id, link.key, account)

        /**
         * The code Shutterkeep shows to link a device to [link]: the Google [account] with only
         * [accessToken] (no sign-in, no client secret), and [claimKey]'s public half.
         */
        @StorageManagerApi
        fun issue(link: LinkSecret, account: AccountSecret, accessToken: String, claimKey: LinkClaims.KeyPair): LinkCode {
            val cfg = GoogleDriveConfig.fromJson(account.config)
            val config = buildJsonObject {
                put("client_id", JsonPrimitive(cfg.clientId))
                put("access_token", JsonPrimitive(accessToken))
                put("folder", JsonPrimitive(cfg.folder))
                put("api", JsonPrimitive(cfg.api))
                put("token_url", JsonPrimitive(cfg.tokenUrl))
            }
            return LinkCode(link.id, link.key, AccountSecret(account.id, account.provider, account.label, config), claim = claimKey.public)
        }
    }
}

/**
 * A device's answer to a version 2 [LinkCode]: `links/<id>.claim` on the code's account, holding
 * the link key the device chose and its name, sealed to the code's claim key (ECDH on P-256):
 *
 * ```
 * "SKC1" | 1 0 0 0 | length of the device's public key (2, big-endian) | that key (X.509)
 *   | nonce (12) | AES-256-GCM(file key, nonce, aad = everything before the nonce ‖ link id, JSON)
 * file key = HMAC-SHA256(ECDH secret, "shutterkeep link claim v1" ‖ device public key ‖ claim key)
 * JSON = {"key": hex, "label": "Shutterlink on Pixel 9"}
 * ```
 *
 * Only Shutterkeep, which kept the claim key's private half in memory while it showed the code,
 * can read it. More than one claim on a link means the code reached two devices: Shutterkeep
 * then cancels the link.
 */
object LinkClaims {
    const val MAX_PUBLIC = 200
    private val MAGIC = "SKC1".toByteArray(Charsets.US_ASCII)
    private val INFO = "shutterkeep link claim v1".toByteArray(Charsets.US_ASCII)
    private const val MAX_CLAIM = 4096

    class KeyPair internal constructor(internal val private: PrivateKey, val public: ByteArray) {
        override fun toString(): String = "LinkClaims.KeyPair(…)"

        /**
         * The private half (PKCS#8), to keep a code's claim key while its link isn't finished, so
         * a claim that arrives after the code's screen closed can still be read. Keep it protected
         * (the manager's device only) and delete it once the link is finished or cancelled.
         */
        fun privateEncoded(): ByteArray = private.encoded

        companion object {
            /** A key pair kept with [privateEncoded] and [public]. */
            fun restore(privateEncoded: ByteArray, public: ByteArray): KeyPair {
                val k = runCatching { KeyFactory.getInstance("EC").generatePrivate(java.security.spec.PKCS8EncodedKeySpec(privateEncoded)) }
                    .getOrElse { throw CloudException.Corrupt("claim key") }
                publicKey(public)
                return KeyPair(k, public)
            }
        }
    }

    /** What a claim says: the device's link key and its name. */
    class Claim(val key: Key, val label: String) {
        override fun toString(): String = "Claim($label, …)"
    }

    fun objectName(id: String): ObjectName {
        if (!Links.ID.matches(id)) throw CloudException.InvalidName("link id $id")
        return ObjectName.parse("${Links.PREFIX}$id.claim")
    }

    /** A new claim key, for one code. */
    fun newKeyPair(): KeyPair {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        return KeyPair(kp.private, kp.public.encoded)
    }

    internal fun publicKey(encoded: ByteArray): ECPublicKey {
        if (encoded.size > MAX_PUBLIC) throw CloudException.Corrupt("claim key")
        val k = runCatching { KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded)) as ECPublicKey }
            .getOrElse { throw CloudException.Corrupt("claim key") }
        if (k.params.curve.field.fieldSize != 256) throw CloudException.Corrupt("claim key")
        return k
    }

    private fun fileKey(private: PrivateKey, other: ByteArray, devicePublic: ByteArray, claimPublic: ByteArray): ByteArray {
        val secret = KeyAgreement.getInstance("ECDH").apply { init(private); doPhase(publicKey(other), true) }.generateSecret()
        return Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }.doFinal(INFO + devicePublic + claimPublic)
    }

    /** The claim of link [id] by a device that chose [key], named [label], sealed to [claimPublic]. */
    fun seal(id: String, claimPublic: ByteArray, key: Key, label: String, rng: Random = Random.SECURE): ByteArray {
        val mine = newKeyPair()
        val head = ByteBuffer.allocate(4 + 4 + 2 + mine.public.size).put(MAGIC).put(byteArrayOf(1, 0, 0, 0))
            .putShort(mine.public.size.toShort()).put(mine.public).array()
        val nonce = ByteArray(12).also(rng::fill)
        val json = buildJsonObject {
            put("key", JsonPrimitive(key.toHex()))
            put("label", JsonPrimitive(label.take(80)))
        }.toString().toByteArray(Charsets.UTF_8)
        val k = fileKey(mine.private, claimPublic, mine.public, claimPublic)
        return head + nonce + Gcm.seal(k, nonce, head + nonce + id.toByteArray(Charsets.US_ASCII), json)
    }

    /** A claim on link [id] opened with the code's [claimKey]; [CloudException] when it isn't one for that code. */
    fun open(data: ByteArray, id: String, claimKey: KeyPair): Claim {
        if (data.size > MAX_CLAIM || data.size < 10 || !data.copyOfRange(0, 4).contentEquals(MAGIC)) throw CloudException.Corrupt("not a link claim")
        if (!data.copyOfRange(4, 8).contentEquals(byteArrayOf(1, 0, 0, 0))) throw CloudException.NeedsUpdate("a link claim from a newer app")
        val len = ByteBuffer.wrap(data, 8, 2).short.toInt() and 0xffff
        if (len > MAX_PUBLIC || data.size < 10 + len + 12 + Gcm.TAG_LEN) throw CloudException.Corrupt("link claim")
        val devicePublic = data.copyOfRange(10, 10 + len)
        val nonceAt = 10 + len
        val nonce = data.copyOfRange(nonceAt, nonceAt + 12)
        val k = fileKey(claimKey.private, devicePublic, devicePublic, claimKey.public)
        val json = Gcm.open(k, nonce, data.copyOfRange(0, nonceAt + 12) + id.toByteArray(Charsets.US_ASCII), data, nonceAt + 12, data.size - nonceAt - 12)
            ?: throw CloudException.Denied("that claim isn't for this code")
        return runCatching {
            val o = Json.parseToJsonElement(json.toString(Charsets.UTF_8)).jsonObject
            val key = unhex(o["key"]!!.jsonPrimitive.content)?.takeIf { it.size == 32 }!!
            Claim(Key(key), o["label"]?.jsonPrimitive?.content.orEmpty().filterNot(Char::isISOControl).take(80))
        }.getOrElse { throw CloudException.Corrupt("link claim") }
    }

    /** Every claim file on link [id] in [provider], read. */
    @StorageManagerApi
    fun read(provider: Provider, id: String): List<ByteArray> {
        val name = objectName(id)
        return provider.list(name.value).filter { it.name == name }.take(8).map { provider.get(it.remote, MAX_CLAIM.toLong()) }
    }
}

/** A linked app's side: joining with a [LinkCode], and picking up the manager's changes. */
object LinkedLibrary {
    /**
     * The library [code] opens, read from its account ([providerFor] opens it), and the link
     * file's bytes (keep them, with the code, to open the library later). Throws
     * [CloudException.NotFound] when the account holds no such link (unlinked, or another library).
     */
    fun join(code: LinkCode, providerFor: (AccountSecret) -> Provider?, deviceLabel: String = "", rng: Random = Random.SECURE): Joined {
        val p = providerFor(code.account) ?: throw CloudException.Unsupported("${code.account.provider} accounts can't be used here")
        val bytes = try {
            Links.read(p, code.linkId)
        } catch (e: CloudException.Denied) {
            if (code.claim == null) throw e
            throw CloudException.Denied("That link code has expired. In Shutterkeep, make a new one (Settings › Linked apps › Link an app).")
        } ?: throw CloudException.NotFound("that code's link isn't on ${code.account.label}: it was cancelled or unlinked in Shutterkeep, or the code is for another library")
        val vault = Links.open(bytes, code.linkId, code.key)
        val claim = code.claim ?: return Joined(vault, bytes, code)
        // version 2: this device's own key, sent sealed to Shutterkeep, which switches the link file over to it
        val mine = Key(ByteArray(32).also(rng::fill))
        p.put(LinkClaims.objectName(code.linkId), ByteArraySource(LinkClaims.seal(code.linkId, claim, mine, deviceLabel, rng)))
        val account = vault.accounts.firstOrNull { it.id == code.account.id } ?: code.account
        return Joined(vault, bytes, LinkCode(code.linkId, mine, account, claim = null, previous = code.key))
    }

    /**
     * A device joined: the library [vault], its link file's [bytes] and the [code] to keep (with
     * this device's own key: keep it, not the code that was scanned). Keep [bytes] and [code], and
     * open the library later with [LinkCode.open].
     */
    data class Joined(val vault: Vault, val bytes: ByteArray, val code: LinkCode)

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
    fun refresh(accounts: List<Account>, code: LinkCode, mine: ByteArray, onError: (String, CloudException) -> Unit = { _, _ -> }): Refresh =
        refresh(accounts, code.linkId, mine, onError, code::open)

    /** [refresh] for a link opened with [key] alone. */
    fun refresh(accounts: List<Account>, linkId: String, key: Key, mine: ByteArray, onError: (String, CloudException) -> Unit = { _, _ -> }): Refresh =
        refresh(accounts, linkId, mine, onError) { Links.open(it, linkId, key) }

    private fun refresh(accounts: List<Account>, linkId: String, mine: ByteArray, onError: (String, CloudException) -> Unit, open: (ByteArray) -> Vault): Refresh {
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
            open(top)
        } catch (e: CloudException.NeedsUpdate) {
            throw e // written by a newer Shutterkeep: this app must stop, not carry on with its own copy
        } catch (e: CloudException) {
            return Refresh.Same // damaged: keep the app's
        }
        return Refresh.Newer(vault, top)
    }
}
