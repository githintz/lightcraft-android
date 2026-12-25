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

/**
 * The user's own files, which the library only reads where they are, and the library's own
 * records, whatever goes wrong (`docs/SECURITY_PLAN.md`, step 0). Each test with an archive
 * compares its files before and after.
 */
@OptIn(StorageManagerApi::class)
class ArchiveSafetyTest {
    @TempDir
    lateinit var temp: File

    /** An account that can be made to fail. */
    private class Faulty(private val inner: Provider, account: String) : Provider by inner {
        /** Another service for each account, so a file can have a copy on both. */
        override val info = inner.info.copy(provider = "folder-$account")
        /** Why reading or storing [ObjectName] fails now, null when it doesn't. */
        @Volatile var get: (String) -> CloudException? = { null }
        @Volatile var put: (String) -> CloudException? = { null }
        val puts = ArrayList<String>()
        val deleted = ArrayList<String>()
        /** What a plain folder's list leaves out. */
        @Volatile var hide: (PlainListed) -> Boolean = { false }

        override fun get(remote: RemoteRef, maxLen: Long): ByteArray { get(remote.key)?.let { throw it }; return inner.get(remote, maxLen) }
        override fun getRange(remote: RemoteRef, offset: Long, length: Int, maxLen: Long): ByteArray { get(remote.key)?.let { throw it }; return inner.getRange(remote, offset, length, maxLen) }
        override fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef { put(name.value)?.let { throw it }; puts += name.value; return inner.put(name, data, onProgress) }
        override fun delete(remote: RemoteRef) { deleted += remote.key; inner.delete(remote) }
        /** Names its lists don't have yet (written by another device a moment ago). */
        @Volatile var missing: Set<String> = emptySet()
        override fun list(prefix: String) = inner.list(prefix).filterNot { it.name.value in missing }
        /** Its lists don't come. */
        @Volatile var down = false
        override fun listPlain(path: List<String>) = if (down) throw CloudException.Transient("busy") else inner.listPlain(path).filterNot { hide(it) }
    }

    private val providers = HashMap<Pair<String, String>, Faulty>()
    private fun at(s: DriveSync, account: String) = providers.getValue(s.fleet.device to account)

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun plainRoot(dir: File, account: String) = File(dir, "plain-$account")

    private val vault by lazy { Vault.open(File(javaClass.getResource("/lightcraft-library")!!.toURI()).resolve("acct-a/vault.enc").readBytes(), "correct horse battery") }

    private fun open(dir: File, device: String, pull: Boolean = true): DriveSync = DriveSync.open(
        vault, device, File(temp, device),
        { s -> if (s.provider == "folder") Faulty(FolderProvider(File(dir, s.id), s.label, plainRoot(dir, s.id)), s.id).also { providers[device to s.id] = it } else null },
    ).also { if (pull) it.pull() }

    private fun write(root: File, path: String, data: ByteArray) = File(root, path).also { it.parentFile.mkdirs(); it.writeBytes(data) }
    private fun bytes(n: Int, seed: Int) = ByteArray(n) { (it * 17 + seed).toByte() }
    private fun pathOf(s: DriveSync, id: String) = s.manifest.path(id).joinToString("/")
    private fun files(s: DriveSync) = s.manifest.entries().filter { it.kind == EntryKind.FILE && !it.trashed && it.id.startsWith(DriveSync.PREFIX) }.associateBy { pathOf(s, it.id) }
    private fun folderId(s: DriveSync, path: String) = s.manifest.entries().first { it.kind == EntryKind.FOLDER && pathOf(s, it.id) == path }.id
    private fun snapshot(root: File): Map<String, String> = root.walkTopDown().filter { it.isFile }
        .associate { it.relativeTo(root).path to ContentId.of(it.readBytes()).hex }

