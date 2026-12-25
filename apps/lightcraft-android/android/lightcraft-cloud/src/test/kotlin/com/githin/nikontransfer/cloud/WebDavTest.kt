package com.githin.nikontransfer.cloud

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A small WebDAV server (PROPFIND, MKCOL, PUT, GET with ranges, DELETE) with faults to inject. */
class FakeDav(private val root: String = "/dav/LightCraft/") : AutoCloseable {
    val files = ConcurrentHashMap<String, ByteArray>()
    val dirs: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { add("/dav/") }
    val methods = ArrayList<String>()
    var puts = 0
    /** The next N requests answer 503. */
    var unavailable = 0
    /** Quota to report, as (available, used); null reports none. */
    var quota: Pair<Long, Long>? = null
    /** Ignore Range headers (send everything). */
    var noRanges = false
    /** Answer hrefs as full URLs. */
    var fullHrefs = false
    var password = "pw"
    /** The next N folder lists stop half-way. */
    var cutLists = 0
    /** A path listed with an error of its own (its properties couldn't be read). */
    var unreadable: String? = null
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url get() = "http://127.0.0.1:${server.address.port}$root"

    init {
        server.createContext("/") { ex -> runCatching { handle(ex) }.onFailure { it.printStackTrace(); ex.sendResponseHeaders(500, -1) }; ex.close() }
        server.start()
    }

    override fun close() = server.stop(0)

