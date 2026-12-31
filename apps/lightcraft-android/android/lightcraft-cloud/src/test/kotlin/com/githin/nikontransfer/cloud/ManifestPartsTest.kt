package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The manifest in parts (library level 2): `docs/STORAGE.md` → The manifest in parts. */
class ManifestPartsTest {
    @TempDir
    lateinit var temp: File

    private val key = Key(ByteArray(32) { it.toByte() })

    /** A folder account that counts what is stored. */
    private class Counting(val inner: FolderProvider) : Provider by inner {
        val puts = ArrayList<String>()
        val gets: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
        override fun get(remote: RemoteRef, maxLen: Long): ByteArray {
            gets += remote.key.substringAfterLast('/')
            return inner.get(remote, maxLen)
        }
        override fun put(name: ObjectName, data: ByteSource, onProgress: (Long) -> Unit): RemoteRef {
            puts += name.value
            return inner.put(name, data, onProgress)
        }
    }

    private fun account(id: String) = Account(id, Counting(FolderProvider(File(temp, id).also { it.mkdirs() }, id)))
    private fun puts(a: Account) = (a.provider as Counting).puts
    private fun gets(a: Account) = (a.provider as Counting).gets

    private fun fleet(device: String, accounts: List<Account>, local: File? = null) =
        Fleet(accounts, key, device, Manifest()).also {
            it.writeParts = true
            it.parts = ManifestParts(key, local?.let(LocalManifest::store) ?: MemoryPartStore())
        }

    /** [days] day folders of [perDay] photos each, under one top folder. */
    private fun fill(m: Manifest, dev: String, days: Int, perDay: Int, tag: String = "") {
        m.record(dev, OpKind.Create(Entry.folder("drive.top", "Photos", null)))
        for (d in 0 until days) {
            val day = "drive.d$tag$d"
            m.record(dev, OpKind.Create(Entry.folder(day, "2025-01-%02d$tag".format(d + 1), "drive.top")))
            for (f in 0 until perDay) {
                val id = "drive.f$tag$d-$f"
                m.record(dev, OpKind.Create(Entry.file(id, "DSC_%04d.NEF".format(f), day, ContentId.of("$tag$d/$f".toByteArray()), 1000L + f, Availability.STANDARD)))
            }
        }
    }

    private fun names(m: Manifest) = m.entries().map { it.id to it.name }.toSet()

    @Test
    fun `a large manifest saves in parts and another device reads it back the same`() {
        val a = account("acct-a")
        val f = fleet("dev-partstest000001", listOf(a))
        fill(f.manifest, "dev-partstest000001", days = 40, perDay = 100)
        f.saveManifest()
        val parts = a.provider.list(ObjectName.PART_PREFIX)
        assertTrue(parts.size > 4, "split into parts: ${parts.size}")
        assertTrue(a.provider.list(ObjectName.SNAPSHOT_PREFIX).isEmpty(), "no snapshot")
        assertEquals(1, a.provider.list(ObjectName.INDEX_PREFIX).size)

        val g = fleet("dev-partstest000002", listOf(a))
        val back = assertNotNull(g.loadManifest())
        assertEquals(names(f.manifest), names(back))
        assertEquals(100, back.children("drive.d7").size)
        assertTrue(java.lang.Long.compareUnsigned(back.clock, f.manifest.clock) >= 0)
    }

    @Test
    fun `a save sends only the parts that changed`() {
        val a = account("acct-a")
        val dev = "dev-partstest000003"
        val f = fleet(dev, listOf(a))
        fill(f.manifest, dev, days = 40, perDay = 100)
        f.saveManifest()
        val first = puts(a).count { it.startsWith(ObjectName.PART_PREFIX) }
        puts(a).clear()

        // a new photo in one day folder
        f.manifest.record(dev, OpKind.Create(Entry.file("drive.new1", "DSC_9999.NEF", "drive.d3", ContentId.of("new".toByteArray()), 5, Availability.STANDARD)))
        f.saveManifest()
        val sent = puts(a).filter { it.startsWith(ObjectName.PART_PREFIX) }
        assertEquals(1, sent.size, "one part again, not $first: $sent")
        assertEquals(1, puts(a).count { it.startsWith(ObjectName.INDEX_PREFIX) })

        // nothing changed: only a new index
        puts(a).clear()
        f.saveManifest()
        assertTrue(puts(a).none { it.startsWith(ObjectName.PART_PREFIX) }, "${puts(a)}")
    }

