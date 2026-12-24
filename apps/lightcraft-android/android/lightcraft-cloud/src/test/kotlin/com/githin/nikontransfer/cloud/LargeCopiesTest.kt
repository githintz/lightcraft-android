@file:OptIn(StorageManagerApi::class)

package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Two copies of a large library on one device: folding one into the other, and listing it again, by what changed only. */
class LargeCopiesTest {
    private val folders = (0 until 40).map { "drive.f$it" }

    /** Any change to any of [ids] files and [folders] (also ones not made yet, and folders inside each other in circles). */
    private fun change(m: Manifest, r: Random, device: String, ids: Int) {
        val folder = r.nextInt(5) == 0
        val id = if (folder) folders.random(r) else "drive.${r.nextInt(ids)}"
        val parent = if (r.nextInt(6) == 0) null else folders.random(r)
        m.record(
            device,
            when (r.nextInt(if (folder) 6 else 9)) {
                0, 1 -> OpKind.Create(if (folder) Entry.folder(id, "Folder ${r.nextInt(9)}", parent) else Entry.file(id, "DSC_${r.nextInt(99)}.${if (r.nextBoolean()) "NEF" else "JPG"}", parent, ContentId.of(byteArrayOf(r.nextInt(50).toByte())), r.nextLong(9999)))
                2 -> OpKind.Move(id, parent)
                3 -> OpKind.Rename(id, "Name ${r.nextInt(9)}.JPG")
                4 -> OpKind.SetTrashed(id, r.nextInt(3) == 0)
                5 -> if (r.nextInt(4) == 0) OpKind.Delete(id) else OpKind.Move(id, parent)
                6 -> OpKind.RemoveReplica(id, "acct-${r.nextInt(3)}")
                7 -> OpKind.SetContent(id, ContentId.of(byteArrayOf(r.nextInt(50).toByte())), 7)
                else -> OpKind.AddReplica(id, "acct-${r.nextInt(3)}", "k${r.nextInt(5)}")
            },
        )
    }

    private fun Manifest.text() = toSnapshot().decodeToString()

    /** Everything of [all] in a manifest that has seen none of them. */
    private fun whole(all: List<Manifest>) = Manifest().also { m -> all.forEach { m.merge(Manifest.fromSnapshot(it.toSnapshot())) } }

    @Test
    fun `copies folded into each other over and over end as if each were read whole`() {
        for (seed in 1..25) {
            val r = Random(seed)
            val all = List(3) { Manifest() }
            repeat(60) {
                val m = r.nextInt(3)
                repeat(r.nextInt(1, 12)) { change(all[m], r, "dev-$m", 120) }
                if (r.nextInt(3) == 0) all[r.nextInt(3)].merge(all[r.nextInt(3)])
            }
            val want = whole(all)
            all.forEach { a -> all.forEach { a.merge(it) } }
            all.forEach { a -> all.forEach { a.merge(it) } }
            for (m in all) assertEquals(want.text(), m.text(), "seed $seed")
            // nothing new: nothing counts as changed
            val at = all[0].changeCount
            all[0].merge(all[1])
            assertEquals(at, all[0].changeCount)
        }
    }

    @Test
    fun `a library larger than one step is folded in whole, and while the other copy changes`() {
        val r = Random(7)
        val a = Manifest()
        repeat(12_000) { change(a, r, "dev-a", 7_000) }
        val b = Manifest().also { it.merge(a) }
        assertEquals(a.text(), b.text())
        val t = Thread { val q = Random(8); repeat(20_000) { change(a, q, "dev-a", 7_000) } }.apply { start() }
        while (t.isAlive) b.merge(a)
        t.join()
        b.merge(a)
        assertEquals(a.text(), b.text())
    }

    @Test
    fun `two copies share what is the same in both`() {
        val a = Manifest()
        a.record("dev-a", OpKind.Create(Entry.file("drive.1", "DSC_1.NEF", null, ContentId.of(byteArrayOf(1)), 5)))
        val b = Manifest.fromSnapshot(a.toSnapshot())
        assertNotSame(a.get("drive.1")!!.name, b.get("drive.1")!!.name)
        b.merge(a)
        assertSame(a.get("drive.1")!!.name, b.get("drive.1")!!.name)
        assertSame(a.get("drive.1")!!.content!!.hex, b.get("drive.1")!!.content!!.hex)
    }

    /** Where an entry shows, as it was worked out before (walking up with a note of every folder seen). */
    private fun parentByWalking(all: Map<String, Entry>, id: String): String? {
        fun folder(i: String) = all[i]?.takeIf { it.kind == EntryKind.FOLDER }
        val first = all.getValue(id).parent ?: return null
        folder(first) ?: return null
        val seen = HashSet<String>()
        var cur = first
        repeat(Manifest.MAX_DEPTH) {
            if (cur == id) return null
            if (!seen.add(cur)) return first
            cur = folder(cur)?.parent ?: return first
        }
        return first
    }