    /** A library with two accounts, the first holding `Photos/` (6 files, 3 albums), read in place. */
    private inner class Archive(device: String = "dev-archivesafe000001") {
        val dir = library()
        val s = open(dir, device)
        val a = s.fleet.accounts[0].id
        val b = s.fleet.accounts[1].id
        val root = plainRoot(dir, a)

        init {
            for (x in listOf(a, b)) s.setAccountSettings(x, s.accountSettings().getValue(x).copy(acceptsUploads = true, cap = 10L shl 30))
            for (d in 1..3) for (i in 1..2) write(root, "Photos/2019/2019-06-0$d/DSC_00$d$i.NEF", bytes(5000 + d * 10 + i, d * 10 + i))
            s.addSource(PlainSource(a, listOf("Photos")))
            s.save()
        }

        val before = photos()
        fun photos() = snapshot(File(root, "Photos"))
        fun intact(what: String) = assertEquals(before, photos(), "the archive is unchanged: $what")
    }

    // ---- removing an account

    @Test
    fun `removing the archive's account moves the library's files and leaves the archive on the drive`() = with(Archive()) {
        val kept = s.uploadTo(PhotoFile("own.jpg", ByteArraySource(bytes(3000, 90)), null), s.folderPath(listOf("Shutterlink")), Availability.STANDARD, 1)
        val stored = s.manifest.get(kept.entryId)!!.replicas.keys.single()
        // one album has a backup copy on the other account
        s.editPlacementRules { it.withBackupFolders(listOf(folderId(s, "Photos/2019/2019-06-01")), keep = true) }
        assertEquals(2, s.backUp(Long.MAX_VALUE).files)
        s.save()
        assertEquals(6, s.ownFilesOn(a))

        val r = s.drain(a)
        assertEquals(emptyList(), r.failed)
        assertEquals(0, r.left)
        assertEquals(6, r.stays)
        s.save()
        intact("after moving the account's files and saving")
        assertTrue(s.copiesOn(a).isEmpty(), "nothing of the library is left on it")
        // the album with a backup copy goes on from there, the others left the library with their folders
        val left = files(s).filterKeys { it.startsWith("Photos/") }
        assertEquals(setOf("Photos/2019/2019-06-01/DSC_0011.NEF", "Photos/2019/2019-06-01/DSC_0012.NEF"), left.keys)
        assertTrue(left.values.all { it.replicas.keys == setOf(b) })
        assertTrue(s.manifest.entries().none { it.kind == EntryKind.FOLDER && it.name == "2019-06-02" })
        assertTrue(s.placementRules().sources.isEmpty())
        assertEquals(setOf(b), s.manifest.get(kept.entryId)!!.replicas.keys, "it was on $stored")
        // the library can be taken off the account; the archive isn't its own to touch
        s.wipe(a)
        intact("after the library was deleted from the account")
        // and taken in again later, with the same ids
        assertEquals(4, open(dir, "dev-archivesafe000009").also { it.addSource(PlainSource(a, listOf("Photos"))) }.ownFilesOn(a))
    }

    @Test
    fun `a removal stopped or stuck leaves the archive in the library`() = with(Archive()) {
        val up = s.uploadTo(PhotoFile("own.jpg", ByteArraySource(bytes(3000, 90)), null), null, Availability.STANDARD, 2)
        assertNotNull(up)
        var calls = 0
        assertEquals(0, s.drain(a, stop = { ++calls > 1 }).stays)
        assertEquals(6, s.ownFilesOn(a))
        // the other account can't take the files that are left
        s.setAccountSettings(b, s.accountSettings().getValue(b).copy(acceptsUploads = false))
        val r = s.drain(a)
        assertTrue(r.left > 0 && r.failed.isNotEmpty(), "$r")
        assertEquals(0, r.stays)
        assertEquals(6, s.ownFilesOn(a))
        assertEquals(listOf(PlainSource(a, listOf("Photos"))), s.placementRules().sources)
        s.save()
        intact("a removal that didn't finish")
    }

