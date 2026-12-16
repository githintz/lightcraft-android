package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A library the size of a real photo archive (85,000 files in about 1,500 day folders, as plain
 * copies): its manifest must stay well under the snapshot limit and load and list in reasonable time.
 */
class LargeLibraryTest {
    @Test
    fun `an 85,000 file library saves, loads and lists in reasonable time`() {
        val m = Manifest()
        val dev = "dev-largelibrary0001"
        var n = 0
        m.record(dev, OpKind.Create(Entry.folder("drive.top", "Photos", null)))
        for (year in 2008..2025) {
            val y = "drive.y$year"
            m.record(dev, OpKind.Create(Entry.folder(y, "$year", "drive.top")))
            for (d in 0 until 85) {
                val day = "drive.d$year-$d"
                m.record(dev, OpKind.Create(Entry.folder(day, "%04d-%02d-%02d Trip".format(year, d / 28 + 1, d % 28 + 1), y)))
                for (f in 0 until 56) {
                    val name = "DSC_%04d.NEF".format(f)
                    val c = ContentId.of("$year/$d/$f".toByteArray())
                    val id = "drive.f$year-$d-$f"
                    m.record(dev, OpKind.Create(Entry.file(id, name, day, c, 25_000_000L + f, Availability.STANDARD)))
                    m.record(dev, OpKind.AddReplica(id, "acct-opendrive", PlainKey.of(RemoteRef("/Photos/$year/$day/$name"))))
                    n++
                }
            }
        }
        assertTrue(n >= 85_000, "$n files")

        fun used(): Long { System.gc(); System.gc(); val r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) / 1_000_000 }
        println("large library: manifest in memory ${used()} MB")
        val t0 = System.nanoTime()
        val snap = m.toSnapshot()
        val t1 = System.nanoTime()
        println("large library: with snapshot ${used()} MB")
        val back = Manifest.fromSnapshot(snap)
        val t2 = System.nanoTime()
        println("large library: both copies ${used()} MB")
        back.children("drive.d2020-39") // the first listing builds the folder index
        val t2b = System.nanoTime()
        val day = back.children("drive.d2020-40")
        val t3 = System.nanoTime()
        val all = back.entries().count()
        val t4 = System.nanoTime()
        println("large library: $n files, snapshot ${snap.size / 1_000_000} MB, save ${(t1 - t0) / 1_000_000} ms, load ${(t2 - t1) / 1_000_000} ms, first folder ${(t2b - t2) / 1_000_000} ms, next ${(t3 - t2b) / 1_000_000} ms, all entries ${(t4 - t3) / 1_000_000} ms")

        assertEquals(56, day.size)
        assertEquals(m.entries().count(), all)
        assertTrue(snap.size < Manifest.MAX_SNAPSHOT / 4, "snapshot ${snap.size} bytes")
        // generous bounds for a slow CI machine; a phone is a few times slower than this one
        assertTrue((t2 - t1) / 1_000_000 < 20_000, "load took ${(t2 - t1) / 1_000_000} ms")
        assertTrue((t2b - t2) / 1_000_000 < 10_000, "the first listing took ${(t2b - t2) / 1_000_000} ms")
        assertTrue((t3 - t2b) / 1_000_000 < 500, "listing a folder took ${(t3 - t2b) / 1_000_000} ms")

        // in parts (library level 2): the whole library once, then a change sends one part
        val key = Key(ByteArray(32) { 7 })
        val store = MemoryPartStore()
        val parts = ManifestParts(key, store)
        val p0 = System.nanoTime()
        val list = parts.parts(m)
        val p1 = System.nanoTime()
        val stored = list.sumOf { store.get(it.id)!!.size.toLong() }
        m.record(dev, OpKind.Rename("drive.f2021-3-4", "Renamed.NEF"))
        val p2 = System.nanoTime()
        val again = parts.parts(m)
        val p3 = System.nanoTime()
        val changed = again.map { it.id }.toSet() - list.map { it.id }.toSet()
        val reader = ManifestParts(key, MemoryPartStore())
        val into = Manifest()
        val p4 = System.nanoTime()
        for (p in again) reader.mergeInto(into, p.id, store.get(p.id)!!, m.clock)
        val p5 = System.nanoTime()
        val biggest = again.maxOf { store.get(it.id)!!.size }
        println("large library in parts: ${list.size} parts, ${stored / 1_000_000} MB stored (largest ${biggest / 1000} kB), first save ${(p1 - p0) / 1_000_000} ms, a change ${(p3 - p2) / 1_000_000} ms (${changed.size} part), load ${(p5 - p4) / 1_000_000} ms")
        assertEquals(1, changed.size)
        assertEquals(m.entries().count(), into.entries().count())
        assertTrue(stored < snap.size / 4, "compressed: $stored bytes")
        assertTrue((p3 - p2) / 1_000_000 < 2_000, "a change took ${(p3 - p2) / 1_000_000} ms")
    }
}
