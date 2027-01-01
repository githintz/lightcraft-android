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
    /** It is at work, and looks at the library once more before it ends; until then at most (it says so again as it goes on). 0: it isn't. Null: it never said, being a worker from before it developed photos. */
    val awake: Long? = null,
    /** Its program knows the brackets of rolling client albums ([AutoMerge]) and develops merged photos with their own look. */
    val sets: Boolean = false,
    /** Its program knows the choices of a merge started by hand ([MergeSet.chosen], [MergeSet.replaces]). */
    val hand: Boolean = false,
    /** The rules its program checks a suggested panorama with ([PanoramaCheck.RULES]); 0: it can't. */
    val rules: Int = 0,
    val use: Boolean = true,
    val useAt: Long = 0,
    /** The server's own device id. */
    val device: String = "",
) {
    /** Merges are made on it: set up, and not switched off since. */
    val on: Boolean get() = start != null && (use || useAt < setAt)

    /** It develops photos for client albums too: its program is new enough. */
    val develops: Boolean get() = awake != null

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

/** How long the server says at a time that it is at work ([MergeServer.awake]): stopped in the middle, it is given up after that. */
const val SERVER_AWAKE_MS = 10L * 60 * 1000

/** How long a phone leaves a photo to be developed to the owner's server ([ClientAlbum.serverHas]). */
const val SERVER_DEVELOP_WAIT_MS = 10L * 60 * 1000

/** Whether it says at [now] that it is at work (no further ahead than it ever says: its clock may be wrong). */
fun MergeServer.awakeAt(now: Long): Boolean = on && (awake ?: 0) > now && awake!! <= now + 2 * SERVER_AWAKE_MS

/** The owner's [server] can develop [p]: one that develops merged photos is newer. */
private fun MergeServer.takes(p: ClientPhoto): Boolean = develops && (p.set == null || sets)

/**
 * Until when (ms) photo [p] of this album is left to the owner's [server]: [SERVER_DEVELOP_WAIT_MS]
 * after it was asked for, and as long as the server is at work, 6 hours at most. 0: not at all.
 */
fun ClientAlbum.serverHas(p: ClientPhoto, server: MergeServer?, now: Long): Long {
    val r = rolling?.takeIf { it.server } ?: return 0
    if (server?.on != true || !server.takes(p)) return 0
    // (paused, or given to the server only now: it couldn't begin before)
    val asked = maxOf(p.asked ?: 0, p.at, r.at)
    // a time far from here yet is a wrong clock's: not waited for
    if (asked > now + SERVER_DEVELOP_WAIT_MS) return 0
    val until = asked + SERVER_DEVELOP_WAIT_MS
    return if (server.awakeAt(now)) maxOf(until, minOf(server.awake!!, asked + MERGE_LEASE_MS)) else until
}

/**
 * Work on [set] can be left to this server: it is on, and its program knows what the set asks for. A panorama
 * nobody answered yet has to be checked by today's rules first: a server that can't do that would only
 * make a preview nobody is shown.
 */
fun MergeServer.takes(set: MergeSet): Boolean = on && !set.onPhone &&
    (set.auto == null || set.auto.server && sets) &&
    (hand || !set.chosen && set.replaces.isEmpty()) &&
    (set.kind != MergeKind.PANORAMA || set.decision != null || set.decisionAt > 0 || rules >= PanoramaCheck.RULES)

/** How long a phone leaves a set to the owner's server before making it itself. */
const val SERVER_WAIT_MS = 20L * 60 * 1000

/**
 * Until when (ms) a phone leaves [set] to the owner's server: [SERVER_WAIT_MS] after it was asked
 * for, or after the server last did something (it may have others to make first). 0: not at all.
 * A client waits for the bracket of a rolling album: that is left to it for [SERVER_DEVELOP_WAIT_MS], and
 * only when the album is developed there.
 */
fun MergeState.serverHas(set: MergeSet): Long {
    val s = server?.takeIf { it.takes(set) } ?: return 0
    val wait = if (set.auto != null) SERVER_DEVELOP_WAIT_MS else SERVER_WAIT_MS
    val asked = if (set.decision == MergeDecision.MERGE) set.decisionAt else maxOf(set.foundAt, set.decisionAt)
    val alive = sets.values.filter { it.workDevice == s.device }.maxOfOrNull { it.workAt } ?: 0
    return minOf(maxOf(asked, alive, s.seenAt) + wait, asked + MERGE_LEASE_MS)
}

/**
 * Whether the owner's server is at work at [now], as far as the library says. Before it ends it says that it
 * isn't any more, then reads what others saved: anything saved while this holds is found by it.
 */
fun MergeState.serverBusy(now: Long): Boolean {
    val s = server?.takeIf { it.on } ?: return false
    return s.awakeAt(now) || sets.values.any { it.work == MergeWork.MERGING && it.workDevice == s.device && now < it.workUntil }
}
