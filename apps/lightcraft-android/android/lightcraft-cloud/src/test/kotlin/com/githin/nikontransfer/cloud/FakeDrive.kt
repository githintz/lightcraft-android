package com.githin.nikontransfer.cloud

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * A small Google Drive (v3) for tests: the calls LightCraft's and Shutterlink's Drive clients
 * make (search, multipart and resumable uploads, download, delete, about, token refresh), with
 * faults to inject. Page size is capped at [pageSize] so paging is exercised.
 */
class FakeDrive(private val pageSize: Int = 3) : AutoCloseable {
    class File(val id: String, var name: String, val parents: List<String>, val mime: String, var data: ByteArray, val created: Int, var trashed: Boolean = false) {
        val properties = HashMap<String, String>()
        val at = System.currentTimeMillis()
        var noDownload = false
        /** Who can open it besides the owner: permission id to type, email address and expiry. */
        val shared = LinkedHashMap<String, Triple<String, String?, String?>>()
    }

    val files = LinkedHashMap<String, File>()
    private val ids = AtomicInteger()
    private val sessions = HashMap<String, Triple<String, Long, java.io.ByteArrayOutputStream>>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url get() = "http://127.0.0.1:${server.address.port}"

    var tokens = 0
    val tokenRequests = ArrayList<Map<String, String>>()
    var uploads = 0
    /** The next N API calls answer 401 (an expired access token). */
    var unauthorized = 0
    /** The next N resumable chunks answer 503. */
    var chunkErrors = 0
    /** Resumable chunks are only half taken (Google keeping less than was sent). */
    var halfChunks = false
    var quotaLimit: Long? = 15L shl 30
    /** Downloads with a Range header answered (206). */
    var rangeRequests = 0
    /** Answer ranged downloads with the whole file (a server that ignores Range). */
    var ignoreRanges = false
    private var validToken = ""
    /** Email addresses Google has no account for. */
    val unknownPeople = HashSet<String>()
    /** Permission requests that asked Google to send an email. */
    var emailsSent = 0

    private fun File.take(meta: JsonObject): File = apply {
        (meta["appProperties"] as? JsonObject)?.forEach { (k, v) -> properties[k] = v.jsonPrimitive.content }
        meta["copyRequiresWriterPermission"]?.let { noDownload = it.jsonPrimitive.content == "true" }
        meta["name"]?.let { name = it.jsonPrimitive.content }
    }

    private fun permissions(ex: HttpExchange, path: String, body: ByteArray, q: Map<String, String>) {
        val parts = path.removePrefix("/drive/v3/files/").split('/')
        val f = files[parts[0]] ?: return reply(ex, 404, "{}")
        val id = parts.getOrNull(2)
        when {
            ex.requestMethod == "GET" -> reply(ex, 200, buildJsonObject {
                put("permissions", JsonArray(listOf(buildJsonObject { put("id", JsonPrimitive("owner1")); put("type", JsonPrimitive("user")); put("role", JsonPrimitive("owner")); put("emailAddress", JsonPrimitive("me@example.com")) }) + f.shared.map { (k, p) ->
                    buildJsonObject { put("id", JsonPrimitive(k)); put("type", JsonPrimitive(p.first)); put("role", JsonPrimitive("reader")); p.second?.let { put("emailAddress", JsonPrimitive(it)) } }
                }))
            }.toString())
            ex.requestMethod == "DELETE" -> { f.shared.remove(id); reply(ex, 204, "") }
            else -> {
                val meta = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
                if (id != null) {
                    f.shared[id] = f.shared.getValue(id).copy(third = meta["expirationTime"]?.jsonPrimitive?.content)
                    return reply(ex, 200, """{"id":"$id"}""")
                }
                val email = meta["emailAddress"]?.jsonPrimitive?.content
                if (email in unknownPeople) return reply(ex, 400, """{"error":{"code":400,"message":"invalidSharingRequest"}}""")
                if (email != null && q["sendNotificationEmail"] != "false") emailsSent++
                val made = if (email == null) "anyoneWithLink" else "p${ids.incrementAndGet()}"
                f.shared[made] = Triple(meta.string("type"), email, null)
                reply(ex, 200, """{"id":"$made"}""")
            }
        }
    }

