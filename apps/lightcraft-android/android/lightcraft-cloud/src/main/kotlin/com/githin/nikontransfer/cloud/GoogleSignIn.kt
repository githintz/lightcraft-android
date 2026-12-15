package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.Base64

/** A Google Cloud OAuth client of type "Desktop app", as LightCraft signs in with (the user's own). */
data class GoogleClient(val clientId: String, val clientSecret: String?) {
    override fun toString(): String = "GoogleClient($clientId)"

    companion object {
        /** The JSON Google Cloud offers to download for a client (`{"installed": {client_id, client_secret, …}}`). */
        fun fromJson(text: String): GoogleClient {
            val root = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrElse { throw CloudException.InvalidName("not a Google client file") }
            val o = (root["installed"] ?: root["web"])?.jsonObject ?: throw CloudException.InvalidName("not a Google client file (no \"installed\" client)")
            if (root["web"] != null && root["installed"] == null) throw CloudException.Unsupported("that's a Web application client; create one of type Desktop app")
            val id = o["client_id"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (!looksLikeClientId(id)) throw CloudException.InvalidName("no client id in that file")
            return GoogleClient(id, o["client_secret"]?.jsonPrimitive?.content?.trim()?.ifEmpty { null })
        }

        fun looksLikeClientId(id: String) = id.endsWith(".apps.googleusercontent.com") && id.length in 30..200 && id.none { it.isWhitespace() }
    }
}

/**
 * Google sign-in the way LightCraft's `crates/cloud/src/oauth.rs` does it: the authorization code
 * flow with PKCE (RFC 7636) and a loopback redirect (RFC 8252 §7.3), in the system browser, no
 * server of ours in between. Same scope, same parameters, so the refresh token it gives is one
 * LightCraft can use too.
 */
class GoogleSignIn(
    val client: GoogleClient,
    private val rng: Random = Random.SECURE,
    private val authUrl: String = "https://accounts.google.com/o/oauth2/v2/auth",
    val tokenUrl: String = "https://oauth2.googleapis.com/token",
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val redirectUri = "http://127.0.0.1:${server.localPort}"
    private val verifier = b64(ByteArray(32).also(rng::fill))
    private val state = b64(ByteArray(16).also(rng::fill))

    /** Open this in the browser. */
    val authorizeUrl: String = authUrl + "?" + form(
        "client_id" to client.clientId,
        "redirect_uri" to redirectUri,
        "response_type" to "code",
        "scope" to GoogleDriveProvider.SCOPE,
        "code_challenge" to b64(sha256(verifier.toByteArray())),
        "code_challenge_method" to "S256",
        "state" to state,
        "access_type" to "offline",
        "prompt" to "consent select_account",
    )

    /**
     * Wait for the browser to come back (up to [timeoutMs]) and answer it with [donePage]; the
     * code. Requests that aren't the redirect (a favicon) get a 404 and waiting goes on.
     *
     * Each connection is answered on its own thread: browsers open spare connections ahead of time
     * (preconnects) and send nothing on them, and one of those mustn't hold up the real redirect
     * queued behind it (the page then timed out and had to be reloaded).
     */
    fun waitForCode(timeoutMs: Int, donePage: (ok: Boolean, message: String) -> String): String {
        val result = java.util.concurrent.LinkedBlockingQueue<Result<String>>()
        val acceptor = Thread({
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    if (!server.isClosed) result.offer(Result.failure(CloudException.Transient("sign-in stopped (${e.message})")))
                    return@Thread
                }
                Thread({ answer(socket, donePage)?.let(result::offer) }, "sign-in-request").apply { isDaemon = true }.start()
            }
        }, "sign-in-listener").apply { isDaemon = true }
        acceptor.start()
        try {
            val r = result.poll(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
                ?: throw CloudException.Transient("the sign-in wasn't finished in time")
            return r.getOrThrow()
        } catch (e: InterruptedException) {
            throw CloudException.Transient("sign-in stopped")
        } finally {
            runCatching { server.close() }
        }
    }

