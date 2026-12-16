package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Uploads into any drive folder, and a file that changes while it is sent (the fixture library LightCraft made). */
class DriveSyncTest {
    @TempDir
    lateinit var temp: File

    private val trips = "drive.00000000000000aa" // LightCraft's "Trips" folder, with notes.txt in it

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun open(dir: File, device: String): DriveSync {
        val vault = Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery")
        return DriveSync.open(vault, device, File(temp, "phone-$device"), { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label) else null })
            .also { it.pull() }
    }

    private fun blobs(dir: File): Set<String> = dir.walkTopDown().filter { it.isFile && "blob" in it.path }.map { it.relativeTo(dir).path }.toSet()

    @Test
    fun `files go into any drive folder, with the dashboard's names, and read back`() {
        val dir = library()
        val sync = open(dir, "dev-shutterkeepup0001")
        val other = "a different notes file".toByteArray()
        val top = sync.uploadTo(PhotoFile("report.pdf", ByteArraySource(ByteArray(9_000_000) { (it % 97).toByte() }), null), null, Availability.STANDARD, 1)
        val inTrips = sync.uploadTo(PhotoFile("notes.txt", ByteArraySource(other), null), trips, Availability.FAST, 2)
        assertIs<UploadResult.Stored>(top)
        assertEquals(listOf("report.pdf"), top.path)
        assertEquals(listOf("Trips", "notes (1).txt"), inTrips.path, "Trips already has a notes.txt")
        assertEquals(Availability.FAST, sync.manifest.get(inTrips.entryId)!!.availability)
        assertIs<UploadResult.AlreadyThere>(sync.uploadTo(PhotoFile("notes.txt", ByteArraySource(other), null), trips, Availability.FAST, 2))
        assertTrue(sync.meta.items.getValue(inTrips.entryId).added > 0)
        sync.save()

        val fresh = open(dir, "dev-shutterkeepup0002")
        assertContentEquals(other, fresh.fleet.restore(fresh.manifest.get(inTrips.entryId)!!))
        assertEquals(trips, fresh.manifest.get(inTrips.entryId)!!.parent)
        assertEquals(9_000_000, fresh.fleet.restore(fresh.manifest.get(top.entryId)!!).size)
    }

    @Test
    fun `a folder that is gone, in the bin or not the drive's is refused`() {
        val dir = library()
        val sync = open(dir, "dev-shutterkeepup0003")
        val f = PhotoFile("a.txt", ByteArraySource("a".toByteArray()), null)
        assertThrows<CloudException.NotFound> { sync.uploadTo(f, "drive.ffffffffffffffff", Availability.STANDARD, 1) }
        assertThrows<CloudException.NotFound> { sync.uploadTo(f, "original.1", Availability.STANDARD, 1) }
        assertThrows<CloudException.NotFound> { sync.uploadTo(f, "drive.00000000000000ab", Availability.STANDARD, 1) }
        sync.fleet.record(OpKind.SetTrashed(trips, true))
        assertThrows<CloudException.Denied> { sync.uploadTo(f, trips, Availability.STANDARD, 1) }
    }

    @Test
    fun `a file that changes while it is sent is taken back, blob and all`() {
        val dir = library()
        val sync = open(dir, "dev-shutterkeepup0004")
        val before = blobs(dir)
        val bytes = ByteArray(5_000_000) { (it % 31).toByte() }
        var reads = 0L
        // hashed as it was, then edited while it's being uploaded
        val changing = object : ByteSource {
            override val size = bytes.size.toLong()
            override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
                System.arraycopy(bytes, position.toInt(), dst, off, len)
                reads += len
                if (reads > size) dst[off] = (dst[off] + 1).toByte()
            }
        }
        val e = assertThrows<CloudException.Corrupt> { sync.uploadTo(PhotoFile("video.mp4", changing, null), null, Availability.STANDARD, 1) }
        assertTrue("changed while it was being uploaded" in e.message!!)
        assertNull(sync.manifest.children(null).firstOrNull { it.name == "video.mp4" }, "no entry left")
        assertEquals(before, blobs(dir), "no blob left that doesn't hold what its name says")

        // saved again, it goes up
        val ok = sync.uploadTo(PhotoFile("video.mp4", ByteArraySource(bytes), null), null, Availability.STANDARD, 1)
        assertContentEquals(bytes, sync.fleet.restore(sync.manifest.get(ok.entryId)!!))
    }

    @Test
    fun `the verifying source checks pieces read again and what it skipped`() {
        val data = ByteArray(3_000) { it.toByte() }
        val id = ContentId.of(data)
        val buf = ByteArray(1_000)

        val inOrder = VerifyingSource(ByteArraySource(data), id)
        inOrder.read(0, buf, 0, 1_000)
        inOrder.read(2_000, buf, 0, 1_000) // skips ahead: the gap is hashed too
        inOrder.read(0, buf, 0, 1_000) // read again, the same
        inOrder.verify()

        VerifyingSource(ByteArraySource(data), id).verify() // nothing read, nothing sent

        val other = data.copyOf().also { it[2_500] = 0 }
        val changed = VerifyingSource(ByteArraySource(other), id)
        changed.read(0, buf, 0, 1_000)
        assertThrows<SourceChangedException> { changed.verify() }

        var flip = false
        val flaky = object : ByteSource {
            override val size = data.size.toLong()
            override fun read(position: Long, dst: ByteArray, off: Int, len: Int) {
                System.arraycopy(data, position.toInt(), dst, off, len)
                if (flip) dst[off] = 99
            }
        }
        val again = VerifyingSource(flaky, id)
        again.read(0, buf, 0, 1_000)
        flip = true
        assertThrows<SourceChangedException> { again.read(0, buf, 0, 1_000) }
    }
}
