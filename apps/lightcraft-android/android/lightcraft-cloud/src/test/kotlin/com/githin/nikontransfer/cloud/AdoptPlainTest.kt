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
    fun `folders read in place that the rules lost are put back, backup copies elsewhere aren't taken for one`() {
        val dir = library()
        val s = open(dir, "dev-adopttest0000lost")
        val (account, other) = s.fleet.accounts.map { it.id }
        val root = plainRoot(dir, account)
        write(root, "Photos/2019/2019-06-14/DSC_0001.JPG", bytes(1000, 1))
        write(root, "Photos/2020/2020-01-02/DSC_0002.JPG", bytes(1000, 2))
        write(root, "Astro/2021-01-01 Orion/Lights/a.NEF", bytes(1000, 3))
        write(root, "Astro/2022-01-01 M31/Lights/b.NEF", bytes(1000, 4))
        s.addSource(PlainSource(account, listOf("Photos")))
        s.addSource(PlainSource(account, listOf("Astro")))
        assertEquals(emptyList(), s.recoverSources())
        // a backup copy of one on the other account
        val photo = s.manifest.entries().first { it.name == "DSC_0001.JPG" }
        s.fleet.copyReplica(photo, account, other)
        s.save()

        s.setPlacementRules(PlacementRules(accounts = mapOf(account to AccountRule(role = AccountRole.BACKUP))))
        assertFalse(s.fleet.inPlace(photo))
        val sources = setOf(PlainSource(account, listOf("Photos")), PlainSource(account, listOf("Astro")))
        assertEquals(sources, s.recoverSources().toSet())
        assertEquals(sources, s.placementRules().sources.toSet())
        assertEquals(AccountRole.BACKUP, s.placementRules().rule(account).role)
        assertTrue(s.fleet.inPlace(s.manifest.get(photo.id)!!, account))
        assertFalse(s.fleet.inPlace(s.manifest.get(photo.id)!!, other))
        s.save()
        assertEquals(sources, open(dir, "dev-adopttest0000los2").placementRules().sources.toSet())
    }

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
    fun `reading a folder again that finds nothing new leaves nothing to save, and a read is on the phone at its end`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000009")
        val account = s.fleet.accounts.first().id
        val root = plainRoot(dir, account)
        for (d in 1..5) for (i in 1..3) write(root, "Photos/2019/2019-06-1$d/DSC_000$i.JPG", bytes(400 + i, d * 10 + i))

        assertEquals(15, s.adoptPlain(account, listOf("Photos")).added)
        assertTrue(s.unsaved)
        // what was read is on the phone already, before any save to the accounts
        val onPhone = DriveSync.open(
            Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), "dev-adopttest000009", File(temp, "dev-adopttest000009"),
            { sec -> if (sec.provider == "folder") FolderProvider(File(dir, sec.id), sec.label, plainRoot(dir, sec.id)) else null },
        )
        assertEquals(15, onPhone.manifest.entries().count { it.kind == EntryKind.FILE && it.replicas[account]?.let(PlainKey::isPlain) == true })
        s.save()
        assertFalse(s.unsaved)

        val again = s.adoptPlain(account, listOf("Photos"))
        assertEquals(0, again.added + again.changed + again.gone, "$again")
        assertFalse(s.unsaved, "a read finding nothing new is no change to save")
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
    fun `a folder is remembered from the start of its first read, and only if it is there`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000008")
        val account = s.fleet.accounts.first().id
        val root = plainRoot(dir, account)
        for (d in 1..5) write(root, "Photos/2021/2021-03-0$d/x.jpg", bytes(50, d))
        assertFailsWith<CloudException.NotFound> { s.addSource(PlainSource(account, listOf("Nothing here"))) }
        assertTrue(s.placementRules().sources.isEmpty())
        var calls = 0
        val first = s.addSource(PlainSource(account, listOf("Photos")), stop = { ++calls > 2 })
        assertTrue(first.stopped)
        assertEquals(listOf(PlainSource(account, listOf("Photos"))), s.placementRules().sources)
        val again = s.rescanSources()
        assertEquals(5, again.single().second.getOrThrow().added + first.added)
        assertEquals(5, s.manifest.entries().count { it.kind == EntryKind.FILE && it.name == "x.jpg" })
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

    private fun snapshot(root: File): Map<String, String> = root.walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(root).path to ContentId.of(it.readBytes()).hex }

    private fun folderId(s: DriveSync, path: String) = s.manifest.entries().first { it.kind == EntryKind.FOLDER && !it.trashed && pathOf(s, it.id) == path }.id

    @Test
    fun `an album set to keep a backup copy is copied to another account, the archive only read`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000010")
        val (a, b) = s.fleet.accounts.map { it.id }.let { it[0] to it[1] }
        s.setAccountSettings(b, s.accountSettings().getValue(b).copy(acceptsUploads = true))
        val root = plainRoot(dir, a)
        for (i in 0 until 4) write(root, "Photos/2019/2019-06-14 Venice/DSC_%04d.NEF".format(i), bytes(150_000, i))
        for (i in 0 until 3) write(root, "Photos/2019/2019-06-20/DSC_%04d.NEF".format(i + 10), bytes(120_000, i + 10))
        s.addSource(PlainSource(a, listOf("Photos")))
        val before = snapshot(root)
        val venice = folderId(s, "Photos/2019/2019-06-14 Venice")
        val inVenice = { e: Entry -> pathOf(s, e.id).startsWith("Photos/2019/2019-06-14 Venice/") }

        // nothing asked yet: nothing to copy
        assertEquals(0, s.backUp(Long.MAX_VALUE).files)
        // b is a main account here: the copy goes there, as there is no backup account
        s.setPlacementRules(s.placementRules().withBackupFolders(listOf(venice), keep = true))
        assertEquals(4, s.balance().unbackedFiles)
        val r = s.backUp(Long.MAX_VALUE)
        assertEquals(4, r.files, "$r")
        val files = s.manifest.entries().filter { it.kind == EntryKind.FILE && !it.trashed && pathOf(s, it.id).startsWith("Photos/") }.toList()
        assertTrue(files.filter(inVenice).all { b in it.replicas }, "the album is backed up")
        assertTrue(files.filterNot(inVenice).none { b in it.replicas }, "the rest isn't")
        assertEquals(0, s.balance().unbackedFiles)
        assertEquals(before, snapshot(root), "the archive folder is unchanged")

        // the backup copy is read first, stays put when rebalancing, and reads back as the file
        val one = files.first { inVenice(it) && it.name == "DSC_0000.NEF" }
        assertEquals(b, s.fleet.readOrder(s.manifest.get(one.id)!!).first().first)
        s.setPlacementRules(s.placementRules().copy(mode = SplitMode.SHARE).withRule(a, AccountRule(share = 0.9)).withRule(b, AccountRule(share = 0.1)))
        assertTrue(s.fleet.planMoves(Long.MAX_VALUE).none { m -> files.any { it.id == m.id } })
        val out = File(temp, "back.nef")
        s.download(one.id, out)
        assertContentEquals(bytes(150_000, 0), out.readBytes())

        // a second run copies nothing more; the setting survives being saved and read back
        assertEquals(0, s.backUp(Long.MAX_VALUE).files)
        assertEquals(setOf(venice), PlacementRules.fromJson(s.placementRules().toJson()).backupFolders)
        assertTrue(s.placementRules().withBackupFolders(listOf(venice), keep = false).backupFolders.isEmpty())
        assertEquals(before, snapshot(root))
    }

    @Test
    fun `archived subs keep only the archive's copy, which is never touched`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000011")
        val (a, b) = s.fleet.accounts.map { it.id }.let { it[0] to it[1] }
        s.setAccountSettings(b, s.accountSettings().getValue(b).copy(acceptsUploads = true))
        val root = plainRoot(dir, a)
        for (i in 0 until 4) write(root, "Astro/2024-03-04 Orion/Lights/DSC_%04d.NEF".format(i), bytes(150_000, i))
        write(root, "Astro/2024-03-04 Orion/Stacked/Orion.tif", bytes(90_000, 40))
        s.addSource(PlainSource(a, listOf("Astro")))
        val session = folderId(s, "Astro/2024-03-04 Orion")
        val lights = folderId(s, "Astro/2024-03-04 Orion/Lights")
        // a backup copy of the whole session first (on b, a main account: there is no backup account)
        s.setPlacementRules(s.placementRules().withBackupFolders(listOf(session), keep = true))
        assertEquals(5, s.backUp(Long.MAX_VALUE).files)
        val before = snapshot(root)
        val bBefore = plainRoot(dir, b).walkTopDown().count { it.isFile }

        // archiving the Lights: their copies on b go; the stack keeps its backup copy
        s.setPlacementRules(s.placementRules().withArchive(folders = setOf(lights)))
        assertEquals(setOf(lights), PlacementRules.fromJson(s.placementRules().toJson()).archivedFolders)
        val subs = s.manifest.entries().filter { it.kind == EntryKind.FILE && pathOf(s, it.id).startsWith("Astro/2024-03-04 Orion/Lights/") }.toList()
        assertTrue(subs.all { s.fleet.archived(it) && s.fleet.archiveDrops(it) == listOf(b) })
        assertEquals(0, s.backUp(Long.MAX_VALUE).files, "archived subs aren't backed up again")
        val r = s.archive()
        assertEquals(4, r.files, "$r")
        assertTrue(subs.all { s.manifest.get(it.id)!!.replicas.keys == setOf(a) })
        val stack = s.manifest.entries().first { it.name == "Orion.tif" }
        assertEquals(setOf(a, b), stack.replicas.keys)
        s.save()
        val bAfter = plainRoot(dir, b).walkTopDown().count { it.isFile }
        assertEquals(bBefore - 4, bAfter, "the copies on b were deleted")
        assertEquals(before, snapshot(root), "the archive folder is unchanged")
        // still read back, from the archive
        val out = File(temp, "sub.nef")
        s.download(subs.first { it.name == "DSC_0000.NEF" }.id, out)
        assertContentEquals(bytes(150_000, 0), out.readBytes())
        assertEquals(0, s.archive().files, "nothing left to do")

        // turned off: nothing is archived (and the backup would copy them again)
        s.setPlacementRules(s.placementRules().withArchive(on = false))
        assertFalse(PlacementRules.fromJson(s.placementRules().toJson()).archiveSubs)
        assertTrue(subs.none { s.fleet.archived(s.manifest.get(it.id)!!) })
    }

    @Test
    fun `archiving keeps every copy when the archive's copy is missing`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000012")
        val (a, b) = s.fleet.accounts.map { it.id }.let { it[0] to it[1] }
        s.setAccountSettings(b, s.accountSettings().getValue(b).copy(acceptsUploads = true))
        val root = plainRoot(dir, a)
        val sub = write(root, "Astro/2024-03-04 Orion/Lights/DSC_0001.NEF", bytes(150_000, 1))
        s.addSource(PlainSource(a, listOf("Astro")))
        s.setPlacementRules(s.placementRules().withBackupFolders(listOf(folderId(s, "Astro/2024-03-04 Orion")), keep = true))
        assertEquals(1, s.backUp(Long.MAX_VALUE).files)
        sub.delete()
        s.setPlacementRules(s.placementRules().withArchive(folders = setOf(folderId(s, "Astro/2024-03-04 Orion/Lights"))))
        val r = s.archive()
        assertEquals(0, r.files)
        assertEquals(1, r.failed.size)
        assertEquals(setOf(a, b), s.manifest.entries().first { it.name == "DSC_0001.NEF" }.replicas.keys)
    }

    @Test
    fun `renaming or moving with the files moves them on the account, and a scan then sees no change`() {
        val dir = library()
        val s = open(dir, "dev-adopttest000011")
        val a = s.fleet.accounts.first().id
        val root = plainRoot(dir, a)
        for (i in 0 until 3) write(root, "Photos/2019/2019-06-14/DSC_%04d.NEF".format(i), bytes(50_000, i))
        write(root, "Photos/2019/2019-06-20/DSC_0100.NEF", bytes(40_000, 100))
        s.addSource(PlainSource(a, listOf("Photos")))
        val file = s.manifest.entries().first { pathOf(s, it.id) == "Photos/2019/2019-06-14/DSC_0000.NEF" }
        val content = file.content

        // without the files: only the library's view changes
        s.rename(file.id, "first.NEF")
        assertTrue(File(root, "Photos/2019/2019-06-14/DSC_0000.NEF").isFile)
        s.rename(file.id, "DSC_0000.NEF")

        // a file renamed with its file
        val (got, r1) = s.renameWithFiles(file.id, "Gondola.NEF")
        assertEquals("Gondola.NEF", got)
        assertEquals(1, r1.moved, "$r1")
        assertTrue(File(root, "Photos/2019/2019-06-14/Gondola.NEF").isFile)
        assertFalse(File(root, "Photos/2019/2019-06-14/DSC_0000.NEF").exists())
        assertEquals("/Photos/2019/2019-06-14/Gondola.NEF", PlainKey.remote(s.manifest.get(file.id)!!.replicas.getValue(a)).key)

        // a day folder renamed: the whole folder moves in one step
        val day = folderId(s, "Photos/2019/2019-06-14")
        val (_, r2) = s.renameWithFiles(day, "2019-06-14 Venice")
        assertEquals(3, r2.moved, "$r2")
        assertTrue(r2.failed.isEmpty())
        assertTrue(File(root, "Photos/2019/2019-06-14 Venice/Gondola.NEF").isFile)
        assertFalse(File(root, "Photos/2019/2019-06-14").exists())

        // a file moved to another folder
        val other = s.manifest.entries().first { pathOf(s, it.id) == "Photos/2019/2019-06-20/DSC_0100.NEF" }
        val (n, r3) = s.moveWithFiles(listOf(other.id), folderId(s, "Photos/2019/2019-06-14 Venice"))
        assertEquals(1, n)
        assertEquals(1, r3.moved)
        assertTrue(File(root, "Photos/2019/2019-06-14 Venice/DSC_0100.NEF").isFile)

        // the moved files still open, keep their content id (edits and thumbnails go by it), and a scan changes nothing
        val out = File(temp, "moved.nef")
        s.download(file.id, out)
        assertContentEquals(bytes(50_000, 0), out.readBytes())
        assertEquals(content, s.manifest.get(file.id)!!.content)
        val again = s.adoptPlain(a, listOf("Photos"))
        assertEquals(0, again.added, "$again")
        assertEquals(0, again.changed, "$again")
        assertEquals(0, again.gone, "$again")

        // a new file where a moved one was gets an entry of its own
        write(root, "Photos/2019/2019-06-20/DSC_0100.NEF", bytes(30_000, 7))
        assertEquals(1, s.adoptPlain(a, listOf("Photos")).added)
        assertTrue(s.manifest.get(other.id)!!.replicas.getValue(a).contains("Venice"))
    }
}
