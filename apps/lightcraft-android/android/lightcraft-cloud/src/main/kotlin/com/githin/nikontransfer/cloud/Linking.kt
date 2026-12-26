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

/*
 * Linking an app or device, step by step. Everything they say to each other goes through `links/`
 * on one of the library's accounts; nothing that opens the library is there before the last step.
 *
 *  1. Shutterkeep makes a claim key and shows a code (LinkInvite): where to answer, and its public half.
 *  2. The device picks its link key and answers under a name of its own: links/<id>.<answer>.claim,
 *     sealed to the claim key (LinkWait.answer).
 *  3. Shutterkeep, having read one answer and no other, writes a random part: links/<id>.<answer>.number,
 *     sealed with that device's key (LinkAnswers.ask). Both work out six digits from it and the key.
 *  4. The user taps, in Shutterkeep, the number the device shows. Only then is the device's key put
 *     into the vault and its link file written, which the device finds (LinkWait.check).
 *
 * Whoever saw the code can reach the folder for as long as its access token lasts (an hour at most),
 * so may read, replace or delete any of these files. They can't open an answer, so they don't know
 * the key the number is made with; the random part comes after the answers are in, so nobody can look
 * for an answer that gives the same number; and a second answer, whoever wrote it, ends the linking.
 */

/**
 * The code Shutterkeep shows to link a device, as a QR code and as text (`shutterkeep-link:3:` and
 * base64url of the JSON). It opens nothing: it says where to answer ([account], with a Google access
 * token that expires within the hour in place of a sign-in), for whom to seal the answer ([claim]),
 * and which library it is ([library], [accounts]' names) so that the app can ask before it answers.
 */
class LinkInvite(
    val linkId: String,
    val account: AccountSecret,
    val claim: ByteArray,
    /** [Vault.libraryId], to tell whether it is the library the app is (or was) linked to. */
    val library: String,
    /** The names of the library's storage accounts, for the user. */
    val accounts: List<String>,
    /** When Shutterkeep stops waiting for an answer (ms). */
    val until: Long,
) {
    override fun toString(): String = "LinkInvite($linkId, ${account.id}, …)"

    fun encode(): String = PREFIX + B64.encodeToString(toJson().toString().toByteArray(Charsets.UTF_8))

    internal fun toJson(): JsonObject = buildJsonObject {
        put("link", JsonPrimitive(linkId))
        put("account", account.toJson())
        put("claim", JsonPrimitive(B64.encodeToString(claim)))
        put("library", JsonPrimitive(library))
        put("accounts", JsonArray(accounts.map(::JsonPrimitive)))
        put("until", JsonPrimitive(until))
    }

    companion object {
        const val PREFIX = "shutterkeep-link:3:"
        internal val B64: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
        private const val MAX_ACCOUNTS = 32

        /** Whether [text] looks like a link code at all (an app's Link button). */
        fun looksLikeOne(text: String): Boolean = "shutterkeep-link:" in text

        /**
         * A code as Shutterkeep shows it (spaces and line breaks allowed); [CloudException.InvalidName]
         * when it isn't one, [CloudException.NeedsUpdate] for another version's.
         */
        fun parse(text: String): LinkInvite {
            val t = text.filterNot { it.isWhitespace() }
            val m = Regex("shutterkeep-link:(\\d{1,6}):").find(t) ?: bad()
            when (m.groupValues[1].toInt()) {
                3 -> {}
                1, 2 -> throw CloudException.NeedsUpdate("That code was made by an older Shutterkeep. Update Shutterkeep, then make a new code there.")
                else -> throw CloudException.NeedsUpdate("That code was made by a newer Shutterkeep. Update this app, then link it again.")
            }
            val body = runCatching { Base64.getUrlDecoder().decode(t.substring(m.range.last + 1)) }.getOrElse { bad() }
            if (body.size > 16 * 1024) bad()
            return fromJson(runCatching { Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject }.getOrElse { bad() })
        }

        private fun bad(): Nothing = throw CloudException.InvalidName("that isn't a Shutterkeep link code")

        internal fun fromJson(o: JsonObject): LinkInvite = runCatching {
            val id = o["link"]!!.jsonPrimitive.content
            require(Links.ID.matches(id))
            val a = o["account"]!!.jsonObject
            val claim = Base64.getUrlDecoder().decode(o["claim"]!!.jsonPrimitive.content)
            LinkAnswers.publicKey(claim)
            LinkInvite(
                id,
                AccountSecret(a["id"]!!.jsonPrimitive.content, a["provider"]!!.jsonPrimitive.content, a["label"]!!.jsonPrimitive.content, a["config"]?.jsonObject ?: JsonObject(emptyMap())),
                claim,
                o["library"]!!.jsonPrimitive.content.also { require(Regex("[0-9a-f]{16}").matches(it)) },
                o["accounts"]!!.jsonArray.take(MAX_ACCOUNTS).map { e -> plain(e.jsonPrimitive.content) },
                o["until"]?.jsonPrimitive?.longOrNull ?: 0,
            )
        }.getOrElse { bad() }

        /**
         * The code for a new link [linkId] of [vault], answered on [account]. A Google Drive account
         * goes in with only [accessToken]; another kind has nothing shorter than its password, so its
         * code is to be shown as a QR code only ([holdsPassword]).
         */
        @StorageManagerApi
        fun issue(linkId: String, vault: Vault, account: AccountSecret, accessToken: String?, claimKey: LinkAnswers.KeyPair, until: Long): LinkInvite {
            val via = if (account.provider != "gdrive") account else {
                val cfg = GoogleDriveConfig.fromJson(account.config)
                val usual = GoogleDriveConfig(cfg.clientId, null, "")
                account.copy(config = buildJsonObject {
                    put("client_id", JsonPrimitive(cfg.clientId))
                    put("access_token", JsonPrimitive(requireNotNull(accessToken) { "no access token" }))
                    if (cfg.folder != usual.folder) put("folder", JsonPrimitive(cfg.folder))
                    if (cfg.api != usual.api) put("api", JsonPrimitive(cfg.api))
                    if (cfg.tokenUrl != usual.tokenUrl) put("token_url", JsonPrimitive(cfg.tokenUrl))
                })
            }
            return LinkInvite(linkId, via, claimKey.public, vault.libraryId, vault.accounts.map { it.label }.take(MAX_ACCOUNTS), until)
        }

        /** Whether a code answered on [account] holds that account's password (WebDAV): not to be copied or sent. */
        fun holdsPassword(account: AccountSecret): Boolean = account.provider == "webdav"

        internal fun plain(text: String): String = text.filterNot(Char::isISOControl).trim().take(80)
    }
}

