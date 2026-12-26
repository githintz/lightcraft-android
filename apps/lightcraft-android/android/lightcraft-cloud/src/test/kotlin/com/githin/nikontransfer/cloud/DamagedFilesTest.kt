package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Files and servers that are broken, or made to do harm: they end in an error or are passed over, never in a crash. */
class DamagedFilesTest {
    @TempDir
    lateinit var temp: File

    private val key = Key(ByteArray(32) { it.toByte() })
    private val dev = "dev-damagedtest01"

    // ---- photos

    /** A NEF whose maker note's preview directory has a maker note of its own: the same one. */
    @Test
    fun `a maker note that points into itself is looked at once`() {
        val b = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        fun entry(at: Int, tag: Int, type: Int, count: Int, value: Int) { b.putShort(at, tag.toShort()); b.putShort(at + 2, type.toShort()); b.putInt(at + 4, count); b.putInt(at + 8, value) }
        b.put("II".toByteArray()).putShort(42).putInt(8)
        b.putShort(8, 1); entry(10, 0x8769, 4, 1, 100)
        b.putShort(100, 1); entry(102, 0x927C, 7, 3000, 200)
        for ((i, x) in "Nikon\u0000\u0002\u0010\u0000\u0000II".toByteArray(Charsets.ISO_8859_1).withIndex()) b.put(200 + i, x)
        b.putShort(212, 42); b.putInt(214, 8)
        // its directory (at 210 + 8) names the preview directory (at 210 + 100), whose maker note is at 200: from there, as a number that wraps round
        b.putShort(218, 1); entry(220, 0x0011, 4, 1, 100)
        b.putShort(310, 1); entry(312, 0x927C, 7, 3000, 200)
        for ((i, x) in "Nikon\u0000\u0002\u0010\u0000\u0000II".toByteArray(Charsets.ISO_8859_1).withIndex()) b.put(410 + i, x)
        b.putShort(422, 42); b.putInt(424, 8)
        b.putShort(428, 1); entry(430, 0x0011, 4, 1, 100)
        assertEquals(MediaInfo(), MediaInspector.inspect(ByteArraySource(b.array()), "DSC_0001.NEF"))

        // a chain of them as long as the file has room for: each pointing to the next, 220 bytes on
        val long = ByteBuffer.allocate(8 shl 20).order(ByteOrder.LITTLE_ENDIAN)
        fun e(at: Int, tag: Int, value: Int) { long.putShort(at, 1); long.putShort(at + 2, tag.toShort()); long.putShort(at + 4, if (tag == 0x927C) 7 else 4); long.putInt(at + 6, if (tag == 0x927C) 1000 else 1); long.putInt(at + 10, value) }
        long.put("II".toByteArray()).putShort(42).putInt(8)
        e(8, 0x8769, 40)
        e(40, 0x927C, 100)
        var at = 100
        while (at + 400 < long.capacity()) {
            for ((i, x) in "Nikon\u0000\u0002\u0010\u0000\u0000II".toByteArray(Charsets.ISO_8859_1).withIndex()) long.put(at + i, x)
            long.putShort(at + 12, 42); long.putInt(at + 14, 8)
            e(at + 18, 0x0011, 40)
            e(at + 50, 0x927C, 60)
            at += 70
        }
        assertEquals(MediaInfo(), MediaInspector.inspect(ByteArraySource(long.array()), "DSC_0002.NEF"))
    }

    // ---- servers

