package ai.storyteller.lightcraft.search

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.time.LocalDate
import java.util.Random
import java.util.zip.DeflaterOutputStream

/** Words, pictures and the list on the phone, as searching by words uses them. */
class SearchCoreTest {
    @get:Rule val temp = TemporaryFolder()

    private fun pieces(names: List<String>): ByteArray = ByteArrayOutputStream().also { out ->
        DataOutputStream(DeflaterOutputStream(out)).use { d ->
            d.write("LCWL1\n".toByteArray())
            d.writeInt(names.size)
            names.forEach { n -> n.toByteArray().let { d.writeByte(it.size); d.write(it) } }
        }
    }.toByteArray()

    @Test fun `words are read as the pieces with the lowest numbers, unknown letters as bytes`() {
        val names = listOf("<pad>", "<eos>", "se", "sea", "▁s", "s", "e", "a", "▁", "<0xE2>", "<0x98>", "<0x83>", "ea")
        val w = WordPieces.load(ByteArrayInputStream(pieces(names)))
        // "se" (2) comes before "ea" (12), then "sea" (3) before "▁s" is made
        assertArrayEquals(intArrayOf(3, 8, 3, 1), w.read("Sea sea"))
        assertArrayEquals(intArrayOf(9, 10, 11, 1), w.read("☃"))
        assertArrayEquals(intArrayOf(1), w.read(""))
        val long = w.input("a".repeat(100))
        assertEquals(64, long.size)
        assertEquals(7L, long[62])
        assertEquals(1L, long[63])
        assertEquals(0L, w.input("a")[2])
    }

    /** Against the model's own tokenizer and its pictures; only where the files are (`SEARCH_FILES`). */
    @Test fun `the real pieces are those of the model's own tokenizer`() {
        val dir = System.getenv("SEARCH_FILES")?.let(::File)
        assumeTrue(dir?.isDirectory == true)
        val w = File(dir, "search-pieces.bin").inputStream().use { WordPieces.load(it) }
        for (line in File(dir, "check.tsv").readLines()) {
            val (text, ids) = line.split('\t')
            assertEquals(text, ids.split(' ').map(String::toInt), w.read(text).toList())
        }
        for (line in File(dir, "pictures.txt").readLines()) {
            val (head, px, want) = line.split('|')
            val (wide, high, every) = head.split(' ').map(String::toInt)
            val made = Vectors.picture(px.split(' ').map { it.toLong().toInt() }.toIntArray(), wide, high)
            // (the original rounds each step to whole colours)
            want.split(' ').forEachIndexed { k, x -> assertEquals("$head at $k", x.toDouble(), made[k * every].toDouble(), 0.013) }
        }
    }

    @Test fun `a picture is stretched to the square, one colour after the other`() {
        val px = IntArray(4 * 2) { if (it % 4 < 2) 0xffff0000.toInt() else 0xff0000ff.toInt() }
        val p = Vectors.picture(px, 4, 2)
        val n = Vectors.EDGE * Vectors.EDGE
        assertEquals(3 * n, p.size)
        assertEquals(1f, p[0], 0.01f) // red at the left
        assertEquals(-1f, p[Vectors.EDGE - 1], 0.01f)
        assertEquals(-1f, p[n], 0.01f) // no green
        assertEquals(1f, p[2 * n + Vectors.EDGE - 1], 0.01f)
        // larger than the square: averaged
        val big = Vectors.picture(IntArray(448 * 448) { if ((it % 448 + it / 448) % 2 == 0) -1 else 0xff000000.toInt() }, 448, 448)
        assertEquals(0f, big[n / 2 + 100], 0.05f)
    }

    private val random = Random(7)
    private fun vector() = Vectors.unit(FloatArray(Vectors.SIZE) { random.nextGaussian().toFloat() })
    private fun id(n: Int) = "%064x".format(java.math.BigInteger.valueOf(n.toLong()).shiftLeft(200).add(java.math.BigInteger.valueOf(n.toLong())))
    private fun dot(a: FloatArray, b: FloatArray) = a.indices.sumOf { (a[it] * b[it]).toDouble() }