    @Test
    fun `whoever asks, a file read in place isn't deleted`() = with(Archive()) {
        val gone = files(s).values.flatMap { e -> e.replicas.map { (acct, k) -> Triple(acct, k, e.content!!) } }.filter { it.first == a && PlainKey.isPlain(it.second) }
        assertEquals(6, gone.size)
        for (e in files(s).values) if (e.replicas.values.any { PlainKey.isPlain(it) }) s.fleet.record(OpKind.Delete(e.id))
        s.fleet.deleteUnused(gone)
        intact("nothing in the library names the files any more")
        // nor when the rules are lost
        s.fleet.rules = PlacementRules()
        s.fleet.deleteUnused(gone)
        intact("the rules are gone too")
    }

    // ---- deleting for good

    @Test
    fun `deleting for good leaves an archive photo on the drive, and no reading brings it back`() = with(Archive()) {
        val one = files(s).getValue("Photos/2019/2019-06-01/DSC_0011.NEF")
        s.trash(listOf(one.id))
        assertEquals(1, s.ownFilesIn(s.trashed()))
        assertEquals(1, s.emptyTrash())
        s.save()
        intact("the trash was emptied")
        assertEquals(1, s.leftOutCount)
        assertEquals(listOf(0, 0, 0), s.rescanSources().single().second.getOrThrow().let { listOf(it.added, it.changed, it.gone) })
        // nor on another phone, nor after a restart
        val other = open(dir, "dev-archivesafe000002")
        assertEquals(0, other.rescanSources().single().second.getOrThrow().added)
        assertEquals(0, open(dir, s.fleet.device).rescanSources().single().second.getOrThrow().added)
        // a whole album: its folder isn't made again either, until something new is in it
        s.trash(listOf(folderId(s, "Photos/2019/2019-06-02")))
        assertEquals(0, s.rescanSources().single().second.getOrThrow().added, "an album in the trash stays there")
        assertTrue(s.manifest.get(folderId(s, "Photos/2019/2019-06-02"))!!.trashed)
        assertEquals(2, s.ownFilesIn(s.trashed()))
        s.emptyTrash()
        s.save()
        s.rescanSources()
        assertTrue(s.manifest.entries().none { it.name == "2019-06-02" })
        intact("an album was deleted for good")
        write(root, "Photos/2019/2019-06-02/new.jpg", bytes(900, 70))
        // another photo put in the place of a deleted one is a new one
        write(root, "Photos/2019/2019-06-01/DSC_0011.NEF", bytes(700, 71))
        s.rescanSources()
        assertEquals(700, files(s).getValue("Photos/2019/2019-06-01/DSC_0011.NEF").size)
        assertEquals(setOf("new.jpg"), s.manifest.children(folderId(s, "Photos/2019/2019-06-02")).map { it.name }.toSet())
        // all of them back
        s.bringBack()
        s.save()
        assertEquals(0, s.leftOutCount)
        assertEquals(2, open(dir, "dev-archivesafe000003").rescanSources().single().second.getOrThrow().added)
    }

    @Test
    fun `a backup copy of a deleted archive photo goes, the photo stays`() = with(Archive()) {
        s.editPlacementRules { it.withBackupFolders(listOf(folderId(s, "Photos/2019/2019-06-01")), keep = true) }
        s.backUp(Long.MAX_VALUE)
        s.save()
        val copies = plainRoot(dir, b).walkTopDown().count { it.isFile }
        assertEquals(2, copies)
        s.deleteForever(listOf(folderId(s, "Photos/2019/2019-06-01")))
        s.save()
        assertEquals(0, plainRoot(dir, b).walkTopDown().count { it.isFile }, "the library's own copies go")
        intact("the originals stay")
    }

