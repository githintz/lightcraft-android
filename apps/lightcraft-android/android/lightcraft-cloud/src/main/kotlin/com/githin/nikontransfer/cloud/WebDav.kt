package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * A WebDAV account's settings, as LightCraft's `WebDavConfig` (`url`, `user`, `password`): [url]
 * is the app folder's collection, ending in `/` (for OpenDrive `https://webdav.opendrive.com/LightCraft/`).
 * [maxFileSize] is the largest file the plan takes (OpenDrive's free plan: 100 MB), null for no
 * limit; LightCraft ignores it.
 */
data class WebDavConfig(val url: String, val user: String, val password: String, val maxFileSize: Long? = null) {
    override fun toString(): String = "WebDavConfig(url=$url, user=$user, maxFileSize=$maxFileSize)"

    fun toJson(): JsonObject = buildJsonObject {
        put("url", JsonPrimitive(url))
        put("user", JsonPrimitive(user))
        put("password", JsonPrimitive(password))
        maxFileSize?.let { put("max_file_size", JsonPrimitive(it)) }
    }

    companion object {
        const val OPENDRIVE_URL = "https://webdav.opendrive.com/LightCraft/"
        /** OpenDrive's free plan: files up to 100 MB. */
        const val OPENDRIVE_FREE_MAX_FILE = 100L * 1000 * 1000

        fun fromJson(o: JsonObject): WebDavConfig {
            fun s(k: String) = o[k]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
            return WebDavConfig(
                url = s("url") ?: throw CloudException.InvalidName("webdav account settings: no url"),
                user = s("user").orEmpty(),
                password = s("password").orEmpty(),
                maxFileSize = o["max_file_size"]?.let { runCatching { it.jsonPrimitive.longOrNull }.getOrNull() }?.takeIf { it > 0 },
            )
        }

        /** [url] as a folder URL: spaces encoded, a trailing `/` added. */
        fun folderUrl(url: String): String {
            val u = url.trim().replace(" ", "%20")
            return if (u.endsWith("/")) u else "$u/"
        }
    }
}

/**
 * WebDAV storage (RFC 4918), as LightCraft's `crates/cloud/src/webdav.rs`: objects are files at
 * their names below one collection (`blobs/ab/<id>.bin`), folders made as needed. Used for
 * OpenDrive, and works with Nextcloud, a NAS and the like. Server errors and rate limits are
 * retried; the password goes only over https (or to this device).
 */
class WebDavProvider(
    private val config: WebDavConfig,
    private val label: String,
    private val http: Http = OkHttpTransport(),
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** OpenDrive's API address, for tests: by itself it's used for OpenDrive's own WebDAV address only. */
    thumbsApi: String? = null,
) : Provider {
    private val base: URI
    private val basePath: String
    private val auth: String?
    private val knownDirs: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The service's daily download allowance when it is known to have one (OpenDrive), else null. */
    override val dailyAllowance: Long? = DownloadMeter.knownAllowance(config.url)

    init {
        val u = runCatching { URI(WebDavConfig.folderUrl(config.url)) }.getOrElse { throw CloudException.InvalidName("WebDAV address: ${it.message}") }
        if (u.scheme !in setOf("https", "http") || u.host.isNullOrEmpty()) throw CloudException.InvalidName("the WebDAV address must start with https://")
        if (u.rawQuery != null || u.rawFragment != null) throw CloudException.InvalidName("the WebDAV address must be a folder, with no ? or #")
        if (u.scheme == "http" && config.password.isNotEmpty() && !isLocal(u.host)) {
            throw CloudException.Denied("refusing to send a password over plain http:// to another computer; use https://")
        }
        base = u
        basePath = u.rawPath.ifEmpty { "/" }
        auth = config.user.takeIf { it.isNotEmpty() }?.let {
            "Basic " + Base64.getEncoder().encodeToString("$it:${config.password}".toByteArray(Charsets.UTF_8))
        }
    }

    override val info get() = ProviderInfo("webdav", label, config.maxFileSize)

    /** A path below the base, or (starting with `/`) a whole path on the server. */
    private fun url(rel: String) = base.scheme + "://" + base.rawAuthority + (if (rel.startsWith("/")) rel else basePath + rel)

    /** Where plain copies live: the folder holding the app folder (`…/LightCraft/` → `…/`). */
    private val plainBase: String = basePath.trimEnd('/').substringBeforeLast('/', "") + "/"

    /** The server path of a plain copy's reference (`/Photos/2025/x.NEF`), each name encoded. */
    private fun plainPath(key: String): String =
        plainBase + PlainPath.check(key.removePrefix("/").split('/')).joinToString("/") { enc(it) }

    /** The request path for a stored object's reference. */
    private fun pathOf(key: String): String = if (key.startsWith("/")) plainPath(key) else ObjectName.parse(key).value

    override val plainFiles: Boolean get() = true

    private val thumbs: OpenDriveThumbs? =
        (thumbsApi ?: OpenDriveThumbs.API.takeIf { base.scheme == "https" && base.host.equals(OpenDriveThumbs.DAV_HOST, ignoreCase = true) && plainBase == "/" })
            ?.takeIf { config.user.isNotEmpty() }?.let { OpenDriveThumbs(config.user, config.password, http, sleep, it) }

    override fun readyPicture(remote: RemoteRef): ByteArray? {
        if (!remote.key.startsWith("/")) return null
        return thumbs?.picture(PlainPath.check(remote.key.removePrefix("/").split('/')))
    }

    /** The app folder's name, which a plain folder listing never enters. */
    private val appFolder: String = decode(basePath.trimEnd('/').substringAfterLast('/')) ?: ""

    override fun listPlain(path: List<String>): List<PlainListed> {
        if (path.isNotEmpty()) PlainPath.check(path)
        if (path.firstOrNull() == appFolder) throw CloudException.Denied("that is the library's own folder")
        val dir = plainBase + path.joinToString("") { enc(it) + "/" }
        val r = listing(dir, PROPFIND_PLAIN)
        if (r.status == 404) throw CloudException.NotFound(path.joinToString("/"))
        val base = decode(plainBase) ?: throw CloudException.Corrupt("bad server path")
        val here = base + path.joinToString("") { "$it/" }
        val out = ArrayList<PlainListed>()
        for (resp in responses(r.text)) {
            val href = elements(resp, "href").firstOrNull()?.trim() ?: continue
            val p = href.indexOf("://").let { i ->
                if (i < 0) href else href.substring(i + 3).let { after -> after.indexOf('/').takeIf { it >= 0 }?.let(after::substring) ?: continue }
            }
            val decoded = decode(p)?.trimEnd('/') ?: continue
            if (!decoded.startsWith(here) || decoded.length <= here.length) continue // the folder itself
            val name = decoded.substring(here.length)
            if (name.isEmpty() || '/' in name) continue
            if (path.isEmpty() && name == appFolder) continue
            val folder = COLLECTION.containsMatchIn(resp)
            val size = elements(resp, "getcontentlength").firstOrNull()?.trim()?.toLongOrNull() ?: 0
            val stamp = elements(resp, "getetag").firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: elements(resp, "getlastmodified").firstOrNull()?.trim().orEmpty()
            out += PlainListed(name, folder, if (folder) 0 else size, stamp, RemoteRef("/" + (path + name).joinToString("/")), known = told(resp))
            if (out.size >= MAX_LISTED) throw CloudException.Transient("more than $MAX_LISTED files in one folder on \"$label\"")
        }
        return out.sortedBy { it.name }
    }

    override fun movePlain(from: RemoteRef, to: List<String>): RemoteRef {
        PlainPath.check(to)
        if (to.firstOrNull() == appFolder) throw CloudException.Denied("that is the library's own folder")
        val src = plainPath(from.key)
        var dir = plainBase
        for (seg in to.dropLast(1)) {
            dir += enc(seg) + "/"
            mkcol(dir)
        }
        var n = 0
        while (n < MAX_NUMBERED) {
            val name = if (n == 0) to.last() else PlainPath.numbered(to.last(), n)
            val target = dir + enc(name)
            if (target == src) return from
            // never over another file: "Overwrite: F" makes the server refuse (412) instead
            val r = call("move", "MOVE", src, listOf("Destination" to url(target), "Overwrite" to "F"))
            when (r.status) {
                201, 204 -> return RemoteRef("/" + (to.dropLast(1) + name).joinToString("/"))
                412 -> n++
                404 -> throw CloudException.NotFound(from.key)
                else -> throw error("move", r)
            }
        }
        throw CloudException.Transient("too many files named like ${to.last()} on \"$label\"")
    }

    override fun movePlainFolder(from: List<String>, to: List<String>): Boolean {
        PlainPath.check(from)
        PlainPath.check(to)
        if (from.firstOrNull() == appFolder || to.firstOrNull() == appFolder) return false
        var dir = plainBase
        for (seg in to.dropLast(1)) {
            dir += enc(seg) + "/"
            mkcol(dir)
        }
        val src = plainBase + from.joinToString("") { enc(it) + "/" }
        val dest = plainBase + to.joinToString("") { enc(it) + "/" }
        val r = call("move folder", "MOVE", src, listOf("Destination" to url(dest), "Overwrite" to "F"))
        return when (r.status) {
            201, 204 -> true
            404, 409, 412 -> false
            else -> throw error("move folder", r)
        }
    }

    override fun putPlain(path: List<String>, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef {
        config.maxFileSize?.let { if (data.size > it) throw CloudException.TooLarge(data.size, it) }
        PlainPath.check(path)
        if (path.firstOrNull() == appFolder) throw CloudException.Denied("that is the library's own folder")
        var dir = plainBase
        for (seg in path.dropLast(1)) {
            dir += enc(seg) + "/"
            mkcol(dir)
        }
        var n = 0
        while (n < MAX_NUMBERED) {
            val name = if (n == 0) path.last() else PlainPath.numbered(path.last(), n)
            val target = dir + enc(name)
            val there = call("check", "PROPFIND", target, listOf("Depth" to "0", XML), ByteArraySource(PROPFIND_LIST.toByteArray()))
            if (there.status == 207) { n++; continue }
            if (there.status != 404) throw error("check", there)
            val r = call(
                "upload", "PUT", target,
                listOf("Content-Type" to PlainDrive.mimeType(name), "If-None-Match" to "*"), data, onSent = onProgress,
            )
            when (r.status) {
                200, 201, 204 -> return RemoteRef("/" + (path.dropLast(1) + name).joinToString("/"))
                412 -> n++ // made by someone else meanwhile
                else -> throw error("upload", r)
            }
        }
        throw CloudException.Transient("too many files named like ${path.last()} on \"$label\"")
    }

    private fun call(
        what: String,
        method: String,
        rel: String,
        headers: List<Pair<String, String>> = emptyList(),
        body: ByteSource? = null,
        maxResponse: Long = META_MAX,
        onSent: (Long) -> Unit = {},
    ): HttpResponse {
        var attempt = 0
        val all = headers + listOfNotNull(auth?.let { "Authorization" to it })
        while (true) {
            val r = try {
                http.send(method, url(rel), all, body, null, maxResponse, onSent)
            } catch (e: CloudException.Transient) {
                if (attempt >= MAX_RETRIES) throw e
                backoff(attempt++, null)
                continue
            }
            if ((r.status == 429 || r.status in 500..504) && attempt < MAX_RETRIES) {
                backoff(attempt++, r)
                continue
            }
            if (r.status == 401 || r.status == 403) {
                throw CloudException.Denied(
                    "\"$label\" refused the user name or password ($what, HTTP ${r.status}${said(r)}). " +
                        "Check them in Shutterkeep (Settings › Storage, the account, Change password)",
                )
            }
            return r
        }
    }

    private fun backoff(attempt: Int, r: HttpResponse?) {
        val server = r?.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000) ?: 0
        sleep(maxOf(1000L shl minOf(attempt, 6), server).coerceAtMost(60_000))
    }

    /** What the server said of its refusal ("daily bandwidth exceeded"), in a few words. */
    private fun said(r: HttpResponse): String {
        if (r.body.size > 16 * 1024) return ""
        val t = r.text.replace(Regex("<(style|script|head)\\b.*?</\\1>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), " ")
            .replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()
        return if (t.isEmpty()) "" else ": ${t.take(120)}"
    }

    private fun error(what: String, r: HttpResponse): CloudException {
        val detail = "$what on \"$label\": HTTP ${r.status}${said(r)}"
        return when (r.status) {
            404, 410 -> CloudException.NotFound(detail)
            413 -> CloudException.TooLarge(0, config.maxFileSize ?: 0)
            507 -> CloudException.QuotaExceeded("\"$label\" is full")
            else -> CloudException.Transient(detail)
        }
    }

    /** Create collection [rel] (`""` = the base, else `a/b/`); one that exists is fine. */
    private fun mkcol(rel: String) {
        // also `/…/` paths outside the base, for plain copies
        if (rel in knownDirs) return
        val r = call("create folder", "MKCOL", rel)
        when (r.status) {
            // 405: already there; some servers answer 301 for an existing collection
            200, 201, 204, 301, 405 -> knownDirs += rel
            409 -> throw CloudException.NotFound("\"$label\": the folder above ${rel.ifEmpty { basePath }} is missing")
            else -> throw error("create folder", r)
        }
    }

    /** Create the app folder if it isn't there (its parent must be). */
    fun ensureRoot() = mkcol("")

    override fun quota(): Quota {
        val r = call("storage", "PROPFIND", "", listOf("Depth" to "0", XML), ByteArraySource(PROPFIND_QUOTA.toByteArray()))
        if (r.status == 207) {
            val avail = elements(r.text, "quota-available-bytes").firstOrNull()?.trim()?.toLongOrNull()
            val used = elements(r.text, "quota-used-bytes").firstOrNull()?.trim()?.toLongOrNull()
            if (avail != null && used != null && avail >= 0 && used >= 0) return Quota(avail + used, used)
        } else if (r.status != 404) {
            throw error("storage", r)
        }
        return Quota(null, list().sumOf { it.size })
    }

    override fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef {
        config.maxFileSize?.let { if (data.size > it) throw CloudException.TooLarge(data.size, it) }
        if (name.blobId() != null) {
            // blobs are named by their content: one of that name and size is the same blob
            val r = call("check", "PROPFIND", name.value, listOf("Depth" to "0", XML), ByteArraySource(PROPFIND_LIST.toByteArray()))
            val size = if (r.status == 207) elements(r.text, "getcontentlength").firstOrNull()?.trim()?.toLongOrNull() else null
            if (size == data.size) return RemoteRef(name.value)
        }
        val segments = name.segments
        var dir = ""
        for (seg in segments.dropLast(1)) {
            dir += "$seg/"
            mkcol(dir)
        }
        var again = true
        while (true) {
            val r = call("upload", "PUT", name.value, listOf("Content-Type" to "application/octet-stream"), data, onSent = onProgress)
            when (r.status) {
                200, 201, 204 -> return RemoteRef(name.value)
                // a folder we thought was there was removed meanwhile: make it again, once
                409 -> if (again) {
                    again = false
                    knownDirs.clear()
                    dir = ""
                    for (seg in segments.dropLast(1)) {
                        dir += "$seg/"
                        mkcol(dir)
                    }
                } else {
                    throw error("upload", r)
                }
                else -> throw error("upload", r)
            }
        }
    }

    override fun get(remote: RemoteRef, maxLen: Long): ByteArray {
        val r = call("download", "GET", pathOf(remote.key), maxResponse = maxLen)
        if (r.status != 200) throw error("download", r)
        return r.body
    }

    override fun getRange(remote: RemoteRef, offset: Long, length: Int, maxLen: Long): ByteArray {
        require(offset >= 0 && length >= 0) { "bad range" }
        if (length == 0) return ByteArray(0)
        val r = call("download", "GET", pathOf(remote.key), listOf("Range" to "bytes=$offset-${offset + length - 1}"), maxResponse = maxLen)
        return when (r.status) {
            206 -> r.body
            416 -> ByteArray(0)
            // the server sent all of it
            200 -> if (offset >= r.body.size) ByteArray(0) else r.body.copyOfRange(offset.toInt(), minOf(r.body.size.toLong(), offset + length).toInt())
            else -> throw error("download", r)
        }
    }

    override fun delete(remote: RemoteRef) {
        val r = call("delete", "DELETE", pathOf(remote.key))
        if (r.status !in setOf(200, 202, 204, 404)) throw error("delete", r)
    }

    override fun list(prefix: String): List<Listed> {
        val out = ArrayList<Listed>()
        // start at the folder the prefix names (`manifest/snapshot-` lists `manifest/` only)
        val start = prefix.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        val queue = ArrayDeque(listOf(start))
        val visited = HashSet<String>()
        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            if (!visited.add(dir) || dir.count { it == '/' } >= ObjectName.MAX_DEPTH) continue
            if (visited.size > MAX_FOLDERS) throw CloudException.Transient("more than $MAX_FOLDERS folders on \"$label\"")
            val r = listing(dir, PROPFIND_LIST)
            if (r.status == 404 && dir == start) return emptyList()
            if (r.status == 404) throw error("list", r)
            knownDirs += dir
            for (resp in responses(r.text)) {
                val href = elements(resp, "href").firstOrNull()?.trim() ?: continue
                val rel = relative(href)?.trimEnd('/') ?: continue
                if (rel.isEmpty() || rel == dir.trimEnd('/')) continue // the folder itself
                val obj = ObjectName.parseOrNull(rel) ?: continue
                if (COLLECTION.containsMatchIn(resp)) {
                    if (prefix.startsWith("$rel/") || "$rel/".startsWith(prefix) || prefix.isEmpty()) queue += "$rel/"
                } else if (rel.startsWith(prefix)) {
                    if (out.size >= MAX_LISTED) throw CloudException.Transient("more than $MAX_LISTED files on \"$label\"")
                    val size = elements(resp, "getcontentlength").firstOrNull()?.trim()?.toLongOrNull() ?: 0
                    out += Listed(obj, RemoteRef(rel), size)
                }
            }
        }
        return out.sortedBy { it.name.value }
    }

    /**
     * The server's list of the folder [dir] (HTTP 207, or 404 when there is none), once it is seen to
     * end as it should: one cut short on the way would pass for a folder with fewer files. Asked
     * for again a few times first.
     */
    private fun listing(dir: String, props: String): HttpResponse {
        var attempt = 0
        while (true) {
            val r = call("list", "PROPFIND", dir, listOf("Depth" to "1", XML), ByteArraySource(props.toByteArray()), maxResponse = LIST_MAX)
            if (r.status == 404) return r
            if (r.status != 207) throw error("list", r)
            if (END.containsMatchIn(r.text)) return r
            if (attempt >= LIST_RETRIES) throw CloudException.Transient("\"$label\" sent only part of a folder's list")
            backoff(attempt++, null)
        }
    }

    /** Whether the server could say what the listed [resp] is: no error for it, nor for all its properties. */
    private fun told(resp: String): Boolean {
        fun ok(status: String) = status.trim().split(' ').getOrNull(1)?.startsWith("2") ?: true
        val props = PROPSTAT.findAll(resp).map { elements(it.value, "status").firstOrNull() }.toList()
        val own = elements(PROPSTAT.replace(resp, ""), "status").firstOrNull()
        return (own == null || ok(own)) && (props.isEmpty() || props.any { it == null || ok(it) })
    }

    /** The object name below the base for an `href` from a PROPFIND reply (a path or a full URL), null when outside it. */
    internal fun relative(href: String): String? {
        val path = href.indexOf("://").let { i ->
            if (i < 0) href else href.substring(i + 3).let { after -> after.indexOf('/').takeIf { it >= 0 }?.let(after::substring) ?: return null }
        }
        val decoded = decode(path) ?: return null
        val baseDecoded = decode(basePath) ?: return null
        return if (decoded.startsWith(baseDecoded)) decoded.substring(baseDecoded.length) else null
    }

    companion object {
        const val MAX_RETRIES = 5
        private const val MAX_NUMBERED = 1000

        /** One path name, percent-encoded for a URL. */
        internal fun enc(name: String): String = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        const val MAX_LISTED = 2_000_000
        const val MAX_FOLDERS = 100_000
        private const val META_MAX = 1L shl 20
        private const val LIST_MAX = 64L shl 20
        private val XML = "Content-Type" to "application/xml; charset=utf-8"
        private const val PROPFIND_LIST =
            """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/></D:prop></D:propfind>"""
        private const val PROPFIND_PLAIN =
            """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/><D:getetag/><D:getlastmodified/></D:prop></D:propfind>"""
        private const val PROPFIND_QUOTA =
            """<?xml version="1.0" encoding="utf-8"?><D:propfind xmlns:D="DAV:"><D:prop><D:quota-available-bytes/><D:quota-used-bytes/></D:prop></D:propfind>"""
        private const val NS = "(?:[A-Za-z_][\\w.-]*:)?"
        private val RESPONSE = Regex("<${NS}response\\b[^>]*>(.*?)</${NS}response\\s*>", RegexOption.DOT_MATCHES_ALL)
        private val COLLECTION = Regex("<${NS}collection\\b")
        private val PROPSTAT = Regex("<${NS}propstat\\b[^>]*>.*?</${NS}propstat\\s*>", RegexOption.DOT_MATCHES_ALL)
        private val END = Regex("</${NS}multistatus\\s*>|<${NS}multistatus\\b[^>]*/>")
        private const val LIST_RETRIES = 2
        private val ENTITY = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);")

        internal fun responses(xml: String): List<String> = RESPONSE.findAll(xml).map { it.groupValues[1] }.toList()

        /** The text of every element named [name] (any namespace prefix), entities decoded. */
        internal fun elements(xml: String, name: String): List<String> =
            Regex("<$NS${Regex.escape(name)}\\b[^>]*?(?:/>|>(.*?)</$NS${Regex.escape(name)}\\s*>)", RegexOption.DOT_MATCHES_ALL)
                .findAll(xml).map { unescape(it.groupValues[1]) }.toList()

        private fun unescape(s: String): String = ENTITY.replace(s) { m ->
            when (val e = m.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                else -> runCatching {
                    val code = if (e.startsWith("#x")) e.substring(2).toInt(16) else e.substring(1).toInt()
                    String(Character.toChars(code))
                }.getOrDefault(m.value)
            }
        }

        private fun decode(path: String): String? = runCatching { URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrNull()

        private fun isLocal(host: String) = host == "localhost" || host == "::1" || host == "[::1]" || host.startsWith("127.")
    }
}
