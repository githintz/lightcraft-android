package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalDate
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GoogleDriveTest {
    private val drive = FakeDrive()
    private val root = drive.folder("LightCraft")
    private val waits = ArrayList<Long>()

    @AfterEach
    fun close() = drive.close()

    private fun config(folder: String = "LightCraft") = GoogleDriveConfig("client", "secret", "refresh", folder, drive.url, "${drive.url}/token")

    private fun provider(folder: String = "LightCraft") =
        GoogleDriveProvider(config(folder), "Test Drive", sleep = { waits += it }, chunk = GoogleDriveProvider.CHUNK_UNIT)

    @Test
    fun `small objects round trip, list by prefix across pages, and delete`() {
        val p = provider()
        val names = (1..5).map { ObjectName.parse("manifest/snapshot-$it.json.enc") }
        for ((i, n) in names.withIndex()) p.put(n, ByteArraySource(ByteArray(10 + i) { 9 }))
        val blob = ObjectName.blob(ContentId.of("x".toByteArray()))
        val ref = p.put(blob, ByteArraySource("x".toByteArray()))
        assertEquals(6, drive.uploads)
        assertTrue(drive.files.values.filter { it.name.startsWith("manifest/") }.all { it.parents == listOf(root) })
        val snaps = p.list(ObjectName.SNAPSHOT_PREFIX)
        assertEquals(names.map { it.value }, snaps.map { it.name.value }, "every page")
        assertEquals(listOf(10L, 11, 12, 13, 14), snaps.map { it.size })
        assertEquals(6, p.list().size)
        assertContentEquals("x".toByteArray(), p.get(ref, 1))
        assertThrows<CloudException.TooLarge> { p.get(RemoteRef(snaps[4].remote.key), 5) }
        p.delete(ref)
        p.delete(ref) // already gone: fine
        assertEquals(5, p.list().size)
        assertEquals(Quota(15L shl 30, 60), p.quota())
    }

    @Test
    fun `copies of an archive are marked, checked, and found again`() {
        val p = provider()
        val big = ByteArray(GoogleDriveProvider.MULTIPART_MAX + 99) { (it % 101).toByte() }
        fun md5(b: ByteArray) = java.security.MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }
        val before = System.currentTimeMillis()
        val made = java.util.concurrent.ConcurrentHashMap<String, String>()
        // several at once into a folder that isn't there yet
        (0 until 4).map { i ->
            Thread {
                val b = if (i == 0) big else ByteArray(1000 + i) { i.toByte() }
                made["drive.$i"] = p.putCopy(listOf("Photos", "Trip", "2025-06-13", "DSC_$i.NEF"), ByteArraySource(b), "drive.$i") { md5(b) }.key
            }.also { it.start() }
        }.forEach { it.join() }
        assertEquals(4, made.size)
        assertEquals(listOf(1, 1, 1), listOf("Photos", "Trip", "2025-06-13").map { drive.named(it).size }, "each folder made once")
        val found = p.copiesSince(before - 5000)
        assertEquals(made.toMap(), found.associate { it.tag to it.ref.key })
        assertEquals(big.size.toLong(), found.single { it.tag == "drive.0" }.size)
        assertTrue(p.copiesSince(before + 60_000).isEmpty())
        // what arrived isn't what was sent
        assertThrows<CloudException.Corrupt> { p.putCopy(listOf("Photos", "x.NEF"), ByteArraySource(ByteArray(10)), "drive.9") { md5(big) } }
        assertTrue(drive.files.values.single { it.name == "x.NEF" }.trashed)
        assertEquals(4, p.copiesSince(before - 5000).size)
    }

    @Test
    fun `a blob that is already there isn't sent again`() {
        val p = provider()
        val data = ByteArraySource("same bytes".toByteArray())
        val blob = ObjectName.blob(ContentId.of("same bytes".toByteArray()))
        val first = p.put(blob, data)
        val second = p.put(blob, data)
        assertEquals(first, second)
        assertEquals(1, drive.uploads)
    }

    @Test
    fun `a stored blob of the wrong size is replaced, not trusted`() {
        val p = provider()
        val bytes = "the whole blob".toByteArray()
        val blob = ObjectName.blob(ContentId.of(bytes))
        p.put(blob, ByteArraySource(bytes.copyOf(5))) // cut short, or planted
        val ref = p.put(blob, ByteArraySource(bytes))
        assertEquals(2, drive.uploads)
        assertContentEquals(bytes, drive.files.getValue(ref.key).data)
        assertEquals(1, drive.files.values.count { it.name == blob.value && !it.trashed }, "the short copy went")
    }

    @Test
    fun `large uploads resume after errors and partly taken chunks`() {
        val p = provider()
        val data = ByteArray(GoogleDriveProvider.MULTIPART_MAX + 700_000) { (it * 13 % 251).toByte() }
        drive.chunkErrors = 2
        drive.halfChunks = true
        val progress = ArrayList<Long>()
        val ref = p.put(ObjectName.parse("blobs/aa/big.bin"), ByteArraySource(data)) { progress += it }
        assertContentEquals(data, drive.files[ref.key]!!.data)
        assertEquals(data.size.toLong(), progress.last())
        assertEquals(2, waits.size, "a wait after each server error")
    }

    @Test
    fun `an expired access token is refreshed once`() {
        val p = provider()
        p.list()
        assertEquals(1, drive.tokens)
        drive.unauthorized = 1
        p.list()
        assertEquals(2, drive.tokens)
    }

    @Test
    fun `a Google account without LightCraft's folder is refused, not filled`() {
        val p = provider(folder = "Elsewhere")
        assertThrows<CloudException.NotFound> { p.put(ObjectName.parse("vault.enc"), ByteArraySource(ByteArray(1))) }
        assertEquals(0, drive.uploads)
    }

    @Test
    fun `credentials never go over plain http to another computer`() {
        assertThrows<CloudException.Denied> { GoogleDriveProvider(config().copy(api = "http://example.com"), "x") }
        assertThrows<CloudException.Denied> { GoogleDriveProvider(config().copy(api = "https://example.com"), "x") }
        assertThrows<CloudException.Denied> { GoogleDriveProvider(config().copy(tokenUrl = "https://googleapis.com.example.com/token"), "x") }
        GoogleDriveProvider(config().copy(api = "https://www.googleapis.com", tokenUrl = "https://oauth2.googleapis.com/token"), "x")
    }

    @Test
    fun `photos stored through the vault's Google account read back on another phone`() {
        val vault = Vault(Key.random(java.security.SecureRandom()), listOf(
            AccountSecret("g1", "gdrive", "My Google Drive", buildJsonObject {
                put("client_id", JsonPrimitive("client"))
                put("client_secret", JsonPrimitive("secret"))
                put("refresh_token", JsonPrimitive("refresh"))
                put("api", JsonPrimitive(drive.url))
                put("token_url", JsonPrimitive("${drive.url}/token"))
            }),
        ))
        val phone = DriveSync.open(vault, "dev-phone000000000a", null, DriveSync.defaultProvider())
        phone.pull()
        val photo = ByteArray(GoogleDriveProvider.MULTIPART_MAX + 1234) { (it % 97).toByte() }
        val r = phone.upload(PhotoFile("DSC_0042.NEF", ByteArraySource(photo), LocalDate.of(2026, 12, 7)), UploadOptions())
        assertIs<UploadResult.Stored>(r)
        assertEquals(listOf("Shutterlink", "2026", "2026-12-07", "DSC_0042.NEF"), r.path)
        phone.save()
        assertEquals(1, drive.named("manifest/snapshot-").size)
        // plain by default: the photo is an ordinary Drive file in Shutterlink/2026/2026-12-07, only meta.drive is a blob
        assertEquals(1, drive.named("blobs/").size, "meta.drive")
        val plain = drive.named("DSC_0042.NEF").single()
        assertContentEquals(photo, plain.data)
        assertEquals("Shutterlink", drive.files.getValue(drive.files.getValue(drive.files.getValue(plain.parents.single()).parents.single()).parents.single()).name)
        assertTrue(PlainKey.isChecked(phone.manifest.get(r.entryId)!!.replicas.values.single()))

        val other = DriveSync.open(vault, "dev-phone000000000b", null, DriveSync.defaultProvider())
        other.pull()
        val e = other.manifest.get(r.entryId)!!
        assertContentEquals(photo, other.fleet.restore(e))
        assertTrue(other.meta.items.getValue(r.entryId).added > 0)
    }

    @Test
    fun `parts of files come back with Range requests, and a server that ignores Range is cut to size`() {
        val p = provider()
        val data = ByteArray(300_000) { (it % 251).toByte() }
        val ref = p.put(ObjectName.blob(ContentId.of(data)), ByteArraySource(data))
        assertContentEquals(data.copyOfRange(1000, 5000), p.getRange(ref, 1000, 4000, data.size.toLong()))
        assertContentEquals(data.copyOfRange(299_990, 300_000), p.getRange(ref, 299_990, 100, data.size.toLong()), "cut at the end")
        assertEquals(0, p.getRange(ref, 400_000, 10, data.size.toLong()).size, "past the end")
        assertEquals(3, drive.rangeRequests)
        drive.ignoreRanges = true
        assertContentEquals(data.copyOfRange(7, 17), p.getRange(ref, 7, 10, data.size.toLong()))

        // an encrypted blob read a segment at a time from Drive
        drive.ignoreRanges = false
        val key = Key(ByteArray(32) { 3 })
        val plain = ByteArray(5 * BlobCrypto.MIN_SEGMENT + 9) { (it * 3).toByte() }
        val sealed = p.put(ObjectName.blob(ContentId.of(plain)), ByteArraySource(BlobCrypto.encrypt(key, plain, TestRandom(9), BlobCrypto.MIN_SEGMENT)))
        val r = BlobReader.open(key, p, sealed, plain.size.toLong())
        val buf = ByteArray(20)
        r.read(4L * BlobCrypto.MIN_SEGMENT - 10, buf, 0, 20)
        assertContentEquals(plain.copyOfRange(4 * BlobCrypto.MIN_SEGMENT - 10, 4 * BlobCrypto.MIN_SEGMENT + 10), buf)
        val out = java.io.ByteArrayOutputStream()
        r.copyTo(out, ContentId.of(plain))
        assertContentEquals(plain, out.toByteArray())
    }
}