    @Test
    fun `asked to delete the files on the drive too, only those go`() = with(Archive()) {
        s.deleteForever(listOf(folderId(s, "Photos/2019/2019-06-01")), ownFiles = true)
        // kept over a restart: deleted once the manifest is saved
        intact("not saved yet")
        val again = open(dir, s.fleet.device)
        assertEquals(0, again.rescanSources().single().second.getOrThrow().added, "files about to go aren't taken in again")
        again.save()
        assertEquals(before.filterKeys { "2019-06-01" !in it }, photos())
        assertEquals(0, again.leftOutCount)
    }

    // ---- the folder read in place, and changes on the drive

    @Test
    fun `the folder read in place can't be renamed or moved on the drive, an album in it can`() = with(Archive()) {
        val top = folderId(s, "Photos")
        assertFailsWith<CloudException.Denied> { s.renameWithFiles(top, "Pictures") }
        assertFailsWith<CloudException.Denied> { s.moveWithFiles(listOf(top), s.mkdir(null, "Elsewhere")) }
        assertEquals("Photos", s.manifest.get(top)!!.name)
        intact("refused")
        val r = s.renameWithFiles(folderId(s, "Photos/2019/2019-06-01"), "2019-06-01 Venice")
        assertEquals(2, r.second.moved)
        s.save()
        assertTrue(File(root, "Photos/2019/2019-06-01 Venice/DSC_0011.NEF").isFile)
        assertEquals(listOf(0, 0, 0), s.rescanSources().single().second.getOrThrow().let { listOf(it.added, it.changed, it.gone) })
        assertTrue(files(s).values.filter { it.replicas[a]?.let(PlainKey::isPlain) == true }.all { s.fleet.inPlace(it) })
    }

    @Test
    fun `files in the trash or elsewhere in the library follow their folder on the drive`() = with(Archive()) {
        val trashed = files(s).getValue("Photos/2019/2019-06-01/DSC_0011.NEF")
        val elsewhere = files(s).getValue("Photos/2019/2019-06-01/DSC_0012.NEF")
        write(root, "Photos/2019/2019-06-01/DSC_0013.NEF", bytes(400, 13))
        s.rescanSources()
        s.trash(listOf(trashed.id))
        s.move(listOf(elsewhere.id), s.mkdir(null, "Best")) // in the library only
        s.renameWithFiles(folderId(s, "Photos/2019/2019-06-01"), "2019-06-01 Venice")
        for (id in listOf(trashed.id, elsewhere.id)) {
            val e = s.manifest.get(id)!!
            assertTrue(PlainKey.remote(e.replicas.getValue(a)).key.startsWith("/Photos/2019/2019-06-01 Venice/"), "${e.replicas}")
            assertEquals(e.size, s.fleet.restore(e).size.toLong())
        }
    }

    @Test
    fun `an archive photo changed on the drive gets a new backup copy, the one before goes to the trash`() = with(Archive()) {
        s.editPlacementRules { it.withBackupFolders(listOf(folderId(s, "Photos/2019/2019-06-01")), keep = true) }
        s.backUp(Long.MAX_VALUE)
        s.save()
        val old = bytes(5011, 11)
        write(root, "Photos/2019/2019-06-01/DSC_0011.NEF", bytes(6000, 77))
        assertEquals(1, s.rescanSources().single().second.getOrThrow().changed)
        val e = files(s).getValue("Photos/2019/2019-06-01/DSC_0011.NEF")
        assertEquals(setOf(a), e.replicas.keys)
        assertContentEquals(bytes(6000, 77), s.fleet.restore(e))
        val former = s.manifest.get(s.trashed().single())!!
        assertEquals("DSC_0011.NEF" to setOf(b), former.name to former.replicas.keys)
        assertContentEquals(old, s.fleet.restore(former))
        assertEquals(1, s.backUp(Long.MAX_VALUE).files)
        s.save()
        val both = s.manifest.get(e.id)!!
        assertEquals(setOf(a, b), both.replicas.keys)
        assertContentEquals(bytes(6000, 77), s.fleet.restore(both.copy(replicas = both.replicas - a)))
        // once the trash is emptied only the former copy goes
        s.emptyTrash()
        s.save()
        assertContentEquals(bytes(6000, 77), s.fleet.restore(s.manifest.get(e.id)!!.let { it.copy(replicas = it.replicas - a) }))
        assertTrue(File(root, "Photos/2019/2019-06-01/DSC_0011.NEF").isFile)
    }

