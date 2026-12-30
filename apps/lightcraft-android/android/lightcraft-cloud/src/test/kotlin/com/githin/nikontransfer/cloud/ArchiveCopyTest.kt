package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The archive's second copy: which files, in what order, stopping, going on, and never touching the archive. */
@OptIn(StorageManagerApi::class)
class ArchiveCopyTest {
    @TempDir
    lateinit var temp: File

    /** A folder as an account that can fail, and that knows the copies made by mark, as Google Drive does. */
    private class Drive(private val inner: Provider, account: String) : Provider by inner {
        override val info = inner.info.copy(provider = "folder-$account")
        @Volatile var read: (String) -> CloudException? = { null }
        @Volatile var store: (String) -> CloudException? = { null }
        @Volatile var quota: () -> Quota = { inner.quota() }
        @Volatile var damage = false
        @Volatile var slow = 0L
        val made = CopyOnWriteArrayList<MarkedCopy>()
        val deleted = CopyOnWriteArrayList<String>()
        val atOnce = AtomicInteger()
        @Volatile var most = 0

        override fun quota(): Quota = quota.invoke()
        override fun getRange(remote: RemoteRef, offset: Long, length: Int, maxLen: Long): ByteArray {
            read(remote.key)?.let { throw it }
            most = maxOf(most, atOnce.incrementAndGet())
            if (slow > 0) Thread.sleep(slow)
            return try { inner.getRange(remote, offset, length, maxLen) } finally { atOnce.decrementAndGet() }
        }
        override fun putCopy(path: List<String>, data: ByteSource, tag: String, md5: () -> String?): RemoteRef {
            store(path.last())?.let { throw it }
            val ref = inner.putPlain(path, data)
            if (damage || md5() == null) { inner.delete(ref); throw CloudException.Corrupt("damaged") }
            made += MarkedCopy(tag, ref, data.size)
            return ref
        }
        override fun copiesSince(ms: Long): List<MarkedCopy> = made
        override fun delete(remote: RemoteRef) { deleted += remote.key; inner.delete(remote) }
    }