    @Test
    fun `two devices' indexes merge, and an older device's snapshot is still read`() {
        val a = account("acct-a")
        val b = account("acct-b")
        val one = fleet("dev-partstest000004", listOf(a, b))
        fill(one.manifest, "dev-partstest000004", days = 10, perDay = 50, tag = "x")
        one.saveManifest()
        val two = fleet("dev-partstest000005", listOf(a, b))
        fill(two.manifest, "dev-partstest000005", days = 10, perDay = 50, tag = "y")
        two.saveManifest()
        // a device still writing snapshots
        val old = Fleet(listOf(a), key, "dev-partstest000006", Manifest())
        old.manifest.record("dev-partstest000006", OpKind.Create(Entry.folder("drive.old", "From the old app", null)))
        old.saveManifest()

        val reader = fleet("dev-partstest000007", listOf(b, a))
        val m = assertNotNull(reader.loadManifest())
        assertEquals(names(one.manifest) + names(two.manifest) + names(old.manifest), names(m))
    }

    @Test
    fun `loading into the open manifest merges part by part`() {
        val a = account("acct-a")
        val f = fleet("dev-partstest000008", listOf(a))
        fill(f.manifest, "dev-partstest000008", days = 5, perDay = 20)
        f.saveManifest()
        val g = fleet("dev-partstest000009", listOf(a))
        g.manifest.record("dev-partstest000009", OpKind.Create(Entry.folder("drive.mine", "Mine", null)))
        val same = g.loadManifest(g.manifest)
        assertTrue(same === g.manifest)
        assertEquals(names(f.manifest) + ("drive.mine" to "Mine"), names(g.manifest))
        assertNull(fleet("dev-partstest000010", listOf(account("acct-empty"))).loadManifest())
    }

    @Test
    fun `a part swapped for another is refused`() {
        val a = account("acct-a")
        val f = fleet("dev-partstest000011", listOf(a))
        fill(f.manifest, "dev-partstest000011", days = 40, perDay = 30)
        f.saveManifest()
        val files = File(temp, "acct-a/manifest").listFiles()!!.filter { it.name.startsWith("part-") }.sortedBy { it.name }
        val (x, y) = files.take(2)
        val xb = x.readBytes()
        x.writeBytes(y.readBytes())
        y.writeBytes(xb)
        val parts = ManifestParts(key, MemoryPartStore())
        val id = x.name.removePrefix("part-").removeSuffix(".enc")
        assertFailsWith<CloudException.Corrupt> { parts.mergeInto(Manifest(), id, x.readBytes(), 1) }
        // the reader keeps what it could read
        val g = fleet("dev-partstest000012", listOf(a))
        val m = assertNotNull(g.loadManifest())
        assertTrue(m.entries().count() < f.manifest.entries().count())
    }

    @Test
    fun `old indexes, snapshots and unused parts are removed, parts only after a while`() {
        val a = account("acct-a")
        val dev = "dev-partstest000013"
        // the library before it moved to parts
        val before = Fleet(listOf(a), key, dev, Manifest())
        fill(before.manifest, dev, days = 3, perDay = 5)
        before.saveManifest()
        assertEquals(1, a.provider.list(ObjectName.SNAPSHOT_PREFIX).size)

        val f = fleet(dev, listOf(a))
        f.loadManifest(f.manifest)
        f.partGraceMs = Long.MAX_VALUE
        for (i in 0 until Fleet.KEEP_INDEXES + 2) {
            f.manifest.record(dev, OpKind.Rename("drive.d1", "Renamed $i"))
            f.saveManifest()
        }
        assertEquals(Fleet.KEEP_INDEXES, a.provider.list(ObjectName.INDEX_PREFIX).size)
        assertTrue(a.provider.list(ObjectName.SNAPSHOT_PREFIX).isEmpty(), "the old snapshot went once indexes covered it")
        val allParts = a.provider.list(ObjectName.PART_PREFIX).size
        // parts named by no kept index stay until the grace time is over
        f.partGraceMs = 0
        f.saveManifest()
        val named = a.provider.list(ObjectName.INDEX_PREFIX).flatMap { l ->
            f.parts.readIndex(a.provider.get(l.remote, 1 shl 20)).second.map { it.id }
        }.toSet()
        val left = a.provider.list(ObjectName.PART_PREFIX).mapNotNull { ObjectName.partId(it.name) }.toSet()
        assertTrue(left.size < allParts, "$allParts parts, $left left")
        assertEquals(named, left)
        assertEquals(names(f.manifest), names(assertNotNull(fleet("dev-partstest000014", listOf(a)).loadManifest())))
    }

