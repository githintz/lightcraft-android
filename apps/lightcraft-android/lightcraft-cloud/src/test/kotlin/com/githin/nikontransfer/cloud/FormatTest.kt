package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A fixed sequence of "random" bytes. */
class TestRandom(private var state: Long = 1) : Random {
    override fun fill(buf: ByteArray) {
        for (i in buf.indices) {
            state = state * 6364136223846793005L + 1442695040888963407L
            buf[i] = (state ushr 56).toByte()
        }
    }
}

class FormatTest {
    private val key = Key(ByteArray(32) { 7 })

    @Test
    fun `blobs round trip at every size around segment edges`() {
        val seg = BlobCrypto.MIN_SEGMENT
        for (n in listOf(0, 1, seg - 1, seg, seg + 1, 2 * seg, 3 * seg + 5)) {
            val plain = ByteArray(n) { (it * 31).toByte() }
            val c = BlobCrypto.encrypt(key, plain, TestRandom(n.toLong()), seg)
            assertEquals(BlobCrypto.encryptedLen(n.toLong(), seg), c.size.toLong(), "size of $n")
            assertContentEquals(plain, BlobCrypto.decrypt(key, c, n.toLong()))
        }
    }

    @Test
    fun `the encrypted form reads the same at any position`() {
        val plain = ByteArray(50_000) { (it % 253).toByte() }
        val whole = EncryptingSource(key, ByteArraySource(plain), TestRandom(5), BlobCrypto.MIN_SEGMENT).readAll()
        val src = EncryptingSource(key, ByteArraySource(plain), TestRandom(5), BlobCrypto.MIN_SEGMENT)
        val parts = java.io.ByteArrayOutputStream()
        var pos = 0L
        // odd piece sizes, backwards jumps (a resumed upload sends a part again)
        for (len in listOf(3, 77, 4096, 10, 9000, 1)) {
            val buf = ByteArray(len)
            src.read(pos, buf, 0, len)
            parts.write(buf)
            pos += len
        }
        val again = ByteArray(100).also { src.read(10, it, 0, 100) }
        assertContentEquals(whole.copyOfRange(10, 110), again)
        val rest = ByteArray((src.size - pos).toInt()).also { src.read(pos, it, 0, it.size) }
        parts.write(rest)
        assertContentEquals(whole, parts.toByteArray())
    }

    @Test
    fun `damage, a wrong key and cutting off are refused`() {
        val plain = ByteArray(20_000) { it.toByte() }
        val c = BlobCrypto.encrypt(key, plain, TestRandom(), BlobCrypto.MIN_SEGMENT)
        assertThrows<CloudException.Corrupt> { BlobCrypto.decrypt(Key(ByteArray(32) { 8 }), c, 1 shl 20) }
        val flipped = c.copyOf().also { it[200] = (it[200].toInt() xor 1).toByte() }
        assertThrows<CloudException.Corrupt> { BlobCrypto.decrypt(key, flipped, 1 shl 20) }
        // dropping the last segment: the one before isn't marked last
        val cut = c.copyOf(BlobCrypto.HEADER_LEN + 4 * (BlobCrypto.MIN_SEGMENT + 16))
        assertThrows<CloudException.Corrupt> { BlobCrypto.decrypt(key, cut, 1 shl 20) }
        assertThrows<CloudException.TooLarge> { BlobCrypto.decrypt(key, c, 100) }
    }

    @Test
    fun `vaults open with their passphrase only`() {
        val accounts = listOf(AccountSecret("a1", "gdrive", "Mine", kotlinx.serialization.json.buildJsonObject {
            put("client_id", kotlinx.serialization.json.JsonPrimitive("c"))
            put("refresh_token", kotlinx.serialization.json.JsonPrimitive("r"))
        }))
        val v = Vault(key, accounts)
        val sealed = v.seal("correct horse", VaultParams.TEST, TestRandom())
        assertEquals(VaultParams.TEST, Vault.params(sealed))
        val back = Vault.open(sealed, "correct horse")
        assertEquals(key, back.dataKey)
        assertEquals(accounts, back.accounts)
        assertThrows<CloudException.WrongPassphrase> { Vault.open(sealed, "wrong horse") }
        // costs outside the accepted range are refused before deriving anything
        val greedy = sealed.copyOf().also { java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(8, 4 * 1024 * 1024) }
        assertThrows<CloudException.Unsupported> { Vault.open(greedy, "correct horse") }
    }