    @Test
    fun `a list that misses files once takes nothing out of the library`() = with(Archive()) {
        val p = at(s, a)
        // an album missing from its year's list, though it is there
        p.hide = { it.name == "2019-06-02" }
        assertEquals(0, s.rescanSources().single().second.getOrThrow().gone)
        // a file the server can't say anything about
        p.hide = { false }
        File(root, "Photos/2019/2019-06-03/DSC_0031.NEF").delete()
        assertEquals(1, s.rescanSources().single().second.getOrThrow().gone)
        assertEquals(5, s.ownFilesOn(a))
        // the whole album really gone
        File(root, "Photos/2019/2019-06-02").deleteRecursively()
        assertEquals(2, s.rescanSources().single().second.getOrThrow().gone)
    }

    // ---- the library's own records

    @Test
    fun `replaced records are deleted only after a manifest without them is saved everywhere`() = with(Archive()) {
        val oldMeta = s.manifest.get(DriveMeta.ID)!!
        s.star(listOf(files(s).values.first().id), true)
        at(s, a).put = { n -> CloudException.Transient("offline").takeIf { n.startsWith("manifest/") } }
        at(s, b).put = at(s, a).put
        assertFailsWith<CloudException.Transient> { s.save() }
        for ((acct, key) in oldMeta.replicas) assertTrue(File(File(dir, acct), key).isFile, "the saved manifest still names it on $acct")
        // one account takes it: what the other still has refers to them
        at(s, b).put = { null }
        s.save()
        for ((acct, key) in oldMeta.replicas) assertTrue(File(File(dir, acct), key).isFile, "on $acct")
        assertFalse(s.unsaved, "nothing to hurry for")
        at(s, a).put = { null }
        s.star(listOf(files(s).values.last().id), true)
        s.save()
        for ((acct, key) in oldMeta.replicas) assertFalse(File(File(dir, acct), key).isFile, "on $acct")
        val stars = open(dir, "dev-archivesafe000004").metaNow().items.values.count { it.starred }
        assertEquals(s.metaNow().items.values.count { it.starred }, stars)
    }

    @Test
    fun `files deleted for good make room on an account that is full`() = with(Archive()) {
        val up = s.uploadTo(PhotoFile("big.jpg", ByteArraySource(bytes(9000, 5)), null), null, Availability.STANDARD, 2).entryId
        s.save()
        val copies = s.manifest.get(up)!!.replicas.map { (x, k) -> if (PlainKey.isPlain(k)) File(plainRoot(dir, x), PlainKey.remote(k).key) else File(File(dir, x), k) }
        val oldMeta = s.manifest.get(DriveMeta.ID)!!.replicas.getValue(b)
        assertTrue(copies.size == 2 && copies.all { it.isFile })
        // b takes nothing any more
        at(s, b).put = { CloudException.QuotaExceeded("full") }
        s.deleteForever(listOf(up))
        s.save()
        assertTrue(copies.none { it.exists() })
        assertTrue(File(File(dir, b), oldMeta).isFile, "its last index still names this record")
        at(s, b).put = { null }
        s.mkdir(null, "Room again")
        open(dir, s.fleet.device).save() // after a restart too
        assertFalse(File(File(dir, b), oldMeta).isFile)
        intact("an account was full")
    }