/**
 * What devices answer to a [LinkInvite], and the number that tells the user which device answered.
 *
 * ```
 * answer: "SKC1" | 2 0 0 0 | length of the device's public key (2, big-endian) | that key (X.509)
 *   | nonce (12) | AES-256-GCM(file key, nonce, aad = everything before ‖ object name, JSON)
 * file key = HMAC-SHA256(ECDH secret, "shutterkeep link claim v2" ‖ device public key ‖ claim key)
 * JSON = {"key": hex, "label": "Shutterlink on Pixel 9"}
 *
 * number file: "SKN1" | 1 0 0 0 | nonce (12) | AES-256-GCM(HMAC-SHA256(link key, "shutterkeep link number v1"),
 *   nonce, aad = everything before ‖ object name, 32 random bytes)
 * number = the first 8 bytes of HMAC-SHA256(link key, "shutterkeep link digits v1" ‖ claim key ‖ object
 *   name ‖ those 32 bytes), as an unsigned number, modulo 1,000,000
 * ```
 */
object LinkAnswers {
    internal const val MAX_PUBLIC = 200
    private const val MAX_FILE = 4096
    private val MAGIC = "SKC1".toByteArray(Charsets.US_ASCII)
    private val VERSION = byteArrayOf(2, 0, 0, 0)
    private val INFO = "shutterkeep link claim v2".toByteArray(Charsets.US_ASCII)
    private val NUMBER_MAGIC = "SKN1".toByteArray(Charsets.US_ASCII)
    private val NUMBER_INFO = "shutterkeep link number v1".toByteArray(Charsets.US_ASCII)
    private val DIGITS_INFO = "shutterkeep link digits v1".toByteArray(Charsets.US_ASCII)
    private const val NUMBER_HEAD = 4 + 4 + 12
    private const val SALT = 32
    private val ID = Regex("[0-9a-f]{16}")