    /** One browser connection: null when it wasn't the redirect (answered, waiting goes on). */
    private fun answer(socket: java.net.Socket, donePage: (ok: Boolean, message: String) -> String): Result<String>? = socket.use { s ->
        s.soTimeout = 15_000
        val line = runCatching { readRequestLine(s.getInputStream()) }.getOrNull() ?: return null
        val target = line.split(' ').getOrNull(1) ?: return null
        fun reply(status: String, html: String) {
            val body = html.toByteArray()
            runCatching {
                s.getOutputStream().apply {
                    write("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n".toByteArray())
                    write(body)
                    flush()
                }
            }
        }
        val path = target.substringBefore('?')
        if (path != "/" || !target.contains('?')) {
            reply("404 Not Found", "")
            return null
        }
        val q = runCatching {
            target.substringAfter('?').split('&').filter { it.isNotEmpty() }.associate {
                val (k, v) = (it.split('=', limit = 2) + "").take(2)
                URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
            }
        }.getOrElse { emptyMap() }
        if (q["state"] != state) {
            reply("400 Bad Request", donePage(false, "This sign-in page is out of date. Start again in the app."))
            return null
        }
        q["error"]?.let { err ->
            val msg = if (err == "access_denied") "Access wasn't allowed." else "Google said: ${err.filter { c -> c.isLetterOrDigit() || c == '_' }.take(60)}"
            reply("200 OK", donePage(false, msg))
            return Result.failure(CloudException.Denied(msg))
        }
        val code = q["code"]?.takeIf { it.isNotEmpty() && it.length < 2048 } ?: run {
            reply("400 Bad Request", donePage(false, "Google's answer had no code."))
            return Result.failure(CloudException.Corrupt("Google's answer had no code"))
        }
        reply("200 OK", donePage(true, "Signed in."))
        Result.success(code)
    }

    /** Trade the code for tokens; the refresh token (LightCraft's account `refresh_token`). */
    fun exchange(http: Http, code: String): String {
        val pairs = mutableListOf(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirectUri,
            "client_id" to client.clientId,
            "code_verifier" to verifier,
        )
        client.clientSecret?.let { pairs += "client_secret" to it }
        val r = http.send(
            "POST", tokenUrl,
            listOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"),
            ByteArraySource(form(*pairs.toTypedArray()).toByteArray()),
            maxResponse = 1L shl 20,
        )
        val o = runCatching { Json.parseToJsonElement(r.text).jsonObject }.getOrNull()
        if (r.status != 200) {
            val err = o?.get("error")?.jsonPrimitive?.content
            val desc = o?.get("error_description")?.jsonPrimitive?.content
            throw CloudException.Denied("Google didn't accept the sign-in (${listOfNotNull(err, desc).joinToString(": ").ifEmpty { "HTTP ${r.status}" }})")
        }
        return o?.get("refresh_token")?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
            ?: throw CloudException.Denied("Google gave no lasting sign-in (refresh token). Remove Shutterlink's access in your Google account's security settings and try again")
    }

    override fun close() {
        runCatching { server.close() }
    }

    private fun readRequestLine(input: java.io.InputStream): String? {
        val out = StringBuilder()
        while (out.length < 8192) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return out.toString().trimEnd('\r')
            out.append(c.toChar())
        }
        return null
    }

    private companion object {
        fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }
}

/**
 * A new LightCraft cloud library made from the phone: a vault with a fresh data key and one Google
 * Drive account, the app folder in My Drive, and the vault and account marker in it, as
 * LightCraft's `cloud.setup` + `cloud.signIn` + a backup would leave them. LightCraft opens it
 * later by restoring from that account with the passphrase.
 */
object NewLibrary {
    const val ACCOUNT_MARKER = "account.json"

    /** What's in the Drive account already: a LightCraft vault (to join instead), or nothing. */
    fun existingVault(provider: GoogleDriveProvider): ByteArray? {
        if (!provider.hasRoot()) return null
        val listed = provider.list(ObjectName.VAULT.value).firstOrNull { it.name == ObjectName.VAULT } ?: return null
        return provider.get(listed.remote, Vault.MAX_VAULT.toLong())
    }

    fun googleAccount(client: GoogleClient, refreshToken: String, label: String, tokenUrl: String = "https://oauth2.googleapis.com/token", api: String? = null): AccountSecret =
        AccountSecret(
            id = "acc-" + hex(ByteArray(6).also(Random.SECURE::fill)),
            provider = "gdrive",
            label = label,
            config = buildJsonObject {
                put("client_id", JsonPrimitive(client.clientId))
                client.clientSecret?.let { put("client_secret", JsonPrimitive(it)) }
                put("refresh_token", JsonPrimitive(refreshToken))
                put("folder", JsonPrimitive("LightCraft"))
                put("api", JsonPrimitive(api ?: "https://www.googleapis.com"))
                put("token_url", JsonPrimitive(tokenUrl))
            },
        )