    private val drives = HashMap<Pair<String, String>, Drive>()
    private val dir by lazy { File(temp, "library").also { File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(it) } }
    private val vault by lazy { Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery") }
    private fun root(account: String) = File(dir, "plain-$account")
    private fun open(device: String): DriveSync = DriveSync.open(vault, device, File(temp, device), { s ->
        if (s.provider == "folder") Drive(FolderProvider(File(dir, s.id), s.label, root(s.id)), s.id).also { drives[device to s.id] = it } else null
    }).also { it.pull() }

    private var clock = 1_800_000_000_000L
    private val server = "dev-server0000001"

    /** Shutterkeep's part: a library with an archive on the first account and room on the second. */
    private inner class Phone(files: Map<String, Int> = FILES) {
        val s = open("dev-phone00000001")
        val a = s.fleet.accounts[0].id
        val b = s.fleet.accounts[1].id
        val book = ArchiveBook(s, "Phone")

        init {
            for (x in listOf(a, b)) s.setAccountSettings(x, s.accountSettings().getValue(x).copy(acceptsUploads = true, cap = 10L shl 30))
            s.editPlacementRules { it.withRule(a, AccountRule(role = AccountRole.BACKUP)) }
            files.entries.forEachIndexed { i, (p, n) -> File(root(a), p).apply { parentFile.mkdirs(); writeBytes(ByteArray(n) { (it * 7 + i).toByte() }) } }
            s.addSource(PlainSource(a, listOf("Photos")))
            s.save()
        }

        val before = archive()
        fun archive() = File(root(a), "Photos").walkTopDown().filter { it.isFile }.associate { it.relativeTo(root(a)).path to it.readBytes().toList() }
        fun copies() = File(root(b), "Photos").walkTopDown().filter { it.isFile }.associate { it.relativeTo(root(b)).path to it.readBytes().toList() }
        fun plan(p: ArchivePlan) { s.pull(); book.write(p.copy(at = ++clock)); s.save() }
        fun status(): ArchiveStatus { s.pull(); return book.status() }
        fun overview() = ArchiveFiles(s.fleet).overview()
        fun id(name: String) = s.manifest.entries().first { it.name == name }.id
    }

    private val quick = ArchiveCopy.Times(look = 50, firstSave = 50, save = 100, finish = 3000)

    private fun copier(device: String = server, by: ArchiveBy = ArchiveBy.SERVER, atOnce: Int = 2, sync: DriveSync = open(device), stop: () -> Boolean = { false }, aside: () -> Boolean = { false }, now: () -> Long = { clock }, onProgress: (ArchiveCopy.Progress) -> Unit = {}) =
        ArchiveCopy(sync, ArchiveBook(sync, device), by, atOnce, 1 shl 20, if (by == ArchiveBy.SERVER) "archive-job" else null, now, stop, aside, onProgress = onProgress, times = quick)

    @Test
    fun `everything is copied to the main account, checked, and the archive isn't touched`() {
        val phone = Phone()
        phone.plan(ArchivePlan())
        assertEquals(0, phone.overview().copied)
        val w = copier().run()
        assertEquals(ArchiveState.DONE, w.state)
        assertEquals(phone.before, phone.archive())
        assertEquals(phone.before, phone.copies())
        assertTrue(drives.getValue(server to phone.a).deleted.none { it.startsWith("/") }, "only records of the library itself")
        val st = phone.status()
        assertEquals("archive-job", st.server!!.job)
        assertEquals(FILES.values.sum().toLong(), st.work!!.today)
        val o = phone.overview()
        assertEquals(FILES.size, o.copied)
        assertEquals(1.0, o.share)
        assertEquals(listOf("2025", "2024", "2019"), o.years.map { it.year })
        // read from the copy from now on, the archive being the backup; and nothing left to do
        val e = phone.s.manifest.get(phone.id("DSC_1.NEF"))!!
        assertEquals(phone.b, phone.s.fleet.readOrder(e).first().first)
        assertFalse(phone.s.fleet.lacksBackup(e))
        val made = drives.getValue(server to phone.b).made.size
        assertEquals(ArchiveState.DONE, copier().run().state)
        assertEquals(made, FILES.size)
        assertEquals(FILES.size, phone.copies().size)
    }

    @Test
    fun `newest first, trips before the others when asked, videos only when wanted`() {
        val phone = Phone()
        val files = ArchiveFiles(phone.s.fleet)
        fun names(p: ArchivePlan, trips: Set<String> = emptySet()) = files.waiting(p, trips).map { it.name }
        assertEquals(listOf("DSC_9.JPG", "DSC_9.NEF", "DSC_1.NEF", "clip.MP4", "DSC_5.NEF", "scan.jpg"), names(ArchivePlan()))
        assertEquals(listOf("DSC_9.JPG", "DSC_9.NEF", "DSC_1.NEF", "DSC_5.NEF", "scan.jpg"), names(ArchivePlan(videos = false)))
        val trip = phone.s.manifest.effectiveParent(phone.id("DSC_5.NEF"))!!
        assertEquals("DSC_5.NEF", names(ArchivePlan(tripsFirst = true), setOf(trip)).first())
        assertEquals("DSC_9.JPG", names(ArchivePlan(), setOf(trip)).first())
        phone.plan(ArchivePlan(videos = false))
        assertEquals(ArchiveState.DONE, copier().run().state)
        assertEquals(FILES.size - 1, phone.copies().size)
    }

    @Test
    fun `nothing is copied without a plan, by another, or while it is paused`() {
        val phone = Phone()
        assertEquals(ArchiveState.READY, copier().run().state)
        phone.plan(ArchivePlan(by = ArchiveBy.PHONE))
        assertEquals(ArchiveState.READY, copier().run().state)
        phone.plan(ArchivePlan(paused = true))
        assertEquals(ArchiveState.PAUSED, copier().run().state)
        phone.plan(ArchivePlan(on = false))
        assertEquals(ArchiveState.READY, copier().run().state)
        assertTrue(phone.copies().isEmpty())
        // (and with nothing new to say, nothing is written)
        val at = phone.status().server!!.at
        clock += 60_000
        copier().run()
        assertEquals(at, phone.status().server!!.at)
    }

    @Test
    fun `of two phones only the one it was started on copies`() {
        val phone = Phone()
        phone.plan(ArchivePlan(by = ArchiveBy.PHONE, phone = "dev-phone00000001"))
        assertEquals(ArchiveState.READY, copier("dev-tablet0000001", ArchiveBy.PHONE).run().state)
        assertTrue(phone.copies().isEmpty())
        assertNull(phone.status().work, "the tablet's word doesn't count")
        assertEquals("dev-phone00000001", phone.status().plan!!.phone)
        assertEquals(ArchiveState.DONE, copier("dev-phone00000001", ArchiveBy.PHONE, sync = phone.s).run().state)
        assertEquals(ArchiveState.DONE, phone.status().work!!.state)
    }

    @Test
    fun `paused in the middle it finishes what it began, and Continue goes on from there`() {
        val phone = Phone(MANY)
        phone.plan(ArchivePlan())
        val sync = open(server)
        drives.getValue(server to phone.a).slow = 60
        var asked = false
        val t = System.currentTimeMillis()
        val w = copier(sync = sync, now = { clock + System.currentTimeMillis() - t }, onProgress = {
            if (it.files >= 3 && !asked) { asked = true; clock += 1; phone.s.pull(); phone.book.write(ArchivePlan(paused = true, at = clock)); phone.s.save() }
        }).run()
        assertEquals(ArchiveState.PAUSED, w.state)
        val n = phone.copies().size
        assertTrue(n in 3 until MANY.size, "$n")
        phone.s.pull()
        assertEquals(n, phone.overview().copied, "every copy made is in the library")
        clock += 100_000
        phone.plan(ArchivePlan())
        assertEquals(ArchiveState.DONE, copier().run().state)
        assertEquals(phone.before, phone.copies())
        assertEquals(phone.before, phone.archive())
    }

    @Test
    fun `stopped without a word, the copies it had made are found again and not made twice`() {
        val phone = Phone(MANY)
        phone.plan(ArchivePlan())
        val lost = open(server)
        // its last copies never reach the library: this device's folder is thrown away with it
        val made = drives.getValue(server to phone.b).made
        val files = ArchiveFiles(lost.fleet).waiting(ArchivePlan()).take(4)
        for (e in files) drives.getValue(server to phone.b).putCopy(lost.manifest.path(e.id), PlainReader(drives.getValue(server to phone.a), PlainKey.remote(e.replicas.getValue(phone.a)), e.size), e.id) { "" }
        assertEquals(4, phone.copies().size)
        val again = open("dev-server0000002")
        drives.getValue("dev-server0000002" to phone.b).made += made
        val w = copier("dev-server0000002", sync = again).run()
        assertEquals(ArchiveState.DONE, w.state)
        assertEquals(phone.before, phone.copies(), "no file twice")
        phone.s.pull()
        assertEquals(MANY.size, phone.overview().copied)
    }

    @Test
    fun `told to stop it ends soon, and the rest is copied the next time`() {
        val phone = Phone(MANY)
        phone.plan(ArchivePlan())
        val sync = open(server)
        drives.getValue(server to phone.a).slow = 40
        var stop = false
        val w = copier(sync = sync, stop = { stop }, onProgress = { if (it.files == 2) stop = true }).run()
        assertEquals(ArchiveState.COPYING, w.state)
        assertTrue(phone.copies().size < MANY.size)
        assertEquals(ArchiveState.DONE, copier().run().state)
        assertEquals(phone.before, phone.copies())
    }

    @Test
    fun `it steps aside for others on the device with the files begun finished`() {
        val phone = Phone(MANY)
        phone.plan(ArchivePlan())
        val sync = open(server)
        drives.getValue(server to phone.a).slow = 20
        var wanted = false
        var files = 0
        val w = copier(sync = sync, aside = { wanted }, onProgress = { files = it.files; if (files == 2) wanted = true }).run()
        assertEquals(ArchiveState.COPYING, w.state)
        assertTrue(files in 2 until MANY.size)
        assertEquals(files, phone.copies().size, "nothing half done, nothing thrown away")
        assertEquals(ArchiveState.DONE, copier().run().state)
        assertEquals(phone.before, phone.copies())
    }

    @Test
    fun `a day's part is kept to, a tenth of it left alone, and the next day goes on`() {
        val phone = Phone(MANY)
        // 12 files of 100,000: nine tenths of 500,000 is four files
        phone.plan(ArchivePlan(perDay = 500_000))
        val w = copier().run()
        assertEquals(ArchiveState.TOMORROW, w.state)
        assertEquals(4, phone.copies().size)
        assertEquals(400_000, w.today)
        assertEquals(0, w.until % ArchiveDay.DAY)
        // looked at again the same day: not one more
        clock += 60_000
        assertEquals(ArchiveState.TOMORROW, copier().run().state)
        assertEquals(4, phone.copies().size)
        clock = w.until + 1000
        assertEquals(ArchiveState.TOMORROW, copier().run().state)
        assertEquals(8, phone.copies().size)
        clock += ArchiveDay.DAY
        assertEquals(ArchiveState.DONE, copier().run().state)
        assertEquals(phone.before, phone.copies())
    }

    @Test
    fun `files that can't be read are named, tried once a day, and don't hold up the rest`() {
        val phone = Phone()
        phone.plan(ArchivePlan())
        fun broken(device: String): DriveSync = open(device).also {
            drives.getValue(device to phone.a).read = { k -> if ("DSC_9.NEF" in k) CloudException.Transient("HTTP 500") else if ("scan" in k) CloudException.NotFound(k) else null }
        }
        val w = copier(sync = broken(server), atOnce = 1).run()
        assertEquals(ArchiveState.DONE, w.state)
        assertEquals(FILES.size - 2, phone.copies().size)
        val t = phone.status().work!!.troubles.associateBy { it.id }
        assertEquals(ArchiveTroubleKind.UNREADABLE, t.getValue(phone.id("DSC_9.NEF")).kind)
        assertEquals(ArchiveTroubleKind.GONE, t.getValue(phone.id("scan.jpg")).kind)
        // well again, but not tried again the same day unless asked
        clock += 60_000
        assertEquals(2, copier().run().troubleCount)
        phone.plan(ArchivePlan(again = clock + 1))
        clock += 10
        val done = copier().run()
        assertEquals(0, done.troubleCount)
        assertEquals(phone.before, phone.copies())
    }

    @Test
    fun `a file in trouble for days says for how many`() {
        val phone = Phone()
        phone.plan(ArchivePlan())
        for (d in 1..3) {
            val sync = open(server)
            drives.getValue(server to phone.a).read = { k -> if ("scan" in k) CloudException.NotFound(k) else null }
            assertEquals(d, copier(sync = sync).run().troubles.single().days)
            clock += ArchiveDay.DAY
        }
    }

    @Test
    fun `when the service refuses one file after another nothing is blamed on the files`() {
        val phone = Phone(MANY)
        phone.plan(ArchivePlan())
        val sync = open(server)
        drives.getValue(server to phone.a).read = { CloudException.Denied("no more today") }
        val w = copier(sync = sync).run()
        assertEquals(ArchiveState.STOPPED, w.state)
        assertEquals("no more today", w.error)
        assertEquals(0, w.troubleCount)
        assertEquals(ArchiveState.DONE, copier().run().state)
        assertNull(phone.status().work!!.error)
    }

    @Test
    fun `a server that ends without an answer says why, and one that stays silent is noticed`() {
        val phone = Phone()
        phone.plan(ArchivePlan())
        copier().failed("Google said no")
        phone.status().work!!.let { assertEquals(ArchiveState.STOPPED to "Google said no", it.state to it.error) }
        // it goes on as if nothing had been
        assertEquals(ArchiveState.DONE, copier().run().state)
        assertNull(phone.status().work!!.error)

        val hour = 3600_000L
        val tomorrow = ArchiveWork(ArchiveState.TOMORROW, at = 10 * hour, until = 20 * hour)
        assertEquals(listOf(false, false, true), listOf(19, 26, 28).map { tomorrow.overdue(it * hour) })
        assertEquals(listOf(false, true), listOf(16, 18).map { ArchiveWork(ArchiveState.COPYING, at = 10 * hour).overdue(it * hour) })
        assertFalse(ArchiveWork(ArchiveState.DONE, at = 0).overdue(1000 * hour))
    }

    @Test
    fun `a copy that arrives damaged is thrown away and named`() {
        val phone = Phone(mapOf("Photos/2025/2025-01-01/one.NEF" to 5000))
        phone.plan(ArchivePlan())
        val sync = open(server)
        drives.getValue(server to phone.b).damage = true
        val w = copier(sync = sync).run()
        assertEquals(ArchiveTroubleKind.CHANGED, w.troubles.single().kind)
        assertTrue(phone.copies().isEmpty())
        assertEquals(phone.before, phone.archive())
    }

    @Test
    fun `without room it says how much is left`() {
        val phone = Phone(MANY)
        phone.plan(ArchivePlan())
        val sync = open(server)
        var n = 0
        drives.getValue(server to phone.b).store = { if (++n > 3) CloudException.QuotaExceeded() else null }
        val w = copier(sync = sync, atOnce = 1).run()
        assertEquals(ArchiveState.FULL, w.state)
        assertEquals(3, phone.copies().size)
        assertEquals(900_000, w.left)
        assertEquals(ArchiveState.DONE, copier().run().state)
    }

    @Test
    fun `an account that can't be asked how much room it has isn't called full`() {
        val phone = Phone()
        phone.plan(ArchivePlan())
        val sync = open(server)
        sync.fleet.account(phone.b)!!.let { it.settings = it.settings.copy(cap = null); it.quota = null }
        val b = drives.getValue(server to phone.b)
        b.quota = { throw CloudException.Transient("no connection") }
        assertFailsWith<CloudException.Transient> { copier(sync = sync).run() }
        b.quota = { throw CloudException.Denied("signed out") }
        assertEquals("signed out", assertFailsWith<CloudException.Denied> { copier(sync = sync).run() }.message)
        assertTrue(phone.copies().isEmpty())
        b.quota = { Quota(10L shl 30, 0) }
        assertEquals(ArchiveState.DONE, copier(sync = sync).run().state)
        assertEquals(phone.before, phone.archive())
    }

    @Test
    fun `the nightly backup leaves the archive to it`() {
        val phone = Phone()
        val top = phone.s.manifest.entries().first { it.kind == EntryKind.FOLDER && it.name == "Photos" && phone.s.manifest.path(it.id).size == 1 }.id
        phone.s.editPlacementRules { it.withBackupFolders(listOf(top), true) }
        phone.s.backUp(Long.MAX_VALUE, archiveToo = false)
        assertTrue(phone.copies().isEmpty())
        phone.s.backUp(Long.MAX_VALUE)
        assertEquals(phone.before, phone.copies())
    }

    @Test
    fun `the records survive a round trip, and broken ones are left out`() {
        val p = ArchivePlan(on = true, by = ArchiveBy.PHONE, perDay = 5, tripsFirst = true, videos = false, paused = true, at = 7, again = 8)
        assertEquals(p, ArchiveBook.decode(ArchiveBook.encode(p)))
        val w = ArchiveWork(ArchiveState.TOMORROW, 1, 2, 3, 4, 5, 6, 7, "why", 8, listOf(ArchiveTrouble("drive.x", ArchiveTroubleKind.GONE, 2, 9)), 1, "job-1", "dev", "Google Cloud")
        assertEquals(w, ArchiveBook.decode(ArchiveBook.encode(w)))
        assertNull((ArchiveBook.decode(ArchiveBook.encode(w.copy(job = "../other"))) as ArchiveWork).job)
        val newer = ArchiveBook.encode(p).decodeToString().replace("\"paused\":true", "\"paused\":true,\"nights\":\"only\"")
        assertTrue("nights" in ArchiveBook.encode(ArchiveBook.decode(newer.toByteArray()) as ArchivePlan).decodeToString())
        for (bad in listOf("", "[]", "{}", "{\"format\":\"shutterkeep-archive\",\"version\":1,\"type\":\"work\",\"state\":[]}")) assertNull(ArchiveBook.decode(bad.toByteArray()))
        assertEquals(45, ArchivePlan(perDay = 50).share)
        assertEquals(2 * ArchiveDay.DAY, ArchivePlan(perDay = 100).timeFor(180, null))
        assertNull(ArchivePlan().timeFor(100, null))
        // OpenDrive's day begins at 20:00 UTC
        assertEquals(20 * 3600_000L, ArchiveDay.OPENDRIVE.endOf(5))
        assertEquals(44 * 3600_000L, ArchiveDay.OPENDRIVE.endOf(20 * 3600_000L))
    }

    private companion object {
        val FILES = linkedMapOf(
            "Photos/2025/2025-06-13 Venice/DSC_9.NEF" to 40_000, "Photos/2025/2025-06-13 Venice/DSC_9.JPG" to 9_000, "Photos/2025/2025-06-12/DSC_1.NEF" to 3_000_000,
            "Photos/2024/2024-02-01/DSC_5.NEF" to 20_000, "Photos/2024/2024-02-02/clip.MP4" to 50_000, "Photos/2019/Old scans/scan.jpg" to 700,
        )
        val MANY = (1..12).associate { "Photos/2025/2025-0${it % 9 + 1}-01/DSC_%02d.NEF".format(it) to 100_000 }
    }
}