    /** The claim key of one code: made for it, kept in Shutterkeep's memory while it waits, and nowhere else. */
    class KeyPair internal constructor(internal val private: PrivateKey, val public: ByteArray) {
        override fun toString(): String = "LinkAnswers.KeyPair(…)"
    }

    fun newKeyPair(): KeyPair {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        return KeyPair(kp.private, kp.public.encoded)
    }

    /** One device's answer: its own name for it, the link key it chose and what it calls itself. */
    class Answer(val id: String, val key: Key, val label: String) {
        override fun toString(): String = "Answer($label, …)"
    }

    /** What a code has been answered with. */
    sealed class Answers {
        object None : Answers()

        class One(val answer: Answer) : Answers()

        /** More than one answer, or one that isn't for this code: it reached someone else too. */
        object Several : Answers()
    }

    internal fun answerName(linkId: String, answer: String): ObjectName = name(linkId, answer, "claim")

    internal fun numberName(linkId: String, answer: String): ObjectName = name(linkId, answer, "number")

    private fun name(linkId: String, answer: String, kind: String): ObjectName {
        if (!ID.matches(answer)) throw CloudException.InvalidName("link answer")
        return ObjectName.parse("${Links.prefixOf(linkId)}$answer.$kind")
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

    internal fun newId(rng: Random): String = hex(ByteArray(8).also(rng::fill))

    /** The answer [name] by a device that chose [key], called [label], sealed to [claimPublic]. */
    internal fun seal(name: ObjectName, claimPublic: ByteArray, key: Key, label: String, rng: Random = Random.SECURE): ByteArray {
        val mine = newKeyPair()
        val nonce = ByteArray(12).also(rng::fill)
        val head = ByteBuffer.allocate(4 + 4 + 2 + mine.public.size).put(MAGIC).put(VERSION).putShort(mine.public.size.toShort()).put(mine.public).array() + nonce
        val json = buildJsonObject {
            put("key", JsonPrimitive(key.toHex()))
            put("label", JsonPrimitive(LinkInvite.plain(label)))
        }.toString().toByteArray(Charsets.UTF_8)
        return head + Gcm.seal(fileKey(mine.private, claimPublic, mine.public, claimPublic), nonce, head + name.value.toByteArray(Charsets.US_ASCII), json)
    }

    private fun open(data: ByteArray, name: ObjectName, answer: String, claimKey: KeyPair): Answer {
        fun corrupt(): Nothing = throw CloudException.Corrupt("link answer")
        if (data.size > MAX_FILE || data.size < 10 || !data.copyOfRange(0, 4).contentEquals(MAGIC) || !data.copyOfRange(4, 8).contentEquals(VERSION)) corrupt()
        val len = ByteBuffer.wrap(data, 8, 2).short.toInt() and 0xffff
        if (len > MAX_PUBLIC || data.size < 10 + len + 12 + Gcm.TAG_LEN) corrupt()
        val devicePublic = data.copyOfRange(10, 10 + len)
        val head = data.copyOfRange(0, 10 + len + 12)
        val k = fileKey(claimKey.private, devicePublic, devicePublic, claimKey.public)
        val json = Gcm.open(k, data.copyOfRange(10 + len, head.size), head + name.value.toByteArray(Charsets.US_ASCII), data, head.size, data.size - head.size) ?: corrupt()
        return runCatching {
            val o = Json.parseToJsonElement(json.toString(Charsets.UTF_8)).jsonObject
            Answer(answer, Key(unhex(o["key"]!!.jsonPrimitive.content)?.takeIf { it.size == 32 }!!), LinkInvite.plain(o["label"]?.jsonPrimitive?.content.orEmpty()))
        }.getOrElse { corrupt() }
    }

    /** Who has answered the code of link [linkId], on [provider]. */
    @StorageManagerApi
    fun read(provider: Provider, linkId: String, claimKey: KeyPair): Answers {
        val prefix = Links.prefixOf(linkId)
        val claims = provider.list(prefix).filter { it.name.value.startsWith(prefix) && it.name.value.endsWith(".claim") }
        val one = claims.firstOrNull() ?: return Answers.None
        if (claims.size > 1) return Answers.Several
        val id = one.name.value.removePrefix(prefix).removeSuffix(".claim")
        if (!ID.matches(id)) return Answers.Several
        val data = try {
            provider.get(one.remote, MAX_FILE.toLong())
        } catch (e: CloudException.TooLarge) {
            return Answers.Several
        } catch (e: CloudException.NotFound) {
            return Answers.None // taken back meanwhile
        }
        return try {
            Answers.One(open(data, one.name, id, claimKey))
        } catch (e: CloudException.Corrupt) {
            Answers.Several
        }
    }

    /**
     * Having read [answer], and no other: write the random part its device needs for the number,
     * and return that number. Once for each linking.
     */
    @StorageManagerApi
    fun ask(provider: Provider, linkId: String, claimKey: KeyPair, answer: Answer, rng: Random = Random.SECURE): String {
        val salt = ByteArray(SALT).also(rng::fill)
        val name = numberName(linkId, answer.id)
        val nonce = ByteArray(12).also(rng::fill)
        val head = NUMBER_MAGIC + byteArrayOf(1, 0, 0, 0) + nonce
        provider.put(name, ByteArraySource(head + Gcm.seal(Links.derived(answer.key, NUMBER_INFO), nonce, head + name.value.toByteArray(Charsets.US_ASCII), salt)))
        return digits(answer.key, claimKey.public, name, salt)
    }

    /** The number the file [data] says to show, or null when it wasn't made for this device's [key]. */
    internal fun number(data: ByteArray, name: ObjectName, claimPublic: ByteArray, key: Key): String? {
        if (data.size != NUMBER_HEAD + SALT + Gcm.TAG_LEN || !data.copyOfRange(0, 4).contentEquals(NUMBER_MAGIC)) return null
        val head = data.copyOfRange(0, NUMBER_HEAD)
        val salt = Gcm.open(Links.derived(key, NUMBER_INFO), data.copyOfRange(8, 20), head + name.value.toByteArray(Charsets.US_ASCII), data, NUMBER_HEAD, data.size - NUMBER_HEAD)
            ?: return null
        return digits(key, claimPublic, name, salt)
    }

    private fun digits(key: Key, claimPublic: ByteArray, name: ObjectName, salt: ByteArray): String {
        val h = Links.derived(key, DIGITS_INFO + claimPublic + name.value.toByteArray(Charsets.US_ASCII) + salt)
        return java.lang.Long.remainderUnsigned(ByteBuffer.wrap(h).long, 1_000_000L).toString().padStart(6, '0')
    }

    /** [number] among [others] random ones, in random order, for the user to pick from. */
    fun choices(number: String, others: Int = 2, rng: Random = Random.SECURE): List<String> {
        fun next(below: Int): Int = (ByteBuffer.wrap(ByteArray(4).also(rng::fill)).int and Int.MAX_VALUE) % below
        val all = linkedSetOf(number)
        // (none that could be mistaken for it: they differ in the first three digits and in the last)
        while (all.size <= others) {
            val n = next(1_000_000).toString().padStart(6, '0')
            if (all.none { it.take(3) == n.take(3) || it.takeLast(3) == n.takeLast(3) }) all += n
        }
        val list = all.toMutableList()
        for (i in list.indices.reversed()) list[i] = list.set(next(i + 1), list[i])
        return list
    }

    /** "482913" as it is shown: "482 913". */
    fun spaced(number: String): String = number.take(3) + " " + number.drop(3)

    /** Take back everything said about link [linkId] on [provider]: nothing was linked. */
    @StorageManagerApi
    fun clear(provider: Provider, linkId: String) {
        val prefix = Links.prefixOf(linkId)
        for (l in provider.list(prefix)) if (l.name.value.let { it.startsWith(prefix) && (it.endsWith(".claim") || it.endsWith(".number")) }) provider.delete(l.remote)
    }
}

/**
 * A device joined: the library [vault], its link file's [bytes] and the [code] to keep. Keep both
 * before anything else, and open the library later with [LinkCode.open].
 */
data class Joined(val vault: Vault, val bytes: ByteArray, val code: LinkCode)

/**
 * A device that answered [invite] and waits for the user to confirm it in Shutterkeep. It holds the
 * link's key: keep it protected ([encode]) if the app may be closed meanwhile.
 */
class LinkWait private constructor(val invite: LinkInvite, private val answer: String, private val key: Key) {
    private var seen = false
    private var missing = 0

