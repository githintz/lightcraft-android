package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What a model saw in the photos, kept in the library (`docs/STORAGE.md` → What is in the photos). */
@OptIn(StorageManagerApi::class)
class SeenPhotosTest {
    @TempDir
    lateinit var temp: File

    private val model = "test-1"

    private fun library(): File = File(temp, "library").also { dest ->
        File(javaClass.getResource("/lightcraft-library")!!.toURI()).copyRecursively(dest)
    }

    private fun open(dir: File, device: String): DriveSync = DriveSync.open(
        Vault.open(File(dir, "acct-a/vault.enc").readBytes(), "correct horse battery"), device, File(temp, device),
        { s -> if (s.provider == "folder") FolderProvider(File(dir, s.id), s.label, File(dir, "plain-${s.id}")) else null },
    ).also { it.pull() }

    private fun row(n: Int) = SeenPhotos.Row("%064x".format(n), ByteArray(12) { (it * 7 + n).toByte() })
    private fun rows(r: IntRange) = r.map(::row)
    private fun seen(s: DriveSync, m: String = model) = s.seenPacks(m).flatMap { s.readSeen(m, it) }

    @Test
    fun `a pack reads back, and anything else is empty`() {
        val back = SeenPhotos.unpack(model, SeenPhotos.pack(model, rows(1..5)))
        assertEquals(rows(1..5).map { it.content }, back.map { it.content })
        assertContentEquals(row(3).data, back[2].data)
        val bytes = SeenPhotos.pack(model, rows(1..5))
        assertEquals(0, SeenPhotos.unpack("test-2", bytes).size, "another model's")
        assertEquals(0, SeenPhotos.unpack(model, bytes.copyOf(bytes.size - 1)).size, "cut short")
        assertEquals(0, SeenPhotos.unpack(model, bytes + 0).size, "too long")
        assertEquals(0, SeenPhotos.unpack(model, ByteArray(0)).size)
        assertEquals(0, SeenPhotos.unpack(model, ByteArray(100) { 0x7f }).size)
        assertFailsWith<IllegalArgumentException> { SeenPhotos.pack(model, listOf(row(1), SeenPhotos.Row(row(2).content, ByteArray(3)))) }
        assertFailsWith<IllegalArgumentException> { SeenPhotos.pack(model, listOf(SeenPhotos.Row("abc", ByteArray(3)))) }
        assertFailsWith<IllegalArgumentException> { SeenPhotos.pack("Not a name", rows(1..1)) }
    }

    @Test
    fun `another device reads what one device saw, and models don't mix`() {
        val dir = library()
        val one = open(dir, "dev-seentest0000001")
        val a = one.fleet.accounts[0].id
        one.storeSeen(model, rows(1..10), setOf(a))
        one.storeSeen("other-1", rows(1..2), setOf(a))
        one.storeSeen(model, rows(8..15), setOf(a))
        assertEquals(1, one.seenPacks(model).size, "one open pack, written again")
        assertEquals(setOf(a), one.seenPacks(model).single().replicas.keys)
        one.save()

        val two = open(dir, "dev-seentest0000002")
        assertEquals(rows(1..15).map { it.content }.toSet(), seen(two).map { it.content }.toSet())
        assertEquals(15, seen(two).size)
        assertEquals(2, seen(two, "other-1").size)
        two.storeSeen(model, rows(16..17), setOf(a))
        two.save()
        one.pull()
        assertEquals(17, seen(one).size)
        assertFailsWith<CloudException.Unsupported> { one.storeSeen(model, rows(20..21), setOf("no-such-account")) }
    }

    @Test
    fun `full packs are closed, and what is in them isn't stored again and again`() {
        val dir = library()
        val s = open(dir, "dev-seentest0000003")
        val a = setOf(s.fleet.accounts[0].id)
        s.storeSeen(model, rows(1..2000), a)
        s.storeSeen(model, rows(2001..2100), a)
        assertEquals(2, s.seenPacks(model).size)
        s.storeSeen(model, rows(2101..2200), a)
        assertEquals(2200, seen(s).map { it.content }.toSet().size)
        assertTrue(seen(s).size <= 2201, "stored twice: ${seen(s).size}")
        s.storeSeen(model, rows(3000..13000), a)
        assertEquals(2200 + 10001, seen(s).map { it.content }.toSet().size)
        s.save()
        assertEquals(2200 + 10001, seen(open(dir, "dev-seentest0000004")).map { it.content }.toSet().size)
    }

    @Test
    fun `the packs are left where they are and are no photos`() {
        val dir = library()
        val s = open(dir, "dev-seentest0000005")
        val a = s.fleet.accounts[0].id
        val before = MediaLibrary.build(s.manifest, s.meta).items.size
        s.storeSeen(model, rows(1..3), setOf(a))
        val e = s.seenPacks(model).single()
        assertTrue(s.fleet.keptWhereItIs(e, a))
        assertEquals(before, MediaLibrary.build(s.manifest, s.meta).items.size)
    }
}