    @Test
    @Timeout(20)
    fun `a folder's list is read in one pass however odd it is`() {
        val item = "<d:response><d:href>/a/%s</d:href><d:propstat><d:prop><d:getcontentlength>7</d:getcontentlength></d:prop></d:propstat></d:response>"
        fun list(inner: String) = DavXml.read("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">$inner</d:multistatus>")

        val a = list("<!-- <d:response> --><d:response a='>'><d:href><![CDATA[/a/b&c]]></d:href><d:status>HTTP/1.1 200 OK</d:status></d:response>" + item.format("x&#32;&#x79;&amp;amp;&unknown;&"))
        assertTrue(a.whole)
        assertEquals(listOf("/a/b&c", "/a/x y&amp;&unknown;&"), a.items.map { it.href })
        assertEquals("7", a.items[1].props["getcontentlength"])

        // the properties that couldn't be told, before those that could
        val told = list("<d:response><d:href>/a/f</d:href><d:propstat><d:prop><d:getetag/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:getetag>\"1\"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>").items.single()
        assertEquals(Triple("\"1\"", true, true), Triple(told.props["getetag"], told.folder, told.known))
        assertFalse(list("<d:response><d:href>/a/f</d:href><d:status>HTTP/1.1 500 Error</d:status></d:response>").items.single().known)

        // cut short, or tags that don't fit together: not a whole list
        assertFalse(DavXml.read("<d:multistatus>" + item.format("x")).whole)
        assertFalse(DavXml.read("<d:multistatus>" + item.format("x") + "<d:response><d:href>/a/y</d:multistatus>").whole)
        assertFalse(DavXml.read("").whole)
        assertFalse(DavXml.read("<html><body>Sign in</body></html>").whole)
        assertTrue(DavXml.read("<multistatus xmlns=\"DAV:\"/>").whole)
        assertFailsWith<CloudException.Corrupt> { DavXml.read("<!DOCTYPE x [<!ENTITY a \"aaaa\">]><multistatus/>") }

        // megabytes made to be slow for search patterns: each a second at most
        val n = 2_000_000
        for (odd in listOf("<d:response>".repeat(n / 12), "<d:response ".repeat(n / 12), "<".repeat(n), "&".repeat(n), "<d:href>" + "&#".repeat(n / 2), "<d:response a=\"".repeat(n / 15), "<!--".repeat(n / 4), "<![CDATA[".repeat(n / 9), ":".repeat(n))) {
            assertFalse(DavXml.read("<d:multistatus>$odd").whole)
        }
        assertEquals(20_000, list((1..20_000).joinToString("") { item.format("$it.NEF") }).items.size)
    }

    @Test
    fun `only this device's own addresses count as this device`() {
        for (h in listOf("localhost", "LOCALHOST", "127.0.0.1", "127.1.2.255", "::1", "[::1]")) assertTrue(WebDavProvider.isLocal(h), h)
        for (h in listOf("127.example.com", "127.0.0.1.example.com", "127.0.0.256", "127.0.0", "localhost.example.com", "10.0.0.1", "")) assertFalse(WebDavProvider.isLocal(h), h)
        assertFailsWith<CloudException.Denied> { WebDavProvider(WebDavConfig("http://127.example.com/dav/", "me", "pw"), "t") }
    }

    /** A server that sends whole files whatever is asked for. */
    private class Whole(val file: ByteArray) : Provider {
        override val info get() = ProviderInfo("test", "test", null)
        override fun quota() = Quota(null, 0)
        override fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef = error("only read")
        override fun delete(remote: RemoteRef) = error("only read")
        override fun list(prefix: String): List<Listed> = emptyList()
        var limit = 0L
        override fun get(remote: RemoteRef, maxLen: Long): ByteArray {
            limit = maxLen
            if (file.size > maxLen) throw CloudException.TooLarge(file.size.toLong(), maxLen)
            return file
        }
    }

    @Test
    fun `a server that knows no parts of files doesn't send a video into memory`() {
        val small = Whole(ByteArray(3_000_000) { it.toByte() })
        val back = ByteArray(100)
        PlainReader(small, RemoteRef("x"), 3_000_000).read(1_000_000, back, 0, 100)
        assertContentEquals(small.file.copyOfRange(1_000_000, 1_000_100), back)
        assertEquals(3_000_000, small.limit)
        val video = 4L shl 30
        for (r in listOf(PlainReader(small, RemoteRef("x"), video), PieceReader(small, RemoteRef("x"), video))) {
            r.read(0, back, 0, 100)
            assertTrue(small.limit <= 64L shl 20, "${small.limit}")
        }
        assertEquals(80L shl 20, answerLimit(video, 80 shl 20), "a part larger than that is asked for by itself")
    }

    @Test
    fun `a whole file isn't begun when the day's allowance hasn't room for it`() {
        val meter = DownloadMeter().also { it.limits = mapOf("a" to 10_000L) }
        val file = Whole(ByteArray(9_500) { 1 })
        val p = MeteredProvider(file, "a", "OpenDrive", meter)
        val out = java.io.ByteArrayOutputStream()
        meter.background {
            assertFailsWith<CloudException.Transient> { PlainReader(p, RemoteRef("x"), 9_500).copyTo(out, ContentId.of(file.file)) }
        }
        assertEquals(0L, meter.used("a"))
        PlainReader(p, RemoteRef("x"), 9_500).copyTo(out, ContentId.of(file.file)) // asked for by the user: read
        assertEquals(9_500, out.size())
    }

    // ---- the library's index

    private fun fleet(device: String, a: Account, inParts: Boolean) = Fleet(listOf(a), key, device, Manifest()).also {
        it.writeParts = inParts
        it.parts = ManifestParts(key, MemoryPartStore())
    }

    @Test
    fun `broken indexes with high numbers don't hide the good ones, nor use the numbers up`() {
        for (inParts in listOf(true, false)) {
            val dir = File(temp, "acct-$inParts").also { it.mkdirs() }
            val a = Account("acct-a", FolderProvider(dir, "a"))
            val f = fleet(dev, a, inParts)
            f.manifest.record(dev, OpKind.Create(Entry.folder("drive.top", "Photos", null)))
            f.saveManifest()
            fun name(clock: Long) = if (inParts) ObjectName.index(clock) else ObjectName.snapshot(clock)
            val prefix = if (inParts) ObjectName.INDEX_PREFIX else ObjectName.SNAPSHOT_PREFIX
            val good = a.provider.list(prefix).single()
            val clock = (if (inParts) ObjectName.indexClock(good.name) else ObjectName.snapshotClock(good.name))!!
            // cut short, no manifest at all, and (an index) a good one under another number
            for (i in 1..14) a.provider.put(name(clock + i * 100_000L), ByteArraySource(a.provider.get(good.remote, 1L shl 20).let { if (i % 2 == 0) it.copyOf(it.size / 2) else ByteArray(300) { 7 } }))
            if (inParts) a.provider.put(name(clock + 99_000_000L), ByteArraySource(a.provider.get(good.remote, 1L shl 20)))
            // numbers no library gets to: one no device follows, one that is no manifest
            a.provider.put(name(1L shl 52), ByteArraySource(ByteArray(300)))
            a.provider.put(ObjectName.parse("${prefix}18446744073709551615.json.enc"), ByteArraySource(ByteArray(300)))

            val g = fleet("dev-damagedtest02", a, inParts)
            val m = assertNotNull(g.loadManifest(), "parts=$inParts")
            assertEquals(listOf("Photos"), m.entries().map { it.name }.toList())
            assertTrue(m.clock <= clock + (1 shl 20), "the clock stays the library's: ${m.clock}")

            // the next saves are kept, and found, beside the broken ones
            g.manifest.merge(m)
            for (i in 1..6) {
                g.manifest.record("dev-damagedtest02", OpKind.Create(Entry.folder("drive.n$i", "New $i", null)))
                assertEquals(emptyList(), g.saveManifest())
            }
            assertTrue(g.manifest.clock < 1L shl 41, "${g.manifest.clock}")
            val h = assertNotNull(fleet("dev-damagedtest03", a, inParts).loadManifest())
            assertEquals(7, h.entries().count(), "parts=$inParts")
        }
    }

    @Test
    fun `an index part is unpacked into no more room than it needs, and no more than is allowed`() {
        val packed = ManifestParts.gzip(ByteArray(5_000_000))
        assertEquals(5_000_000, ManifestParts.gunzip(packed, 6_000_000).size)
        assertFailsWith<CloudException.TooLarge> { ManifestParts.gunzip(packed, 4_000_000) }
    }

    @Test
    fun `records with an impossible parent or size are refused`() {
        val content = ContentId.of(byteArrayOf(1))
        assertFailsWith<CloudException.Corrupt> { Op(Stamp(1, dev), OpKind.Create(Entry.file("drive.a", "a.NEF", null, content, -5))).check() }
        assertFailsWith<CloudException.Corrupt> { Op(Stamp(1, dev), OpKind.SetContent("drive.a", content, -1)).check() }
        val m = Manifest()
        m.record(dev, OpKind.Create(Entry.file("drive.a", "a.NEF", null, content, 5)))
        val good = m.toSnapshot().decodeToString()
        Manifest.fromSnapshot(good.toByteArray())
        assertFailsWith<CloudException.Corrupt> { Manifest.fromSnapshot(good.replace("\"${content.hex}\",5", "\"${content.hex}\",-5").also { assertTrue(it != good) }.toByteArray()) }
        assertFailsWith<CloudException.Corrupt> { Manifest.fromSnapshot(good.replace(Regex("(\"parent\":\\{\"at\":\\{[^}]*\\},\"value\":)null"), "$1\"../x\"").also { assertTrue(it != good) }.toByteArray()) }
    }

    @Test
    @Timeout(20)
    fun `folders in a circle show at the top, whatever its length`() {
        for (n in listOf(1, 2, 3, 300, 1000)) {
            val m = Manifest()
            for (i in 0 until n) m.record(dev, OpKind.Create(Entry.folder("f$i", "Folder $i", "f${(i + 1) % n}")))
            m.record(dev, OpKind.Create(Entry.folder("under", "Under", "f0")))
            m.record(dev, OpKind.Create(Entry.folder("deeper", "Deeper", "under")))
            m.record(dev, OpKind.Create(Entry.file("p", "p.NEF", "f0", ContentId.of(byteArrayOf(1)), 1)))
            assertEquals(n, m.children(null).size, "$n")
            assertEquals("f0", m.effectiveParent("under"))
            assertEquals("under", m.effectiveParent("deeper"))
            assertEquals(listOf("Folder 0", "Under", "Deeper"), m.path("deeper"))
        }
        val deep = Manifest()
        for (i in 0 until 400) deep.record(dev, OpKind.Create(Entry.folder("d$i", "D$i", if (i == 0) null else "d${i - 1}")))
        assertEquals("d398", deep.effectiveParent("d399"))
    }

    // ---- the vault, and what newer versions write

    @Test
    fun `a level that can't be read needs an update, a missing one doesn't`() {
        fun of(json: String) = Requires.fromJson(Json.parseToJsonElement(json))
        assertEquals(Requires(), Requires.fromJson(null))
        assertEquals(Requires(1, 2), of("""{"write":2}"""))
        assertEquals(Requires(1, 1), of("""{"read":0,"write":null}"""))
        for (odd in listOf("""{"read":"three"}""", """{"read":99999999999}""", """{"read":{"level":3}}""", "\"3\"", "[3]")) {
            assertFailsWith<CloudException.NeedsUpdate>(odd) { LibraryLevel.checkRead(of(odd)) }
        }
        assertFailsWith<CloudException.NeedsUpdate> { LibraryLevel.checkWrite(of("""{"write":2.5}""")) }
    }

    @Test
    fun `a vault can't ask for more memory than a phone has`() {
        VaultParams(256 * 1024, 3, 1).check()
        assertFailsWith<CloudException.Unsupported> { VaultParams(256 * 1024 + 1, 3, 1).check() }
    }

    @Test
    fun `what a newer version adds to the vault, rules and albums is kept`() {
        fun json(b: ByteArray) = Json.parseToJsonElement(b.decodeToString()).jsonObject
        val v = Vault(key, listOf(AccountSecret("a", "folder", "A", JsonObject(emptyMap()))))
        val sealed = JsonObject(v.body() + mapOf("future" to JsonPrimitive("x")))
        val back = Vault.fromBody(sealed.toString().toByteArray(), "test")
        assertEquals(JsonPrimitive("x"), Vault.open(back.seal("pass", VaultParams.TEST), "pass").body()["future"])
        assertNull(back.withoutLinks().body(withLinks = false)["future"], "linked apps get what is known only")
        assertEquals(JsonPrimitive("x"), v.mergedWith(back).body()["future"])
        assertFalse(v.sameAs(back))
        assertEquals(back.body(), Vault.fromBody(back.body().toString().toByteArray(), "test").body())

        val rules = """{"version":1,"mode":"split","accounts":{"a":{"role":"main","share":0.5,"later":[1]}},"soon":true}"""
        val r = json(PlacementRules.fromJson(rules.toByteArray()).toJson())
        assertEquals("[1]", r["accounts"]!!.jsonObject["a"]!!.jsonObject["later"].toString())
        assertEquals(JsonPrimitive(true), r["soon"])

        val albums = AlbumFolders()
        val id = albums.create("Venice", listOf("day1"), now = 5)
        val more = albums.toJson().decodeToString().replace("\"name\":\"Venice\"", "\"name\":\"Venice\",\"colour\":\"blue\"")
        val a = AlbumFolders.fromJson(more.toByteArray())
        a.rename(id, "Venice 2025", now = 6)
        assertEquals(JsonPrimitive("blue"), json(a.toJson())["folders"]!!.jsonObject[id]!!.jsonObject["colour"])
    }

    // ---- files that change while they are sent

    @Test
    fun `a file that changes is noticed whichever pieces it is read again in`() {
        val size = 700_000
        val data = ByteArray(size) { (it * 31 + it / 700).toByte() }
        val now = data.copyOf()
        val live = object : ByteSource {
            override val size = data.size.toLong()
            override fun read(position: Long, dst: ByteArray, off: Int, len: Int) = System.arraycopy(now, position.toInt(), dst, off, len)
        }
        fun fresh() = VerifyingSource(live, ContentId.of(data)).also { v -> val b = ByteArray(100_000); for (i in 0 until 5) v.read(i * 100_000L, b, 0, b.size) }
        val buf = ByteArray(size)
        // unchanged: any pieces, over the end of what was read, then the whole is right
        fresh().run { read(10, buf, 0, 77); read(262_100, buf, 5, 90_000); read(450_000, buf, 0, 250_000); read(0, buf, 0, size); verify() }
        for ((changed, from, len) in listOf(
            Triple(50, 0, 60), Triple(300_000, 299_999, 2), Triple(300_000, 200_000, 150_000), Triple(480_000, 479_000, 2_000), Triple(262_144, 262_144, 1), Triple(10, 5, 600_000),
        )) {
            data.copyInto(now)
            val v = fresh()
            now[changed] = (now[changed] + 1).toByte()
            assertFailsWith<SourceChangedException>("$changed in $from+$len") { v.read(from.toLong(), buf, 0, len) }
        }
    }

    @Test
    fun `an edit record's picture that is far too large is left out`() {
        fun record(chars: Int) = """{"format":"lightcraft-edit","version":1,"photo":"p","content":"c","device":"d","modified":1,"thumbnail":"${"A".repeat(chars)}"}""".toByteArray()
        assertNotNull(EditLook.decode(record(200_000))!!.thumbnail)
        assertNull(EditLook.decode(record(3_000_000))!!.thumbnail)
    }

    // ---- the phone's own copies

    @Test
    fun `the drive's dates and stars are kept encrypted on the phone, and an old readable copy goes`() {
        val dir = File(temp, "local").also { it.mkdirs() }
        val meta = DriveMeta().also { it.items["drive.venice"] = ItemMeta(1, 2, true, null) }
        File(dir, DriveMeta.FILE).writeBytes(meta.toJson())
        assertEquals(meta.items.toMap(), DriveMeta.loadLocal(dir, key)!!.items.toMap(), "the old kind is still read")
        meta.items["drive.b"] = ItemMeta(3, 4)
        meta.saveLocal(dir, key)
        assertFalse(File(dir, DriveMeta.FILE).exists())
        assertFalse(File(dir, DriveMeta.LOCAL_FILE).readBytes().decodeToString().contains("venice"))
        assertEquals(meta.items.toMap(), DriveMeta.loadLocal(dir, key)!!.items.toMap())
        assertNull(DriveMeta.loadLocal(dir, Key(ByteArray(32) { 9 })), "another library's key reads nothing")
        assertEquals(listOf(DriveMeta.LOCAL_FILE), dir.list()!!.toList())
    }

    @Test
    fun `encrypting into a file gives what decrypting reads, of any size`() {
        for (n in listOf(0, 1, 4096, BlobCrypto.DEFAULT_SEGMENT, BlobCrypto.DEFAULT_SEGMENT + 5)) {
            val f = File(temp, "e$n")
            val plain = ByteArray(n) { it.toByte() }
            BlobCrypto.encryptTo(f, key, plain)
            assertContentEquals(plain, BlobCrypto.decrypt(key, f.readBytes(), 1L shl 30))
        }
    }

    @Test
    fun `the download counts go when the library is forgotten`() {
        val meter = DownloadMeter().also { it.limits = mapOf("a" to 100L) }
        meter.add("a", 50)
        meter.clear()
        assertEquals(0L, meter.used("a"))
        assertFalse(meter.toJson().decodeToString().contains("\"a\""))
    }
}
