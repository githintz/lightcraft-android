package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BlobReaderTest {
    @TempDir
    lateinit var temp: File

    private val key = Key(ByteArray(32) { 7 })
    private val seg = BlobCrypto.MIN_SEGMENT

    private fun plain(n: Int) = ByteArray(n) { (it * 31 + 5).toByte() }

    /** A reader over [stored], counting fetches. */
    private class Store(val bytes: ByteArray) {
        var fetches = 0
        fun fetch(offset: Long, length: Int): ByteArray {
            fetches++
            if (offset >= bytes.size) return ByteArray(0)
            return bytes.copyOfRange(offset.toInt(), minOf(bytes.size.toLong(), offset + length).toInt())
        }
    }

    private fun reader(stored: ByteArray, size: Long, k: Key = key) = Store(stored).let { s -> s to BlobReader(k, size, s::fetch) }

    @Test
    fun `any range reads back the plaintext, for every size around segment edges`() {
        for (n in listOf(0, 1, seg - 1, seg, seg + 1, 3 * seg + 5)) {
            val p = plain(n)
            val (_, r) = reader(BlobCrypto.encrypt(key, p, TestRandom(n.toLong()), seg), n.toLong())
            assertEquals(seg, r.segment)
            assertEquals(BlobCrypto.encryptedLen(n.toLong(), seg), r.storedSize)
            assertContentEquals(p, r.readAll(), "size $n")
            val rnd = java.util.Random(n.toLong())
            repeat(50) {
                if (n == 0) return@repeat
                val from = rnd.nextInt(n)
                val len = rnd.nextInt(n - from + 1)
                val buf = ByteArray(len)
                r.read(from.toLong(), buf, 0, len)
                assertContentEquals(p.copyOfRange(from, from + len), buf, "size $n at $from+$len")
            }
        }
    }

    @Test
    fun `only the segments a read touches are fetched`() {
        val p = plain(10 * seg)
        val (store, r) = reader(BlobCrypto.encrypt(key, p, TestRandom(1), seg), p.size.toLong())
        assertEquals(1, store.fetches, "the header (and the first segment with it)")
        val buf = ByteArray(10)
        r.read(7L * seg + 3, buf, 0, 10)
        assertEquals(2, store.fetches)
        r.read(7L * seg + 100, buf, 0, 10)
        assertEquals(2, store.fetches, "cached")
        assertContentEquals(p.copyOfRange(7 * seg + 100, 7 * seg + 110), buf)
    }

    @Test
    fun `wrong key, damage, and a wrong recorded size are errors, never data`() {
        val p = plain(3 * seg + 10)
        val stored = BlobCrypto.encrypt(key, p, TestRandom(2), seg)
        assertThrows<CloudException.Corrupt> { reader(stored, p.size.toLong(), Key(ByteArray(32) { 8 })) }

        val damaged = stored.copyOf().also { it[BlobCrypto.HEADER_LEN + 2 * (seg + 16) + 5] = (it[BlobCrypto.HEADER_LEN + 2 * (seg + 16) + 5] + 1).toByte() }
        val (_, r) = reader(damaged, p.size.toLong())
        val ok = ByteArray(seg)
        r.read(seg.toLong(), ok, 0, seg) // the second segment is fine
        assertContentEquals(p.copyOfRange(seg, 2 * seg), ok)
        assertThrows<CloudException.Corrupt> { r.read(2L * seg, ByteArray(1), 0, 1) }

        // a size that doesn't match the stored blob puts the "last" segment in the wrong place
        for (wrong in listOf(p.size - 1L, p.size + 1L, p.size - 10L, 4L * seg)) {
            val (_, w) = reader(stored, wrong)
            assertThrows<CloudException.Corrupt>("size $wrong") { w.readAll() }
        }
        // cut short
        val (_, cut) = reader(stored.copyOf(stored.size - 3), p.size.toLong())
        assertThrows<CloudException.Corrupt> { cut.readAll() }
        // not a blob at all
        assertThrows<CloudException.Corrupt> { reader(ByteArray(200), 100) }
        assertThrows<CloudException.Corrupt> { reader(ByteArray(10), 100) }
    }

    @Test
    fun `a full copy checks the content id, so a swapped blob of the same size is caught`() {
        val a = plain(2 * seg + 1)
        val b = plain(2 * seg + 1).also { it[100] = 0 }
        val storedB = BlobCrypto.encrypt(key, b, TestRandom(3), seg)
        val (_, r) = reader(storedB, a.size.toLong())
        assertThrows<CloudException.Corrupt> { r.copyTo(ByteArrayOutputStream(), ContentId.of(a)) }
        val out = ByteArrayOutputStream()
        val progress = ArrayList<Long>()
        reader(storedB, b.size.toLong()).second.copyTo(out, ContentId.of(b)) { progress += it }
        assertContentEquals(b, out.toByteArray())
        assertEquals(listOf(seg.toLong(), 2L * seg, 2L * seg + 1), progress)
    }

    @Test
    fun `restoreTo streams to a file and falls back to another account's copy`() {
        val p = plain(3 * seg + 77)
        val good = File(temp, "good").also { it.mkdirs() }
        val bad = File(temp, "bad").also { it.mkdirs() }
        val name = ObjectName.blob(ContentId.of(p))
        FolderProvider(good).put(name, ByteArraySource(BlobCrypto.encrypt(key, p, TestRandom(4), seg)))
        // the first account holds a damaged copy
        FolderProvider(bad).put(name, ByteArraySource(BlobCrypto.encrypt(key, p, TestRandom(5), seg).also { it[it.size - 1] = 0 }))
        val fleet = Fleet(listOf(Account("bad", FolderProvider(bad)), Account("good", FolderProvider(good))), key, "dev-test", Manifest())
        val entry = Entry.file("drive.0000000000000001", "x.bin", null, ContentId.of(p), p.size.toLong()).copy(
            replicas = linkedMapOf("bad" to name.value, "good" to name.value),
        )
        val dest = File(temp, "out/x.bin")
        assertEquals("good", fleet.restoreTo(entry, dest))
        assertContentEquals(p, dest.readBytes())
        assertTrue(dest.parentFile.listFiles()!!.all { it.name == "x.bin" }, "no temporary files left")
        // reader() opens the first account whose header is fine (damage shows when reading)
        val (from, r) = fleet.reader(entry, prefer = listOf("good"))
        assertEquals("good", from)
        assertContentEquals(p, r.readAll())
    }

    @Test
    fun `folder accounts read parts of objects`() {
        val dir = File(temp, "acct").also { it.mkdirs() }
        val p = FolderProvider(dir)
        val name = ObjectName.parse("blobs/ab/x.bin")
        val ref = p.put(name, ByteArraySource(plain(1000)))
        assertContentEquals(plain(1000).copyOfRange(10, 30), p.getRange(ref, 10, 20, 1000))
        assertContentEquals(plain(1000).copyOfRange(990, 1000), p.getRange(ref, 990, 20, 1000))
        assertEquals(0, p.getRange(ref, 1000, 20, 1000).size)
    }
}
