package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Grid thumbnails kept in packs on other accounts (`docs/STORAGE.md` → Thumbnail packs). */
@OptIn(StorageManagerApi::class)
class ThumbPacksTest {
    @TempDir
    lateinit var temp: File

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun open(dir: File, device: String): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label, File(dir, "plain-${s.id}")) else null },
    ).also { it.pull() }

    private fun jpeg(n: Int, seed: Int) = ByteArray(n) { (it * 31 + seed).toByte() }

    /** What a reader does: every device's index, then the thumbnail's bytes out of its pack. */
    private fun readThumb(s: DriveSync, key: String): ByteArray? {
        val spots = HashMap<String, ThumbPacks.Spot>()
        for (e in s.manifest.entries().filter { it.id.startsWith(ThumbPacks.INDEX_PREFIX) && !it.trashed }) {
            spots.putAll(ThumbPacks.Index.fromJson(s.fleet.restore(e)).spots())
        }
        val spot = spots[key] ?: return null
        val (_, r) = s.fleet.reader(s.manifest.get(spot.pack)!!)
        return ByteArray(spot.length).also { r.read(spot.offset, it, 0, spot.length) }
    }

    @Test
    fun `packing keeps each thumbnail's place and leaves out what doesn't fit`() {
        val a = jpeg(1000, 1)
        val b = jpeg(2500, 2)
        val (bytes, items) = ThumbPacks.pack(listOf("k1" to a, "k2" to b, "k1" to a, "big" to ByteArray(ThumbPacks.MAX_THUMB + 1), "empty" to ByteArray(0)))
        assertEquals(setOf("k1", "k2"), items.keys)
        assertEquals(3500, bytes.size)
        val (off, len) = items.getValue("k2")
        assertContentEquals(b, bytes.copyOfRange(off.toInt(), off.toInt() + len))

        val many = (0 until ThumbPacks.MAX_PER_PACK + 10).map { "k$it" to jpeg(10, it) }
        assertEquals(ThumbPacks.MAX_PER_PACK, ThumbPacks.pack(many).second.size)

        val index = ThumbPacks.Index().plus("thumbs.p.one", items).plus("thumbs.p.two", mapOf("k3" to (0L to 5)))
        val back = ThumbPacks.Index.fromJson(index.toJson())
        assertEquals(index.spots(), back.spots())
        assertEquals(ThumbPacks.Spot("thumbs.p.two", 0, 5), back.spots()["k3"])
        assertEquals(setOf("k3"), back.without(setOf("thumbs.p.one")).spots().keys)
        // a newer index version isn't guessed at
        assertEquals(0, ThumbPacks.Index.fromJson("""{"v":2,"packs":[]}""".toByteArray()).size)
    }

    @Test
    fun `a pack is kept only on the accounts named, and another device reads it back`() {
        val dir = library()
        val s = open(dir, "dev-thumbtest000001")
        val (b, a) = s.fleet.accounts.map { it.id }.let { it[0] to it[1] }
        val thumbs = (0 until 5).map { "content$it" to jpeg(800 + it * 100, it) }
        val spots = s.storeThumbPack(thumbs, setOf(b))
        assertEquals(thumbs.map { it.first }.toSet(), spots.keys)
        val pack = s.manifest.get(spots.getValue("content0").pack)!!
        assertEquals(setOf(b), pack.replicas.keys, "only on the account named")
        val index = assertNotNull(s.manifest.get(ThumbPacks.indexId("dev-thumbtest000001")))
        assertEquals(setOf(b), index.replicas.keys)
        s.save()

        val other = open(dir, "dev-thumbtest000002")
        for ((k, v) in thumbs) assertContentEquals(v, readThumb(other, k), k)

        assertFailsWith<CloudException.Unsupported> { s.storeThumbPack(thumbs, setOf("no-such-account")) }
        assertTrue(a != b)
    }

    @Test
    fun `two devices each keep their own index, and a reader sees both`() {
        val dir = library()
        val b = open(dir, "dev-thumbtest000003").fleet.accounts[0].id
        val one = open(dir, "dev-thumbtest000003")
        one.storeThumbPack(listOf("x1" to jpeg(700, 1)), setOf(b))
        one.save()
        val two = open(dir, "dev-thumbtest000004")
        two.storeThumbPack(listOf("x2" to jpeg(900, 2)), setOf(b))
        two.save()
        // the first device adds a second pack to its own index, keeping the first
        one.pull()
        one.storeThumbPack(listOf("x3" to jpeg(600, 3)), setOf(b))
        one.save()

        val reader = open(dir, "dev-thumbtest000005")
        assertContentEquals(jpeg(700, 1), readThumb(reader, "x1"))
        assertContentEquals(jpeg(900, 2), readThumb(reader, "x2"))
        assertContentEquals(jpeg(600, 3), readThumb(reader, "x3"))
        assertEquals(2, reader.manifest.entries().count { it.id.startsWith(ThumbPacks.INDEX_PREFIX) && !it.trashed })
    }

    @Test
    fun `a reader takes many thumbnails at once, pack by pack, from every device's index`() {
        val dir = library()
        val b = open(dir, "dev-thumbtest000007").fleet.accounts[0].id
        val one = open(dir, "dev-thumbtest000007")
        val first = (0 until 40).map { "a$it" to jpeg(3000 + it, it) }
        one.storeThumbPack(first, setOf(b))
        one.save()
        val two = open(dir, "dev-thumbtest000008")
        val second = (0 until 3).map { "b$it" to jpeg(500 + it, 100 + it) }
        two.storeThumbPack(second, setOf(b))
        two.save()

        val s = open(dir, "dev-thumbtest000009")
        val reader = ThumbPacks.Reader(s)
        assertTrue(reader.refresh())
        assertEquals(43, reader.spots.size)
        // nothing changed: the indexes aren't read again
        assertTrue(!reader.refresh())
        val groups = reader.byPack(listOf("a0", "a39", "b1", "not-packed"))
        assertEquals(2, groups.size)
        assertEquals(setOf("a0", "a39", "b1"), groups.values.flatten().toSet())
        // a whole pack's worth read at once, and a few read with ranged reads: the same bytes
        for ((pack, keys) in reader.byPack(first.map { it.first } + "b1")) {
            val got = reader.read(pack, keys)
            assertEquals(keys.toSet(), got.keys)
            for (k in keys) assertContentEquals((first + second).toMap().getValue(k), got.getValue(k), k)
        }
        val few = reader.byPack(listOf("a5")).entries.single()
        assertContentEquals(first.toMap().getValue("a5"), reader.read(few.key, few.value).getValue("a5"))
        // a key of another pack isn't taken from this one
        assertTrue(reader.read(few.key, listOf("b0")).isEmpty())
    }

    @Test
    fun `the lists of packs are kept on the phone, so a restart needs no download to use them`() {
        val dir = library()
        val b = open(dir, "dev-thumbtest000020").fleet.accounts[0].id
        val one = open(dir, "dev-thumbtest000020")
        one.storeThumbPack((0 until 5).map { "k$it" to jpeg(500 + it, it) }, setOf(b))
        one.save()
        val kept = File(temp, "kept")
        val s = open(dir, "dev-thumbtest000021")
        assertTrue(!ThumbPacks.Reader(s, keptIn = kept).load(), "nothing kept yet, and nothing downloaded for it")
        ThumbPacks.Reader(s, keptIn = kept).refresh()
        assertTrue(kept.listFiles()!!.single().readBytes().toString(Charsets.ISO_8859_1).let { "thumbs.p." !in it }, "kept encrypted")
        val after = ThumbPacks.Reader(s, keptIn = kept)
        assertTrue(after.load())
        assertEquals((0 until 5).map { "k$it" }.toSet(), after.spots.keys)
        // a changed index takes the old copy's place
        one.storeThumbPack(listOf("k9" to jpeg(700, 9)), setOf(b))
        one.save()
        s.pull()
        assertTrue(after.refresh())
        assertEquals(6, after.spots.size)
        assertEquals(1, kept.listFiles()!!.size)
        // a damaged copy is read from the account again
        kept.listFiles()!!.single().writeBytes(ByteArray(40))
        val again = ThumbPacks.Reader(s, keptIn = kept)
        assertTrue(!again.load())
        assertTrue(again.refresh())
        assertEquals(6, again.spots.size)
    }

    @Test
    fun `one thumbnail brings the ones stored beside it, for the same download`() {
        val dir = library()
        val b = open(dir, "dev-thumbtest000022").fleet.accounts[0].id
        val one = open(dir, "dev-thumbtest000022")
        // 30 pictures of 400 KB: 12 MB, so three encrypted segments of 4 MiB
        val thumbs = (0 until 30).map { "k$it" to jpeg(400_000, it) }
        assertEquals(30, one.storeThumbPack(thumbs, setOf(b)).size)
        one.storeThumbPack(listOf("other" to jpeg(900, 3)), setOf(b))
        one.save()
        val r = ThumbPacks.Reader(open(dir, "dev-thumbtest000023")).also { it.refresh() }
        val start = r.around("k2")
        assertEquals("k2", start.keys.first())
        assertEquals((0 until 10).map { "k$it" }.toSet(), start.keys, "all that lie whole in the first segment")
        // one on the border of two segments, and one in the last
        val border = r.around("k10")
        assertTrue(border.keys.containsAll((0 until 20).map { "k$it" }), "both segments it is in")
        val end = r.around("k29")
        assertTrue("k28" in end && "k15" !in end && "other" !in end)
        for (got in listOf(start, border, end)) for ((k, v) in got) assertContentEquals(thumbs.toMap().getValue(k), v, k)
        assertTrue(r.around("not packed").isEmpty())
    }

    @Test
    fun `grid pictures are packed for files only encrypted or only on an account with an allowance`() {
        val big = 30L shl 20
        val drive = "drive" to "blobkey"
        val open = "open" to "blobkey"
        fun worth(vararg copies: Pair<String, String>, size: Long = big) = ThumbPacks.worthPacking(mapOf(*copies), size, setOf("open"))
        assertTrue(worth(drive), "encrypted: 4 MB for its picture")
        assertTrue(worth(drive, open))
        assertTrue(worth("open" to PlainKey.UNCHECKED + "Photos/a.NEF"), "read in place on the account with the allowance")
        assertTrue(worth(drive, "open" to PlainKey.PREFIX + "Photos/a.NEF"), "its plain copy costs allowance")
        assertTrue(!worth("drive" to PlainKey.PREFIX + "Photos/a.NEF", open), "a plain copy gives its picture for little")
        assertTrue(!worth(drive, size = 200_000), "a small file is read whole anyway")
        assertTrue(worth(open, size = 200_000))
        assertTrue(!worth())
    }

    @Test
    fun `accounts with a download allowance are known, from a rule or from OpenDrive's address`() {
        assertEquals(DownloadMeter.OPENDRIVE_DAILY, DownloadMeter.knownAllowance("https://webdav.opendrive.com/Photos"))
        assertEquals(null, DownloadMeter.knownAllowance("https://cloud.example.org/remote.php/dav"))
        assertEquals(null, DownloadMeter.knownAllowance("https://notopendrive.com/"))
        val dir = library()
        val s = open(dir, "dev-thumbtest000010")
        val (a, b) = s.fleet.accounts.map { it.id }.let { it[0] to it[1] }
        assertTrue(!s.fleet.rationed(a))
        s.setPlacementRules(s.placementRules().withRule(a, AccountRule(dailyDownload = 1L shl 30)))
        assertTrue(s.fleet.rationed(a))
        assertTrue(!s.fleet.rationed(b))
        val e = s.manifest.entries().first { !it.trashed && it.content != null && it.replicas.isNotEmpty() && !ThumbPacks.isThumbs(it.id) }
        assertEquals(e.replicas.keys.any { it != a }, s.fleet.freeToRead(e))
    }

    @Test
    fun `small pictures have their own packs and index, written once for a run of packs`() {
        val dir = library()
        val s = open(dir, "dev-thumbtest000011")
        val (b, a) = s.fleet.accounts.map { it.id }.let { it[0] to it[1] }
        // the account with a download allowance never gets packs, even taking new files
        s.setAccountSettings(a, s.accountSettings().getValue(a).copy(acceptsUploads = true))
        s.setPlacementRules(s.placementRules().withRule(a, AccountRule(dailyDownload = 1L shl 30)))
        assertEquals(setOf(b), s.thumbAccounts())
        val first = (0 until 1500).map { "s$it" to jpeg(40, it) }
        val second = (1500 until 2600).map { "s$it" to jpeg(40, it) }
        val one = s.storeThumbPack(first, tier = ThumbPacks.Tier.SMALL, indexNow = false)
        assertEquals(1500, one.size, "far more small pictures fit in a pack than grid ones")
        assertTrue(one.values.all { it.pack.startsWith(ThumbPacks.SMALL_PACK_PREFIX) })
        assertEquals(null, s.manifest.get(ThumbPacks.Tier.SMALL.indexId("dev-thumbtest000011")), "index not written yet")
        s.storeThumbPack(second, tier = ThumbPacks.Tier.SMALL, indexNow = false)
        s.storeThumbIndexes()
        val index = assertNotNull(s.manifest.get(ThumbPacks.Tier.SMALL.indexId("dev-thumbtest000011")))
        assertEquals(setOf(b), index.replicas.keys)
        // a grid picture too, kept apart
        s.storeThumbPack(listOf("g1" to jpeg(900, 1)))
        s.save()

        val other = open(dir, "dev-thumbtest000012")
        val small = ThumbPacks.Reader(other, ThumbPacks.Tier.SMALL)
        small.refresh()
        assertEquals(2600, small.spots.size)
        assertTrue("g1" !in small.spots)
        val grid = ThumbPacks.Reader(other)
        grid.refresh()
        assertEquals(setOf("g1"), grid.spots.keys, "a reader of grid pictures sees no small ones")
        for ((pack, keys) in small.byPack(listOf("s0", "s1499", "s2599"))) {
            for ((k, v) in small.read(pack, keys)) assertContentEquals((first + second).toMap().getValue(k), v, k)
        }
        // the device's own small index keeps its packs when it adds more later
        val again = open(dir, "dev-thumbtest000011")
        again.storeThumbPack(listOf("s9999" to jpeg(40, 9)), tier = ThumbPacks.Tier.SMALL)
        again.save()
        val r = ThumbPacks.Reader(open(dir, "dev-thumbtest000013"), ThumbPacks.Tier.SMALL)
        r.refresh()
        assertEquals(2601, r.spots.size)
    }

    @Test
    fun `packs stay where they were put, are never backed up, and show nowhere`() {
        val dir = library()
        val s = open(dir, "dev-thumbtest000006")
        val (b, a) = s.fleet.accounts.map { it.id }.let { it[0] to it[1] }
        s.setAccountSettings(a, s.accountSettings().getValue(a).copy(acceptsUploads = true))
        val spots = s.storeThumbPack((0 until 30).map { "c$it" to jpeg(20_000, it) }, setOf(b))
        val pack = spots.values.first().pack
        // b holds far more than its share: the pack still stays on it
        s.setPlacementRules(s.placementRules().copy(mode = SplitMode.SHARE).withRule(a, AccountRule(share = 0.9)).withRule(b, AccountRule(share = 0.1)))
        assertTrue(s.fleet.planMoves(Long.MAX_VALUE).none { ThumbPacks.isThumbs(it.id) })
        s.rebalance(Long.MAX_VALUE)
        assertEquals(setOf(b), s.manifest.get(pack)!!.replicas.keys)
        // with a as a backup account, nothing of it is copied there
        s.setPlacementRules(s.placementRules().withRule(a, AccountRule(role = AccountRole.BACKUP)))
        s.backUp(Long.MAX_VALUE)
        assertEquals(setOf(b), s.manifest.get(pack)!!.replicas.keys)
        // not a photo, not a file in My files
        val library = MediaLibrary.build(s.manifest, DriveMeta())
        assertTrue(library.items.none { ThumbPacks.isThumbs(it.id) })
    }
}