    /** Make the library on [provider] (the account in [account]); the sealed vault. */
    @StorageManagerApi
    fun create(provider: GoogleDriveProvider, account: AccountSecret, passphrase: String, params: VaultParams = VaultParams.DEFAULT, rng: Random = Random.SECURE): ByteArray {
        if (passphrase.length < MIN_PASSPHRASE) throw CloudException.Unsupported("a passphrase of at least $MIN_PASSPHRASE characters")
        val vault = Vault(Key(ByteArray(32).also(rng::fill)), listOf(account))
        val sealed = vault.seal(passphrase, params, rng)
        provider.createRoot()
        if (existingVault(provider) != null) throw CloudException.Unsupported("this Google Drive already holds a LightCraft library")
        provider.put(ObjectName.parse(ACCOUNT_MARKER), ByteArraySource(buildJsonObject {
            put("format", JsonPrimitive("lightcraft-cloud-account"))
            put("id", JsonPrimitive(account.id))
        }.toString().toByteArray()))
        provider.put(ObjectName.VAULT, ByteArraySource(sealed))
        return sealed
    }

    /**
     * The library on [provider] opened with [passphrase], with the Google account it is (its
     * `account.json`, else the only one with this client) given the new [refreshToken]: a sign-in
     * that expired (an OAuth app in "Testing" ends them after 7 days) or was revoked works again.
     *
     * The library's other accounts ([others] opens them; null or a failure: left out) may hold a
     * newer vault, written by the library's manager (Shutterkeep) after it added or removed an
     * account: the renewal is made to the copy most of them hold ([VaultCopies.choose]), so its
     * accounts and its `removed` list are kept. The renewed vault is written to this Drive and to
     * every other account that can be reached. The sealed vault to connect with.
     */
    @StorageManagerApi
    fun renewSignIn(
        provider: GoogleDriveProvider,
        existing: ByteArray,
        passphrase: String,
        client: GoogleClient,
        refreshToken: String,
        rng: Random = Random.SECURE,
        params: VaultParams? = null,
        others: (AccountSecret) -> Provider? = { null },
    ): ByteArray {
        val vault = Vault.open(existing, passphrase)
        val marked = runCatching {
            val l = provider.list(ACCOUNT_MARKER).firstOrNull { it.name.value == ACCOUNT_MARKER } ?: return@runCatching null
            Json.parseToJsonElement(provider.get(l.remote, 4096).decodeToString()).jsonObject["id"]?.jsonPrimitive?.content
        }.getOrNull()
        fun sameClient(a: AccountSecret) = a.provider == "gdrive" && a.config["client_id"]?.jsonPrimitive?.content == client.clientId
        val target = vault.accounts.firstOrNull { it.id == marked && sameClient(it) }
            ?: vault.accounts.filter(::sameClient).singleOrNull()
            ?: return existing // signed in with another client than the library's: nothing to renew
        val reached = LinkedHashMap<String, Provider>()
        fun reach(accounts: List<AccountSecret>) = accounts.forEach { a ->
            if (a.id != target.id && a.id !in reached) runCatching { others(a) }.getOrNull()?.let { reached[a.id] = it }
        }
        reach(vault.accounts)
        val held = listOf(existing) + reached.values.mapNotNull { p -> runCatching { VaultCopies.read(p) }.getOrNull() }
        val choice = VaultCopies.choose(held, existing, vault, passphrase)
        val base = choice?.vault ?: vault
        LibraryLevel.checkWrite(base.requires)
        val inBase = base.accounts.firstOrNull { it.id == target.id }
        val renewed = inBase?.takeIf { it.config["refresh_token"]?.jsonPrimitive?.content != refreshToken }
            ?.let { it.copy(config = JsonObject(it.config + ("refresh_token" to JsonPrimitive(refreshToken)))) }
        // nothing to change: this account already has this sign-in (or the manager took it out)
        if (renewed == null && choice == null) return existing
        val sealed = if (renewed == null && choice!!.asIs) choice.from
        else (renewed?.let(base::withAccount) ?: base).seal(passphrase, params ?: VaultCopies.paramsOf(choice?.from ?: existing), rng)
        reach(base.accounts)
        // a Drive the manager took out of the library doesn't get the library's vault back
        if (inBase != null) provider.put(ObjectName.VAULT, ByteArraySource(sealed))
        for ((id, p) in reached) {
            if (base.accounts.none { it.id == id }) continue // removed from the library
            runCatching { p.put(ObjectName.VAULT, ByteArraySource(sealed)) } // unreachable now: it gets the manager's next copy
        }
        return sealed
    }

    const val MIN_PASSPHRASE = 10
}