    @Test
    fun `the phone's copy is kept in parts and only changed parts are written`() {
        val dir = File(temp, "phone")
        val parts = ManifestParts(key, LocalManifest.store(dir))
        val m = Manifest()
        fill(m, "dev-partstest000015", days = 40, perDay = 60)
        LocalManifest.save(dir, m, parts)
        val partFiles = File(dir, LocalManifest.PARTS_DIR).listFiles()!!.associate { it.name to it.lastModified() }
        assertTrue(partFiles.size > 4)
        Thread.sleep(20)
        m.record("dev-partstest000015", OpKind.Rename("drive.f2-3", "Renamed.NEF"))
        LocalManifest.save(dir, m, parts)
        val after = File(dir, LocalManifest.PARTS_DIR).listFiles()!!.map { it.name }.toSet()
        assertEquals(1, (after - partFiles.keys).size, "one part written again")
        assertEquals(partFiles.size + 1, after.size, "the old one kept with the previous index")

        val back = assertNotNull(LocalManifest.load(dir, key, ManifestParts(key, LocalManifest.store(dir))))
        assertEquals(names(m), names(back))
        assertEquals("Renamed.NEF", back.get("drive.f2-3")!!.name)
    }

    @Test
    fun `the phone's copy survives a missing part, from the index before`() {
        val dir = File(temp, "phone")
        val parts = ManifestParts(key, LocalManifest.store(dir))
        val m = Manifest()
        fill(m, "dev-partstest000017", days = 40, perDay = 60)
        LocalManifest.save(dir, m, parts)
        m.record("dev-partstest000017", OpKind.Rename("drive.f5-5", "Renamed.NEF"))
        LocalManifest.save(dir, m, parts)
        // the part written last is lost (another copy of the app removed it, say)
        val newest = File(dir, LocalManifest.PARTS_DIR).listFiles()!!.maxByOrNull { it.lastModified() }!!
        val (_, list) = parts.readIndex(File(dir, LocalManifest.INDEX_FILE).readBytes())
        val changed = list.map { it.id }.toSet() - parts.readIndex(File(dir, LocalManifest.PREVIOUS_FILE).readBytes()).second.map { it.id }.toSet()
        File(dir, "${LocalManifest.PARTS_DIR}/${changed.single()}.enc").delete()
        val back = assertNotNull(LocalManifest.load(dir, key, ManifestParts(key, LocalManifest.store(dir))))
        assertEquals(m.entries().map { it.id }.toSet(), back.entries().map { it.id }.toSet(), "nothing lost: ${newest.name}")
    }

    @Test
    fun `the phone's older single-file copy is still read, then replaced`() {
        val dir = File(temp, "phone").also { it.mkdirs() }
        val m = Manifest()
        fill(m, "dev-partstest000016", days = 2, perDay = 3)
        File(dir, DriveSync.MANIFEST_FILE).writeBytes(BlobCrypto.encrypt(key, m.toSnapshot()))
        val parts = ManifestParts(key, LocalManifest.store(dir))
        val back = assertNotNull(LocalManifest.load(dir, key, parts))
        assertEquals(names(m), names(back))
        LocalManifest.save(dir, back, parts)
        assertTrue(!File(dir, DriveSync.MANIFEST_FILE).exists())
        assertEquals(names(m), names(assertNotNull(LocalManifest.load(dir, key, ManifestParts(key, LocalManifest.store(dir))))))
    }

