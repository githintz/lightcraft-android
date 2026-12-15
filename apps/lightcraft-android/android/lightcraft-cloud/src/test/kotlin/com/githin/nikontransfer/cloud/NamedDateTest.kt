package com.githin.nikontransfer.cloud

import org.junit.jupiter.api.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NamedDateTest {
    private fun ms(y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0, s: Int = 0) =
        LocalDateTime.of(y, m, d, h, min, s).toInstant(ZoneOffset.UTC).toEpochMilli()

    @Test
    fun `a day folder gives its day, with or without a label`() {
        assertEquals(ms(2025, 6, 12), NamedDate.ofFolders(listOf("Photos", "2025", "2025-06-12")))
        assertEquals(ms(2025, 6, 12), NamedDate.ofFolders(listOf("Photos", "2025", "2025-06-12 Venice")))
        assertEquals(ms(2025, 6, 12), NamedDate.ofFolders(listOf("Photos", "2025", "2025-06-12 Venice", "Edited")))
    }

    @Test
    fun `folders without a day give nothing`() {
        assertNull(NamedDate.ofFolders(listOf("Photos", "2025", "Undated")))
        assertNull(NamedDate.ofFolders(listOf("Photos", "2025-13-40")))
        assertNull(NamedDate.ofFolders(listOf("Photos", "2025-06-12x")))
        assertNull(NamedDate.ofFolders(emptyList()))
    }

    @Test
    fun `phone and camera names with the date in them`() {
        assertEquals(ms(2025, 6, 12, 10, 15, 0), NamedDate.ofName("IMG_20250612_101500.jpg"))
        assertEquals(ms(2025, 6, 12, 10, 15, 30), NamedDate.ofName("PXL_20250612_101530123.jpg"))
        assertEquals(ms(2025, 6, 12), NamedDate.ofName("Screenshot 20250612.png"))
        assertEquals(ms(2025, 6, 12, 23, 59, 59), NamedDate.ofName("VID-20250612-235959.mp4"))
    }

    @Test
    fun `camera counters and impossible dates aren't dates`() {
        assertNull(NamedDate.ofName("DSC_0001.NEF"))
        assertNull(NamedDate.ofName("P1234567.JPG"))
        assertNull(NamedDate.ofName("IMG_20251340_101500.jpg"))
        assertEquals(ms(2025, 6, 12), NamedDate.ofName("IMG_20250612_996099.jpg"))
    }

    @Test
    fun `the library sorts adopted files by their folder's day until their own date is known`() {
        val m = Manifest()
        fun op(k: OpKind) = m.record("a", k)
        op(OpKind.Create(Entry.folder("drive.f1", "2024-03-01 Walk", null)))
        op(OpKind.Create(Entry.folder("drive.f2", "2025-06-12 Venice", null)))
        val c1 = ContentId.of("one".toByteArray())
        val c2 = ContentId.of("two".toByteArray())
        op(OpKind.Create(Entry.file("drive.a", "DSC_0001.NEF", "drive.f1", c1, 3, Availability.STANDARD)))
        op(OpKind.Create(Entry.file("drive.b", "DSC_0002.NEF", "drive.f2", c2, 3, Availability.STANDARD)))
        val lib = MediaLibrary.build(m, DriveMeta())
        assertEquals(listOf("drive.b", "drive.a"), lib.items.map { it.id })
        assertEquals(ms(2025, 6, 12), lib.item("drive.b")?.date)
        // once read, the file's own date counts
        val read = MediaLibrary.build(m, DriveMeta(), { c -> if (c == c1.hex) ms(2026, 1, 1) else null })
        assertEquals(listOf("drive.a", "drive.b"), read.items.map { it.id })
        assertNull(read.item("drive.a")?.named)
    }
}