    sealed class Step {
        /** Shutterkeep hasn't read the answer yet. */
        object Waiting : Step()

        /** Show [number]: the user compares it with what Shutterkeep shows. */
        class Number(val number: String) : Step()

        /** Confirmed: this device is linked. */
        class Linked(val joined: Joined) : Step()

        /** Shutterkeep took it back: cancelled there, "None of these", or another device answered too. */
        object Refused : Step()

        /** The code's time ran out. */
        object Expired : Step()
    }

    override fun toString(): String = "LinkWait(${invite.linkId}, …)"

    /**
     * Look once where the linking stands ([provider] opens [LinkInvite.account]); every few seconds
     * while the app shows it. Throws [CloudException.Transient] when the account can't be reached now.
     */
    fun check(provider: Provider, now: Long = System.currentTimeMillis()): Step {
        val mine = LinkAnswers.answerName(invite.linkId, answer)
        val number = LinkAnswers.numberName(invite.linkId, answer)
        try {
            val here = provider.list(Links.prefixOf(invite.linkId)).associateBy { it.name }
            here[Links.objectName(invite.linkId)]?.let { file ->
                val bytes = provider.get(file.remote, Vault.MAX_VAULT.toLong())
                val vault = try {
                    Links.open(bytes, invite.linkId, key)
                } catch (e: CloudException.Denied) {
                    return Step.Refused // another device's
                }
                if (vault.libraryId != invite.library) return Step.Refused // not the library the user agreed to
                val account = vault.accounts.firstOrNull { it.id == invite.account.id } ?: vault.accounts.firstOrNull() ?: return Step.Refused
                return Step.Linked(Joined(vault, bytes, LinkCode(invite.linkId, key, account)))
            }
            here[number]?.let { file ->
                seen = true
                missing = 0
                return LinkAnswers.number(provider.get(file.remote, 1024), number, invite.claim, key)?.let { Step.Number(it) } ?: Step.Refused
            }
            if (mine in here) {
                seen = true
                missing = 0
            } else if (++missing >= if (seen) 2 else 8) {
                return Step.Refused // (a list can lag a moment behind what was just stored)
            }
        } catch (e: CloudException.Denied) {
            return Step.Expired // the code's access token ran out
        } catch (e: CloudException.NotFound) {
            return Step.Waiting // changed while it was being read: look again
        }
        return if (invite.until in 1 until now - LATE_MS) Step.Expired else Step.Waiting
    }