    @Test
    fun `a refresh reads only what it hasn't taken in yet`() {
        val a = account("acct-a")
        val one = fleet("dev-partstest000020", listOf(a))
        fill(one.manifest, "dev-partstest000020", days = 40, perDay = 100)
        one.saveManifest()
        val two = fleet("dev-partstest000021", listOf(a))
        two.loadManifest(two.manifest)
        assertEquals(names(one.manifest), names(two.manifest))
        assertTrue(gets(a).size > 4)

        // nothing new: the listing only
        gets(a).clear()
        assertTrue(two.loadManifest(two.manifest) === two.manifest)
        assertEquals(emptyList(), gets(a))

        // one photo more on the other device: its new index and the one part that changed
        one.manifest.record("dev-partstest000020", OpKind.Create(Entry.file("drive.new2", "DSC_8888.NEF", "drive.d5", ContentId.of("n2".toByteArray()), 9, Availability.STANDARD)))
        one.saveManifest()
        gets(a).clear()
        two.loadManifest(two.manifest)
        assertEquals("DSC_8888.NEF", two.manifest.get("drive.new2")?.name)
        assertEquals(1, gets(a).count { it.startsWith("index-") }, "${gets(a)}")
        assertEquals(1, gets(a).count { it.startsWith("part-") }, "${gets(a)}")

        // its own saved index is not read back either
        two.manifest.record("dev-partstest000021", OpKind.Rename("drive.f1-1", "Mine.NEF"))
        two.saveManifest()
        gets(a).clear()
        two.loadManifest(two.manifest)
        assertEquals(emptyList(), gets(a))
    }

    @Test
    fun `reading the parts tells how far it is, and only counts the parts it reads`() {
        val a = account("acct-a")
        val one = fleet("dev-partstest000040", listOf(a))
        fill(one.manifest, "dev-partstest000040", days = 40, perDay = 100)
        one.saveManifest()
        val two = fleet("dev-partstest000041", listOf(a))
        val seen = ArrayList<Pair<Int, Int>>()
        two.onManifestParts = { done, total -> seen += done to total }
        two.loadManifest(two.manifest)
        val total = seen.first().second
        assertEquals(gets(a).count { it.startsWith("part-") }, total)
        assertTrue(seen.all { it.second == total && it.first in 0..total })
        assertEquals(total to total, seen.last())
        // nothing new: nothing to tell
        seen.clear()
        two.loadManifest(two.manifest)
        assertEquals(emptyList(), seen)
    }

    @Test
    fun `the phone's copy remembers what it took in, for the next start`() {
        val a = account("acct-a")
        val one = fleet("dev-partstest000022", listOf(a))
        fill(one.manifest, "dev-partstest000022", days = 30, perDay = 50)
        one.saveManifest()
        val dir = File(temp, "phone2")
        val first = fleet("dev-partstest000023", listOf(a), local = dir)
        first.loadManifest(first.manifest)
        LocalManifest.save(dir, first.manifest, first.parts)

        // the app starts again: the saved copy, and nothing read from the account but the listing
        val parts = ManifestParts(key, LocalManifest.store(dir))
        val back = assertNotNull(LocalManifest.load(dir, key, parts))
        val again = Fleet(listOf(a), key, "dev-partstest000023", back).also { it.writeParts = true; it.parts = parts }
        gets(a).clear()
        again.loadManifest(again.manifest)
        assertEquals(emptyList(), gets(a))
        assertEquals(names(one.manifest), names(again.manifest))

        // a list saved for another copy of the manifest is not trusted
        File(dir, LocalManifest.MERGED_FILE).writeText("0".repeat(64) + "\n" + File(dir, LocalManifest.MERGED_FILE).readText().substringAfter('\n'))
        val parts3 = ManifestParts(key, LocalManifest.store(dir))
        val third = Fleet(listOf(a), key, "dev-partstest000023", assertNotNull(LocalManifest.load(dir, key, parts3))).also { it.writeParts = true; it.parts = parts3 }
        gets(a).clear()
        third.loadManifest(third.manifest)
        assertEquals(1, gets(a).count { it.startsWith("index-") }, "${gets(a)}")
        assertEquals(names(one.manifest), names(third.manifest))
    }

