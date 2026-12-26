package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI

/** One Google account as the vault stores it (LightCraft's `GoogleDriveConfig`). */
data class GoogleDriveConfig(
    val clientId: String,
    val clientSecret: String?,
    val refreshToken: String,
    val folder: String = "LightCraft",
    val api: String = "https://www.googleapis.com",
    val tokenUrl: String = "https://oauth2.googleapis.com/token",
    /**
     * A short-lived access token used as it is, in place of signing in with [refreshToken] (which
     * is then empty): what a link code carries (code version 2), so the code goes dead within the hour.
     */
    val accessToken: String? = null,
) {
    override fun toString(): String = "GoogleDriveConfig(clientId=$clientId, folder=$folder, api=$api)"

    companion object {
        fun fromJson(o: JsonObject): GoogleDriveConfig {
            fun s(k: String) = o[k]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
            return GoogleDriveConfig(
                clientId = s("client_id") ?: throw CloudException.InvalidName("gdrive account settings: no client_id"),
                clientSecret = s("client_secret"),
                refreshToken = s("refresh_token") ?: if (s("access_token") != null) "" else throw CloudException.InvalidName("gdrive account settings: no refresh_token"),
                folder = s("folder") ?: "LightCraft",
                api = s("api") ?: "https://www.googleapis.com",
                tokenUrl = s("token_url") ?: "https://oauth2.googleapis.com/token",
                accessToken = s("access_token")?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

/**
 * Google Drive (REST v3), as LightCraft's `crates/cloud/src/gdrive.rs`: objects are files directly
 * in one app folder in My Drive (`LightCraft`), each named by its whole object name
 * (`blobs/ab/<id>.bin`, the `/` included); a [RemoteRef] is the Drive file id. Access is the
 * `drive.file` scope of the sign-in LightCraft made (its refresh token comes from the vault).
 *
 * Uploads up to 5 MiB are one multipart request; larger ones a resumable session sent in 8 MiB
 * chunks, resumed where Google says it stopped. Rate limits and server errors are retried.
 * Drive allows two files of one name: the oldest counts, as in LightCraft.
 */
class GoogleDriveProvider(
    config: GoogleDriveConfig,
    private val label: String,
    private val http: Http = UrlConnectionHttp(),
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val now: () -> Long = System::currentTimeMillis,
    private val chunk: Int = DEFAULT_CHUNK,
) : Provider {
    private val cfg = config
    private val api = config.api.trimEnd('/')
    private var access: Pair<String, Long>? = null
    private var folderId: String? = null

    init {
        require(chunk > 0 && chunk % CHUNK_UNIT == 0) { "chunks must be a multiple of $CHUNK_UNIT bytes" }
        for (u in listOf(api, config.tokenUrl)) {
            val uri = runCatching { URI(u) }.getOrElse { throw CloudException.InvalidName("Drive URL $u") }
            if (uri.scheme != "https" && !(uri.scheme == "http" && uri.host in LOCAL)) {
                throw CloudException.Denied("refusing to send Google credentials over plain http:// to another computer")
            }
            // Google's own addresses only (or this computer, for tests): a vault or link code naming
            // another server would otherwise send it the account's sign-in (audit #11)
            val host = uri.host?.lowercase().orEmpty()
            if (uri.scheme == "https" && host != "googleapis.com" && !host.endsWith(".googleapis.com") && host !in LOCAL) {
                throw CloudException.Denied("refusing to send Google credentials to $host, which isn't Google")
            }
        }
        if (config.clientId.isEmpty() || (config.refreshToken.isEmpty() && config.accessToken == null)) throw CloudException.Denied("not signed in to Google (no client id or refresh token)")
        if (config.folder.isBlank()) throw CloudException.InvalidName("Drive folder name")
    }

    override val info get() = ProviderInfo("gdrive", label, MAX_FILE_SIZE)

    /** An access token for this account now (Shutterkeep puts one in a link code). */
    @StorageManagerApi
    fun accessToken(): String = bearer()

    /**
     * End this account's sign-in for this library's Google client everywhere: every app and phone
     * that used it is signed out, and a new sign-in is needed. (Google ends all of a client's
     * sign-ins to one account together.) Fine when it had ended already.
     */
    @StorageManagerApi
    fun signOutEverywhere() {
        val url = cfg.tokenUrl.removeSuffix("/token") + "/revoke"
        var attempt = 0
        while (true) {
            val r = http.send(
                "POST", url, listOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"),
                ByteArraySource(form("token" to cfg.refreshToken).toByteArray()), maxResponse = 1L shl 20,
            )
            access = null
            if (r.status == 200) return
            val err = runCatching { Json.parseToJsonElement(r.text).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()
            if (r.status == 400 && err == "invalid_token") return // ended already
            if ((r.status == 429 || r.status >= 500) && attempt < MAX_RETRIES) {
                backoff(attempt++, r)
                continue
            }
            throw CloudException.Transient("Google didn't end the sign-in (HTTP ${r.status}${err?.let { ", $it" } ?: ""})")
        }
    }

    private fun bearer(): String {
        cfg.accessToken?.let { return it }
        access?.let { (t, until) -> if (now() < until) return t }
        val pairs = mutableListOf("grant_type" to "refresh_token", "refresh_token" to cfg.refreshToken, "client_id" to cfg.clientId)
        cfg.clientSecret?.let { pairs += "client_secret" to it }
        var attempt = 0
        while (true) {
            val r = http.send(
                "POST", cfg.tokenUrl,
                listOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"),
                ByteArraySource(form(*pairs.toTypedArray()).toByteArray()),
                maxResponse = 1L shl 20,
            )
            if (r.status == 200) {
                val o = runCatching { Json.parseToJsonElement(r.text).jsonObject }.getOrElse { throw CloudException.Corrupt("token reply") }
                val token = o["access_token"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() } ?: throw CloudException.Corrupt("token reply without an access token")
                val life = (o["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600).coerceIn(0, 86_400) - 60
                access = token to now() + life * 1000
                return token
            }
            if ((r.status == 429 || r.status >= 500) && attempt < MAX_RETRIES) {
                backoff(attempt++, r)
                continue
            }
            val err = runCatching { Json.parseToJsonElement(r.text).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()
            throw if (err == "invalid_grant") {
                CloudException.Denied("Google sign-in for \"$label\" has expired or was revoked. Sign in to it again in Shutterkeep (Settings › Storage, the account, Sign in again)")
            } else {
                CloudException.Denied("Google sign-in failed (HTTP ${r.status}${err?.let { ", $it" } ?: ""})")
            }
        }
    }

    private fun backoff(attempt: Int, r: HttpResponse?) {
        val server = r?.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000) ?: 0
        sleep(maxOf(1000L shl minOf(attempt, 6), server).coerceAtMost(60_000))
    }

    /** An authorized call: a rejected token is refreshed once; rate limits, server and network errors are retried. */
    private fun call(
        what: String,
        method: String,
        url: String,
        headers: List<Pair<String, String>> = emptyList(),
        body: ByteSource? = null,
        range: LongRange? = null,
        maxResponse: Long = META_MAX,
        onSent: (Long) -> Unit = {},
    ): HttpResponse {
        var refreshed = false
        var attempt = 0
        while (true) {
            val r = try {
                http.send(method, url, headers + ("Authorization" to "Bearer ${bearer()}"), body, range, maxResponse, onSent)
            } catch (e: CloudException.Transient) {
                if (attempt >= MAX_RETRIES) throw e
                backoff(attempt++, null)
                continue
            }
            when {
                r.status == 401 && !refreshed -> { access = null; refreshed = true }
                (r.status == 429 || r.status in 500..504) && attempt < MAX_RETRIES -> backoff(attempt++, r)
                r.status == 403 && isRateLimit(r) && attempt < MAX_RETRIES -> backoff(attempt++, r)
                r.status == 403 -> throw driveError(what, r)
                else -> return r
            }
        }
    }

    private fun isRateLimit(r: HttpResponse): Boolean = reasons(r).any { it == "rateLimitExceeded" || it == "userRateLimitExceeded" }

    private fun reasons(r: HttpResponse): List<String> = runCatching {
        Json.parseToJsonElement(r.text).jsonObject["error"]!!.jsonObject["errors"]!!.jsonArray.mapNotNull { it.jsonObject["reason"]?.jsonPrimitive?.content }
    }.getOrDefault(emptyList())

    private fun driveError(what: String, r: HttpResponse): CloudException {
        val message = runCatching { Json.parseToJsonElement(r.text).jsonObject["error"]!!.jsonObject["message"]!!.jsonPrimitive.content }
            .getOrNull()?.filterNot(Char::isISOControl)?.take(200).orEmpty()
        val detail = if (message.isEmpty()) "$what: HTTP ${r.status}" else "$what: $message"
        if ("storageQuotaExceeded" in reasons(r)) return CloudException.QuotaExceeded("the Google Drive \"$label\" is full")
        return when (r.status) {
            404 -> CloudException.NotFound(detail)
            401, 403 -> CloudException.Denied(detail)
            413 -> CloudException.TooLarge(0, 0)
            in 500..599, 429, 408 -> CloudException.Transient(detail)
            else -> CloudException.Transient(detail)
        }
    }

    private fun json(what: String, r: HttpResponse): JsonObject {
        if (r.status != 200) throw driveError(what, r)
        return runCatching { Json.parseToJsonElement(r.text).jsonObject }.getOrElse { throw CloudException.Corrupt("$what: Drive reply") }
    }

    private fun fileId(what: String, r: HttpResponse): String =
        checkId(json(what, r)["id"]?.jsonPrimitive?.content ?: throw CloudException.Corrupt("$what: no file id"))

    /** The oldest file matching a search, if any. */
    private fun firstMatch(q: String): String? {
        val url = "$api/drive/v3/files?" + form("q" to q, "fields" to "files(id)", "orderBy" to "createdTime", "pageSize" to "1", "spaces" to "drive")
        val files = json("search", call("search", "GET", url))["files"]?.jsonArray ?: return null
        return files.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content?.let(::checkId)
    }

    /**
     * The app folder's id. Unlike LightCraft it is never created here: a missing folder means the
     * account isn't LightCraft's (or is another Google account), and photos must not go elsewhere.
     */
    fun root(): String {
        folderId?.let { return it }
        val q = "name = ${quote(cfg.folder)} and mimeType = ${quote(FOLDER_MIME)} and 'root' in parents and trashed = false"
        val id = firstMatch(q) ?: throw CloudException.NotFound(
            "no \"${cfg.folder}\" folder in the Google Drive \"$label\" (LightCraft makes it when the account is added)",
        )
        folderId = id
        return id
    }

    /** Whether the app folder is there. */
    fun hasRoot(): Boolean = try {
        root()
        true
    } catch (e: CloudException.NotFound) {
        false
    }

    /** The app folder, made when it isn't there: only when setting up a new library from the phone. */
    fun createRoot(): String {
        if (hasRoot()) return root()
        val meta = buildJsonObject {
            put("name", JsonPrimitive(cfg.folder))
            put("mimeType", JsonPrimitive(FOLDER_MIME))
            put("parents", JsonArray(listOf(JsonPrimitive("root"))))
        }.toString()
        val r = call("create folder", "POST", "$api/drive/v3/files?fields=id", listOf("Content-Type" to "application/json; charset=UTF-8"), ByteArraySource(meta.toByteArray()))
        return fileId("create folder", r).also { folderId = it }
    }

    /** The signed-in account's address, for its label; null when Google doesn't say. */
    fun userEmail(): String? = runCatching {
        json("account", call("account", "GET", "$api/drive/v3/about?fields=user(emailAddress)"))["user"]?.jsonObject?.get("emailAddress")?.jsonPrimitive?.content
    }.getOrNull()?.filterNot(Char::isISOControl)?.take(200)?.ifEmpty { null }

    override fun quota(): Quota {
        val o = json("storage quota", call("storage quota", "GET", "$api/drive/v3/about?fields=storageQuota"))
        val q = o["storageQuota"]?.jsonObject ?: JsonObject(emptyMap())
        fun num(k: String) = q[k]?.jsonPrimitive?.content?.trim()?.toLongOrNull()
        return Quota(num("limit"), num("usage") ?: 0)
    }

    private fun find(name: ObjectName): String? = firstFile("name = ${quote(name.value)} and ${quote(root())} in parents and trashed = false")?.first

    /** The oldest file [q] matches: its id and size (null when Drive gives none). */
    private fun firstFile(q: String): Pair<String, Long?>? {
        val url = "$api/drive/v3/files?" + form("q" to q, "fields" to "files(id,size)", "orderBy" to "createdTime", "pageSize" to "1", "spaces" to "drive")
        val f = json("search", call("search", "GET", url))["files"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
        val id = f["id"]?.jsonPrimitive?.content?.let(::checkId) ?: return null
        return id to f["size"]?.jsonPrimitive?.content?.toLongOrNull()
    }

    override fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef {
        if (data.size > MAX_FILE_SIZE) throw CloudException.TooLarge(data.size, MAX_FILE_SIZE)
        val folder = root()
        val found = firstFile("name = ${quote(name.value)} and ${quote(folder)} in parents and trashed = false")
        val existing = found?.first
        if (existing != null && name.blobId() != null && found.second == data.size) {
            // the same content is already there (blobs are named by it, and the stored copy is the
            // right size: a cut-short or planted one of another size is replaced, audit #12)
            onProgress(data.size)
            return RemoteRef(existing)
        }
        val meta = buildJsonObject {
            put("name", JsonPrimitive(name.value))
            put("parents", JsonArray(listOf(JsonPrimitive(folder))))
            put("mimeType", JsonPrimitive(OCTET))
        }.toString()
        val id = (if (data.size <= MULTIPART_MAX) uploadMultipart(meta, data, OCTET) else null) ?: uploadResumable(meta, data, OCTET, onProgress)
        onProgress(data.size)
        if (existing != null) {
            // a replaced object: the new copy stays, the older one goes (list() takes the oldest)
            runCatching { delete(RemoteRef(existing)) }
        }
        return RemoteRef(checkId(id))
    }

    /** One request with metadata and bytes; null if the bytes happen to contain the part boundary. */
    private fun uploadMultipart(meta: String, data: ByteSource, mime: String): String? {
        val bytes = data.readAll()
        val boundary = "lightcraft-" + hex(sha256(bytes).copyOf(16))
        if (indexOf(bytes, boundary.toByteArray()) >= 0) return null
        val out = java.io.ByteArrayOutputStream(bytes.size + 512)
        out.write("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n".toByteArray())
        out.write("--$boundary\r\nContent-Type: $mime\r\n\r\n".toByteArray())
        out.write(bytes)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        val r = call(
            "upload", "POST", "$api/upload/drive/v3/files?uploadType=multipart&fields=id",
            listOf("Content-Type" to "multipart/related; boundary=$boundary"), ByteArraySource(out.toByteArray()),
        )
        return fileId("upload", r)
    }

    private fun uploadResumable(meta: String, data: ByteSource, mime: String, onProgress: (Long) -> Unit): String {
        val total = data.size
        val start = call(
            "start upload", "POST", "$api/upload/drive/v3/files?uploadType=resumable&fields=id",
            listOf(
                "Content-Type" to "application/json; charset=UTF-8",
                "X-Upload-Content-Type" to mime,
                "X-Upload-Content-Length" to total.toString(),
            ),
            ByteArraySource(meta.toByteArray()),
        )
        if (start.status != 200) throw driveError("start upload", start)
        val session = start.header("Location") ?: throw CloudException.Corrupt("upload session without an address")
        // the session address carries the right to write: it must be on the API's server
        val a = URI(api)
        val s = runCatching { URI(session) }.getOrElse { throw CloudException.Corrupt("upload session address") }
        if (s.scheme != a.scheme || s.host != a.host || s.port != a.port) throw CloudException.Corrupt("upload session on another server: ${s.host}")

        var offset = 0L
        var failures = 0
        var ask = false
        val maxRequests = (total / chunk + 1) * 8 + 64
        var requests = 0L
        while (true) {
            if (++requests > maxRequests) throw CloudException.Transient("the upload stopped making progress")
            val asking = ask || offset >= total
            val r = try {
                if (asking) {
                    http.send("PUT", session, listOf("Content-Range" to "bytes */$total"), null, null, META_MAX)
                } else {
                    val end = minOf(offset + chunk, total)
                    val base = offset
                    http.send("PUT", session, listOf("Content-Range" to "bytes $offset-${end - 1}/$total"), data, offset until end, META_MAX) {
                        onProgress(base + it)
                    }
                }
            } catch (e: CloudException.Transient) {
                if (++failures > MAX_RETRIES) throw e
                backoff(failures - 1, null)
                ask = true
                continue
            }
            ask = false
            when (r.status) {
                200, 201 -> return fileId("upload", r)
                308 -> {
                    val next = r.header("Range")?.let { h ->
                        h.trim().removePrefix("bytes=0-").takeIf { it != h.trim() }?.trim()?.toLongOrNull()?.plus(1)
                            ?: throw CloudException.Corrupt("upload Range header ${h.take(40)}")
                    } ?: 0L
                    if (next > total) throw CloudException.Corrupt("Google holds $next bytes of a $total-byte upload")
                    if (next > offset) {
                        failures = 0
                    } else if (!asking || next >= total) {
                        if (++failures > MAX_RETRIES) throw CloudException.Transient("the upload stopped making progress")
                        backoff(failures - 1, null)
                    }
                    offset = next
                    onProgress(offset)
                }
                404, 410 -> throw CloudException.Transient("the upload session expired; try again")
                429, 500, 502, 503, 504 -> {
                    if (++failures > MAX_RETRIES) throw driveError("upload", r)
                    backoff(failures - 1, r)
                    ask = true
                }
                else -> throw driveError("upload", r)
            }
        }
    }

    // ---- plain files: ordinary Drive folders and files outside the app folder, which the user
    // can open in Drive itself. With the drive.file scope only what this OAuth client made is seen.

    /** A file or folder in an ordinary Drive folder. */
    data class PlainItem(val id: String, val name: String, val size: Long, val folder: Boolean, val md5: String? = null)

    /** What's in the folder [parent] ("root": the top of My Drive), every page. */
    fun plainChildren(parent: String): List<PlainItem> {
        val q = "${quote(checkId(parent))} in parents and trashed = false"
        val out = ArrayList<PlainItem>()
        var page: String? = null
        var pages = 0
        while (true) {
            if (++pages > MAX_LISTED / 100) throw CloudException.Transient("too many listing pages from Google Drive")
            val params = mutableListOf("q" to q, "fields" to "nextPageToken,files(id,name,size,mimeType,md5Checksum)", "orderBy" to "createdTime", "pageSize" to "1000", "spaces" to "drive")
            page?.let { params += "pageToken" to it }
            val o = json("list", call("list", "GET", "$api/drive/v3/files?" + form(*params.toTypedArray())))
            for (f in o["files"]?.jsonArray.orEmpty()) {
                val fo = f.jsonObject
                val id = runCatching { checkId(fo["id"]!!.jsonPrimitive.content) }.getOrNull() ?: continue
                val name = fo["name"]?.jsonPrimitive?.content ?: continue
                out += PlainItem(
                    id, name, fo["size"]?.jsonPrimitive?.content?.trim()?.toLongOrNull() ?: 0,
                    fo["mimeType"]?.jsonPrimitive?.content == FOLDER_MIME,
                    fo["md5Checksum"]?.jsonPrimitive?.content?.lowercase()?.takeIf { it.length == 32 },
                )
            }
            val next = o["nextPageToken"]?.jsonPrimitive?.content
            if (next.isNullOrEmpty() || next.length > 4096) return out
            page = next
        }
    }

    /** The folder [name] in [parent] ("root": the top of My Drive), made when it isn't there (the oldest of several counts). */
    fun plainFolder(parent: String, name: String): String {
        firstMatch("name = ${quote(name)} and mimeType = ${quote(FOLDER_MIME)} and ${quote(checkId(parent))} in parents and trashed = false")?.let { return it }
        val meta = buildJsonObject {
            put("name", JsonPrimitive(name))
            put("mimeType", JsonPrimitive(FOLDER_MIME))
            put("parents", JsonArray(listOf(JsonPrimitive(parent))))
        }.toString()
        val r = call("create folder", "POST", "$api/drive/v3/files?fields=id", listOf("Content-Type" to "application/json; charset=UTF-8"), ByteArraySource(meta.toByteArray()))
        return fileId("create folder", r)
    }

    /** Move a plain file to Drive's trash (the user can restore it there for 30 days). */
    fun plainTrash(id: String) {
        // HttpURLConnection can't send PATCH; Google's APIs take the method override
        val r = call(
            "trash", "POST", "$api/drive/v3/files/${checkId(id)}?fields=id",
            listOf("Content-Type" to "application/json; charset=UTF-8", "X-HTTP-Method-Override" to "PATCH"),
            ByteArraySource("""{"trashed":true}""".toByteArray()),
        )
        if (r.status != 200 && r.status != 404) throw driveError("trash", r)
    }

    /** A new file [name] in [parent] holding [data], typed [mime] so Drive can preview it; its id. [more]: other fields of it. */
    fun plainUpload(
        parent: String, name: String, mime: String, data: ByteSource, more: Map<String, JsonElement> = emptyMap(), onProgress: (Long) -> Unit = {},
    ): String {
        if (data.size > MAX_FILE_SIZE) throw CloudException.TooLarge(data.size, MAX_FILE_SIZE)
        val meta = buildJsonObject {
            put("name", JsonPrimitive(name))
            put("parents", JsonArray(listOf(JsonPrimitive(checkId(parent)))))
            put("mimeType", JsonPrimitive(mime))
            more.forEach { (k, v) -> put(k, v) }
        }.toString()
        val id = (if (data.size <= MULTIPART_MAX) uploadMultipart(meta, data, mime) else null) ?: uploadResumable(meta, data, mime, onProgress)
        onProgress(data.size)
        return checkId(id)
    }

    private val plainFolders = java.util.concurrent.ConcurrentHashMap<String, String>()

    override val plainFiles: Boolean get() = true

    /** A plain copy in ordinary My Drive folders (made as needed); Drive keeps same-named files apart, so nothing is replaced. */
    override fun putPlain(path: List<String>, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef {
        return RemoteRef(plainInto(path, data, emptyMap(), onProgress))
    }

    private fun plainInto(path: List<String>, data: ByteSource, more: Map<String, JsonElement>, onProgress: (Long) -> Unit): String {
        PlainPath.check(path)
        var parent = "root"
        var key = ""
        for (seg in path.dropLast(1)) {
            key += "/" + seg
            val p = parent
            // (one at a time: two files at once would each make the folder, and Drive keeps both)
            parent = plainFolders[key] ?: synchronized(plainFolders) { plainFolders[key] ?: plainFolder(p, seg).also { plainFolders[key] = it } }
        }
        return try {
            plainUpload(parent, path.last(), PlainDrive.mimeType(path.last()), data, more, onProgress)
        } catch (e: CloudException.NotFound) {
            plainFolders.clear() // a folder was removed meanwhile; the next try makes it again
            throw CloudException.Transient("a folder for ${path.last()} was removed on Google Drive")
        }
    }

    override fun putCopy(path: List<String>, data: ByteSource, tag: String, md5: () -> String?): RemoteRef {
        val id = plainInto(path, data, mapOf("appProperties" to JsonObject(mapOf(MARKED to JsonPrimitive("1"), MARK to JsonPrimitive(tag)))), {})
        val sent = md5()
        val o = json("check", call("check", "GET", "$api/drive/v3/files/$id?fields=md5Checksum,size"))
        val size = o["size"]?.jsonPrimitive?.content?.toLongOrNull()
        val got = o["md5Checksum"]?.jsonPrimitive?.content
        if (size != data.size || sent == null || got != null && !got.equals(sent, ignoreCase = true)) {
            runCatching { plainTrash(id) }
            throw CloudException.Corrupt("${path.last()} didn't arrive on Google Drive as it was sent")
        }
        return RemoteRef(id)
    }

    override fun copiesSince(ms: Long): List<MarkedCopy> {
        val out = ArrayList<MarkedCopy>()
        val since = java.time.Instant.ofEpochMilli(maxOf(0, ms)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
        pages("appProperties has { key='$MARKED' and value='1' } and createdTime > '$since' and trashed = false", "files(id,size,appProperties)") { f ->
            val tag = (f["appProperties"] as? JsonObject)?.get(MARK)?.jsonPrimitive?.content ?: return@pages
            val size = f["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@pages
            out += MarkedCopy(tag, RemoteRef(checkId(f.getValue("id").jsonPrimitive.content)), size)
        }
        return out
    }

    /** A plain file moved to [to] (its folders made as needed) and renamed; Drive keeps same-named files apart. Its id stays. */
    override fun movePlain(from: RemoteRef, to: List<String>): RemoteRef {
        PlainPath.check(to)
        val id = checkId(from.key)
        var parent = "root"
        var key = ""
        for (seg in to.dropLast(1)) {
            key += "/" + seg
            val p = parent
            parent = plainFolders[key] ?: plainFolder(p, seg).also { plainFolders[key] = it }
        }
        val now = json("move", call("move", "GET", "$api/drive/v3/files/$id?fields=parents"))["parents"]?.jsonArray
            ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty()
        val params = buildList {
            if (parent !in now) {
                add("addParents" to parent)
                if (now.isNotEmpty()) add("removeParents" to now.joinToString(","))
            }
            add("fields" to "id")
        }
        val body = buildJsonObject { put("name", JsonPrimitive(to.last())) }.toString()
        // HttpURLConnection can't send PATCH; Google's APIs take the method override
        val r = call(
            "move", "POST", "$api/drive/v3/files/$id?" + form(*params.toTypedArray()),
            listOf("Content-Type" to "application/json; charset=UTF-8", "X-HTTP-Method-Override" to "PATCH"),
            ByteArraySource(body.toByteArray()),
        )
        if (r.status == 404) {
            plainFolders.clear()
            throw CloudException.NotFound(from.key)
        }
        if (r.status != 200) throw driveError("move", r)
        return from
    }

    // ---- client albums: ordinary folders of copies, shared by a link (or with some people)

    @StorageManagerApi
    override fun clientSharing(): ClientSharing = GoogleSharing()

    /** A change to file or folder [id]; false when it is gone. (HttpURLConnection can't send PATCH; Google's APIs take the override.) */
    private fun patch(what: String, path: String, change: JsonObject): Boolean {
        val r = call(
            what, "POST", "$api/drive/v3/files/$path",
            listOf("Content-Type" to "application/json; charset=UTF-8", "X-HTTP-Method-Override" to "PATCH"),
            ByteArraySource(change.toString().toByteArray()),
        )
        if (r.status == 404) return false
        if (r.status != 200) throw driveError(what, r)
        return true
    }

    @StorageManagerApi
    private inner class GoogleSharing : ClientSharing {
        override fun clientFolder(name: String, tag: String, known: String?): String {
            if (known != null) {
                val r = call("client folder", "GET", "$api/drive/v3/files/${checkId(known)}?fields=id,trashed")
                if (r.status == 200) {
                    if (json("client folder", r)["trashed"]?.jsonPrimitive?.content != "true") return known
                } else if (r.status != 404) {
                    throw driveError("client folder", r)
                }
            }
            val found = firstMatch(
                "appProperties has { key='$CLIENT' and value=${quote(tag)} } and mimeType = ${quote(FOLDER_MIME)} and trashed = false",
            )
            if (found != null) return found
            val meta = buildJsonObject {
                put("name", JsonPrimitive(name))
                put("mimeType", JsonPrimitive(FOLDER_MIME))
                put("parents", JsonArray(listOf(JsonPrimitive(plainFolder("root", CLIENT_FOLDERS)))))
                put("appProperties", JsonObject(mapOf(CLIENT to JsonPrimitive(tag))))
            }.toString()
            val r = call("client folder", "POST", "$api/drive/v3/files?fields=id", listOf("Content-Type" to "application/json; charset=UTF-8"), ByteArraySource(meta.toByteArray()))
            return fileId("client folder", r)
        }

        override fun renameClientFolder(id: String, name: String) {
            if (!patch("rename", "${checkId(id)}?fields=id", JsonObject(mapOf("name" to JsonPrimitive(name))))) throw CloudException.NotFound("the client folder")
        }

        override fun clientCopies(id: String): List<SharedCopy> {
            val out = ArrayList<SharedCopy>()
            pages("${quote(checkId(id))} in parents and trashed = false", "files(id,name,size,appProperties)") { f ->
                val file = runCatching { checkId(f["id"]!!.jsonPrimitive.content) }.getOrNull() ?: return@pages
                out += SharedCopy(
                    file, f["name"]?.jsonPrimitive?.content.orEmpty(), f["size"]?.jsonPrimitive?.content?.trim()?.toLongOrNull() ?: 0,
                    (f["appProperties"] as? JsonObject)?.get(COPY)?.jsonPrimitive?.content,
                )
            }
            return out
        }

        override fun putClientCopy(id: String, name: String, mime: String, tag: String, download: Boolean, data: ByteSource, onProgress: (Long) -> Unit): String {
            val more = buildMap {
                put("appProperties", JsonObject(mapOf(COPY to JsonPrimitive(tag))))
                if (!download) put(NO_DOWNLOAD, JsonPrimitive(true))
            }
            return plainUpload(id, name, mime, data, more, onProgress)
        }

        override fun setClientDownload(file: String, download: Boolean) {
            patch("downloads", "${checkId(file)}?fields=id", JsonObject(mapOf(NO_DOWNLOAD to JsonPrimitive(!download))))
        }

        override fun shareClientFolder(id: String, people: List<String>, end: Long?): String {
            val folder = checkId(id)
            val wanted = people.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            val had = permissions(folder)
            // first those who may no longer open it
            for (p in had) if (p.type == "anyone" && wanted.isNotEmpty() || p.type != "anyone" && p.email !in wanted) removePermission(folder, p.id)
            if (wanted.isEmpty()) {
                if (had.none { it.type == "anyone" }) {
                    addPermission(folder, mapOf("type" to "anyone", "role" to "reader"), "Google wouldn't share the folder")
                }
            } else {
                for (who in wanted) {
                    val p = had.firstOrNull { it.email == who }?.id
                        ?: addPermission(folder, mapOf("type" to "user", "role" to "reader", "emailAddress" to who), "Google couldn't share it with $who. It needs a Google account")
                    // Google can end a person's access itself (not a link's); the phone ends it in any case
                    if (end != null) runCatching {
                        patch("end date", "$folder/permissions/$p?fields=id", JsonObject(mapOf("role" to JsonPrimitive("reader"), "expirationTime" to JsonPrimitive(java.time.Instant.ofEpochMilli(end).toString()))))
                    } else runCatching {
                        patch("end date", "$folder/permissions/$p?fields=id&removeExpiration=true", JsonObject(mapOf("role" to JsonPrimitive("reader"))))
                    }
                }
            }
            val o = json("link", call("link", "GET", "$api/drive/v3/files/$folder?fields=webViewLink"))
            return o["webViewLink"]?.jsonPrimitive?.content?.takeIf { it.startsWith("https://") } ?: "https://drive.google.com/drive/folders/$folder"
        }

        override fun unshareClientFolder(id: String) {
            val folder = checkId(id)
            for (p in permissions(folder)) removePermission(folder, p.id)
        }

        override fun deleteClientCopy(file: String) = delete(RemoteRef(file))

        override fun dropClientFolder(id: String) = plainTrash(id)

        /** Who can open [folder] besides its owner; empty when it is gone. */
        private fun permissions(folder: String): List<Permission> {
            val out = ArrayList<Permission>()
            var page: String? = null
            repeat(100) {
                val params = mutableListOf("fields" to "nextPageToken,permissions(id,type,role,emailAddress)", "pageSize" to "100")
                page?.let { params += "pageToken" to it }
                val r = call("sharing", "GET", "$api/drive/v3/files/$folder/permissions?" + form(*params.toTypedArray()))
                if (r.status == 404) return out
                val o = json("sharing", r)
                for (p in o["permissions"]?.jsonArray.orEmpty()) {
                    val po = p.jsonObject
                    if (po["role"]?.jsonPrimitive?.content == "owner") continue
                    out += Permission(checkId(po["id"]!!.jsonPrimitive.content), po["type"]?.jsonPrimitive?.content.orEmpty(), po["emailAddress"]?.jsonPrimitive?.content?.lowercase())
                }
                page = o["nextPageToken"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() } ?: return out
            }
            return out
        }

        private fun addPermission(folder: String, who: Map<String, String>, refused: String): String {
            // the user sends the link; Google sends nobody an email
            val query = if (who["type"] == "user") "fields=id&sendNotificationEmail=false" else "fields=id"
            val r = try {
                call(
                    "share", "POST", "$api/drive/v3/files/$folder/permissions?$query",
                    listOf("Content-Type" to "application/json; charset=UTF-8"), ByteArraySource(JsonObject(who.mapValues { JsonPrimitive(it.value) }).toString().toByteArray()),
                )
            } catch (e: CloudException.Denied) {
                throw CloudException.Denied(refused)
            }
            if (r.status == 400) throw CloudException.Denied(refused)
            return fileId("share", r)
        }

        private fun removePermission(folder: String, id: String) {
            val r = call("stop sharing", "DELETE", "$api/drive/v3/files/$folder/permissions/$id")
            if (r.status !in setOf(200, 204, 404)) throw driveError("stop sharing", r)
        }
    }

    private class Permission(val id: String, val type: String, val email: String?)

    /** Every file [q] matches, page by page. */
    private fun pages(q: String, fields: String, each: (JsonObject) -> Unit) {
        var page: String? = null
        repeat(MAX_LISTED / 100) {
            val params = mutableListOf("q" to q, "fields" to "nextPageToken,$fields", "orderBy" to "createdTime", "pageSize" to "1000", "spaces" to "drive")
            page?.let { params += "pageToken" to it }
            val o = json("list", call("list", "GET", "$api/drive/v3/files?" + form(*params.toTypedArray())))
            o["files"]?.jsonArray.orEmpty().forEach { each(it.jsonObject) }
            page = o["nextPageToken"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() && it.length <= 4096 } ?: return
        }
        throw CloudException.Transient("too many listing pages from Google Drive")
    }

    override fun get(remote: RemoteRef, maxLen: Long): ByteArray {
        val id = checkId(remote.key)
        val r = call("download", "GET", "$api/drive/v3/files/$id?alt=media", maxResponse = maxLen)
        if (r.status != 200) throw driveError("download", r)
        return r.body
    }

    /** Part of a file (an HTTP Range request); a server that sends the whole file anyway is cut to the range. */
    override fun getRange(remote: RemoteRef, offset: Long, length: Int, maxLen: Long): ByteArray {
        require(offset >= 0 && length >= 0) { "bad range" }
        if (length == 0) return ByteArray(0)
        val id = checkId(remote.key)
        val last = offset + length - 1
        val r = call("download", "GET", "$api/drive/v3/files/$id?alt=media", listOf("Range" to "bytes=$offset-$last"), maxResponse = maxLen)
        return when (r.status) {
            206 -> {
                val start = r.header("Content-Range")?.let { Regex("""bytes (\d+)-(\d+)/(\d+|\*)""").matchEntire(it.trim()) }?.groupValues?.get(1)?.toLongOrNull()
                if (start != offset) throw CloudException.Corrupt("download: Drive answered another range (${r.header("Content-Range")?.take(60)})")
                if (r.body.size > length) throw CloudException.Corrupt("download: Drive sent more than the range")
                r.body
            }
            200 -> if (offset >= r.body.size) ByteArray(0) else r.body.copyOfRange(offset.toInt(), minOf(r.body.size.toLong(), offset + length).toInt())
            416 -> ByteArray(0)
            else -> throw driveError("download", r)
        }
    }

    override fun delete(remote: RemoteRef) {
        val id = checkId(remote.key)
        val r = call("delete", "DELETE", "$api/drive/v3/files/$id")
        if (r.status !in setOf(200, 204, 404)) throw driveError("delete", r)
    }

    override fun list(prefix: String): List<Listed> {
        val folder = root()
        // Drive matches `name contains` by prefix; names are checked again below
        val q = "${quote(folder)} in parents and trashed = false" + if (prefix.isNotEmpty()) " and name contains ${quote(prefix)}" else ""
        val out = LinkedHashMap<String, Listed>()
        var page: String? = null
        var pages = 0
        while (true) {
            if (++pages > MAX_LISTED / 100) throw CloudException.Transient("too many listing pages from Google Drive")
            val params = mutableListOf(
                "q" to q, "fields" to "nextPageToken,files(id,name,size)", "orderBy" to "createdTime", "pageSize" to "1000", "spaces" to "drive",
            )
            page?.let { params += "pageToken" to it }
            val o = json("list", call("list", "GET", "$api/drive/v3/files?" + form(*params.toTypedArray())))
            for (f in o["files"]?.jsonArray.orEmpty()) {
                val fo = f.jsonObject
                val name = ObjectName.parseOrNull(fo["name"]?.jsonPrimitive?.content ?: continue) ?: continue
                val id = runCatching { checkId(fo["id"]!!.jsonPrimitive.content) }.getOrNull() ?: continue
                if (!name.value.startsWith(prefix)) continue
                val size = fo["size"]?.jsonPrimitive?.content?.trim()?.toLongOrNull() ?: 0
                out.putIfAbsent(name.value, Listed(name, RemoteRef(id), size))
            }
            val next = o["nextPageToken"]?.jsonPrimitive?.content
            if (next.isNullOrEmpty() || next.length > 4096) return out.values.toList()
            page = next
        }
    }

    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/drive.file"
        /** The folder in My Drive that holds the client albums' folders. */
        const val CLIENT_FOLDERS = "Shutterkeep client albums"
        private const val CLIENT = "shutterkeepClient"
        private const val COPY = "shutterkeepCopy"
        /** On every copy of an archive's file ([putCopy]), and which file it is a copy of. */
        private const val MARKED = "shutterkeepArchive"
        private const val MARK = "shutterkeepOf"
        /** Google's name for "viewers can't download, print or copy". */
        private const val NO_DOWNLOAD = "copyRequiresWriterPermission"
        const val MAX_FILE_SIZE = 5L * 1024 * 1024 * 1024 * 1024
        const val MULTIPART_MAX = 5 * 1024 * 1024
        const val DEFAULT_CHUNK = 8 * 1024 * 1024
        const val CHUNK_UNIT = 256 * 1024
        const val MAX_LISTED = 2_000_000
        const val MAX_RETRIES = 5
        private const val META_MAX = 16L * 1024 * 1024
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val OCTET = "application/octet-stream"
        private val LOCAL = setOf("127.0.0.1", "localhost", "[::1]", "::1")

        internal fun quote(s: String) = "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"

        internal fun checkId(id: String): String {
            if (id.isNotEmpty() && id.length <= 256 && id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }) return id
            throw CloudException.Corrupt("not a Drive file id: ${id.take(64)}")
        }

        private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
            outer@ for (i in 0..hay.size - needle.size) {
                for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
                return i
            }
            return -1
        }
    }
}
