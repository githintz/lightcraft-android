package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Plain copies: files kept as themselves on an account, at their library path (`docs/STORAGE.md` → Plain copies). */
@OptIn(StorageManagerApi::class)
class PlainCopiesTest {
    @TempDir
    lateinit var temp: File

    private val mb = 1L shl 20

    private fun library(name: String = "library"): File = File(temp, name).also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    /** The account's plain files: the folder holding its app folder, as on WebDAV. */
    private fun plainRoot(dir: File, account: String) = File(dir, "plain-$account")

    private fun open(dir: File, device: String, plain: Boolean = true): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label, if (plain) plainRoot(dir, s.id) else null) else null },
    ).also { it.pull() }

    private fun bytes(n: Int, seed: Int) = ByteArray(n) { (it * 31 + seed).toByte() }

    private fun put(s: DriveSync, name: String, data: ByteArray, folders: List<String>) =
        s.uploadTo(PhotoFile(name, ByteArraySource(data), null), s.folderPath(folders), Availability.STANDARD, 1)

    private fun onlyOn(s: DriveSync, id: String): Pair<String, String> = s.manifest.get(id)!!.replicas.entries.single().toPair()

    @Test
    fun `uploads are plain by default, at their folder path, and read back every way`() {
        val dir = library()
        val s = open(dir, "dev-plaintest000001")
        val data = bytes(3 * mb.toInt() + 17, 1)
        val r = put(s, "DSC_0001.NEF", data, listOf("Photos", "2025", "2025-06-12"))
        s.save()
        val (account, key) = onlyOn(s, r.entryId)
        assertTrue(PlainKey.isChecked(key), key)
        val file = File(plainRoot(dir, account), "Photos/2025/2025-06-12/DSC_0001.NEF")
        assertContentEquals(data, file.readBytes(), "the file as itself, where the library shows it")
        assertTrue(File(dir, account).walk().none { it.path.contains("blobs") && it.isFile && it.length() >= data.size }, "no encrypted copy")

        // another phone reads it whole, in ranges, and downloads it
        val other = open(dir, "dev-plaintest000002")
        val e = other.manifest.get(r.entryId)!!
        assertContentEquals(data, other.fleet.restore(e))
        val (_, reader) = other.fleet.reader(e)
        val part = ByteArray(1000).also { reader.read(2 * mb + 5, it, 0, it.size) }
        assertContentEquals(data.copyOfRange((2 * mb + 5).toInt(), (2 * mb + 1005).toInt()), part)
        val out = File(temp, "out")
        other.download(r.entryId, out)
        assertContentEquals(data, out.readBytes())
    }

    @Test
    fun `a plain copy changed outside the library is never handed out as the photo`() {
        val dir = library()
        val s = open(dir, "dev-plaintest000003")
        val data = bytes(500_000, 2)
        val r = put(s, "a.jpg", data, listOf("Photos"))
        s.save()
        val (account, _) = onlyOn(s, r.entryId)
        File(plainRoot(dir, account), "Photos/a.jpg").writeBytes(data.copyOf().also { it[10] = (it[10] + 1).toByte() })
        val other = open(dir, "dev-plaintest000004")
        assertFailsWith<CloudException.Corrupt> { other.download(r.entryId, File(temp, "x")) }
        assertFalse(File(temp, "x").exists() && File(temp, "x").length() > 0, "nothing half-written left")
        assertFailsWith<CloudException.Corrupt> { other.fleet.restore(other.manifest.get(r.entryId)!!) }
    }

    @Test
    fun `a folder set to encrypted stores blobs, and a folder inside it can be set back to plain`() {
        val dir = library()
        val s = open(dir, "dev-plaintest000005")
        val secret = s.folderPath(listOf("Private"))
        val inside = s.folderPath(listOf("Private", "Shared"))
        s.setPlacementRules(s.fleet.rules.withEncryption(secret, true).withEncryption(inside, false))
        val a = put(s, "a.jpg", bytes(1000, 3), listOf("Private"))
        val b = put(s, "b.jpg", bytes(1000, 4), listOf("Private", "Sub"))
        val c = put(s, "c.jpg", bytes(1000, 5), listOf("Private", "Shared"))
        assertFalse(PlainKey.isPlain(onlyOn(s, a.entryId).second), "encrypted folder")
        assertFalse(PlainKey.isPlain(onlyOn(s, b.entryId).second), "follows the folder above")
        assertTrue(PlainKey.isPlain(onlyOn(s, c.entryId).second), "set back to plain")
        // and the setting itself travels with the library
        s.save()
        val other = open(dir, "dev-plaintest000006")
        assertTrue(other.fleet.rules.encrypts(secret) { other.manifest.effectiveParent(it) })
        assertTrue(other.fleet.rules.encrypts(other.manifest.get(b.entryId)!!.parent) { other.manifest.effectiveParent(it) })
    }

    @Test
    fun `encrypted by default, and accounts that can't keep plain files get blobs`() {
        val dir = library()
        val s = open(dir, "dev-plaintest000007")
        s.setPlacementRules(s.fleet.rules.copy(encryptByDefault = true))
        val a = put(s, "a.jpg", bytes(1000, 6), listOf("Photos"))
        assertFalse(PlainKey.isPlain(onlyOn(s, a.entryId).second))
        val noPlain = open(library("lib2"), "dev-plaintest000008", plain = false)
        val b = put(noPlain, "b.jpg", bytes(1000, 7), listOf("Photos"))
        assertFalse(PlainKey.isPlain(onlyOn(noPlain, b.entryId).second))
    }

    @Test
    fun `a plain copy never replaces a file already there`() {
        val dir = library()
        val s = open(dir, "dev-plaintest000009")
        val one = bytes(2000, 8)
        val two = bytes(2000, 9)
        val r1 = put(s, "DSC_0001.JPG", one, listOf("Photos", "2025-06-12"))
        val (account, _) = onlyOn(s, r1.entryId)
        // a file of that name put there by hand, outside the library
        val day = File(plainRoot(dir, account), "Photos/2025-06-12")
        File(day, "DSC_0002.JPG").writeBytes(byteArrayOf(1, 2, 3))
        val r2 = put(s, "DSC_0002.JPG", two, listOf("Photos", "2025-06-12"))
        assertContentEquals(byteArrayOf(1, 2, 3), File(day, "DSC_0002.JPG").readBytes(), "left alone")
        assertContentEquals(two, File(day, "DSC_0002 (1).JPG").readBytes())
        assertContentEquals(two, s.fleet.restore(s.manifest.get(r2.entryId)!!))
        assertContentEquals(one, File(day, "DSC_0001.JPG").readBytes())
    }

    @Test
    fun `copies keep their form between accounts, can be encrypted or made plain, and go when deleted`() {
        val dir = library()
        val s = open(dir, "dev-plaintest000010")
        s.setAccountSettings("acct-a", AccountSettings(cap = 100 * mb))
        s.setAccountSettings("acct-b", AccountSettings(cap = 100 * mb))
        s.setPlacementRules(PlacementRules(SplitMode.ORDER, mapOf("acct-a" to AccountRule(order = 1), "acct-b" to AccountRule(order = 2))))
        val data = bytes(mb.toInt() + 3, 10)
        val r = put(s, "v.mov", data, listOf("Photos", "Trip"))
        assertEquals("acct-a", onlyOn(s, r.entryId).first)

        val e = s.manifest.get(r.entryId)!!
        val onB = s.fleet.copyReplica(e, "acct-a", "acct-b")
        assertTrue(PlainKey.isPlain(onB), "plain stays plain")
        assertContentEquals(data, File(plainRoot(dir, "acct-b"), "Photos/Trip/v.mov").readBytes())

        s.fleet.record(OpKind.RemoveReplica(r.entryId, "acct-b"))
        s.fleet.deleteUnused(listOf(Triple("acct-b", onB, e.content!!)))
        assertFalse(File(plainRoot(dir, "acct-b"), "Photos/Trip/v.mov").exists(), "an unused plain copy is deleted")

        // encrypted on request
        val enc = s.fleet.copyReplica(s.manifest.get(r.entryId)!!, "acct-a", "acct-b", encrypt = true)
        assertFalse(PlainKey.isPlain(enc))
        val cur = s.manifest.get(r.entryId)!!
        assertEquals(cur.replicas["acct-b"], s.fleet.copyReplica(cur, "acct-a", "acct-b", encrypt = true), "already there in that form")
        assertFailsWith<CloudException.Denied> { s.fleet.copyReplica(cur, "acct-a", "acct-b") }

        // a blob made plain, next to a stray file of the same name rather than over it
        s.fleet.record(OpKind.RemoveReplica(r.entryId, "acct-a"))
        s.fleet.deleteUnused(listOf(Triple("acct-a", cur.replicas.getValue("acct-a"), cur.content!!)))
        val stray = File(plainRoot(dir, "acct-a"), "Photos/Trip/v.mov")
        assertFalse(stray.exists(), "its plain copy was deleted")
        stray.writeBytes(byteArrayOf(7))
        val back = s.fleet.copyReplica(s.manifest.get(r.entryId)!!, "acct-b", "acct-a", decrypt = true)
        assertTrue(PlainKey.isChecked(back))
        assertContentEquals(byteArrayOf(7), stray.readBytes(), "left alone")
        assertContentEquals(data, File(plainRoot(dir, "acct-a"), "Photos/Trip/v (1).mov").readBytes())

        // deleted for good: after the save, its plain copies and blob are gone
        s.deleteForever(listOf(r.entryId))
        s.save()
        assertFalse(File(plainRoot(dir, "acct-a"), "Photos/Trip/v (1).mov").exists())
        assertTrue(stray.exists(), "the stray file isn't the library's")
        assertTrue(File(dir, "acct-b").walk().none { it.isFile && it.length() >= data.size }, "the blob is gone too")
    }

    @Test
    fun `plain paths and numbered names`() {
        assertEquals("DSC_0001 (2).NEF", PlainPath.numbered("DSC_0001.NEF", 2))
        assertEquals("README (1)", PlainPath.numbered("README", 1))
        assertEquals(".hidden (1)", PlainPath.numbered(".hidden", 1))
        for (bad in listOf(listOf(""), listOf(".."), listOf("a/b"), listOf(" a"), listOf("a\u0000"), emptyList())) {
            assertFailsWith<CloudException.InvalidName>(bad.toString()) { PlainPath.check(bad) }
        }
        assertEquals(listOf("Photos", "2025", "x.jpg"), PlainPath.check(listOf("Photos", "2025", "x.jpg")))
        assertEquals(RemoteRef("/a/b.jpg"), PlainKey.remote(PlainKey.of(RemoteRef("/a/b.jpg"))))
        assertEquals(RemoteRef("id1"), PlainKey.remote(PlainKey.of(RemoteRef("id1"), checked = false)))
        assertFalse(PlainKey.isChecked(PlainKey.of(RemoteRef("x"), checked = false)))
        assertFalse(PlainKey.isPlain("blobs/ab/abc.bin"))
    }

    @Test
    fun `the encryption settings survive the rules file, and other keys are kept`() {
        val r = PlacementRules().withEncryption("drive.f1", true).withEncryption("drive.f2", false).copy(encryptByDefault = true)
        val back = PlacementRules.fromJson(r.toJson())
        assertEquals(r.encryptedFolders, back.encryptedFolders)
        assertTrue(back.encryptByDefault)
        assertEquals(mapOf("drive.f1" to true), back.withEncryption("drive.f2", null).encryptedFolders)
        assertFalse(PlacementRules.fromJson(PlacementRules().toJson()).encryptByDefault, "plain by default")
    }
}
