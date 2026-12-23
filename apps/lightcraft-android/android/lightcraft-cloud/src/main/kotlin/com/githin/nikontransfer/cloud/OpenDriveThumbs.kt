package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * The thumbnails OpenDrive makes of the files it stores (up to 256 px, some 10 KB), from its REST
 * API (`docs/STORAGE.md` › Thumbnail packs): for photos with no preview inside, whose picture
 * would take a download of the whole file. Only reads: it signs in with the account's own user
 * name and password, lists the folder a photo is in, and gets the thumbnail.
 *
 * A sign-in refused (or one that needs a second step) isn't tried again: every later call throws
 * [CloudException.Unsupported] at once.
 */
class OpenDriveThumbs(
    private val user: String,
    private val password: String,
    private val http: Http,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val api: String = API,
) {
    @Volatile private var session: String? = null
    /** Why no more is asked of the API, once it refused. */
    @Volatile private var off: String? = null
    private var renewed = 0

    /** File ids by name, of the folders read last. */
    private val folders = object : LinkedHashMap<String, Map<String, String>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>) = size > FOLDERS_KEPT
    }
    private val reading = ConcurrentHashMap<String, Any>()

    /** The thumbnail of the file at [path] (names from the account's top), JPEG or WebP bytes; null when it has none. */
    fun picture(path: List<String>): ByteArray? {
        if (path.size < 2) return null
        val id = files(path.dropLast(1).joinToString("/"))[path.last()] ?: return null
        val r = signedIn { s -> get("$api/file/thumb.json/${enc(id)}?session_id=${enc(s)}", MAX_PICTURE) }
        // (a file without a thumbnail gets a PNG icon of its type)
        return r.body.takeIf { r.status == 200 && isPicture(it) }
    }

    private fun files(folder: String): Map<String, String> {
        synchronized(folders) { folders[folder] }?.let { return it }
        // one listing for all the photos of a folder waiting for it
        synchronized(reading.computeIfAbsent(folder) { Any() }) {
            synchronized(folders) { folders[folder] }?.let { return it }
            val found = signedIn { s -> post("$api/folder/idbypath.json", "session_id" to s, "path" to folder) }
            val id = if (found.status == 200) text(json(found), "FolderId") else null
            val names = HashMap<String, String>()
            if (id != null) {
                val r = signedIn { s -> get("$api/folder/list.json/${enc(s)}/${enc(id)}", MAX_LIST) }
                if (r.status == 200) for (f in json(r)["Files"] as? JsonArray ?: JsonArray(emptyList())) {
                    val o = f as? JsonObject ?: continue
                    names[text(o, "Name") ?: continue] = text(o, "FileId") ?: continue
                }
            }
            synchronized(folders) { folders[folder] = names }
            return names
        }
    }

    /** [call] with the session, signing in first when there is none, and once more when it ended. */
    private fun signedIn(call: (String) -> HttpResponse): HttpResponse {
        val s = signIn(null)
        val r = call(s)
        return if (r.status == 401) call(signIn(s)) else r
    }

    /** The session; a new one when there is none or it is [ended]. */
    @Synchronized
    private fun signIn(ended: String?): String {
        off?.let { throw CloudException.Unsupported(it) }
        session?.takeIf { it != ended }?.let { return it }
        if (ended != null && ++renewed > MAX_RENEWED) refuse("sessions keep ending")
        val r = post("$api/session/login.json", "username" to user, "passwd" to password)
        if (r.status != 200) refuse("the sign-in was refused (HTTP ${r.status})")
        val o = json(r)
        if (text(o, "Active2FA") == "1") refuse("the account asks for a second sign-in step")
        return (text(o, "SessionID")?.takeIf { it.length >= 8 } ?: refuse("no session")).also { session = it }
    }

    private fun refuse(why: String): Nothing {
        off = "OpenDrive's own thumbnails can't be used: $why"
        throw CloudException.Unsupported(off!!)
    }

    private fun get(url: String, max: Long) = send("GET", url, null, max)

    private fun post(url: String, vararg fields: Pair<String, String>) =
        send("POST", url, JsonObject(fields.associate { (k, v) -> k to JsonPrimitive(v) }).toString().toByteArray(Charsets.UTF_8), MAX_REPLY)

    private fun send(method: String, url: String, body: ByteArray?, max: Long): HttpResponse {
        var attempt = 0
        while (true) {
            val r = http.send(
                method, url,
                if (body != null) listOf("Content-Type" to "application/json") else emptyList(),
                body?.let { ByteArraySource(it) }, null, max,
            )
            if (r.status != 429 && r.status !in 500..504) return r
            if (attempt >= MAX_RETRIES) throw CloudException.Transient("OpenDrive's thumbnails: HTTP ${r.status}")
            sleep(1000L shl attempt++)
        }
    }

    private fun json(r: HttpResponse): JsonObject =
        runCatching { Json.parseToJsonElement(r.text).jsonObject }.getOrElse { throw CloudException.Transient("OpenDrive's thumbnails: a reply that can't be read") }

    private fun text(o: JsonObject, k: String): String? = (o[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    private fun isPicture(b: ByteArray): Boolean {
        fun at(i: Int, s: String) = b.size >= i + s.length && s.indices.all { b[i + it] == s[it].code.toByte() }
        return b.size > 100 && (at(0, "\u00FF\u00D8\u00FF") || (at(0, "RIFF") && at(8, "WEBP")))
    }

    companion object {
        const val API = "https://dev.opendrive.com/api/v1"
        /** OpenDrive's WebDAV host, whose accounts the API serves. */
        const val DAV_HOST = "webdav.opendrive.com"
        private const val MAX_PICTURE = 2L shl 20
        private const val MAX_LIST = 32L shl 20
        private const val MAX_REPLY = 1L shl 20
        private const val FOLDERS_KEPT = 64
        private const val MAX_RETRIES = 3
        /** Sessions that ended before no more are asked for (each is a sign-in on the account). */
        private const val MAX_RENEWED = 20

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}