    init {
        server.createContext("/") { ex ->
            try {
                handle(ex)
            } catch (e: Throwable) {
                e.printStackTrace()
                reply(ex, 500, "{}")
            }
        }
        server.start()
    }

    fun folder(name: String, parent: String = "root"): String = add(name, listOf(parent), FOLDER, ByteArray(0)).id

    fun add(name: String, parents: List<String>, mime: String, data: ByteArray): File {
        val f = File("f${ids.incrementAndGet()}x", name, parents, mime, data, ids.get())
        files[f.id] = f
        return f
    }

    fun named(prefix: String) = files.values.filter { it.name.startsWith(prefix) && !it.trashed }

    override fun close() = server.stop(0)

    private fun reply(ex: HttpExchange, status: Int, body: String, headers: Map<String, String> = emptyMap()) = reply(ex, status, body.toByteArray(), headers)

    private fun reply(ex: HttpExchange, status: Int, body: ByteArray, headers: Map<String, String> = emptyMap()) {
        headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
        ex.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) ex.responseBody.use { it.write(body) }
        ex.close()
    }

    private fun query(ex: HttpExchange): Map<String, String> =
        (ex.requestURI.rawQuery ?: "").split('&').filter { it.isNotEmpty() }.associate {
            val (k, v) = (it.split('=', limit = 2) + "").take(2)
            URLDecoder.decode(k, Charsets.UTF_8) to URLDecoder.decode(v, Charsets.UTF_8)
        }

    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path
        val body = ex.requestBody.readBytes()
        if (path == "/token") {
            val form = String(body).split('&').associate { val (k, v) = (it.split('=', limit = 2) + "").take(2); k to URLDecoder.decode(v, Charsets.UTF_8) }
            tokenRequests += form
            tokens++
            validToken = "at-$tokens"
            val refresh = if (form["grant_type"] == "authorization_code") ""","refresh_token":"rt-from-${form["code"]}"""" else ""
            return reply(ex, 200, """{"access_token":"$validToken","expires_in":3600,"token_type":"Bearer"$refresh}""")
        }
        if (path.startsWith("/session/")) return session(ex, path.removePrefix("/session/"), body)
        if (ex.requestHeaders.getFirst("Authorization") != "Bearer $validToken" || unauthorized > 0) {
            if (unauthorized > 0) unauthorized--
            return reply(ex, 401, """{"error":{"code":401,"message":"Invalid Credentials"}}""")
        }
        val q = query(ex)
        when {
            path.startsWith("/drive/v3/files/") && "/permissions" in path -> permissions(ex, path, body, q)
            path.startsWith("/drive/v3/files/") && ex.requestMethod == "GET" && q["fields"]?.let { "trashed" in it || "webViewLink" in it } == true -> {
                val f = files[path.removePrefix("/drive/v3/files/")] ?: return reply(ex, 404, "{}")
                reply(ex, 200, """{"id":"${f.id}","trashed":${f.trashed},"webViewLink":"https://drive.google.com/drive/folders/${f.id}?usp=x"}""")
            }
            path.startsWith("/drive/v3/files/") && ex.requestMethod == "GET" && q["fields"] == "md5Checksum,size" -> {
                val f = files[path.removePrefix("/drive/v3/files/")] ?: return reply(ex, 404, "{}")
                reply(ex, 200, """{"size":"${f.data.size}","md5Checksum":"${java.security.MessageDigest.getInstance("MD5").digest(f.data).joinToString("") { "%02x".format(it) }}"}""")
            }
            path == "/drive/v3/about" && q["fields"]?.startsWith("user") == true -> reply(ex, 200, """{"user":{"emailAddress":"me@example.com"}}""")
            path == "/drive/v3/files" && ex.requestMethod == "POST" -> {
                val meta = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
                val f = add(meta.string("name"), meta["parents"]!!.jsonArray.map { it.jsonPrimitive.content }, meta.string("mimeType"), ByteArray(0)).take(meta)
                reply(ex, 200, """{"id":"${f.id}"}""")
            }
            path == "/drive/v3/about" -> reply(ex, 200, buildJsonObject {
                put("storageQuota", buildJsonObject {
                    quotaLimit?.let { put("limit", JsonPrimitive(it.toString())) }
                    put("usage", JsonPrimitive(files.values.sumOf { it.data.size.toLong() }.toString()))
                })
            }.toString())
            path == "/drive/v3/files" && ex.requestMethod == "GET" -> search(ex, q)
            path.startsWith("/drive/v3/files/") && ex.requestMethod == "GET" -> {
                val f = files[path.removePrefix("/drive/v3/files/")]
                val range = ex.requestHeaders.getFirst("Range")?.let { Regex("""bytes=(\d+)-(\d+)""").matchEntire(it) }
                when {
                    f == null || q["alt"] != "media" -> reply(ex, 404, """{"error":{"code":404,"message":"File not found"}}""")
                    range != null && ignoreRanges -> reply(ex, 200, f.data)
                    range != null -> {
                        rangeRequests++
                        val from = range.groupValues[1].toInt()
                        val to = minOf(range.groupValues[2].toInt(), f.data.size - 1)
                        if (from >= f.data.size) {
                            reply(ex, 416, "", mapOf("Content-Range" to "bytes */${f.data.size}"))
                        } else {
                            reply(ex, 206, f.data.copyOfRange(from, to + 1), mapOf("Content-Range" to "bytes $from-$to/${f.data.size}"))
                        }
                    }
                    else -> reply(ex, 200, f.data)
                }
            }
            path.startsWith("/drive/v3/files/") && ex.requestMethod == "POST" && ex.requestHeaders.getFirst("X-HTTP-Method-Override") == "PATCH" -> {
                val f = files[path.removePrefix("/drive/v3/files/")] ?: return reply(ex, 404, "{}")
                val meta = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
                meta["trashed"]?.jsonPrimitive?.content?.let { f.trashed = it == "true" }
                f.take(meta)
                reply(ex, 200, """{"id":"${f.id}"}""")
            }
            path.startsWith("/drive/v3/files/") && ex.requestMethod == "DELETE" -> {
                files.remove(path.removePrefix("/drive/v3/files/"))
                reply(ex, 204, "")
            }
            path == "/upload/drive/v3/files" && q["uploadType"] == "multipart" -> {
                val boundary = ex.requestHeaders.getFirst("Content-Type")!!.substringAfter("boundary=")
                val text = String(body, Charsets.ISO_8859_1)
                val parts = text.split("--$boundary").drop(1).dropLast(1)
                val meta = Json.parseToJsonElement(parts[0].substringAfter("\r\n\r\n").removeSuffix("\r\n")).jsonObject
                val data = parts[1].substringAfter("\r\n\r\n").removeSuffix("\r\n").toByteArray(Charsets.ISO_8859_1)
                uploads++
                val f = add(meta.string("name"), meta["parents"]!!.jsonArray.map { it.jsonPrimitive.content }, meta.string("mimeType"), data).take(meta)
                reply(ex, 200, """{"id":"${f.id}"}""")
            }
            path == "/upload/drive/v3/files" && q["uploadType"] == "resumable" -> {
                val meta = Json.parseToJsonElement(body.toString(Charsets.UTF_8)).jsonObject
                val total = ex.requestHeaders.getFirst("X-Upload-Content-Length")!!.toLong()
                val sid = "s${ids.incrementAndGet()}"
                sessions[sid] = Triple(meta.toString(), total, java.io.ByteArrayOutputStream())
                reply(ex, 200, "", mapOf("Location" to "$url/session/$sid"))
            }
            else -> reply(ex, 404, """{"error":{"code":404,"message":"no such call ${ex.requestMethod} $path"}}""")
        }
    }

    private fun search(ex: HttpExchange, q: Map<String, String>) {
        var hits = files.values.toList().sortedBy { it.created }
        var query = q["q"].orEmpty()
        Regex("""appProperties has \{ key='([^']*)' and value='([^']*)' \}( and )?""").find(query)?.let { m ->
            hits = hits.filter { it.properties[m.groupValues[1]] == m.groupValues[2] }
            query = query.removeRange(m.range)
        }
        for (clause in query.split(" and ")) {
            val c = clause.trim()
            val lit = Regex("""'((?:\\.|[^'])*)'""").find(c)?.groupValues?.get(1)?.replace("\\'", "'")?.replace("\\\\", "\\")
            hits = when {
                c.startsWith("name = ") -> hits.filter { it.name == lit }
                c.startsWith("name contains ") -> hits.filter { it.name.startsWith(lit!!) }
                c.startsWith("mimeType = ") -> hits.filter { it.mime == lit }
                c.endsWith(" in parents") -> hits.filter { lit in it.parents }
                c.startsWith("createdTime > ") -> java.time.Instant.parse(lit!!).toEpochMilli().let { since -> hits.filter { it.at > since } }
                c == "trashed = false" -> hits.filter { !it.trashed }
                else -> error("unexpected clause $c")
            }
        }
        val size = minOf(q["pageSize"]?.toInt() ?: 100, pageSize)
        val start = q["pageToken"]?.toInt() ?: 0
        val page = hits.drop(start).take(size)
        reply(ex, 200, buildJsonObject {
            put("files", JsonArray(page.map { f ->
                buildJsonObject {
                    put("id", JsonPrimitive(f.id))
                    put("name", JsonPrimitive(f.name))
                    put("size", JsonPrimitive(f.data.size.toString()))
                    put("mimeType", JsonPrimitive(f.mime))
                    if (f.properties.isNotEmpty()) put("appProperties", JsonObject(f.properties.mapValues { JsonPrimitive(it.value) }))
                    if (f.mime != FOLDER) put("md5Checksum", JsonPrimitive(java.security.MessageDigest.getInstance("MD5").digest(f.data).joinToString("") { "%02x".format(it) }))
                }
            }))
            if (start + size < hits.size) put("nextPageToken", JsonPrimitive((start + size).toString()))
        }.toString())
    }

    private fun session(ex: HttpExchange, sid: String, body: ByteArray) {
        val (metaText, total, got) = sessions[sid] ?: return reply(ex, 404, "{}")
        val range = ex.requestHeaders.getFirst("Content-Range")!!
        fun incomplete() = reply(ex, 308, "", if (got.size() > 0) mapOf("Range" to "bytes=0-${got.size() - 1}") else emptyMap())
        fun done() {
            val meta = Json.parseToJsonElement(metaText).jsonObject
            uploads++
            sessions.remove(sid)
            val f = add(meta.string("name"), meta["parents"]!!.jsonArray.map { it.jsonPrimitive.content }, meta.string("mimeType"), got.toByteArray()).take(meta)
            reply(ex, 200, """{"id":"${f.id}"}""")
        }
        if (range.startsWith("bytes */")) return if (got.size().toLong() == total) done() else incomplete()
        if (chunkErrors > 0) {
            chunkErrors--
            return reply(ex, 503, """{"error":{"code":503,"message":"Backend Error"}}""")
        }
        val start = range.removePrefix("bytes ").substringBefore('-').toLong()
        if (start != got.size().toLong()) return incomplete()
        val take = if (halfChunks && body.size > 1) body.size / 2 else body.size
        got.write(body, 0, take)
        if (got.size().toLong() == total) done() else incomplete()
    }

    companion object {
        const val FOLDER = "application/vnd.google-apps.folder"
        private fun JsonObject.string(k: String) = this[k]!!.jsonPrimitive.content
    }
}