    @Test
    fun `dates and stars that can't be read are not written over`() = with(Archive()) {
        val starred = files(s).values.first().id
        s.star(listOf(starred), true)
        s.save()
        val entry = s.manifest.get(DriveMeta.ID)!!
        val other = open(dir, "dev-archivesafe000005", pull = false)
        for (x in listOf(a, b)) at(other, x).get = { k -> CloudException.Transient("busy").takeIf { k in entry.replicas.values } }
        other.pull()
        other.mkdir(null, "New")
        assertFailsWith<CloudException.Transient> { other.save() }
        assertEquals(entry.content, open(dir, "dev-archivesafe000006").manifest.get(DriveMeta.ID)!!.content)
        for (x in listOf(a, b)) at(other, x).get = { null }
        other.save()
        assertTrue(open(dir, "dev-archivesafe000007").metaNow().items.getValue(starred).starred)
    }

    @Test
    fun `the library's records keep a home when no account takes new files`() = with(Archive()) {
        for (x in listOf(a, b)) s.setAccountSettings(x, s.accountSettings().getValue(x).copy(acceptsUploads = false))
        val stars = s.metaNow().items.values.count { it.starred } + 1
        s.star(listOf(files(s).getValue("Photos/2019/2019-06-01/DSC_0011.NEF").id), true)
        s.save()
        val m = open(dir, "dev-archivesafe000008")
        for (id in listOf(DriveMeta.ID, CloudSettingsEntry.ID, PlacementRules.ID)) assertTrue(m.manifest.get(id)!!.replicas.isNotEmpty(), id)
        assertEquals(stars, m.metaNow().items.values.count { it.starred })
        // and when none can be reached, they keep what they had
        val had = s.manifest.get(DriveMeta.ID)!!
        for (x in listOf(a, b)) at(s, x).put = { CloudException.Transient("offline") }
        assertFailsWith<CloudException.Transient> { s.fleet.storeEverywhere(DriveMeta.ID, DriveMeta.FILE, Availability.INSTANT, bytes(50, 1)) }
        assertEquals(had, s.manifest.get(DriveMeta.ID))
    }

    @Test
    fun `without the library's rules nothing is moved, and the ones read last are in force from the start`() = with(Archive()) {
        val entry = s.manifest.get(PlacementRules.ID)!!
        val other = open(dir, "dev-archivesafe000010", pull = false)
        for (x in listOf(a, b)) at(other, x).get = { k -> CloudException.Transient("busy").takeIf { k in entry.replicas.values } }
        other.pull()
        assertFailsWith<CloudException.Transient> { other.rebalance(Long.MAX_VALUE) }
        assertFailsWith<CloudException.Transient> { other.backUp(Long.MAX_VALUE) }
        assertFailsWith<CloudException.Transient> { other.archive() }
        assertFailsWith<CloudException.Transient> { other.drain(a) }
        assertFailsWith<CloudException.Transient> { other.rescanSources() }
        assertFailsWith<CloudException.Transient> { other.uploadTo(PhotoFile("x.jpg", ByteArraySource(bytes(10, 1)), null), null, Availability.STANDARD, 1) }
        for (x in listOf(a, b)) at(other, x).get = { null }
        assertEquals(1, other.rescanSources().size)
        // read once: known at the next start, before anything is read
        other.pull()
        assertEquals(s.placementRules().sources, open(dir, "dev-archivesafe000010", pull = false).placementRules().sources)
        intact("runs without rules")
    }

    @Test
    fun `rules that aren't rules don't count as read`() = with(Archive()) {
        s.fleet.storeEverywhere(PlacementRules.ID, PlacementRules.NAME, Availability.INSTANT, "not rules".toByteArray())
        s.fleet.saveManifest()
        val other = open(dir, "dev-archivesafe000011")
        assertFailsWith<CloudException.Transient> { other.backUp(Long.MAX_VALUE) }
        assertFailsWith<CloudException> { other.editPlacementRules { it.withRule(a, AccountRule(dailyDownload = 5)) } }
    }

