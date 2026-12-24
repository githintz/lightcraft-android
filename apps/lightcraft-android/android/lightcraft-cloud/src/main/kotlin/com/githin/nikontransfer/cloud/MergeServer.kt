package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

/**
 * The owner's own server for merges (`docs/STORAGE.md` › A server for merges): the worker as a job in
 * their Google Cloud project that sleeps until it is started. Its [start] is written into the
 * library by the server itself when it is set up, so the owner's apps can start it; [use] is the
 * owner's switch in Shutterkeep.
 */
data class MergeServer(
    /** How to start it; null in a record that only holds the switch. */
    val start: ServerStart? = null,
    val setAt: Long = 0,
    /** When it last did something. */
    val seenAt: Long = 0,
    val use: Boolean = true,
    val useAt: Long = 0,
    /** The server's own device id. */
    val device: String = "",
) {
    /** Merges are made on it: set up, and not switched off since. */
    val on: Boolean get() = start != null && (use || useAt < setAt)

    companion object {
        const val KEY = "server"
    }
}

/**
 * What starts the job: its name in Google Cloud, and the key of a service account that may do that
 * one thing (`roles/run.invoker` on this job; no photos, no library, no other part of the project).
 */
class ServerStart(val project: String, val region: String, val job: String, val account: String, val key: ByteArray) {
    init {
        // (they end up in an address)
        require(NAME.matches(project) && NAME.matches(region) && NAME.matches(job)) { "not a job's name" }
        require(ACCOUNT.matches(account)) { "not a service account" }
    }

    override fun equals(other: Any?) = other is ServerStart && project == other.project && region == other.region && job == other.job && account == other.account && key.contentEquals(other.key)
    override fun hashCode() = arrayOf(project, region, job, account).contentHashCode()
    override fun toString() = "ServerStart($region/$job)"

    companion object {
        private val NAME = Regex("[a-z][a-z0-9-]{0,62}")
        private val ACCOUNT = Regex("[a-z0-9-]{1,63}@[a-z0-9-]{1,63}\\.iam\\.gserviceaccount\\.com")

        /** From the key file `gcloud iam service-accounts keys create` writes. */
        fun of(project: String, region: String, job: String, keyFile: String): ServerStart {
            val o = Json.parseToJsonElement(keyFile).jsonObject
            fun text(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull ?: throw IllegalArgumentException("not a service account's key file: no $k")
            val pem = text("private_key").lineSequence().filter { !it.startsWith("-----") }.joinToString("").trim()
            return ServerStart(project, region, job, text("client_email"), Base64.getDecoder().decode(pem))
        }
    }
}

/** Starts the owner's merge server. Google's two addresses are fixed here: a record never names one. */
class ServerWake(private val http: Http = UrlConnectionHttp(15_000, 30_000), private val now: () -> Long = System::currentTimeMillis) {
    /**
     * Ask Google to start the job. Returns once it is starting (the merges take minutes).
     * [CloudException.Transient]: worth trying again; [CloudException.Denied]: the server has to be set up again.
     */
    fun wake(s: ServerStart) {
        val asked = "grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=" + assertion(s)
        val t = http.send("POST", TOKEN, listOf("Content-Type" to "application/x-www-form-urlencoded"), ByteArraySource(asked.toByteArray()), maxResponse = MAX)
        check(t, "sign in")
        val token = (json(t)?.get("access_token") as? JsonPrimitive)?.contentOrNull ?: throw CloudException.Transient("Google gave no access to start the server")
        val url = "https://run.googleapis.com/v2/projects/${s.project}/locations/${s.region}/jobs/${s.job}:run"
        val r = http.send("POST", url, listOf("Authorization" to "Bearer $token", "Content-Type" to "application/json"), ByteArraySource("{}".toByteArray()), maxResponse = MAX)
        check(r, "start")
    }

    private fun check(r: HttpResponse, what: String) {
        if (r.status in 200..299) return
        if (r.status == 429 || r.status >= 500) throw CloudException.Transient("Google Cloud is busy (HTTP ${r.status})")
        val why = json(r)?.let { o ->
            (o["error"] as? JsonObject)?.get("status")?.let { (it as? JsonPrimitive)?.contentOrNull } ?: (o["error"] as? JsonPrimitive)?.contentOrNull
        }
        throw CloudException.Denied("The server couldn't $what (HTTP ${r.status}${why?.let { ", $it" } ?: ""})")
    }

    private fun json(r: HttpResponse) = runCatching { Json.parseToJsonElement(r.text) as? JsonObject }.getOrNull()

    /** A short-lived note signed with the service account's key, which Google changes for an access token. */
    internal fun assertion(s: ServerStart): String {
        val at = now() / 1000
        fun part(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        val head = part("""{"alg":"RS256","typ":"JWT"}""".toByteArray())
        val body = part("""{"iss":"${s.account}","scope":"https://www.googleapis.com/auth/cloud-platform","aud":"$TOKEN","iat":${at - 30},"exp":${at + 600}}""".toByteArray())
        val signed = Signature.getInstance("SHA256withRSA").run {
            initSign(KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(s.key)))
            update("$head.$body".toByteArray())
            sign()
        }
        return "$head.$body.${part(signed)}"
    }

    private companion object {
        const val TOKEN = "https://oauth2.googleapis.com/token"
        const val MAX = 1L shl 20
    }
}

/** How long a phone leaves a set to the owner's server before making it itself. */
const val SERVER_WAIT_MS = 20L * 60 * 1000

/**
 * Until when (ms) a phone leaves [set] to the owner's server: [SERVER_WAIT_MS] after it was asked
 * for, or after the server last did something (it may have others to make first). 0: not at all.
 */
fun MergeState.serverHas(set: MergeSet): Long {
    val s = server?.takeIf { it.on } ?: return 0
    val asked = if (set.decision == MergeDecision.MERGE) set.decisionAt else maxOf(set.foundAt, set.decisionAt)
    val alive = sets.values.filter { it.workDevice == s.device }.maxOfOrNull { it.workAt } ?: 0
    return minOf(maxOf(asked, alive, s.seenAt) + SERVER_WAIT_MS, asked + MERGE_LEASE_MS)
}

/**
 * Whether the owner's server is merging a set at [now], as far as the library says. It saves the set as
 * done, reading what others saved, before it looks for the next: a set saved while this holds is found by it.
 */
fun MergeState.serverBusy(now: Long): Boolean {
    val s = server?.takeIf { it.on } ?: return false
    return sets.values.any { it.work == MergeWork.MERGING && it.workDevice == s.device && now < it.workUntil }
}
