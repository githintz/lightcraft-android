package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What an app's small records cost it: read once and kept, and several at the same time. */
@OptIn(StorageManagerApi::class)
class RecordsAtOnceTest {
    @TempDir
    lateinit var temp: File

    private val reads = AtomicInteger()
    private val going = AtomicInteger()
    @Volatile private var most = 0
    @Volatile private var slow = 0L
    /** Waited for before a file larger than a record is stored. */
    @Volatile private var gate: CountDownLatch? = null
    private val atGate = CountDownLatch(1)

    private fun library(): File = File(temp, "library").also { dest -> if (!dest.exists()) File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest) }

    private inner class Watched(private val of: Provider) : Provider by of {
        private fun <T> counted(block: () -> T): T {
            most = maxOf(most, going.incrementAndGet())
            try {
                if (slow > 0) Thread.sleep(slow)
                return block()
            } finally {
                going.decrementAndGet()
            }
        }

        override fun get(remote: RemoteRef, maxLen: Long): ByteArray = counted { reads.incrementAndGet(); of.get(remote, maxLen) }

        override fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef {
            waitFor(data)
            return counted { of.put(name, data, onProgress) }
        }

        override fun putPlain(path: List<String>, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef {
            waitFor(data)
            return of.putPlain(path, data, onProgress)
        }

        private fun waitFor(data: ByteSource) {
            if (data.size > 50_000) gate?.let { atGate.countDown(); it.await(20, TimeUnit.SECONDS) }
        }
    }

    private fun open(device: String): DriveSync = DriveSync.open(
        Vault.open(File(library(), "acct-a/vault.enc").readBytes(), "correct horse battery"), "dev-$device-00000001", File(temp, device),
        { s -> if (s.provider == "folder") Watched(FolderProvider(File(library(), s.id), s.label, File(library(), "plain-${s.id}"))) else null },
    ).also { it.pull() }

    private fun set(n: Int) = MergeSet(MergeKind.HDR, "album1", listOf("p$n", "q$n", "r$n"), foundAt = 10)

    @Test
    fun `merge records are read several at once, and not again after the app was closed`() {
        val keep = open("keep")
        val book = MergeBook(keep, "Pixel 8")
        for (n in 1..20) set(n).let { book.writeSet(MergeSet.keyOf(it.kind, it.photos), it.copy(work = MergeWork.PREVIEWED, workAt = 10, preview = ByteArray(3_000) { b -> (b * n).toByte() }, previewOf = it.photos)) }
        keep.save()

        val dir = File(temp, "kept")
        val first = open("craft")
        reads.set(0); most = 0; slow = 40
        assertEquals(20, MergeBook(first, "LightCraft", dir).state().sets.size)
        assertTrue(reads.get() >= 20 && most in 4..8, "${reads.get()} reads, $most at once")
        slow = 0

        // closed and opened again: nothing is read, and the files on the phone say nothing to anyone else
        reads.set(0)
        val again = MergeBook(first, "LightCraft", dir)
        assertEquals(20, again.state().sets.size)
        assertEquals(0, reads.get())
        assertTrue(dir.listFiles()!!.size == 20 && dir.listFiles()!!.none { String(it.readBytes(), Charsets.ISO_8859_1).contains("album1") })

        // one changed: only that one; its own are never read back
        val one = set(3).let { MergeSet.keyOf(it.kind, it.photos) }
        book.writeSet(one, book.working(one)!!.copy(decision = MergeDecision.MERGE, decisionAt = 30))
        keep.save()
        first.pull()
        reads.set(0)
        assertEquals(MergeDecision.MERGE, again.state().sets.getValue(one).decision)
        assertEquals(1, reads.get())
        reads.set(0)
        again.writeSet(one, again.working(one)!!.copy(work = MergeWork.MERGING, workAt = 40, workUntil = 99))
        assertEquals(MergeWork.MERGING, again.state().sets.getValue(one).work)
        assertEquals(0, reads.get())

        // a kept file that is damaged is read from the library again
        dir.listFiles()!!.first().writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(21, MergeBook(first, "LightCraft", dir).records().size)
        assertEquals(1, reads.get())
    }

    @Test
    fun `many edit records are sent a few at a time, all of them`() {
        val s = open("craft")
        val records = (1..40).associate { DriveSync.editRecordId("photo$it", "dev-craft-00000001") to "{\"n\":$it}".toByteArray() }
        most = 0; slow = 20
        assertEquals(records.keys, s.writeEditRecords(records))
        assertTrue(most in 3..6, "$most at once")
        slow = 0
        s.save()
        val other = open("other")
        for ((id, data) in records) assertEquals(String(data), String(other.readEditRecord(id)))
        // the same again: nothing to send
        most = 0
        assertEquals(records.keys, s.writeEditRecords(records))
        assertEquals(0, most)
    }

    @Test
    fun `a large file on its way doesn't keep the library from being read, changed and saved`() {
        val s = open("craft")
        val photo = assertIs<UploadResult.Stored>(s.upload(PhotoFile("P1.NEF", ByteArraySource(ByteArray(900) { it.toByte() }), LocalDate.of(2026, 6, 14)), UploadOptions(folder = "Shoot"))).entryId
        s.save()
        gate = CountDownLatch(1)
        var result: UploadResult? = null
        val large = thread { result = s.uploadMerged(photo, PhotoFile("P1-HDR.dng", ByteArraySource(ByteArray(200_000) { (it * 7).toByte() }), LocalDate.now()), UploadOptions()) }
        assertTrue(atGate.await(20, TimeUnit.SECONDS))
        // meanwhile: a record written and saved, and another device takes it in and changes something itself
        val id = DriveSync.editRecordId(photo, "dev-craft-00000001")
        s.writeEditRecord(id, "{}".toByteArray())
        s.save()
        val other = open("other")
        assertEquals("{}", String(other.readEditRecord(id)))
        assertTrue(other.manifest.entries().none { it.name == "P1-HDR.dng" }, "a file nobody has yet")
        other.writeEditRecord(DriveSync.editRecordId(photo, "dev-other-00000001"), "{}".toByteArray())
        other.save()
        s.pull()
        gate!!.countDown()
        large.join(20_000)
        s.save()
        val dng = assertIs<UploadResult.Stored>(result)
        other.pull()
        assertEquals(1, other.manifest.entries().count { it.name == "P1-HDR.dng" && it.replicas.isNotEmpty() })
        assertEquals(s.manifest.effectiveParent(photo), other.manifest.effectiveParent(dng.entryId))
        assertEquals(2, other.editRecords().size - open("fresh").editRecords().count { !it.id.startsWith(DriveSync.editRecordPrefix(photo)) })
    }
}