    @Test
    fun `object names follow LightCraft's rules`() {
        val id = ContentId.of("hello".toByteArray())
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", id.hex)
        val blob = ObjectName.blob(id)
        assertEquals("blobs/2c/${id.hex}.bin", blob.value)
        assertEquals(id, blob.blobId())
        assertNull(ObjectName.parse("blobs/2d/${id.hex}.bin").blobId())
        assertEquals(17L, ObjectName.snapshotClock(ObjectName.snapshot(17)))
        for (bad in listOf("", "a/../b", ".hidden", "Upper", "a//b", "a/b/c/d/e", "space here")) {
            assertNull(ObjectName.parseOrNull(bad), bad)
        }
    }

    @Test
    fun `ops in any order, merged in any order, give the same manifest`() {
        val c1 = ContentId.of("a".toByteArray())
        val c2 = ContentId.of("b".toByteArray())
        fun op(l: Long, d: String, k: OpKind) = Op(Stamp(l, d), k)
        val ops = listOf(
            op(1, "mac", OpKind.Create(Entry.folder("f1", "Trips", null))),
            op(2, "mac", OpKind.Create(Entry.file("p1", "IMG_1.CR3", "f1", c1, 10))),
            op(3, "mac", OpKind.AddReplica("p1", "nas", "blobs/aa/x.bin")),
            op(3, "pc", OpKind.Rename("p1", "renamed.CR3")),
            op(4, "mac", OpKind.Rename("p1", "mac name.CR3")),
            op(5, "pc", OpKind.SetContent("p1", c2, 20)),
            op(6, "pc", OpKind.SetAvailability("p1", Availability.ARCHIVE)),
            op(7, "mac", OpKind.SetTrashed("f1", true)),
            op(8, "pc", OpKind.SetTrashed("f1", false)),
            op(9, "mac", OpKind.RemoveReplica("p1", "nas")),
            op(10, "pc", OpKind.Create(Entry.file("p2", "gone.jpg", null, c1, 1))),
            op(11, "mac", OpKind.Delete("p2")),
        )
        val forward = Manifest().also { m -> ops.forEach(m::apply) }
        val backward = Manifest().also { m -> ops.reversed().forEach(m::apply) }
        val twice = Manifest().also { m -> (ops + ops.shuffled(kotlin.random.Random(3))).forEach(m::apply) }
        val split = Manifest().also { m -> ops.filterIndexed { i, _ -> i % 2 == 0 }.forEach(m::apply) }
        split.merge(Manifest().also { m -> ops.filterIndexed { i, _ -> i % 2 == 1 }.forEach(m::apply) })
        for (m in listOf(backward, twice, split)) {
            assertContentEquals(forward.toSnapshot(), m.toSnapshot())
        }
        val p1 = forward.get("p1")!!
        assertEquals("mac name.CR3", p1.name)
        assertEquals(c2, p1.content)
        assertEquals(20, p1.size)
        assertEquals(Availability.ARCHIVE, p1.availability)
        assertTrue(p1.replicas.isEmpty())
        assertNull(forward.get("p2"))
        assertEquals(listOf("Trips", "mac name.CR3"), forward.path("p1"))
        assertEquals(11, forward.clock)

        val back = Manifest.fromSnapshot(forward.toSnapshot())
        assertContentEquals(forward.toSnapshot(), back.toSnapshot())
    }

    @Test
    fun `folders moved into each other show at the top instead of looping`() {
        val m = Manifest()
        m.record("d", OpKind.Create(Entry.folder("a", "A", null)))
        m.record("d", OpKind.Create(Entry.folder("b", "B", "a")))
        m.record("d", OpKind.Move("a", "b"))
        assertNull(m.effectiveParent("a"))
        assertNull(m.effectiveParent("b"))
        assertEquals(listOf("A", "B"), m.children(null).map { it.name })
    }

    @Test
    fun `hostile snapshots are refused`() {
        fun snap(records: String) = """{"format":"lightcraft-cloud-manifest","version":1,"manifest":{"clock":1,"records":$records}}""".toByteArray()
        val at = """{"lamport":1,"device":"d"}"""
        fun rec(name: String, replicas: String = "{}") =
            """{"exists":{"at":$at,"value":true},"kind":{"at":$at,"value":"file"},"name":{"at":$at,"value":"$name"},"parent":{"at":$at,"value":null},"content":{"at":$at,"value":null},"availability":{"at":$at,"value":"standard"},"trashed":{"at":$at,"value":false},"replicas":$replicas}"""
        Manifest.fromSnapshot(snap("""{"ok":${rec("fine.jpg")}}"""))
        assertThrows<CloudException.Corrupt> { Manifest.fromSnapshot(snap("""{"../x":${rec("x")}}""")) }
        assertThrows<CloudException.Corrupt> { Manifest.fromSnapshot(snap("""{"ok":${rec("bad\u0001name")}}""")) }
        assertThrows<CloudException.Corrupt> { Manifest.fromSnapshot(snap("""{"ok":${rec("x", """{"a b":{"at":$at,"value":"k"}}""")}}""")) }
        assertThrows<CloudException.Unsupported> {
            Manifest.fromSnapshot("""{"format":"lightcraft-cloud-manifest","version":2,"manifest":{"clock":0,"records":{}}}""".toByteArray())
        }
    }