    @Test
    fun `after opening the phone's copy, a save writes only the changed part`() {
        val dir = File(temp, "phone3")
        val m = Manifest()
        fill(m, "dev-partstest000030", days = 40, perDay = 60)
        LocalManifest.save(dir, m, ManifestParts(key, LocalManifest.store(dir)))
        val before = File(dir, LocalManifest.PARTS_DIR).listFiles()!!.map { it.name }.toSet()

        val parts = ManifestParts(key, LocalManifest.store(dir))
        val back = assertNotNull(LocalManifest.load(dir, key, parts))
        back.record("dev-partstest000030", OpKind.Rename("drive.f7-2", "Again.NEF"))
        LocalManifest.save(dir, back, parts)
        val after = File(dir, LocalManifest.PARTS_DIR).listFiles()!!.map { it.name }.toSet()
        assertEquals(1, (after - before).size, "one part written: ${after - before}")
        val again = assertNotNull(LocalManifest.load(dir, key, ManifestParts(key, LocalManifest.store(dir))))
        assertEquals(names(back), names(again))
        assertEquals("Again.NEF", again.get("drive.f7-2")!!.name)
    }

    @Test
    fun `the number of parts grows with the library`() {
        assertEquals(1, ManifestParts.shardCount(0))
        assertEquals(1, ManifestParts.shardCount(400))
        assertEquals(2, ManifestParts.shardCount(401))
        assertEquals(256, ManifestParts.shardCount(85_680))
        assertEquals(ManifestParts.MAX_PARTS, ManifestParts.shardCount(Int.MAX_VALUE))
    }

    /** Answers part by part after a moment, counting how many are asked for at once; [fails]: how many fail first. */
    private class Slow(val inner: FolderProvider, val waitMs: Long = 20, fails: Int = 0) : Provider by inner {
        val going = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        val gets = java.util.concurrent.atomic.AtomicInteger()
        private val left = java.util.concurrent.atomic.AtomicInteger(fails)
        override fun get(remote: RemoteRef, maxLen: Long): ByteArray {
            if (!remote.key.substringAfterLast('/').startsWith("part-")) return inner.get(remote, maxLen)
            val n = going.incrementAndGet()
            most.accumulateAndGet(n, ::maxOf)
            try {
                gets.incrementAndGet()
                Thread.sleep(waitMs)
                if (left.getAndDecrement() > 0) throw CloudException.Transient("no answer")
                return inner.get(remote, maxLen)
            } finally {
                going.decrementAndGet()
            }
        }
    }

    @Test
    fun `parts are read several at once, and how far it is only goes up`() {
        val a = account("acct-a")
        val f = fleet("dev-partstest000031", listOf(a))
        fill(f.manifest, "dev-partstest000031", days = 60, perDay = 200)
        f.saveManifest()
        val slow = Slow(FolderProvider(File(temp, "acct-a"), "acct-a"))
        val g = fleet("dev-partstest000032", listOf(Account("acct-a", slow)))
        val told = java.util.Collections.synchronizedList(ArrayList<Pair<Int, Int>>())
        g.onManifestParts = { done, total -> told += done to total }
        val back = assertNotNull(g.loadManifest())
        assertEquals(names(f.manifest), names(back))
        assertTrue(slow.most.get() in 2..Fleet.PARTS_AT_ONCE, "${slow.most.get()} at once")
        val total = told.first().second
        assertEquals((0..total).toList(), told.map { it.first })
        assertEquals(total, slow.gets.get())
    }

    @Test
    fun `a lost connection stops the reading, and the next one asks only for the rest`() {
        val a = account("acct-a")
        val f = fleet("dev-partstest000033", listOf(a))
        fill(f.manifest, "dev-partstest000033", days = 60, perDay = 200)
        f.saveManifest()
        val parts = a.provider.list(ObjectName.PART_PREFIX).size
        val phone = File(temp, "phone")
        val lost = Slow(FolderProvider(File(temp, "acct-a"), "acct-a"), fails = 1)
        assertFailsWith<CloudException.Transient> { fleet("dev-partstest000034", listOf(Account("acct-a", lost)), phone).loadManifest() }
        assertTrue(lost.gets.get() <= Fleet.PARTS_AT_ONCE * 2, "no more are begun: ${lost.gets.get()} of $parts")
        val again = Slow(FolderProvider(File(temp, "acct-a"), "acct-a"))
        val back = assertNotNull(fleet("dev-partstest000034", listOf(Account("acct-a", again)), phone).loadManifest())
        assertEquals(names(f.manifest), names(back))
        assertEquals(parts - (lost.gets.get() - 1), again.gets.get(), "what came the first time isn't asked for again")
    }
}
