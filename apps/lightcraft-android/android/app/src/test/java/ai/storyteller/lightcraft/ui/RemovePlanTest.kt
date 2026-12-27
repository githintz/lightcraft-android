package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.FoundStays
import ai.storyteller.lightcraft.core.FoundThing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemovePlanTest {
    private fun thing(x: Int, y: Int, w: Int, h: Int, stays: FoundStays? = null, sky: Boolean = false, on: (Int, Int) -> Boolean = { _, _ -> true }) =
        FoundThing(x.toUInt(), y.toUInt(), w.toUInt(), h.toUInt(), ByteArray(w * h) { if (on(it % w, it / w)) -1 else 0 }, stays, sky)

    private fun ObjectArea.has(x: Int, y: Int) = on[y * width + x].toInt() != 0

    private fun plan(vararg t: FoundThing, kind: FindKind = FindKind.PEOPLE) = RemovePlan(kind, 100, 60, t.toList())

    @Test
    fun `the subject and who sits in a car start without a tick, and it says why`() {
        val p = plan(thing(10, 10, 10, 20), thing(50, 10, 10, 20, FoundStays.VEHICLE))
        assertEquals(setOf(0), p.on)
        assertTrue(p.hint.startsWith("Someone in a car"))
        assertTrue(p.toggled(1).hint.startsWith("Red goes"))
        val s = plan(thing(10, 10, 40, 40, FoundStays.SUBJECT))
        assertTrue(s.on.isEmpty() && s.area().isEmpty && "nobody is ticked" in s.hint)
        assertTrue(s.allOrNone().all && s.allOrNone().allOrNone().on.isEmpty())
        assertTrue("may be something else" in plan(thing(0, 0, 9, 2), thing(0, 9, 9, 2, FoundStays.COVERING), kind = FindKind.LINES).hint)
        assertTrue("None of these" in plan(thing(0, 0, 9, 2, FoundStays.COVERING), kind = FindKind.LINES).hint)
    }

    @Test
    fun `what stays is left whole where it stands in front of what goes`() {
        val p = plan(thing(10, 10, 20, 20), thing(20, 10, 20, 20))
        assertTrue(p.area().has(25, 15))
        val a = p.toggled(1).area()
        assertTrue(a.has(15, 15))
        assertFalse(a.has(25, 15) || a.has(35, 15))
    }

    @Test
    fun `the seam between a wire and its piece over a roof goes with either`() {
        val p = plan(thing(0, 10, 50, 3, sky = true), thing(40, 10, 50, 3, FoundStays.COVERING), kind = FindKind.LINES)
        assertTrue(p.area().has(45, 11))
        assertFalse(p.area().has(60, 11))
    }

    @Test
    fun `painting stays when a tick is changed`() {
        var p = plan(thing(10, 10, 20, 20), thing(60, 10, 10, 10))
        p = p.painted(listOf(0.85 to 0.8), 0.05, rub = false).painted(listOf(0.15 to 0.25), 0.03, rub = true)
        assertTrue(p.area().has(85, 48) && !p.area().has(15, 15) && p.area().has(25, 25))
        p = p.toggled(1).toggled(0)
        assertTrue(p.area().has(85, 48) && !p.area().has(25, 25) && p.onlyPainted)
        p = p.toggled(0)
        assertFalse(p.area().has(15, 15) || p.onlyPainted)
        assertTrue(p.area().has(25, 25))
        // painted over a place that was rubbed out
        assertTrue(p.painted(listOf(0.15 to 0.25), 0.02, rub = false).area().has(15, 15))
    }

    @Test
    fun `a tick stands on its thing, also on a line that sags`() {
        val t = thing(0, 10, 100, 30, on = { x, y -> kotlin.math.abs(y - (x - 50) * (x - 50) / 100) <= 1 })
        val at = plan(t, kind = FindKind.LINES).things[0].at
        assertTrue(plan(t).thingAt(at) == 0)
        assertNull(plan(t).thingAt(0.01 to 0.9))
        // the smaller of two at one place
        assertEquals(1, plan(thing(0, 0, 50, 50), thing(10, 10, 5, 5)).thingAt(0.125 to 0.2))
    }

    @Test
    fun `only one large thing is a big area, not many small ones`() {
        val many = plan(*Array(6) { thing(it * 15, 0, 14, 10) })
        assertFalse(many.big)
        val large = plan(thing(0, 0, 40, 30), thing(60, 0, 5, 5))
        assertTrue(large.big)
        assertFalse(large.toggled(0).big)
    }

    @Test
    fun `counts read well`() {
        assertEquals("1 person", FindKind.PEOPLE.count(1))
        assertEquals("5 people", FindKind.PEOPLE.count(5))
        assertEquals("1 line", FindKind.LINES.count(1))
    }
}
