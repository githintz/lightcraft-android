package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A plain folder of photos taken into the library where it is (`docs/STORAGE.md` → Taking in a folder of photos). */
@OptIn(StorageManagerApi::class)
class AdoptPlainTest {
    @TempDir
    lateinit var temp: File

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun plainRoot(dir: File, account: String) = File(dir, "plain-$account")

    private fun open(dir: File, device: String): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label, plainRoot(dir, s.id)) else null },
    ).also { it.pull() }

    private fun write(root: File, path: String, data: ByteArray) = File(root, path).also { it.parentFile.mkdirs(); it.writeBytes(data) }

    private fun bytes(n: Int, seed: Int) = ByteArray(n) { (it * 17 + seed).toByte() }

    private fun pathOf(s: DriveSync, id: String) = s.manifest.path(id).joinToString("/")

    @Test
    fun `a folder of photos becomes the library's, where it is, and reads back`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000001")
        val account = s.fleet.accounts.first().id
        val root = plainRoot(dir, account)
        val nef = bytes(300_000, 1)
        write(root, "Photos/2019/2019-06-14 Anna's wedding/DSC_0001.NEF", nef)
        write(root, "Photos/2019/2019-06-14 Anna's wedding/DSC_0001.JPG", bytes(1000, 2))
        write(root, "Photos/2019/2019-06-14 Anna's wedding/Edited/DSC_0001-Edit.jpg", bytes(900, 3))
        write(root, "Photos/2019/2019-06-14 Anna's wedding/.DS_Store", bytes(10, 4))
        write(root, "Photos/Undated/scan.tif", bytes(500, 5))
        write(root, "Misc/not this.txt", bytes(5, 6))

        val r = s.adoptPlain(account, listOf("Photos"))
        assertEquals(4, r.added, "$r")
        assertEquals(0, r.gone)
        val byPath = s.manifest.entries().filter { it.kind == EntryKind.FILE }.associateBy { pathOf(s, it.id) }
        val photo = assertNotNull(byPath["Photos/2019/2019-06-14 Anna's wedding/DSC_0001.NEF"], byPath.keys.toString())
        assertNotNull(byPath["Photos/2019/2019-06-14 Anna's wedding/Edited/DSC_0001-Edit.jpg"])
        assertNotNull(byPath["Photos/Undated/scan.tif"])
        assertTrue(byPath.keys.none { it.contains(".DS_Store") || it.startsWith("Misc") })
        val key = photo.replicas.getValue(account)
        assertTrue(PlainKey.isPlain(key) && !PlainKey.isChecked(key), key)
        assertEquals(nef.size.toLong(), photo.size)

        // nothing copied: read back from the file itself, on another phone too
        val out = File(temp, "out.nef")
        s.download(photo.id, out)
        assertContentEquals(nef, out.readBytes())
        s.save()
        val other = open(dir, "dev-adopttest000002")
        assertContentEquals(nef, other.fleet.restore(other.manifest.get(photo.id)!!))
        val (_, reader) = other.fleet.reader(other.manifest.get(photo.id)!!)
        val part = ByteArray(100).also { reader.read(1000, it, 0, it.size) }
        assertContentEquals(nef.copyOfRange(1000, 1100), part)
    }

    @Test
    fun `scanning again adds new files, notes changed ones and drops gone ones`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000003")
        val account = s.fleet.accounts.first().id
        val root = plainRoot(dir, account)
        write(root, "Photos/2020/2020-01-01/a.jpg", bytes(100, 1))
        val b = write(root, "Photos/2020/2020-01-01/b.jpg", bytes(100, 2))
        val c = write(root, "Photos/2020/2020-01-02/c.jpg", bytes(100, 3))
        s.addSource(PlainSource(account, listOf("Photos")))
        assertEquals(listOf(PlainSource(account, listOf("Photos"))), s.fleet.rules.sources)
        val before = s.manifest.entries().count { it.kind == EntryKind.FILE }

        // again with nothing changed: nothing to do
        val same = s.rescanSources().single().second.getOrThrow()
        assertEquals(listOf(0, 0, 0), listOf(same.added, same.changed, same.gone))

        write(root, "Photos/2020/2020-01-03/d.jpg", bytes(100, 4))
        b.writeBytes(bytes(150, 9))
        b.setLastModified(b.lastModified() + 5000)
        c.delete()
        val again = s.rescanSources().single().second.getOrThrow()
        assertEquals(1, again.added, "$again")
        assertEquals(1, again.changed)
        assertEquals(1, again.gone)
        val files = s.manifest.entries().filter { it.kind == EntryKind.FILE }.associateBy { pathOf(s, it.id) }
        assertEquals(150, files.getValue("Photos/2020/2020-01-01/b.jpg").size)
        assertNull(files["Photos/2020/2020-01-02/c.jpg"])
        assertEquals(before, s.manifest.entries().count { it.kind == EntryKind.FILE })
        val out = File(temp, "b.jpg")
        s.download(files.getValue("Photos/2020/2020-01-01/b.jpg").id, out)
        assertContentEquals(bytes(150, 9), out.readBytes())

        // the rules travel: another phone scans the same folders
        s.save()
        assertEquals(s.fleet.rules.sources, open(dir, "dev-adopttest000004").fleet.rules.sources)
    }

    @Test
    fun `photos the library already keeps there are not taken twice, and its day folders are the same`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000005")
        val account = s.fleet.accounts.first().id
        val root = plainRoot(dir, account)
        // a photo Shutterlink backed up (plain, checked) into Photos/2025/2025-06-12
        val r = s.uploadTo(PhotoFile("DSC_0100.NEF", ByteArraySource(bytes(2000, 7)), null), s.folderPath(listOf("Photos", "2025", "2025-06-12")), Availability.STANDARD, 1)
        val (acct, key) = s.manifest.get(r.entryId)!!.replicas.entries.single().toPair()
        assertEquals(account, acct, "the folder account took it")
        assertTrue(PlainKey.isChecked(key))
        write(root, "Photos/2025/2025-06-12/DSC_0101.NEF", bytes(2000, 8))

        val res = s.adoptPlain(account, listOf("Photos"))
        assertEquals(1, res.added, "$res")
        val day = s.folderPath(listOf("Photos", "2025", "2025-06-12"))
        assertEquals(setOf("DSC_0100.NEF", "DSC_0101.NEF"), s.manifest.children(day).map { it.name }.toSet())
        assertEquals(1, s.manifest.entries().count { it.kind == EntryKind.FOLDER && it.name == "2025-06-12" })
        // and its photo stays when a scan no longer finds the folder's other files
        File(root, "Photos/2025/2025-06-12/DSC_0101.NEF").delete()
        assertEquals(1, s.adoptPlain(account, listOf("Photos")).gone)
        assertNotNull(s.manifest.get(r.entryId))
    }

    @Test
    fun `a scan that stops or fails part-way removes nothing`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000006")
        val account = s.fleet.accounts.first().id
        val root = plainRoot(dir, account)
        for (d in 1..5) write(root, "Photos/2021/2021-02-0$d/x.jpg", bytes(50, d))
        s.adoptPlain(account, listOf("Photos"))
        for (d in 1..5) File(root, "Photos/2021/2021-02-0$d/x.jpg").delete()
        var calls = 0
        val stopped = s.adoptPlain(account, listOf("Photos"), stop = { ++calls > 2 })
        assertTrue(stopped.stopped)
        assertEquals(0, stopped.gone)
        assertEquals(5, s.manifest.entries().count { it.kind == EntryKind.FILE && it.name == "x.jpg" })
        assertFailsWith<CloudException.NotFound> { s.adoptPlain(account, listOf("Nothing here")) }
    }

    @Test
    fun `placement rules keep their sources`() {
        val r = PlacementRules().withSource(PlainSource("acct-od", listOf("Photos")), keep = true)
        val back = PlacementRules.fromJson(r.toJson())
        assertEquals(listOf(PlainSource("acct-od", listOf("Photos"))), back.sources)
        assertFalse(back.withSource(PlainSource("acct-od", listOf("Photos")), keep = false).sources.any())
    }

    @Test
    fun `files read in place are never moved by rebalancing or copied by backup`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000009")
        val (a, b) = s.fleet.accounts.map { it.id }.let { it[0] to it[1] }
        val root = plainRoot(dir, a)
        for (i in 0 until 20) write(root, "Photos/2019/2019-06-14/DSC_%04d.NEF".format(i), bytes(200_000, i))
        s.addSource(PlainSource(a, listOf("Photos")))
        // a main account holding far more than its share: the archive still stays where it is
        s.setPlacementRules(s.placementRules().copy(mode = SplitMode.SHARE).withRule(a, AccountRule(share = 0.1)).withRule(b, AccountRule(share = 0.9)))
        val adopted = s.manifest.entries().filter { e -> e.replicas[a]?.let { PlainKey.isPlain(it) } == true }.toList()
        assertEquals(20, adopted.size)
        assertTrue(adopted.all { s.fleet.inPlace(it) })
        assertTrue(s.fleet.planMoves(Long.MAX_VALUE).none { m -> adopted.any { it.id == m.id } })
        s.rebalance(Long.MAX_VALUE)
        assertTrue(adopted.all { s.manifest.get(it.id)!!.replicas.keys == setOf(a) }, "nothing moved")
        // and with b as a backup account, nothing of it is copied there
        s.setPlacementRules(s.placementRules().withRule(b, AccountRule(role = AccountRole.BACKUP)))
        assertEquals(0, s.balance().unbackedFiles - s.manifest.entries().count { e -> !e.trashed && e.content != null && e.replicas.isNotEmpty() && b !in e.replicas && !s.fleet.inPlace(e) })
        s.backUp(Long.MAX_VALUE)
        assertTrue(adopted.all { b !in s.manifest.get(it.id)!!.replicas }, "nothing backed up")
    }
}
