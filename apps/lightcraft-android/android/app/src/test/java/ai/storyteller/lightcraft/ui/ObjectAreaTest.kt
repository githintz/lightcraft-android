package ai.storyteller.lightcraft.ui

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ObjectAreaTest {
    private fun area(vararg rows: String) = ObjectArea(rows[0].length, rows.size, ByteArray(rows[0].length * rows.size) { if (rows[it / rows[0].length][it % rows[0].length] == '#') -1 else 0 })

    private fun size(o: DoubleArray, w: Int, h: Int): Double {
        var a = 0.0
        val n = o.size / 2
        for (i in 0 until n) {
            val j = (i + 1) % n
            a += o[2 * i] * w * o[2 * j + 1] * h - o[2 * j] * w * o[2 * i + 1] * h
        }
        return abs(a / 2)
    }

    @Test
    fun `painting adds and rubbing out takes away`() {
        val none = ObjectArea.none(8256.0, 5504.0)
        assertEquals(1536 to 1024, none.width to none.height)
        assertTrue(none.isEmpty)
        val line = none.painted(listOf(0.2 to 0.5, 0.6 to 0.5), 0.02, rub = false)
        // 614 long, a 61 wide brush with round ends
        assertEquals((614.4 * 61.4 + Math.PI * 30.7 * 30.7) / (1536 * 1024), line.share, 0.001)
        assertEquals(1, line.things())
        val two = line.painted(listOf(0.4 to 0.5), 0.05, rub = true)
        assertEquals(2, two.things())
        assertTrue(two.painted(listOf(0.1 to 0.5, 0.7 to 0.5), 0.05, rub = true).isEmpty)
        assertTrue(none.isEmpty)
        // over the photo's edge
        assertTrue(none.painted(listOf(-0.1 to -0.1, 0.02 to 0.02), 0.02, rub = false).share > 0)
    }

    @Test
    fun `outlines go round each thing and its holes`() {
        val a = area(
            "............",
            ".#####......",
            ".#...#..##..",
            ".#...#..##..",
            ".#####......",
            "............",
        )
        val o = a.outlines()
        assertEquals(3, o.size)
        // two that touch at a corner stay two
        assertEquals(2, area("##..", "##..", "..##", "..##").outlines().size)
        assertTrue(area("....", "....").outlines().isEmpty())
        val disc = ObjectArea.none(3000.0, 2000.0).painted(listOf(0.5 to 0.5), 0.1, rub = false)
        val round = disc.outlines().single()
        assertTrue("${round.size}", round.size / 2 in 12..160)
        assertEquals(disc.share, size(round, disc.width, disc.height) / (disc.width * disc.height), disc.share * 0.02)
        val (x, y) = disc.middle()!!
        assertEquals(0.5, x, 0.002)
        assertEquals(0.5, y, 0.002)
    }

    @Test
    fun `the middle is on the thing`() {
        val ring = ObjectArea.none(3000.0, 2000.0).painted(listOf(0.5 to 0.5), 0.1, rub = false).painted(listOf(0.5 to 0.5), 0.08, rub = true)
        val (x, y) = ring.middle()!!
        assertTrue(ring.on[(y * ring.height).toInt() * ring.width + (x * ring.width).toInt()].toInt() != 0)
    }

    @Test
    fun `a loop is filled`() {
        val none = ObjectArea.none(1000.0, 1000.0)
        val square = ObjectArea.inside(listOf(0.25 to 0.25, 0.75 to 0.25, 0.75 to 0.75, 0.25 to 0.75), none)
        assertEquals(0.25, square.share, 0.002)
        assertEquals(square.share, (square + none).share, 0.0)
        assertTrue(ObjectArea.inside(listOf(0.2 to 0.2, 0.6 to 0.6), none).share < 0.002)
    }

    @Test
    fun `a circle goes round and a stroke goes along`() {
        fun arc(degrees: Int, rx: Double, ry: Double) = (0..degrees step 10).map { Math.toRadians(it.toDouble()).let { a -> rx * Math.cos(a) to ry * Math.sin(a) } }
        assertTrue(ObjectRemover.isLoop(arc(360, 100.0, 60.0)))
        assertTrue("not quite closed", ObjectRemover.isLoop(arc(300, 100.0, 60.0)))
        assertFalse("a bow", ObjectRemover.isLoop(arc(170, 100.0, 60.0)))
        assertFalse(ObjectRemover.isLoop(listOf(0.0 to 0.0, 50.0 to 3.0, 100.0 to 0.0)))
        assertFalse("there and back along a wire", ObjectRemover.isLoop(arc(360, 100.0, 6.0)))
        val none = ObjectArea.none(1000.0, 1000.0)
        val thing = none.painted(listOf(0.5 to 0.5), 0.1, rub = false)
        assertTrue(ObjectRemover.circled(thing, none.painted(listOf(0.5 to 0.5), 0.16, rub = false)))
        assertFalse("much more than the circle", ObjectRemover.circled(none.painted(listOf(0.5 to 0.5), 0.4, rub = false), thing))
        assertFalse("a bit of it", ObjectRemover.circled(none.painted(listOf(0.5 to 0.5), 0.03, rub = false), thing))
        assertTrue(thing.at(0.5, 0.5) && !thing.at(0.7, 0.5) && !thing.at(1.2, 0.5))
    }

    @Test
    fun `a zoomed view is looked at more closely`() {
        assertTrue(LookAt.of(listOf(0.0 to 0.0, 1.0 to 1.0)).whole)
        assertTrue(LookAt.of(listOf(-0.3 to -0.2, 0.6 to 0.5)).whole)
        val a = LookAt.of(listOf(0.4 to 0.6, 0.6 to 0.4, 0.4 to 0.4, 0.6 to 0.6))
        assertFalse(a.whole)
        assertEquals(0.37, a.left, 1e-9)
        assertEquals(0.63, a.bottom, 1e-9)
        assertTrue(a.holds(0.5 to 0.5))
        val (x, y) = a.within(0.5 to 0.37)
        assertEquals(0.5, x, 1e-9)
        assertEquals(0.0, y, 1e-9)
    }
}
