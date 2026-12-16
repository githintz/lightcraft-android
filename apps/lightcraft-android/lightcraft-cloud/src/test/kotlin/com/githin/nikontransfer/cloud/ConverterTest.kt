package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Converting the cloud's Shutterlink folder between plain Drive files and the encrypted library. */
class ConverterTest {
    private val drive = FakeDrive(pageSize = 50)
    init { drive.folder("LightCraft") }

    @TempDir
    lateinit var tmp: File

    @AfterEach
    fun close() = drive.close()

    private val vault = Vault(Key.random(java.security.SecureRandom()), listOf(
        AccountSecret("g1", "gdrive", "My Google Drive", buildJsonObject {
            put("client_id", JsonPrimitive("client"))
            put("client_secret", JsonPrimitive("secret"))
            put("refresh_token", JsonPrimitive("refresh"))
            put("api", JsonPrimitive(drive.url))
            put("token_url", JsonPrimitive("${drive.url}/token"))
        }),
    ))

    private fun google() = GoogleDriveProvider(
        GoogleDriveConfig("client", "secret", "refresh", "LightCraft", drive.url, "${drive.url}/token"),
        "My Google Drive", sleep = {}, chunk = GoogleDriveProvider.CHUNK_UNIT,
    )

    private fun sync() = DriveSync.open(vault, "dev-phone000000000a", null, DriveSync.defaultProvider()).also { it.pull() }

    private val day = LocalDate.of(2026, 12, 7)
    // a JPEG, a video over several encryption segments and Drive chunks, an empty file
    private val photos = mapOf(
        "DSC_0001.JPG" to Random(1).nextBytes(300_000),
        "DSC_0002.MOV" to Random(2).nextBytes(9 * 1024 * 1024 + 77),
        "DSC_0003.NEF" to ByteArray(0),
    )

    private fun visiblePlain() = drive.files.values.filter { it.mime != FakeDrive.FOLDER && !it.trashed && it.parents.none { p -> drive.files[p]?.name == "LightCraft" } }

    @Test
    fun `plain files move into the library and back, byte for byte, keeping their folders`() {
        val plain = PlainDrive(google())
        for ((n, b) in photos) plain.upload(PhotoFile(n, ByteArraySource(b), day), UploadOptions())

        // plain → encrypted, originals to Drive's trash
        val s1 = sync()
        val toLib = Converter(s1, PlainDrive(google()), File(tmp, "a"))
        val o1 = Converter.Options(Converter.Direction.TO_ENCRYPTED, "Shutterlink", UploadOptions(), removeOriginals = true)
        val r1 = toLib.run(o1, checkpoint = { s1.save() })
        assertEquals(3, r1.converted, r1.summary())
        assertEquals(3, r1.trashed)
        assertTrue(visiblePlain().isEmpty(), "plain originals trashed")
        val inLib = sync().filesIn("Shutterlink")
        assertEquals(
            setOf("Shutterlink/2026/2026-12-07/DSC_0001.JPG", "Shutterlink/2026/2026-12-07/DSC_0002.MOV", "Shutterlink/2026/2026-12-07/DSC_0003.NEF"),
            inLib.map { it.path.joinToString("/") }.toSet(),
        )
        val s2 = sync()
        for (f in inLib) {
            val out = File(tmp, "check")
            s2.download(f.id, out)
            assertContentEquals(photos.getValue(f.path.last()), out.readBytes(), f.path.last())
        }
        assertTrue(drive.rangeRequests > 0, "read in ranges, not whole")

        // running it again finds nothing left to do
        assertEquals(0, Converter(sync(), PlainDrive(google()), File(tmp, "a")).run(o1).converted)

        // encrypted → plain, keeping the library's copies
        val s3 = sync()
        val o2 = Converter.Options(Converter.Direction.TO_PLAIN, "Shutterlink", UploadOptions(), removeOriginals = false)
        val r2 = Converter(s3, PlainDrive(google()), File(tmp, "b")).run(o2, checkpoint = { s3.save() })
        assertEquals(3, r2.converted, r2.summary())
        assertEquals(0, r2.trashed)
        val back = PlainDrive(google()).filesIn("Shutterlink")
        assertEquals(3, back.size)
        for (f in visiblePlain()) assertContentEquals(photos.getValue(f.name), f.data, f.name)
        assertEquals(3, sync().filesIn("Shutterlink").size, "library copies kept")

        // and moving them over trashes the library's entries (restorable there)
        val s4 = sync()
        val r3 = Converter(s4, PlainDrive(google()), File(tmp, "c")).run(o2.copy(removeOriginals = true), checkpoint = { s4.save() })
        assertEquals(3, r3.already)
        assertEquals(3, r3.trashed)
        assertEquals(0, sync().filesIn("Shutterlink").size)
        assertTrue(File(tmp, "c").listFiles().orEmpty().isEmpty(), "temporary files removed")
    }

