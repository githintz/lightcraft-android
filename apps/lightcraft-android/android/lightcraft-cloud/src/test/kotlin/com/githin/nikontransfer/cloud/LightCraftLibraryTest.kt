package com.githin.nikontransfer.cloud

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Against a library LightCraft's own code made (`tools/lightcraft-interop gen`): a vault, two
 * folder accounts (one paused for new files), the library's backup, a drive folder with a file, a
 * hand-made "Shutterlink" folder, drive metadata and account settings.
 *
 * Normally that's the copy in test resources. `tools/lightcraft-interop/run.sh` sets
 * LIGHTCRAFT_INTEROP_DIR to a fresh one and afterwards checks with LightCraft's code what this
 * test wrote (`expected.json`).
 */
class LightCraftLibraryTest {
    @TempDir
    lateinit var temp: File

    private val passphrase = "correct horse battery"

    private fun library(): File = System.getenv("LIGHTCRAFT_INTEROP_DIR")?.let(::File) ?: File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun open(dir: File, device: String, local: File?): DriveSync {
        val vault = Vault.open(File(dir, "acct-a/vault.enc").readBytes(), passphrase)
        return DriveSync.open(vault, device, local, { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label) else null })
    }

    @Test
    fun `photos go into a LightCraft library's drive next to what is there`() {
        val dir = library()
        val device = "dev-shutterlinktest1"
        val sync = open(dir, device, File(temp, "phone"))
        assertEquals(listOf("acct-od"), sync.skipped.map { it.first.id }, "OneDrive isn't used from the phone yet")
        sync.pull()

        // what LightCraft stored, as it stored it
        val m = sync.manifest
        assertEquals("/Users/me/Pictures/IMG_0001.NEF", m.get("original.1")!!.name)
        assertEquals(listOf("Trips", "notes.txt"), m.path("drive.00000000000000ab"))
        assertContentEquals("hello".toByteArray(), sync.fleet.restore(m.get("drive.00000000000000ab")!!))
        assertTrue(sync.meta.items.getValue("drive.00000000000000aa").starred)
        assertFalse(sync.fleet.account("acct-b")!!.settings.acceptsUploads, "account settings come from cloud.settings")
        assertEquals(10L shl 30, sync.fleet.account("acct-a")!!.settings.cap)

        val day = LocalDate.of(2026, 12, 7)
        val raw = ByteArray(6_000_000) { (it * 7 % 251).toByte() }
        val jpeg = ByteArray(120_000) { (it % 13).toByte() }
        val otherRaw = ByteArray(5_000) { 3 }
        val video = ByteArray(70_000) { 5 }
        val files = listOf(
            PhotoFile("DSC_0001.NEF", ByteArraySource(raw), day),
            PhotoFile("DSC_0001.JPG", ByteArraySource(jpeg), day),
            // another camera's DSC_0001.NEF the same day: kept, under a new name
            PhotoFile("DSC_0001.NEF", ByteArraySource(otherRaw), day),
            PhotoFile("DSC_0002.MOV", ByteArraySource(video), null),
        )
        val results = files.map { sync.upload(it, UploadOptions()) }
        // the same photo again: not stored twice
        assertIs<UploadResult.AlreadyThere>(sync.upload(files[0], UploadOptions()))
        // a file put in LightCraft's own Trips folder (Shutterkeep's My files), next to its notes.txt
        val note = PhotoFile("notes.txt", ByteArraySource("written on the phone".toByteArray()), null)
        val inTrips = sync.uploadTo(note, "drive.00000000000000aa", Availability.STANDARD, 1)
        assertEquals(listOf("Trips", "notes (1).txt"), inTrips.path)
        // organised on the phone: a new folder, a file moved, renamed and starred into it, one in the
        // trash and one deleted for good
        val draft = PhotoFile("draft.txt", ByteArraySource("moved and renamed".toByteArray()), null)
        val binned = PhotoFile("binned.txt", ByteArraySource("in the trash".toByteArray()), null)
        val gone = PhotoFile("gone.txt", ByteArraySource("deleted for good".toByteArray()), null)
        val (draftId, binnedId, goneId) = listOf(draft, binned, gone).map { sync.uploadTo(it, null, Availability.STANDARD, 1).entryId }
        val phoneFolder = sync.mkdir(null, "From the phone")
        assertEquals(1, sync.move(listOf(draftId), phoneFolder))
        assertEquals("final.txt", sync.rename(draftId, "final.txt"))
        sync.star(listOf(draftId), true)
        sync.trash(listOf(binnedId, goneId))
        assertEquals(1, sync.deleteForever(listOf(goneId)))
        // managed on the phone: an account's settings, and a vault with an account added and one removed, a link and levels
        val acctA = sync.fleet.account("acct-a")!!.settings.copy(priority = 0.75, speed = SpeedClass.FAST)
        sync.setAccountSettings("acct-a", acctA)
        val phoneVault = Vault.open(File(dir, "acct-a/vault.enc").readBytes(), passphrase)
            .withAccount(AccountSecret("acct-p", "folder", "Added on the phone", buildJsonObject { put("path", JsonPrimitive(File(dir, "acct-p").path)) }))
            .withoutAccount("acct-od")
            // the fields only these apps use, which LightCraft's vault code must pass over
            .withLink(Links.create("Shutterlink", 0))
            .requiring(Requires(write = LibraryLevel.SUPPORTED + 1))
        File(dir, "phone-vault.enc").writeBytes(phoneVault.seal(passphrase))
        // LightCraft Android's edit record of a photo: written twice, the first copy goes with the save
        val editId = DriveSync.editRecordId(results[0].entryId, device)
        assertTrue(editId.startsWith(DriveSync.editRecordPrefix(results[0].entryId)))
        assertNotEquals(editId, DriveSync.editRecordId(results[0].entryId, "dev-other"), "one record per device")
        sync.writeEditRecord(editId, """{"format":"lightcraft-edit","version":1,"develop":{"light":{"exposure":0.5}}}""".toByteArray())
        val firstEdit = sync.manifest.get(editId)!!.content!!
        val edit = """{"format":"lightcraft-edit","version":1,"develop":{"light":{"exposure":1.0}}}""".toByteArray()
        sync.writeEditRecord(editId, edit)
        assertEquals(listOf(editId), sync.editRecords().map { it.id })
        assertContentEquals(edit, sync.readEditRecord(editId))
        sync.save()

        val today = LocalDate.now()
        assertEquals(
            listOf(
                listOf("Shutterlink", "2026", "2026-12-07", "DSC_0001.NEF"),
                listOf("Shutterlink", "2026", "2026-12-07", "DSC_0001.JPG"),
                listOf("Shutterlink", "2026", "2026-12-07", "DSC_0001 (1).NEF"),
                listOf("Shutterlink", "%04d".format(today.year), today.toString(), "DSC_0002.MOV"),
            ),
            results.map { it.path },
        )
        // into the existing Shutterlink folder, on the account that takes new files
        assertEquals("drive.00000000000000ac", sync.manifest.get(sync.manifest.get(results[0].entryId)!!.parent!!)!!.parent!!.let { sync.manifest.get(it)!!.parent })
        for (r in results) assertEquals(setOf("acct-a"), sync.manifest.get(r.entryId)!!.replicas.keys)

        // for LightCraft's check (run.sh)
        File(dir, "expected.json").writeText(buildJsonObject {
            put("device", JsonPrimitive(device))
            fun path(p: List<String>) = JsonArray(p.map(::JsonPrimitive))
            val stored = (results.map { it.path } + listOf(inTrips.path, sync.manifest.path(draftId), sync.manifest.path(binnedId))).zip(files + note + draft + binned)
            put("files", JsonArray(stored.map { (p, f) ->
                buildJsonObject {
                    put("path", path(p))
                    put("sha256", JsonPrimitive(ContentId.of(f.source).hex))
                    put("size", JsonPrimitive(f.source.size))
                }
            }))
            put("organised", buildJsonObject {
                put("folder", path(sync.manifest.path(phoneFolder)))
                put("starred", path(sync.manifest.path(draftId)))
                put("trashed", path(sync.manifest.path(binnedId)))
                put("deleted_sha256", JsonPrimitive(ContentId.of(gone.source).hex))
            })
            put("settings", buildJsonObject { put("acct-a", acctA.toJson()) })
            put("phone_vault", JsonArray(phoneVault.accounts.map { JsonPrimitive(it.id) }))
            put("edit_record", buildJsonObject {
                put("id", JsonPrimitive(editId))
                put("sha256", JsonPrimitive(ContentId.of(edit).hex))
                put("replaced_sha256", JsonPrimitive(firstEdit.hex))
            })
        }.toString())

        // what the library view lists: the four, not LightCraft's own Trips folder
        val listed = sync.filesIn("shutterlink")
        assertEquals(results.map { it.entryId }.toSet(), listed.map { it.id }.toSet())
        assertEquals(results[2].path, listed.single { it.id == results[2].entryId }.path)
        assertEquals(emptyList(), sync.filesIn("Nope"))

        // another phone (no local copy) sees it all
        val other = open(dir, "dev-shutterlinktest2", null)
        other.pull()
        for ((r, f) in results.zip(files)) {
            assertEquals(r.path, other.manifest.path(r.entryId))
            assertContentEquals(f.source.readAll(), other.fleet.restore(other.manifest.get(r.entryId)!!))
            assertTrue(other.meta.items.getValue(r.entryId).added > 0)
        }
        assertTrue(other.meta.items.getValue("drive.00000000000000aa").starred, "LightCraft's metadata kept")
        assertContentEquals(edit, other.readEditRecord(editId))
        assertTrue(File(dir, "acct-a/manifest").list()!!.size <= 2, "old snapshots removed")
    }

    @Test
    fun `an interrupted run is picked up from the phone's own copy`() {
        val dir = library()
        val local = File(temp, "phone")
        val first = open(dir, "dev-shutterlinktest3", local)
        first.pull()
        val r = first.upload(PhotoFile("DSC_0100.JPG", ByteArraySource(ByteArray(1000) { 1 }), LocalDate.of(2026, 1, 2)), UploadOptions())
        // the app is killed before save(): the blob is stored, the manifest isn't
        val again = open(dir, "dev-shutterlinktest3", local)
        assertTrue(again.unsaved)
        again.pull()
        assertEquals(r.path, again.manifest.path(r.entryId))
        again.save()
        val fresh = open(dir, "dev-shutterlinktest4", null)
        fresh.pull()
        assertEquals(listOf("Shutterlink", "2026", "2026-01-02", "DSC_0100.JPG"), fresh.manifest.path(r.entryId))
    }

    @Test
    fun `two phones saving one after the other keep both their photos`() {
        val dir = library()
        val a = open(dir, "dev-shutterlinkphoneA", null).also { it.pull() }
        val b = open(dir, "dev-shutterlinkphoneB", null).also { it.pull() }
        val ra = a.upload(PhotoFile("A.JPG", ByteArraySource(ByteArray(10) { 1 }), LocalDate.of(2026, 5, 1)), UploadOptions())
        val rb = b.upload(PhotoFile("B.JPG", ByteArraySource(ByteArray(10) { 2 }), LocalDate.of(2026, 5, 1)), UploadOptions())
        a.save()
        b.save()
        val c = open(dir, "dev-shutterlinkphoneC", null).also { it.pull() }
        assertEquals(listOf("Shutterlink", "2026", "2026-05-01", "A.JPG"), c.manifest.path(ra.entryId))
        assertEquals(listOf("Shutterlink", "2026", "2026-05-01", "B.JPG"), c.manifest.path(rb.entryId))
        // both made the day folders: the derived ids make them one folder, not two
        val days = c.manifest.children(c.manifest.get(ra.entryId)!!.parent.let { c.manifest.get(it!!)!!.parent })
        assertEquals(1, days.count { it.name == "2026-05-01" })
        assertTrue(c.meta.items.containsKey(ra.entryId) && c.meta.items.containsKey(rb.entryId))
    }

    @Test
    fun `a desktop save with a lower clock than the phone's is still read`() {
        // a copy: this leaves a third snapshot, which run.sh's check (two at most) would flag
        val dir = File(temp, "desktop-case").also { library().copyRecursively(it) }
        // the desktop has the library open from before the phone's upload
        val desktop = open(dir, "dev-desktopdesktop1", null).also { it.pull() }
        val phone = open(dir, "dev-shutterlinkphoneD", null).also { it.pull() }
        val r = phone.upload(PhotoFile("P.JPG", ByteArraySource(ByteArray(10) { 4 }), LocalDate.of(2026, 6, 1)), UploadOptions())
        phone.save()
        // LightCraft's desktop saves without reading first and without raising its clock
        desktop.fleet.record(OpKind.Create(Entry.folder("drive.00000000000000d1", "From the desktop", null)))
        val acct = desktop.fleet.account("acct-a")!!
        val low = desktop.manifest.clock
        assertTrue(java.lang.Long.compareUnsigned(low, phone.manifest.clock) < 0)
        acct.provider.put(ObjectName.snapshot(low), ByteArraySource(BlobCrypto.encrypt(desktop.fleet.dataKey, desktop.manifest.toSnapshot())))

        val next = open(dir, "dev-shutterlinkphoneE", null).also { it.pull() }
        assertEquals("From the desktop", next.manifest.get("drive.00000000000000d1")!!.name)
        assertEquals(r.path, next.manifest.path(r.entryId))
    }

    @Test
    fun `every file LightCraft stored reads back through the seekable reader and restoreTo`() {
        val dir = library()
        val sync = open(dir, "dev-shutterlinktest2", null)
        sync.pull()
        var n = 0
        for (e in sync.manifest.entries()) {
            if (e.content == null || e.replicas.keys.none { sync.fleet.account(it) != null }) continue
            val whole = sync.fleet.restore(e)
            assertContentEquals(whole, sync.fleet.reader(e).second.readAll(), e.id)
            val dest = File(temp, "restored/${e.id}")
            sync.fleet.restoreTo(e, dest)
            assertContentEquals(whole, dest.readBytes(), e.id)
            n++
        }
        assertTrue(n >= 5, "read $n files")
    }
}