    /** The user cancelled here: take the answer back. */
    fun withdraw(provider: Provider) {
        val names = setOf(LinkAnswers.answerName(invite.linkId, answer), LinkAnswers.numberName(invite.linkId, answer))
        for (l in provider.list(Links.prefixOf(invite.linkId))) if (l.name in names) provider.delete(l.remote)
    }

    fun encode(): String = buildJsonObject {
        put("invite", invite.toJson())
        put("answer", JsonPrimitive(answer))
        put("key", JsonPrimitive(key.toHex()))
    }.toString()

    companion object {
        /** Shutterkeep stops at the code's end; what it did just before may still have to arrive. */
        private const val LATE_MS = 5 * 60_000L

        /** Answer [invite] on its account ([provider]) as [label] ("LightCraft on Pixel 9"), with a new key. */
        fun answer(invite: LinkInvite, provider: Provider, label: String, rng: Random = Random.SECURE): LinkWait {
            val wait = LinkWait(invite, LinkAnswers.newId(rng), Key(ByteArray(32).also(rng::fill)))
            val name = LinkAnswers.answerName(invite.linkId, wait.answer)
            try {
                provider.put(name, ByteArraySource(LinkAnswers.seal(name, invite.claim, wait.key, label, rng)))
            } catch (e: CloudException.Denied) {
                throw CloudException.Denied("That link code has expired. In Shutterkeep, make a new one (Settings › Library › Link an app).")
            }
            return wait
        }

        /** One kept with [encode], or null when it can't be read. */
        fun decode(text: String): LinkWait? = runCatching {
            val o = Json.parseToJsonElement(text).jsonObject
            LinkWait(LinkInvite.fromJson(o["invite"]!!.jsonObject), o["answer"]!!.jsonPrimitive.content, Key(unhex(o["key"]!!.jsonPrimitive.content)!!))
        }.getOrNull()
    }
}