    @Test
    fun `a copy in the library's trash is brought back before the plain original goes`() {
        // audit #14: the library already has the photo, but in its trash
        val bytes = photos.getValue("DSC_0001.JPG")
        val s0 = sync()
        val stored = s0.upload(PhotoFile("DSC_0001.JPG", ByteArraySource(bytes), day), UploadOptions(), listOf("Shutterlink", "2026", "2026-12-07"), encrypt = true)
        s0.trash(listOf(stored.entryId))
        s0.save()
        assertEquals(0, sync().filesIn("Shutterlink").size)
        PlainDrive(google()).upload(PhotoFile("DSC_0001.JPG", ByteArraySource(bytes), day), UploadOptions())

        val s = sync()
        val o = Converter.Options(Converter.Direction.TO_ENCRYPTED, "Shutterlink", UploadOptions(), removeOriginals = true)
        val r = Converter(s, PlainDrive(google()), File(tmp, "a")).run(o, checkpoint = { s.save() })
        assertEquals(1, r.already, r.summary())
        assertEquals(1, r.trashed)
        assertEquals(listOf("DSC_0001.JPG"), sync().filesIn("Shutterlink").map { it.path.last() }, "out of the library's trash")
    }

    @Test
    fun `a different plain file of the same name and size keeps the library's original`() {
        val bytes = photos.getValue("DSC_0001.JPG")
        val s0 = sync()
        s0.upload(PhotoFile("DSC_0001.JPG", ByteArraySource(bytes), day), UploadOptions(), listOf("Shutterlink", "2026", "2026-12-07"), encrypt = true)
        s0.save()
        // another card's DSC_0001.JPG, by chance the same size
        PlainDrive(google()).upload(PhotoFile("DSC_0001.JPG", ByteArraySource(bytes.copyOf().also { it[9] = (it[9] + 1).toByte() }), day), UploadOptions())

        val s = sync()
        val o = Converter.Options(Converter.Direction.TO_PLAIN, "Shutterlink", UploadOptions(), removeOriginals = true)
        val r = Converter(s, PlainDrive(google()), File(tmp, "b")).run(o, checkpoint = { s.save() })
        assertEquals(0, r.trashed, r.summary())
        assertEquals(1, r.failed.size)
        assertEquals(1, sync().filesIn("Shutterlink").size, "the library's copy is kept")
    }

    @Test
    fun `the phone's own copy is used when its checksum matches, not otherwise`() {
        val plain = PlainDrive(google())
        for ((n, b) in photos) plain.upload(PhotoFile(n, ByteArraySource(b), day), UploadOptions())
        val s = sync()
        val gets = drive.rangeRequests
        val o = Converter.Options(Converter.Direction.TO_ENCRYPTED, "Shutterlink", UploadOptions(), removeOriginals = false)
        val r = Converter(s, PlainDrive(google()), File(tmp, "a")).run(o, local = { f ->
            val b = photos.getValue(f.path.last())
            // a stale phone copy of the JPEG (same size, other bytes) must not be used
            ByteArraySource(if (f.path.last() == "DSC_0001.JPG") b.copyOf().also { it[0] = (it[0] + 1).toByte() } else b)
        }, checkpoint = { s.save() })
        assertEquals(3, r.converted)
        assertEquals(gets + 1 + 0, drive.rangeRequests, "only the JPEG was downloaded (one 8 MB range); the video came from the phone")
        val s2 = sync()
        for (f in s2.filesIn("Shutterlink")) {
            val out = File(tmp, "x")
            s2.download(f.id, out)
            assertContentEquals(photos.getValue(f.path.last()), out.readBytes())
        }
    }

    @Test
    fun `streamed decryption matches the whole-blob decryption`() {
        val key = Key.random(java.security.SecureRandom())
        for (size in listOf(0, 1, BlobCrypto.MIN_SEGMENT - 1, BlobCrypto.MIN_SEGMENT, 3 * BlobCrypto.MIN_SEGMENT + 5)) {
            val plainBytes = Random(size).nextBytes(size)
            val enc = BlobCrypto.encrypt(key, plainBytes, segment = BlobCrypto.MIN_SEGMENT)
            val out = java.io.ByteArrayOutputStream()
            val id = BlobCrypto.decryptStream(key, size.toLong(), { off, len -> enc.copyOfRange(off.toInt(), minOf(enc.size, (off + len).toInt())) }) { out.write(it) }
            assertContentEquals(plainBytes, out.toByteArray(), "size $size")
            assertEquals(ContentId.of(plainBytes), id)
        }
    }
}