    @Test
    fun `placement prefers free space, respects speed and spreads copies over providers`() {
        val gb = 1L shl 30
        fun acct(id: String, provider: String = id, free: Long = 10 * gb, speed: SpeedClass = SpeedClass.STANDARD, open: Boolean = true) =
            PlacementAccount(id, provider, free, 15 * gb, speed, 1.0, 0.5, open, null)
        assertEquals(listOf("b"), Placement.choose(listOf(acct("a", free = 2 * gb), acct("b", free = 12 * gb)), PlacementRequest(gb, Availability.STANDARD)).map { it.id })
        assertEquals(listOf("fast"), Placement.choose(listOf(acct("slow", speed = SpeedClass.SLOW, free = 14 * gb), acct("fast", speed = SpeedClass.FAST, free = 3 * gb)), PlacementRequest(gb, Availability.INSTANT)).map { it.id })
        assertThrows<PlacementError.NoSpace> { Placement.choose(listOf(acct("a", free = gb / 2)), PlacementRequest(gb, Availability.STANDARD)) }
        assertThrows<PlacementError.NoAccounts> { Placement.choose(listOf(acct("a", open = false)), PlacementRequest(1, Availability.STANDARD)) }
        assertThrows<PlacementError.NotEnoughProviders> {
            Placement.choose(listOf(acct("a", "gdrive"), acct("b", "gdrive")), PlacementRequest(1, Availability.STANDARD, copies = 2))
        }
        assertEquals(setOf("a", "c"), Placement.choose(listOf(acct("a", "gdrive"), acct("b", "gdrive", free = gb), acct("c", "s3")), PlacementRequest(1, Availability.STANDARD, copies = 2)).map { it.id }.toSet())
        assertEquals(0, Placement.usableFree(null, 0, null, 0))
        assertEquals(9 * gb, Placement.usableFree(null, 0, 10 * gb, gb))
        assertEquals(gb, Placement.usableFree(15 * gb, 14 * gb, null, 0))
    }

    @Test
    fun `drive names are cleaned and kept unique like LightCraft's`() {
        assertEquals("a-b-c.jpg", DriveSync.cleanName(" a/b\\c.jpg "))
        assertNull(DriveSync.cleanName(".."))
        assertEquals("DSC_0001 (2).NEF", DriveSync.uniqueName("DSC_0001.NEF", listOf("dsc_0001.nef", "DSC_0001 (1).NEF")))
        assertEquals("notes", DriveSync.uniqueName("notes", emptyList()))
        assertEquals("notes (1)", DriveSync.uniqueName("notes", listOf("NOTES")))
    }

    @Test
    fun `drive metadata merges item by item, the later change winning`() {
        val a = DriveMeta(sortedMapOf("drive.1" to ItemMeta(1, 5, true), "drive.3" to ItemMeta(1, 1)))
        val b = DriveMeta(sortedMapOf("drive.1" to ItemMeta(1, 3, false), "drive.2" to ItemMeta(2, 2)))
        a.merge(b)
        assertTrue(a.items["drive.1"]!!.starred)
        assertEquals(setOf("drive.1", "drive.2", "drive.3"), a.items.keys)
        assertEquals(a.items, DriveMeta.fromJson(a.toJson()).items)
    }

    @Test
    fun `drive metadata adopted from this device's own newer copy keeps stars and restores`() {
        val before = DriveMeta(sortedMapOf("drive.1" to ItemMeta(added = 5, modified = 7, trashedAt = 9), "drive.2" to ItemMeta(modified = 20)))
        val after = DriveMeta(sortedMapOf("drive.1" to ItemMeta(added = 5, modified = 7, starred = true), "drive.2" to ItemMeta(modified = 10)))
        // a plain merge (LightCraft's rule, the later modified wins) keeps the older copy on a tie
        val merged = DriveMeta(before.items.toSortedMap()).also { it.merge(after) }
        kotlin.test.assertFalse(merged.items.getValue("drive.1").starred)
        val adopted = DriveMeta(before.items.toSortedMap()).also { it.adopt(after) }
        kotlin.test.assertEquals(ItemMeta(added = 5, modified = 7, starred = true), adopted.items.getValue("drive.1"))
        kotlin.test.assertEquals(20L, adopted.items.getValue("drive.2").modified, "a strictly later modified stays")
    }
}