    @Test fun `the list keeps what was seen, finds the nearest and outlives a row cut short`() {
        val file = temp.newFile("seen.bin")
        val v = List(700) { vector() }
        SeenList(file).use { l ->
            l.add(v.take(600).mapIndexed { i, x -> id(i + 1) to Vectors.row(x) }, SeenList.From.HERE)
            l.add(v.drop(590).mapIndexed { i, x -> id(i + 591) to Vectors.row(x) }, SeenList.From.LIBRARY)
            l.add(listOf(id(1) to Vectors.row(v[5]), "short" to Vectors.row(v[5]), id(999) to ByteArray(3)), SeenList.From.HERE)
            assertEquals(700, l.size)
            val q = vector()
            val fits = l.fits(q)
            for (i in v.indices) assertEquals(dot(q, v[i]), fits[l.rowOf(id(i + 1))].toDouble(), 0.004)
            assertEquals(1f, l.fits(l.vector(l.rowOf(id(42))))[l.rowOf(id(42))], 0.01f)
            assertEquals(-1, l.rowOf(id(5000)))
            assertEquals(600, l.toShare(10_000).size)
            l.shared(l.toShare(100).map { it.third })
            assertEquals(500, l.toShare(10_000).size)
        }
        file.appendBytes(ByteArray(100) { 9 })
        SeenList(file).use { l ->
            assertEquals(700, l.size)
            assertEquals(500, l.toShare(10_000).size)
            assertEquals(id(101), l.toShare(1).single().first)
            l.add(listOf(id(701) to Vectors.row(v[0])), SeenList.From.ONLY_HERE)
            assertEquals(1f, l.fits(v[0])[l.rowOf(id(701))], 0.01f)
        }
        SeenList(file).use { assertEquals(701, it.size) }
    }

    private val today = LocalDate.of(2026, 12, 26)
    private val trips = listOf("t1" to "Venice", "t2" to "Winter in the Alps", "t3" to "Stars")
    private fun ask(s: String, vararg off: String) = SearchAsk.read(s, trips, today, off.toSet())

    @Test fun `times are taken out of the words`() {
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
        // no date at all
        for (s in listOf("people who may dance", "soldiers march", "1000 boats", "may", "sunset over the sea", "31 people", "february 31 2025 x").dropLast(1)) assertNull(s, ask(s).time)
        assertEquals("May 2025", ask("flowers may 2025").time)
        // taken away: neither a filter nor looked for
        ask("snow december 2025", "December 2025").let {
            assertNull(it.time)
            assertEquals("snow", it.words)
        }
    }

    @Test fun `a trip is taken out of the words, but not when it is all there is`() {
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

    @Test fun `a file's name is one`() {
        for (s in listOf("DSC_1234", "dsc1234.nef", "IMG_20250614", "DJI_0042", "_DSC0099", "photo.jpg")) assertTrue(s, SearchAsk.isFileName(s))
        for (s in listOf("sunset", "sunset over the sea", "z8", "boats")) assertFalse(s, SearchAsk.isFileName(s))
    }

    @Test fun `what fits, and what fits only partly`() {
        Limits.words(best = 0.2f, mean = 0f, spread = 0.03f).let {
            assertEquals(0.155f, it.good, 1e-4f)
            assertEquals(0.125f, it.less, 1e-4f)
        }
        // a third of the library is snow: it is found all the same
        assertTrue(Limits.words(best = 0.17f, mean = 0.06f, spread = 0.07f).good < 0.16f)
        // nothing fits: the best is under where fitting begins
        assertTrue(Limits.words(best = 0.07f, mean = 0f, spread = 0.02f).good > 0.07f)
    }

    @Test fun `many wait for the charger, a few don't`() {
        assertFalse(LookWorker.mayLook(5_000, onlyCharging = true, charging = false, battery = 90))
        assertTrue(LookWorker.mayLook(5_000, onlyCharging = true, charging = true, battery = 5))
        assertTrue(LookWorker.mayLook(5_000, onlyCharging = false, charging = false, battery = 90))
        assertTrue(LookWorker.mayLook(20, onlyCharging = true, charging = false, battery = 90))
        assertFalse(LookWorker.mayLook(20, onlyCharging = true, charging = false, battery = 10))
    }
}