    @Test
    fun `listed again after changes, a library is as if listed from nothing, with what didn't change kept`() {
        for (seed in 1..40) {
            val r = Random(seed)
            val m = Manifest()
            val meta = DriveMeta()
            val taken = HashMap<String, Long>()
            var entries = emptyMap<String, Entry>()
            var at = -1L
            var library = MediaLibrary.EMPTY
            repeat(25) {
                repeat(r.nextInt(0, 9)) { change(m, r, "dev-a", 150) }
                if (r.nextInt(3) == 0) meta.items["drive.${r.nextInt(150)}"] = ItemMeta(r.nextLong(3), r.nextLong(3), r.nextBoolean())
                if (r.nextInt(3) == 0) taken[ContentId.of(byteArrayOf(r.nextInt(50).toByte())).hex] = r.nextLong(5)
                val upTo = m.changeCount
                entries = m.entriesById(entries, at)
                at = upTo
                assertEquals(m.entries().toList(), entries.values.toList())
                for (id in entries.keys) assertEquals(parentByWalking(entries, id), m.effectiveParent(id))
                val before = library
                library = MediaLibrary.build(m, meta, taken::get, byId = entries, before = before)
                val fresh = MediaLibrary.build(m, meta, taken::get)
                assertEquals(fresh.items, library.items, "seed $seed")
                assertEquals(fresh.albums, library.albums)
                for (i in library.items) before.item(i.id)?.takeIf { it == i }?.let { assertSame(it, i) }
                assertEquals(m.entries().filter { it.id.startsWith("drive.f1") }.toList(), m.entriesUnder("drive.f1"))
            }
        }
    }

    @Test
    fun `the drive's details are written as before, and read whatever wrote them`() {
        val meta = DriveMeta().apply {
            items["drive.b"] = ItemMeta(1, 2, true, 3)
            items["drive.a"] = ItemMeta(0, -5, false, null)
            items["odd \"id\"\n é"] = ItemMeta(9, 9, false, null)
        }
        val text = meta.toJson().decodeToString()
        assertTrue(text.startsWith("""{"items":{"drive.a":{"added":0,"modified":-5,"starred":false,"trashedAt":null},"drive.b":{"added":1,"modified":2,"starred":true,"trashedAt":3},"""), text)
        assertEquals(meta.items.toMap(), DriveMeta.fromJson(meta.toJson()).items.toMap())
        assertContentEquals("""{"items":{}}""".toByteArray(), DriveMeta().toJson())
        for (other in listOf(
            """{}""", """{"items":{}}""", """{"v":2,"more":{"a":[1,{}]},"items":{"x":{"modified":4,"new":{"y":1},"added":3}}}""",
            """{"items":{"x":{"added":1.5,"modified":2,"starred":"yes"},"y":7,"z":{"trashedAt":12}}}""", """ { "items" : { "x" : { "added" : 1 } } } """,
            """{"items":{"x":{"added":null,"starred":true}}}""",
        )) assertEquals(DriveMeta.fromTree(other.toByteArray()).items.toMap(), DriveMeta.fromJson(other.toByteArray()).items.toMap(), other)
        assertEquals(ItemMeta(3, 4), DriveMeta.fromJson("""{"items":{"x":{"modified":4,"new":{"y":1},"added":3}}}""".toByteArray()).items["x"])
        for (bad in listOf("", "[1]", """{"items":{"x":""", "text")) assertTrue(runCatching { DriveMeta.fromJson(bad.toByteArray()) }.isFailure, bad)
    }

    @Test
    fun `a linked app makes no difference to an open library, an account does`() {
        val v = Vault(Key(ByteArray(32) { 1 }), listOf(AccountSecret("a", "folder", "A", kotlinx.serialization.json.JsonObject(emptyMap()))))
        val linked = v.withLink(LinkSecret("l1", "Phone", Key(ByteArray(32) { 2 }), 5))
        assertNotEquals(v.links, linked.links)
        assertTrue(linked.opensAs(v))
        assertTrue(linked.withoutLink("l1").opensAs(v))
        assertFalse(v.withAccount(v.accounts[0].copy(id = "b")).opensAs(v))
        assertFalse(v.withAccount(v.accounts[0].copy(label = "New")).opensAs(v))
        assertFalse(v.requiring(Requires(2, 2)).opensAs(v))
        assertFalse(Vault(Key(ByteArray(32) { 9 }), v.accounts).opensAs(v))
    }
}