    @Test
    fun `rules lost on every account are written again by a phone that had read them`() = with(Archive()) {
        val entry = s.manifest.get(PlacementRules.ID)!!
        val phone = open(dir, "dev-archivesafe000012")
        s.editPlacementRules { it.withRule(b, AccountRule(dailyDownload = 77)) }
        s.save()
        for ((acct, key) in s.manifest.get(PlacementRules.ID)!!.replicas) assertTrue(File(File(dir, acct), key).delete())
        phone.pull()
        assertEquals(1, phone.rescanSources().size)
        phone.save()
        val again = open(dir, "dev-archivesafe000018")
        assertEquals(entry.content, again.manifest.get(PlacementRules.ID)!!.content)
        assertEquals(listOf(PlainSource(a, listOf("Photos"))), again.placementRules().sources)
    }

    // ---- copies

    @Test
    fun `a copy goes only when another one is there, whole`() = with(Archive()) {
        val up = (1..3).map { i -> s.uploadTo(PhotoFile("p$i.jpg", ByteArraySource(bytes(4000 + i, 100 + i)), null), null, Availability.STANDARD, 2).entryId }
        s.save()
        fun copy(id: String, account: String): File {
            val key = s.manifest.get(id)!!.replicas.getValue(account)
            return if (PlainKey.isPlain(key)) File(plainRoot(dir, account), PlainKey.remote(key).key) else File(File(dir, account), key)
        }
        for (id in up) assertEquals(setOf(a, b), s.manifest.get(id)!!.replicas.keys, "stored twice")
        copy(up[0], b).delete()
        copy(up[1], b).let { it.writeBytes(it.readBytes().copyOf(1000)) }
        // b can't be asked: nothing goes on the record's word
        at(s, b).get = { CloudException.Transient("busy") }
        at(s, b).down = true
        val r = s.drain(a)
        assertEquals(3, r.failed.count { it.first in setOf("p1.jpg", "p2.jpg", "p3.jpg") }, "$r")
        for (id in up) assertEquals(setOf(a, b), s.manifest.get(id)!!.replicas.keys)
        at(s, b).get = { null }
        at(s, b).down = false
        // now it can: the third is whole there, the others are copied again
        assertEquals(0, s.drain(a).left)
        s.save()
        for ((i, id) in up.withIndex()) {
            val e = s.manifest.get(id)!!
            assertEquals(setOf(b), e.replicas.keys)
            assertContentEquals(bytes(4001 + i, 101 + i), s.fleet.restore(e))
        }
        intact("a removal with damaged copies")
    }

    @Test
    fun `an upload taken back leaves a blob another device had stored`() = with(Archive()) {
        s.editPlacementRules { it.copy(encryptByDefault = true) }
        s.save()
        val data = bytes(9000, 55)
        val other = open(dir, "dev-archivesafe000013")
        val first = other.uploadTo(PhotoFile("same.jpg", ByteArraySource(data), null), null, Availability.STANDARD, 2)
        // this phone hasn't heard of it; its own upload of the same file finds the blob on the first account and is cancelled at the second
        var puts = 0
        for (x in listOf(a, b)) at(s, x).put = { n -> if (n.startsWith("blobs/") && ++puts == 2) throw IllegalStateException("cancelled") else null }
        assertFailsWith<IllegalStateException> { s.uploadTo(PhotoFile("same.jpg", ByteArraySource(data), null), null, Availability.STANDARD, 2) }
        assertEquals(2, puts)
        assertNull(s.manifest.get(first.entryId)?.takeIf { it.replicas.isNotEmpty() })
        other.save()
        val seen = open(dir, "dev-archivesafe000014")
        val e = seen.manifest.get(first.entryId)!!
        assertEquals(setOf(a, b), e.replicas.keys)
        for (x in e.replicas.keys) assertContentEquals(data, seen.fleet.restore(e.copy(replicas = e.replicas.filterKeys { it == x })), x)
    }

