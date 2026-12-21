package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** An app's export of a library photo saved into the `Edited` folder of the photo's album. */
@OptIn(StorageManagerApi::class)
class EditedSaveTest {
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

    private fun bytes(n: Int, seed: Int) = ByteArray(n) { (it * 31 + seed).toByte() }

    private fun file(name: String, data: ByteArray) = PhotoFile(name, ByteArraySource(data), LocalDate.of(2019, 6, 14))

    private fun pathOf(s: DriveSync, id: String) = s.manifest.path(id).joinToString("/")

    private fun filesOnDisk(root: File) = root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).path }.toSet()

    @Test
    fun `an export of an archive photo goes into the album's own Edited folder, encrypted, without touching the archive`() {
        val dir = library()
        val s = open(dir, "dev-editedsave00001")
        val account = s.fleet.accounts.first().id
        val root = plainRoot(dir, account)
        val album = "Photos/2019/2019-06-14 Anna's wedding"
        File(root, "$album/DSC_0001.NEF").apply { parentFile.mkdirs(); writeBytes(bytes(5000, 1)) }
        File(root, "$album/Edited/DSC_0001.jpg").apply { parentFile.mkdirs(); writeBytes(bytes(900, 2)) }
        s.adoptPlain(account, listOf("Photos"))
        val photo = s.manifest.entries().first { pathOf(s, it.id) == "$album/DSC_0001.NEF" }
        val before = filesOnDisk(root)

        val first = assertIs<UploadResult.Stored>(s.uploadEdited(photo.id, file("DSC_0001.jpg", bytes(700, 3)), UploadOptions()))
        assertEquals("$album/Edited/DSC_0001 (1).jpg", first.path.joinToString("/"))
        val second = assertIs<UploadResult.Stored>(s.uploadEdited(photo.id, file("DSC_0001.jpg", bytes(800, 4)), UploadOptions()))
        assertEquals("$album/Edited/DSC_0001 (2).jpg", second.path.joinToString("/"))
        // the same picture again is the one already there
        assertIs<UploadResult.AlreadyThere>(s.uploadEdited(photo.id, file("DSC_0001.jpg", bytes(800, 4)), UploadOptions()))
        // one Edited folder: the archive's own
        assertEquals(1, s.manifest.entries().count { it.kind == EntryKind.FOLDER && !it.trashed && pathOf(s, it.id) == "$album/Edited" })
        // encrypted copies only: no file written into the archive's folders
        s.save()
        assertEquals(before, filesOnDisk(root))
        val stored = s.manifest.get(first.entryId)!!
        assertTrue(stored.replicas.values.none { PlainKey.isPlain(it) })
        assertTrue(open(dir, "dev-editedsave00002").manifest.get(second.entryId) != null, "another device sees it")
    }

    @Test
    fun `a merge goes beside its first photo in the album, encrypted when the album is read in place`() {
        val dir = library()
        val s = open(dir, "dev-mergedsave00001")
        val account = s.fleet.accounts.first().id
        val root = plainRoot(dir, account)
        val album = "Photos/2019/2019-06-14 Anna's wedding"
        File(root, "$album/DSC_0001.NEF").apply { parentFile.mkdirs(); writeBytes(bytes(5000, 1)) }
        s.adoptPlain(account, listOf("Photos"))
        val photo = s.manifest.entries().first { pathOf(s, it.id) == "$album/DSC_0001.NEF" }
        val before = filesOnDisk(root)

        val merged = assertIs<UploadResult.Stored>(s.uploadMerged(photo.id, file("DSC_0001-HDR.dng", bytes(1200, 5)), UploadOptions()))
        assertEquals("$album/DSC_0001-HDR.dng", merged.path.joinToString("/"))
        val again = assertIs<UploadResult.Stored>(s.uploadMerged(photo.id, file("DSC_0001-HDR.dng", bytes(1300, 6)), UploadOptions()))
        assertEquals("$album/DSC_0001-HDR (1).dng", again.path.joinToString("/"))
        s.save()
        assertEquals(before, filesOnDisk(root))
    }

    @Test
    fun `merge records written by two devices combine the answer and the work`() {
        val dir = library()
        val keep = open(dir, "dev-shutterkeep0001")
        val book = MergeBook(keep, "Pixel 8")
        val found = MergeSet(MergeKind.HDR, "album1", listOf("p1", "p2", "p3"), foundAt = 10)
        val key = MergeSet.keyOf(MergeKind.HDR, found.photos)
        book.writeAlbum(MergeAlbum("album1", hdr = true, panoramas = false, modified = 5, device = ""))
        book.writeSet(key, found.copy(work = MergeWork.FOUND, workAt = 10))
        keep.save()

        val craft = open(dir, "dev-lightcraft00001")
        val other = MergeBook(craft, "Pixel 8 (LightCraft)")
        val seen = other.state()
        assertEquals(MergeStep.PREVIEW, seen.sets.getValue(key).nextStep(seen.settingsFor("album1", null), charging = false))
        other.writeSet(key, found.copy(work = MergeWork.PREVIEWED, workAt = 20, preview = byteArrayOf(1, 2, 3), previewOf = found.photos))
        craft.save()

        keep.pull()
        book.writeSet(key, found.copy(decision = MergeDecision.MERGE, decisionAt = 30))
        val both = book.state().sets.getValue(key)
        assertEquals(MergeDecision.MERGE, both.decision)
        assertEquals(MergeWork.PREVIEWED, both.work)
        assertEquals("Pixel 8 (LightCraft)", both.workDeviceName)
        assertEquals(MergeStep.MERGE, both.nextStep(book.state().settingsFor("album1", null), charging = true))
    }

    @Test
    fun `an export of a photo saved by an app makes the Edited folder beside it`() {
        val dir = library()
        val s = open(dir, "dev-editedsave00003")
        val up = assertIs<UploadResult.Stored>(s.upload(file("DSC_0042.NEF", bytes(3000, 5)), UploadOptions(folder = "Photos")))
        val edited = assertIs<UploadResult.Stored>(s.uploadEdited(up.entryId, file("DSC_0042.jpg", bytes(600, 6)), UploadOptions(folder = "Photos")))
        val album = up.path.dropLast(1)
        assertEquals(album + listOf("Edited", "DSC_0042.jpg"), edited.path)
        assertNotNull(s.manifest.get(edited.entryId))
    }

    @Test
    fun `saving a variant again replaces its earlier export but never a file read in place`() {
        val dir = library()
        val s = open(dir, "dev-editedsave00005")
        val up = assertIs<UploadResult.Stored>(s.upload(file("DSC_0050.NEF", bytes(3000, 8)), UploadOptions(folder = "Photos")))
        val name = EditLook.exportName("DSC_0050.NEF", "Warm", "jpg")
        val first = assertIs<UploadResult.Stored>(s.uploadEdited(up.entryId, file(name, bytes(600, 9)), UploadOptions(folder = "Photos"), replace = true))
        val second = assertIs<UploadResult.Stored>(s.uploadEdited(up.entryId, file(name, bytes(650, 10)), UploadOptions(folder = "Photos"), replace = true))
        assertEquals("DSC_0050 (Warm).jpg", second.path.last())
        assertTrue(s.manifest.get(first.entryId)!!.trashed, "the earlier export goes to the trash")
        // without replace, a second one is numbered
        val third = assertIs<UploadResult.Stored>(s.uploadEdited(up.entryId, file(name, bytes(700, 11)), UploadOptions(folder = "Photos")))
        assertEquals("DSC_0050 (Warm) (1).jpg", third.path.last())

        // an archive's own export of the same name, read in place, stays
        val account = s.fleet.accounts.first().id
        val root = plainRoot(dir, account)
        val album = "Photos/2019/2019-06-14 Anna's wedding"
        File(root, "$album/DSC_0001.NEF").apply { parentFile.mkdirs(); writeBytes(bytes(5000, 12)) }
        File(root, "$album/Edited/DSC_0001 (Warm).jpg").apply { parentFile.mkdirs(); writeBytes(bytes(900, 13)) }
        s.adoptPlain(account, listOf("Photos"))
        val photo = s.manifest.entries().first { pathOf(s, it.id) == "$album/DSC_0001.NEF" }
        val archived = s.manifest.entries().first { pathOf(s, it.id) == "$album/Edited/DSC_0001 (Warm).jpg" }
        val saved = assertIs<UploadResult.Stored>(s.uploadEdited(photo.id, file("DSC_0001 (Warm).jpg", bytes(800, 14)), UploadOptions(), replace = true))
        assertEquals("DSC_0001 (Warm) (1).jpg", saved.path.last())
        assertTrue(!s.manifest.get(archived.id)!!.trashed)
    }

    @Test
    fun `a photo no longer in the library can't take an edited version`() {
        val dir = library()
        val s = open(dir, "dev-editedsave00004")
        assertFailsWith<CloudException.NotFound> { s.uploadEdited("no-such-photo", file("x.jpg", bytes(10, 7)), UploadOptions()) }
    }
}
