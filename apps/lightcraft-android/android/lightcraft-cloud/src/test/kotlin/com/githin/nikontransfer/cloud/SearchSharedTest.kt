package com.githin.nikontransfer.cloud

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.time.LocalDate
import java.util.zip.DeflaterOutputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchSharedTest {
    private fun pieces(names: List<String>): ByteArray {
        val raw = ByteArrayOutputStream()
        DataOutputStream(DeflaterOutputStream(raw)).use { d ->
            d.write("LCWL1\n".toByteArray())
            d.writeInt(names.size)
            for (s in names) {
                val b = s.toByteArray()
                d.writeByte(b.size)
                d.write(b)
            }
        }
        return raw.toByteArray()
    }

    @Test
    fun `word pieces join neighbours by lowest number and fall back to byte tokens`() {
        val names = listOf(
            "<pad>", "</s>", "se", "sea", "s", "e", "x", "a", "▁",
            "<0xE2>", "<0x98>", "<0x83>", "ea", "▁s",
        )
        val w = WordPieces.load(ByteArrayInputStream(pieces(names)))
        assertContentEquals(intArrayOf(3, 8, 3, 1), w.read("Sea sea"))
        assertContentEquals(intArrayOf(9, 10, 11, 1), w.read("☃"))
        assertContentEquals(intArrayOf(1), w.read(""))
        val long = w.input("a".repeat(100))
        assertEquals(64, long.size)
        assertEquals(7L, long[62])
        assertEquals(1L, long[63])
        assertEquals(0L, w.input("a")[2])
    }

    @Test
    fun `a picture is stretched to the square and rows round trip`() {
        val px = IntArray(4 * 2) { if (it % 4 < 2) 0xffff0000.toInt() else 0xff0000ff.toInt() }
        val p = Vectors.picture(px, 4, 2)
        val n = Vectors.EDGE * Vectors.EDGE
        assertEquals(3 * n, p.size)
        assertTrue(abs(1f - p[0]) < 0.01f)
        assertTrue(abs(-1f - p[Vectors.EDGE - 1]) < 0.01f)
        assertTrue(abs(-1f - p[n]) < 0.01f)
        assertTrue(abs(1f - p[2 * n + Vectors.EDGE - 1]) < 0.01f)

        val v = Vectors.unit(FloatArray(Vectors.SIZE) { (it % 17 - 8).toFloat() })
        val back = Vectors.ofRow(Vectors.row(v))
        for (i in v.indices) assertTrue(abs(v[i] - back[i]) < 0.01f)
    }

    private val today = LocalDate.of(2026, 12, 26)
    private val trips = listOf("t1" to "Venice", "t2" to "Winter in the Alps", "t3" to "Stars")
    private fun ask(s: String, vararg off: String) = SearchAsk.read(s, trips, today, off.toSet())

    @Test
    fun `times are taken out of the words`() {
        ask("snow december 2025").let {
            assertEquals("snow", it.words)
            assertEquals(LocalDate.of(2025, 12, 1), it.from)
            assertEquals(LocalDate.of(2025, 12, 31), it.until)
            assertEquals("December 2025", it.time)
        }
        assertEquals(LocalDate.of(2025, 6, 14), ask("boats on 14 june 2025").from)
        assertEquals("boats", ask("boats on 14 june 2025").words)
        assertEquals(LocalDate.of(2025, 6, 14), ask("June 14th, 2025 boats").until)
        assertEquals("2024", ask("houses in 2024").time)
        assertEquals("houses", ask("houses in 2024").words)
        assertEquals(LocalDate.of(2026, 6, 30), ask("beach june").until)
        assertEquals(LocalDate.of(2025, 12, 31), SearchAsk.read("fog december", emptyList(), LocalDate.of(2026, 3, 1)).until)
        assertEquals(today.minusDays(1), ask("yesterday").from)
        assertEquals("", ask("yesterday").words)
        assertEquals(LocalDate.of(2025, 2, 28), ask("2025-02").until)
        for (s in listOf("people who may dance", "soldiers march", "1000 boats", "may", "sunset over the sea", "31 people")) {
            assertNull(ask(s).time, s)
        }
        assertEquals("May 2025", ask("flowers may 2025").time)
        ask("snow december 2025", "December 2025").let {
            assertNull(it.time)
            assertEquals("snow", it.words)
        }
    }

    @Test
    fun `a trip is taken out of the words except when it is all there is`() {
        ask("boats in venice").let {
            assertEquals("t1", it.trip)
            assertEquals("boats", it.words)
        }
        ask("Winter in the Alps lake 2025").let {
            assertEquals("t2", it.trip)
            assertEquals("lake", it.words)
            assertEquals("2025", it.time)
        }
        assertNull(ask("venice").trip)
        assertEquals("venice", ask("venice").words)
        assertNull(ask("stars").trip)
        assertNull(ask("boats in venice", "Venice").trip)
        assertEquals("boats", ask("boats in venice", "Venice").words)
    }

    @Test
    fun `file names are recognized as names and not visual words`() {
        for (s in listOf("DSC_1234", "dsc1234.nef", "IMG_20250614", "DJI_0042", "_DSC0099", "photo.jpg")) {
            assertTrue(SearchAsk.isFileName(s), s)
        }
        for (s in listOf("sunset", "sunset over the sea", "z8", "boats")) {
            assertFalse(SearchAsk.isFileName(s), s)
        }
    }

    @Test
    fun `search limits separate good matches partial matches and nothing fitting`() {
        SearchLimits.words(best = 0.2f, mean = 0f, spread = 0.03f).let {
            assertTrue(abs(0.155f - it.good) < 1e-4f)
            assertTrue(abs(0.125f - it.less) < 1e-4f)
        }
        assertTrue(SearchLimits.words(best = 0.17f, mean = 0.06f, spread = 0.07f).good < 0.16f)
        assertTrue(SearchLimits.words(best = 0.07f, mean = 0f, spread = 0.02f).good > 0.07f)
    }
}