    @Test
    fun `an upload taken back deletes what it sent itself`() = with(Archive()) {
        s.editPlacementRules { it.copy(encryptByDefault = true) }
        val data = bytes(9000, 56)
        var puts = 0
        for (x in listOf(a, b)) at(s, x).put = { n -> if (n.startsWith("blobs/") && ++puts == 2) throw IllegalStateException("cancelled") else null }
        assertFailsWith<IllegalStateException> { s.uploadTo(PhotoFile("mine.jpg", ByteArraySource(data), null), null, Availability.STANDARD, 2) }
        val blob = ObjectName.blob(ContentId.of(data)).value
        assertTrue(listOf(a, b).none { File(File(dir, it), blob).isFile })
    }

    @Test
    fun `two devices saving at the same moment both keep their changes`() = with(Archive()) {
        val x = open(dir, "dev-archivesafe000015")
        val y = open(dir, "dev-archivesafe000016")
        val fx = x.mkdir(null, "From x")
        val fy = y.mkdir(null, "From y")
        // both list the accounts before either has written
        val nx = x.fleet.manifest.clock
        assertEquals(nx, y.fleet.manifest.clock)
        x.save()
        // (y as if it listed the accounts before x saved)
        for (acct in listOf(a, b)) at(y, acct).missing = at(x, acct).puts.toSet()
        y.save()
        for (acct in listOf(a, b)) at(y, acct).missing = emptySet()
        val z = open(dir, "dev-archivesafe000017")
        assertNotNull(z.manifest.get(fx))
        assertNotNull(z.manifest.get(fy))
        // the clocks they'd have taken from the same start differ
        fun clocks(s: DriveSync) = (at(s, a).puts).mapNotNull { n -> ObjectName.parseOrNull(n)?.let { ObjectName.snapshotClock(it) ?: ObjectName.indexClock(it) } }
        assertTrue(clocks(x).none { it in clocks(y) })
        assertTrue(clocks(x).single() % 65536 != clocks(y).single() % 65536)
    }

    @Test
    fun `an index's clock is never behind what its parts hold`() {
        val m = Manifest()
        val parts = ManifestParts(Key(ByteArray(32) { 7 }), MemoryPartStore(), Random.SECURE)
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val t = Thread { var i = 0; while (!stop.get()) m.record("dev-clock", OpKind.Create(Entry.folder("drive.%016x".format(i++ % 3000), "f$i", null))) }.also { it.start() }
        try {
            repeat(60) {
                val (clock, list) = parts.partsNow(m)
                val into = Manifest()
                for (p in list) parts.stored(p.id)?.let { parts.mergeInto(into, p.id, it, 0) } ?: return@repeat
                val newest = into.withRecords { r -> r.values.maxOfOrNull { it.name.at.lamport } ?: 0 }
                assertTrue(newest <= clock, "a record of $newest in an index of $clock")
            }
        } finally {
            stop.set(true)
            t.join()
        }
    }

    @Test
    fun `an older phone's list of files to delete is read as before`() {
        val list = LeftOut()
        list.add("acct-a", "/Photos/a.jpg", 10, 5)
        list.addFolder("acct-a", listOf("Photos"), 5)
        val back = LeftOut.fromJson(list.toJson())
        assertTrue(back.has("acct-a", "/Photos/a.jpg", 10))
        assertFalse(back.has("acct-a", "/Photos/a.jpg", 11))
        assertFalse(back.has("acct-b", "/Photos/a.jpg", 10))
        assertTrue(back.hasFolder("acct-a", listOf("Photos")))
        assertEquals(1, back.count)
        // brought back on one phone, left out again later on another: the later one wins, in any order
        val x = LeftOut.fromJson(list.toJson()).also { it.clear(8) }
        assertEquals(0, x.count)
        assertTrue(back.merge(x))
        assertEquals(0, back.count)
        assertFalse(back.merge(list))
        list.add("acct-a", "/Photos/a.jpg", 10, 9)
        assertTrue(x.merge(list))
        assertTrue(x.has("acct-a", "/Photos/a.jpg", 10))
        assertNull(runCatching { LeftOut.fromJson("[]".toByteArray()) }.getOrNull())
    }
}
