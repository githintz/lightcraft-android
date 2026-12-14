package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlainDriveTest {
    private val drive = FakeDrive()

    @AfterEach
    fun close() = drive.close()

    private fun provider() = GoogleDriveProvider(
        GoogleDriveConfig("client", "secret", "refresh", "LightCraft", drive.url, "${drive.url}/token"),
        "Test Drive", sleep = {}, chunk = GoogleDriveProvider.CHUNK_UNIT,
    )

    private fun plain() = PlainDrive(provider(), today = { LocalDate.of(2026, 12, 8) })

    @Test
    fun `photos become ordinary files in year and day folders, typed for Drive's preview`() {
        val p = plain()
        val jpeg = Random(1).nextBytes(300_000)
        val video = Random(2).nextBytes(6 * 1024 * 1024 + 123) // resumable
        val day = LocalDate.of(2026, 12, 7)
        val a = p.upload(PhotoFile("DSC_0001.JPG", ByteArraySource(jpeg), day), UploadOptions())
        val b = p.upload(PhotoFile("DSC_0002.MOV", ByteArraySource(video), day), UploadOptions())
        val c = p.upload(PhotoFile("DSC_0003.NEF", ByteArraySource(byteArrayOf(1, 2, 3)), null), UploadOptions(byDate = true))
        assertIs<UploadResult.Stored>(a)
        assertEquals(listOf("Shutterlink", "2026", "2026-12-07", "DSC_0001.JPG"), a.path)
        assertEquals(listOf("Shutterlink", "2026", "2026-12-08", "DSC_0003.NEF"), c.path, "no capture date: today")
        assertTrue(a.entryId.startsWith(PlainDrive.ID_PREFIX))

        val folders = drive.files.values.filter { it.mime == FakeDrive.FOLDER }
        assertEquals(listOf("Shutterlink", "2026", "2026-12-07", "2026-12-08"), folders.map { it.name }, "one of each folder")
        val top = folders.first { it.name == "Shutterlink" }
        assertEquals(listOf("root"), top.parents)
        val files = drive.files.values.filter { it.mime != FakeDrive.FOLDER }
        assertEquals(listOf("image/jpeg", "video/quicktime", "image/x-nikon-nef"), files.map { it.mime })
        assertContentEquals(jpeg, files[0].data)
        assertContentEquals(video, files[1].data, "not encrypted")
        assertEquals(b.entryId, PlainDrive.ID_PREFIX + files[1].id)

        // the listing a new run (or another phone) sees
        val listed = plain().filesIn("Shutterlink")
        assertEquals(
            setOf("Shutterlink/2026/2026-12-07/DSC_0001.JPG", "Shutterlink/2026/2026-12-07/DSC_0002.MOV", "Shutterlink/2026/2026-12-08/DSC_0003.NEF"),
            listed.map { it.path.joinToString("/") }.toSet(),
        )
        assertEquals(video.size.toLong(), listed.first { it.path.last() == "DSC_0002.MOV" }.size)
        assertEquals(emptyList(), plain().filesIn("Nothing here"))
    }

    @Test
    fun `a file already in its folder isn't sent again, another of the same name is`() {
        val bytes = Random(3).nextBytes(1000)
        val day = LocalDate.of(2026, 12, 7)
        plain().upload(PhotoFile("DSC_0001.JPG", ByteArraySource(bytes), day), UploadOptions())
        val uploads = drive.uploads
        val again = plain().upload(PhotoFile("DSC_0001.JPG", ByteArraySource(bytes), day), UploadOptions())
        assertIs<UploadResult.AlreadyThere>(again)
        assertEquals(uploads, drive.uploads)
        val other = plain().upload(PhotoFile("DSC_0001.JPG", ByteArraySource(bytes + 1), day), UploadOptions())
        assertIs<UploadResult.Stored>(other)
        assertEquals(1, drive.files.values.count { it.name == "Shutterlink" }, "folders reused across runs")
    }

    @Test
    fun `a day folder labelled in Drive takes that day's photos`() {
        val p = plain()
        p.upload(PhotoFile("a.jpg", ByteArraySource(byteArrayOf(1)), LocalDate.of(2025, 6, 12)), UploadOptions(folder = "Photos"))
        val year = drive.files.values.first { it.mime == FakeDrive.FOLDER && it.name == "2025" }
        val prov = provider()
        prov.plainFolder(year.id, "2025-06-13 Venice")
        val r = plain().upload(PhotoFile("b.jpg", ByteArraySource(byteArrayOf(2)), LocalDate.of(2025, 6, 13)), UploadOptions(folder = "Photos"))
        assertEquals(listOf("Photos", "2025", "2025-06-13 Venice", "b.jpg"), r.path)
        assertEquals(0, drive.files.values.count { it.name == "2025-06-13" }, "no second folder for the day")
    }

    @Test
    fun `without date folders everything goes in the top folder`() {
        val r = plain().upload(PhotoFile("a.jpg", ByteArraySource(byteArrayOf(1)), LocalDate.of(2020, 1, 1)), UploadOptions(folder = "Camera", byDate = false))
        assertEquals(listOf("Camera", "a.jpg"), r.path)
    }
}