    private fun handle(ex: HttpExchange) {
        val method = ex.requestMethod
        synchronized(methods) { methods += method }
        val body = ex.requestBody.readBytes()
        if (unavailable > 0) {
            unavailable--
            return ex.sendResponseHeaders(503, -1)
        }
        val expected = "Basic " + Base64.getEncoder().encodeToString("me:$password".toByteArray())
        if (ex.requestHeaders.getFirst("Authorization") != expected) return ex.sendResponseHeaders(401, -1)
        val path = URLDecoder.decode(ex.requestURI.rawPath, "UTF-8")
        val parent = path.trimEnd('/').substringBeforeLast('/') + "/"
        when (method) {
            "MKCOL" -> {
                val dir = if (path.endsWith("/")) path else "$path/"
                when {
                    dir in dirs -> ex.sendResponseHeaders(405, -1)
                    parent !in dirs -> ex.sendResponseHeaders(409, -1)
                    else -> { dirs += dir; ex.sendResponseHeaders(201, -1) }
                }
            }
            "PUT" -> {
                if (parent !in dirs) return ex.sendResponseHeaders(409, -1)
                if (ex.requestHeaders.getFirst("If-None-Match") == "*" && files.containsKey(path)) return ex.sendResponseHeaders(412, -1)
                puts++
                val existed = files.containsKey(path)
                files[path] = body
                ex.sendResponseHeaders(if (existed) 204 else 201, -1)
            }
            "GET" -> {
                val data = files[path] ?: return ex.sendResponseHeaders(404, -1)
                val range = ex.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.split('-')
                if (range != null && !noRanges) {
                    val from = range[0].toLong()
                    if (from >= data.size) return ex.sendResponseHeaders(416, -1)
                    val to = minOf(range[1].toLong(), data.size - 1L)
                    val part = data.copyOfRange(from.toInt(), to.toInt() + 1)
                    ex.sendResponseHeaders(206, part.size.toLong())
                    ex.responseBody.write(part)
                } else {
                    ex.sendResponseHeaders(200, data.size.toLong())
                    ex.responseBody.write(data)
                }
            }
            "DELETE" -> ex.sendResponseHeaders(if (files.remove(path) != null) 204 else 404, -1)
            "MOVE" -> {
                val dest = URLDecoder.decode(java.net.URI(ex.requestHeaders.getFirst("Destination")!!).rawPath, "UTF-8")
                val noOverwrite = ex.requestHeaders.getFirst("Overwrite") == "F"
                val destParent = dest.trimEnd('/').substringBeforeLast('/') + "/"
                if (destParent !in dirs) return ex.sendResponseHeaders(409, -1)
                val asDir = if (path.endsWith("/")) path else "$path/"
                if (asDir in dirs) {
                    val to = if (dest.endsWith("/")) dest else "$dest/"
                    if (noOverwrite && (to in dirs || files.containsKey(dest.trimEnd('/')))) return ex.sendResponseHeaders(412, -1)
                    for (d in dirs.filter { it.startsWith(asDir) }) { dirs -= d; dirs += to + d.removePrefix(asDir) }
                    for (f in files.keys.filter { it.startsWith(asDir) }) files[to + f.removePrefix(asDir)] = files.remove(f)!!
                    return ex.sendResponseHeaders(201, -1)
                }
                val data = files[path] ?: return ex.sendResponseHeaders(404, -1)
                if (noOverwrite && files.containsKey(dest)) return ex.sendResponseHeaders(412, -1)
                files.remove(path)
                files[dest] = data
                ex.sendResponseHeaders(201, -1)
            }
            "PROPFIND" -> {
                val depth = ex.requestHeaders.getFirst("Depth")
                val xml = StringBuilder("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">""")
                fun href(p: String) = (if (fullHrefs) "http://127.0.0.1:${server.address.port}" else "") + p.replace(" ", "%20")
                fun file(p: String, size: Int) = if (p == unreadable) xml.append("<d:response><d:href>${href(p)}</d:href><d:propstat><d:prop><d:getcontentlength/></d:prop><d:status>HTTP/1.1 500 Internal Server Error</d:status></d:propstat></d:response>") else xml.append("<d:response><d:href>${href(p)}</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>$size</d:getcontentlength><d:getetag>&quot;${files[p]?.contentHashCode()}-$size&quot;</d:getetag></d:prop></d:propstat></d:response>")
                fun dir(p: String) = xml.append("<d:response><d:href>${href(p)}</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>")
                val asDir = if (path.endsWith("/")) path else "$path/"
                when {
                    asDir in dirs -> {
                        dir(asDir)
                        if (String(body).contains("quota") && quota != null) {
                            xml.append("<d:response><d:href>${href(asDir)}</d:href><d:propstat><d:prop><d:quota-available-bytes>${quota!!.first}</d:quota-available-bytes><d:quota-used-bytes>${quota!!.second}</d:quota-used-bytes></d:prop></d:propstat></d:response>")
                        }
                        if (depth == "1") {
                            dirs.filter { it != asDir && it.startsWith(asDir) && it.removePrefix(asDir).trimEnd('/').none { c -> c == '/' } }.forEach(::dir)
                            files.filter { it.key.startsWith(asDir) && '/' !in it.key.removePrefix(asDir) }.forEach { (p, d) -> file(p, d.size) }
                        }
                    }
                    files.containsKey(path) -> file(path, files[path]!!.size)
                    else -> return ex.sendResponseHeaders(404, -1)
                }
                if (cutLists > 0) cutLists-- else xml.append("</d:multistatus>")
                val bytes = xml.toString().toByteArray()
                ex.sendResponseHeaders(207, bytes.size.toLong())
                ex.responseBody.write(bytes)
            }
            else -> ex.sendResponseHeaders(405, -1)
        }
    }
}

class WebDavTest {
    private val dav = FakeDav()
    private val waits = ArrayList<Long>()

    @AfterEach
    fun close() = dav.close()

    private fun provider(maxFile: Long? = null, url: String = dav.url) =
        WebDavProvider(WebDavConfig(url, "me", "pw", maxFile), "OpenDrive", sleep = { waits += it }).also { it.ensureRoot() }

    @Test
    fun `plain copies go beside the app folder, as themselves, and never over a file already there`() {
        val p = provider()
        assertTrue(p.plainFiles)
        val path = listOf("Photos", "2025", "2025-06-12 Venice #1", "DSC 0001 100%.NEF")
        val data = ByteArray(5000) { (it * 7).toByte() }
        val ref = p.putPlain(path, ByteArraySource(data))
        assertEquals("/Photos/2025/2025-06-12 Venice #1/DSC 0001 100%.NEF", ref.key)
        assertContentEquals(data, dav.files.getValue("/dav/Photos/2025/2025-06-12 Venice #1/DSC 0001 100%.NEF"), "outside /dav/LightCraft/")
        assertContentEquals(data, p.get(ref, 10_000))
        assertContentEquals(data.copyOfRange(10, 30), p.getRange(ref, 10, 20))
        // the same name again: numbered, the first left alone
        val again = p.putPlain(path, ByteArraySource(byteArrayOf(1)))
        assertEquals("/Photos/2025/2025-06-12 Venice #1/DSC 0001 100% (1).NEF", again.key)
        assertContentEquals(data, dav.files.getValue("/dav/Photos/2025/2025-06-12 Venice #1/DSC 0001 100%.NEF"))
        // not listed as part of the library's own objects
        assertTrue(p.list().none { it.name.value.contains("DSC") })
        p.delete(again)
        assertTrue(!dav.files.containsKey("/dav/Photos/2025/2025-06-12 Venice #1/DSC 0001 100% (1).NEF"))
        assertThrows<CloudException.InvalidName> { p.putPlain(listOf("..", "x"), ByteArraySource(data)) }
        assertThrows<CloudException.InvalidName> { p.get(RemoteRef("/a/../../etc"), 10) }
    }

    @Test
    fun `objects round trip in folders made as needed, list by prefix, and delete`() {
        val p = provider()
        val snaps = (1..3).map { ObjectName.parse("manifest/snapshot-$it.json.enc") }
        for ((i, n) in snaps.withIndex()) p.put(n, ByteArraySource(ByteArray(10 + i) { 7 }))
        val blob = ObjectName.blob(ContentId.of("x".toByteArray()))
        val ref = p.put(blob, ByteArraySource("x".toByteArray()))
        p.put(ObjectName.parse("vault.enc"), ByteArraySource(ByteArray(5)))
        assertTrue("/dav/LightCraft/blobs/" in dav.dirs)
        assertEquals(snaps.map { it.value }, p.list(ObjectName.SNAPSHOT_PREFIX).map { it.name.value })
        assertEquals(listOf(10L, 11, 12), p.list(ObjectName.SNAPSHOT_PREFIX).map { it.size })
        assertEquals(5, p.list().size)
        assertEquals(listOf(blob.value), p.list("blobs/").map { it.name.value })
        assertContentEquals("x".toByteArray(), p.get(ref, 10))
        assertThrows<CloudException.TooLarge> { p.get(RemoteRef(snaps[2].value), 5) }
        p.delete(ref)
        p.delete(ref) // already gone: fine
        assertEquals(4, p.list().size)
        assertTrue(p.list("nothing/here").isEmpty())
    }

    @Test
    fun `a blob that is already there isn't sent again, a different-sized one is`() {
        val p = provider()
        val blob = ObjectName.blob(ContentId.of("same".toByteArray()))
        p.put(blob, ByteArraySource("same".toByteArray()))
        p.put(blob, ByteArraySource("same".toByteArray()))
        assertEquals(1, dav.puts)
        dav.files[dav.files.keys.single()] = ByteArray(2)
        p.put(blob, ByteArraySource("same".toByteArray()))
        assertEquals(2, dav.puts)
    }

    @Test
    fun `ranges are read, and a server that ignores them still gives the right bytes`() {
        val p = provider()
        val data = ByteArray(1000) { it.toByte() }
        val ref = p.put(ObjectName.blob(ContentId.of(data)), ByteArraySource(data))
        assertContentEquals(data.copyOfRange(100, 150), p.getRange(ref, 100, 50))
        assertContentEquals(data.copyOfRange(990, 1000), p.getRange(ref, 990, 50))
        assertEquals(0, p.getRange(ref, 5000, 10).size)
        dav.noRanges = true
        assertContentEquals(data.copyOfRange(100, 150), p.getRange(ref, 100, 50))
    }

    @Test
    fun `quota comes from the server, else from what the app folder holds`() {
        val p = provider()
        p.put(ObjectName.parse("vault.enc"), ByteArraySource(ByteArray(40)))
        assertEquals(Quota(null, 40), p.quota())
        dav.quota = 1000L to 500L
        assertEquals(Quota(1500, 500), p.quota())
    }

    @Test
    fun `a file over the plan's limit is refused before it is sent`() {
        val p = provider(maxFile = 100)
        assertEquals(100L, p.info.maxFileSize)
        assertThrows<CloudException.TooLarge> { p.put(ObjectName.parse("vault.enc"), ByteArraySource(ByteArray(101))) }
        assertEquals(0, dav.puts)
    }

    @Test
    fun `server errors are retried, a wrong password is refused with what to do`() {
        val p = provider()
        dav.unavailable = 2
        p.put(ObjectName.parse("vault.enc"), ByteArraySource(ByteArray(3)))
        assertEquals(2, waits.size)
        dav.password = "changed"
        val e = assertThrows<CloudException.Denied> { p.list() }
        assertTrue("Change password" in e.message!!)
    }

    @Test
    fun `a refused download says what the server said`() {
        fun answering(status: Int, text: String) = object : Http {
            override fun send(
                method: String, url: String, headers: List<Pair<String, String>>, body: ByteSource?, bodyRange: LongRange?,
                maxResponse: Long, onSent: (Long) -> Unit,
            ) = HttpResponse(status, emptyMap(), text.toByteArray())
        }
        fun read(status: Int, text: String) = runCatching {
            WebDavProvider(WebDavConfig("https://h/x/", "me", "pw"), "OpenDrive", answering(status, text), sleep = {}).getRange(RemoteRef("/a.NEF"), 0, 10)
        }.exceptionOrNull()!!
        val page = "<html><head><title>x</title></head><body><h1>Daily bandwidth</h1>\n exceeded</body></html>"
        assertTrue("HTTP 509: Daily bandwidth exceeded" in read(509, page).message!!)
        val denied = read(403, page)
        assertTrue(denied is CloudException.Denied && "HTTP 403: Daily bandwidth exceeded" in denied.message!!, denied.message)
        assertTrue(read(509, "").message!!.endsWith("HTTP 509"))
    }

    @Test
    fun `full-URL hrefs and spaces in the folder name are understood`() {
        dav.close()
        FakeDav("/dav/Light Craft/").use { d ->
            d.fullHrefs = true
            val p = WebDavProvider(WebDavConfig(d.url, "me", "pw"), "NAS", sleep = {}).also { it.ensureRoot() }
            p.put(ObjectName.parse("manifest/snapshot-1.json.enc"), ByteArraySource(ByteArray(3)))
            assertEquals(listOf("manifest/snapshot-1.json.enc"), p.list().map { it.name.value })
        }
    }

    @Test
    fun `settings are checked, kept as LightCraft's, and the password is never printed`() {
        assertThrows<CloudException.Denied> { WebDavProvider(WebDavConfig("http://nas.example/dav/", "me", "pw"), "t") }
        assertThrows<CloudException.InvalidName> { WebDavProvider(WebDavConfig("ftp://h/x/", "me", "pw"), "t") }
        assertThrows<CloudException.InvalidName> { WebDavProvider(WebDavConfig("https://h/x/?a=1", "me", "pw"), "t") }
        val c = WebDavConfig("https://webdav.opendrive.com/LightCraft", "me", "hunter2", WebDavConfig.OPENDRIVE_FREE_MAX_FILE)
        assertTrue("hunter2" !in c.toString())
        val json = c.toJson()
        assertEquals(setOf("url", "user", "password", "max_file_size"), json.keys)
        assertEquals(c, WebDavConfig.fromJson(json))
        assertNull(WebDavConfig.fromJson(buildJsonObject { put("url", JsonPrimitive("https://h/")) }).maxFileSize)
        assertEquals("https://webdav.opendrive.com/LightCraft/", WebDavConfig.folderUrl(c.url))
        val opened = DriveSync.defaultProvider()(AccountSecret("od", "webdav", "OpenDrive", json))
        assertIs<WebDavProvider>(opened)
    }

    @Test
    fun `LightCraft's library is read and takes uploads over WebDAV`() {
        val fixture = java.io.File(javaClass.getResource("/lightcraft-library")!!.toURI())
        val servers = HashMap<String, FakeDav>()
        fun serverFor(id: String) = servers.getOrPut(id) {
            FakeDav().also { d ->
                d.dirs += "/dav/LightCraft/"
                java.io.File(fixture, id).walkTopDown().forEach { f ->
                    val rel = f.relativeTo(java.io.File(fixture, id)).invariantSeparatorsPath
                    if (f.isDirectory && rel.isNotEmpty()) d.dirs += "/dav/LightCraft/$rel/"
                    if (f.isFile) d.files["/dav/LightCraft/$rel"] = f.readBytes()
                }
            }
        }
        try {
            val vault = Vault.open(java.io.File(fixture, "acct-a/vault.enc").readBytes(), "correct horse battery")
            val temp = kotlin.io.path.createTempDirectory("dav").toFile()
            val providers = { s: AccountSecret -> WebDavProvider(WebDavConfig(serverFor(s.id).url, "me", "pw"), s.label, sleep = {}) }
            val sync = DriveSync.open(vault, "dev-shutterkeepdav001", java.io.File(temp, "a"), providers).also { it.pull() }
            val before = sync.manifest.entries().count()
            val bytes = ByteArray(300_000) { (it % 13).toByte() }
            val up = sync.uploadTo(PhotoFile("from-dav.jpg", ByteArraySource(bytes), null), null, Availability.STANDARD, 1)
            assertIs<UploadResult.Stored>(up)
            sync.save()
            val fresh = DriveSync.open(vault, "dev-shutterkeepdav002", java.io.File(temp, "b"), providers).also { it.pull() }
            assertEquals(before + 1, fresh.manifest.entries().count())
            assertContentEquals(bytes, fresh.fleet.restore(fresh.manifest.get(up.entryId)!!))
            temp.deleteRecursively()
        } finally {
            servers.values.forEach { it.close() }
        }
    }

    @Test
    fun `a folder list cut short is asked for again, and never taken for a shorter one`() {
        val p = provider()
        p.putPlain(listOf("Photos", "a.jpg"), ByteArraySource(ByteArray(10) { 1 }))
        p.put(ObjectName.VAULT, ByteArraySource(ByteArray(10) { 2 }))
        dav.cutLists = 2
        assertEquals(listOf("a.jpg"), p.listPlain(listOf("Photos")).map { it.name })
        dav.cutLists = 1
        assertEquals(1, p.list("").size)
        dav.cutLists = 100
        assertFailsWith<CloudException.Transient> { p.listPlain(listOf("Photos")) }
        assertFailsWith<CloudException.Transient> { p.list("") }
    }

    @Test
    fun `a file the server can't describe is listed as not known`() {
        val p = provider()
        for (n in listOf("a.jpg", "b.jpg")) p.putPlain(listOf("Photos", n), ByteArraySource(ByteArray(10) { 1 }))
        dav.unreadable = "/dav/Photos/a.jpg"
        assertEquals(mapOf("a.jpg" to false, "b.jpg" to true), p.listPlain(listOf("Photos")).associate { it.name to it.known })
    }

    @Test
    fun `plain files never go into the app's own folder`() {
        val p = provider()
        assertFailsWith<CloudException.Denied> { p.putPlain(listOf("LightCraft", "blobs", "x.jpg"), ByteArraySource(ByteArray(10) { 1 })) }
        assertTrue(dav.files.isEmpty())
    }

    @Test
    fun `a plain folder is listed below the app folder's parent, never the app folder`() {
        val p = provider()
        p.putPlain(listOf("Photos", "2019", "2019-06-14 Anna's wedding", "DSC_0001.NEF"), ByteArraySource(ByteArray(1234) { 1 }))
        p.putPlain(listOf("Photos", "top.jpg"), ByteArraySource(ByteArray(10) { 2 }))
        val top = p.listPlain(emptyList())
        assertEquals(listOf("Photos"), top.map { it.name }, "the app folder isn't listed")
        val photos = p.listPlain(listOf("Photos"))
        assertEquals(listOf("2019" to true, "top.jpg" to false), photos.map { it.name to it.folder })
        val day = p.listPlain(listOf("Photos", "2019", "2019-06-14 Anna's wedding")).single()
        assertEquals("DSC_0001.NEF", day.name)
        assertEquals(1234, day.size)
        assertTrue(day.stamp.isNotEmpty())
        assertEquals("/Photos/2019/2019-06-14 Anna's wedding/DSC_0001.NEF", day.ref.key)
        assertContentEquals(ByteArray(1234) { 1 }, p.get(day.ref, 1 shl 20))
        // changed content: another stamp
        p.delete(day.ref)
        p.putPlain(listOf("Photos", "2019", "2019-06-14 Anna's wedding", "DSC_0001.NEF"), ByteArraySource(ByteArray(1234) { 3 }))
        assertTrue(p.listPlain(listOf("Photos", "2019", "2019-06-14 Anna's wedding")).single().stamp != day.stamp)
        assertFailsWith<CloudException.NotFound> { p.listPlain(listOf("Nothing")) }
        assertFailsWith<CloudException.Denied> { p.listPlain(listOf("LightCraft")) }
    }

    @Test
    fun `hrefs outside the app folder are ignored, multistatus is parsed with any prefix`() {
        val p = WebDavProvider(WebDavConfig("https://cloud.example/remote.php/dav/files/me/Light%20Craft/", "me", "pw"), "t")
        assertEquals("blobs/ab/x.bin", p.relative("/remote.php/dav/files/me/Light%20Craft/blobs/ab/x.bin"))
        assertEquals("blobs/", p.relative("https://cloud.example/remote.php/dav/files/me/Light Craft/blobs/"))
        assertNull(p.relative("/remote.php/dav/files/me/Other/x"))
        val xml = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/a/b&amp;c</D:href><D:propstat><D:prop><D:resourcetype><D:collection /></D:resourcetype></D:prop></D:propstat></D:response>
<response xmlns="DAV:"><href>/a/x</href><propstat><prop><getcontentlength>42</getcontentlength></prop></propstat></response></D:multistatus>"""
        val rs = WebDavProvider.responses(xml)
        assertEquals(2, rs.size)
        assertEquals(listOf("/a/b&c"), WebDavProvider.elements(rs[0], "href"))
        assertEquals(listOf("42"), WebDavProvider.elements(rs[1], "getcontentlength"))
    }

    @Test
    fun `plain files and folders move with MOVE, never over another file`() {
        val p = provider()
        val a = p.putPlain(listOf("Photos", "2019", "2019-06-14", "DSC_0001.NEF"), ByteArraySource(ByteArray(10) { 1 }))
        p.putPlain(listOf("Photos", "2019", "2019-06-14", "DSC_0002.NEF"), ByteArraySource(ByteArray(10) { 2 }))
        p.putPlain(listOf("Photos", "2019", "2019-06-20", "Gondola.NEF"), ByteArraySource(ByteArray(10) { 3 }))
        // a name taken at the destination gets a number
        val moved = p.movePlain(a, listOf("Photos", "2019", "2019-06-20", "Gondola.NEF"))
        assertEquals("/Photos/2019/2019-06-20/Gondola (1).NEF", moved.key)
        assertContentEquals(ByteArray(10) { 3 }, dav.files.getValue("/dav/Photos/2019/2019-06-20/Gondola.NEF"), "the file there is untouched")
        assertContentEquals(ByteArray(10) { 1 }, p.get(moved, 100))
        // folders are made as needed
        val deep = p.movePlain(moved, listOf("Photos", "2020", "2020-01-01", "x.NEF"))
        assertEquals("/Photos/2020/2020-01-01/x.NEF", deep.key)
        // a whole folder in one step, only when nothing is at the destination
        assertTrue(p.movePlainFolder(listOf("Photos", "2019", "2019-06-14"), listOf("Photos", "2019", "2019-06-14 Venice")))
        assertContentEquals(ByteArray(10) { 2 }, dav.files.getValue("/dav/Photos/2019/2019-06-14 Venice/DSC_0002.NEF"))
        assertTrue(!p.movePlainFolder(listOf("Photos", "2019", "2019-06-14 Venice"), listOf("Photos", "2019", "2019-06-20")))
        assertContentEquals(ByteArray(10) { 3 }, dav.files.getValue("/dav/Photos/2019/2019-06-20/Gondola.NEF"))
        assertFailsWith<CloudException.Denied> { p.movePlain(deep, listOf("LightCraft", "x.NEF")) }
    }
}
