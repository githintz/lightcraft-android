package ai.storyteller.lightcraft.ui

import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaskShapesTest {
    private val dp = 0.001
    private val right = Pt(1.0, 0.0)
    private fun near(want: Pt, got: Pt) {
        assertEquals(want.x, got.x, 1e-9)
        assertEquals(want.y, got.y, 1e-9)
    }

    private val linear = LinearShape(Pt(0.5, 0.2), Pt(0.5, 0.4))
    private val radial = RadialShape(Pt(0.5, 0.3), 0.2, 0.1, 0.0, 50.0)

    @Test
    fun `a line dragged makes the fade wider without turning it`() {
        val s = linear.dragged(Grip.START, Pt(0.5, 0.2), Pt(0.7, 0.1))
        near(Pt(0.5, 0.1), s.start)
        near(linear.end, s.end)
        // and never past the other line
        val past = linear.dragged(Grip.START, Pt(0.5, 0.2), Pt(0.5, 0.9))
        assertTrue(past.start.y < past.end.y)
        val other = linear.dragged(Grip.END, Pt(0.5, 0.4), Pt(0.5, -0.9))
        assertTrue(other.start.y < other.end.y)
    }

    @Test
    fun `the turn handle turns a linear gradient about its middle`() {
        val handle = linear.grips(dp).first { it.first == Grip.TURN }.second
        val middle = Pt(0.5, 0.3)
        val s = linear.dragged(Grip.TURN, handle, middle + (handle - middle).turned(90.0))
        near(Pt(0.6, 0.3), s.start)
        near(Pt(0.4, 0.3), s.end)
        assertEquals(90, s.turn)
        assertEquals(0, linear.turn)
    }

    @Test
    fun `a linear gradient moves from anywhere between its lines and not from outside`() {
        assertEquals(Grip.MOVE, linear.grab(Pt(0.05, 0.3), dp))
        assertEquals(Grip.START, linear.grab(Pt(0.05, 0.205), dp))
        assertNull(linear.grab(Pt(0.05, 0.1), dp))
        assertEquals(Grip.TURN, linear.grab(linear.grips(dp, -1).first { it.first == Grip.TURN }.second, dp, -1))
        near(Pt(0.6, 0.5), linear.dragged(Grip.MOVE, Pt(0.0, 0.0), Pt(0.1, 0.1)).end)
    }

    @Test
    fun `a radial's dots change one side each, also when it is turned`() {
        assertEquals(0.25, radial.dragged(Grip.LEFT, Pt(0.3, 0.3), Pt(0.25, 0.35)).rx, 1e-9)
        assertEquals(0.1, radial.dragged(Grip.LEFT, Pt(0.3, 0.3), Pt(0.25, 0.35)).ry, 1e-9)
        val turned = radial.copy(angle = 90.0)
        // its right dot is below it now
        near(Pt(0.5, 0.5), turned.grips(dp).first { it.first == Grip.RIGHT }.second)
        assertEquals(0.3, turned.dragged(Grip.RIGHT, Pt(0.5, 0.5), Pt(0.9, 0.6)).rx, 1e-9)
        // never to nothing or inside out
        assertEquals(0.01, radial.dragged(Grip.RIGHT, Pt(0.7, 0.3), Pt(0.0, 0.3)).rx, 1e-9)
    }

    @Test
    fun `the feather dot sets where the soft edge begins`() {
        val dot = radial.grips(dp).first { it.first == Grip.FEATHER }.second
        near(Pt(0.6, 0.3), dot)
        assertEquals(25.0, radial.dragged(Grip.FEATHER, dot, Pt(0.65, 0.3)).feather, 1e-9)
        assertEquals(100.0, radial.dragged(Grip.FEATHER, dot, Pt(0.0, 0.3)).feather, 1e-9)
        // at either end it keeps clear of the other dots, and it goes where there's no room for it
        near(Pt(0.528, 0.3), radial.copy(feather = 100.0).grips(dp).first { it.first == Grip.FEATHER }.second)
        assertNull(radial.copy(rx = 0.05).grips(dp).firstOrNull { it.first == Grip.FEATHER })
    }

    @Test
    fun `a radial moves from anywhere inside it`() {
        assertEquals(Grip.MOVE, radial.grab(Pt(0.42, 0.34), dp))
        assertNull(radial.grab(Pt(0.68, 0.38), dp))
        assertEquals(20, radial.dragged(Grip.TURN, Pt(0.5, 0.1), Pt(0.5, 0.3) + Pt(0.0, -0.2).turned(20.0)).turn)
        // half a turn is no turn
        assertEquals(0, radial.copy(angle = 180.0).turn)
        assertEquals(10, radial.copy(angle = -170.0).turn)
    }

    @Test
    fun `a gradient drawn reaches the finger`() {
        val r = drawnShape("radial", Pt(0.5, 0.3), Pt(0.6, 0.35), right) as RadialShape
        assertEquals(1.0, (0.1 / r.rx) * (0.1 / r.rx) + (0.05 / r.ry) * (0.05 / r.ry), 1e-9)
        // drawn straight across it still has a height
        val flat = drawnShape("radial", Pt(0.5, 0.3), Pt(0.6, 0.3), right) as RadialShape
        assertTrue(flat.ry > 0.04)
        val l = drawnShape("linear", Pt(0.1, 0.1), Pt(0.2, 0.3), right) as LinearShape
        near(Pt(0.1, 0.1), l.start)
        near(Pt(0.2, 0.3), l.end)
        // level on the screen, whichever way up the photo is kept
        assertEquals(90.0, (drawnShape("radial", Pt(0.5, 0.3), Pt(0.6, 0.35), Pt(0.0, 1.0)) as RadialShape).angle, 1e-9)
    }

    @Test
    fun `one placed by a tap is smaller the further in the photo is`() {
        assertEquals(0.05, (placedShape("radial", Pt(0.5, 0.3), right, 4.0) as RadialShape).rx, 1e-9)
        val l = placedShape("linear", Pt(0.5, 0.3), right * 0.002, 1.0) as LinearShape
        near(Pt(0.5, 0.18), l.start)
        near(Pt(0.5, 0.42), l.end)
    }

    @Test
    fun `the brush's rings`() {
        val hard = brushRings(20f, 0f)
        assertEquals(20f, hard.first, 0.01f)
        assertEquals(20f, hard.second, 0.01f)
        val soft = brushRings(20f, 100f)
        assertEquals(0f, soft.first, 0.01f)
        // a tenth is left there: e^(-u²)
        assertEquals(0.1, Math.exp(-(soft.second / 20.0) * (soft.second / 20.0)), 0.002)
        assertTrue(brushRings(20f, 50f).let { it.first < 20f && it.second > 20f })
    }

    @Test
    fun `photo units keep an angle an angle`() {
        val u = PhotoUnits(6000.0, 4000.0)
        near(Pt(1.0, 2 / 3.0), u.of(1.0, 1.0))
        val (x, y) = u.back(u.of(0.3, 0.7))
        assertEquals(0.3, x, 1e-12)
        assertEquals(0.7, y, 1e-12)
        assertEquals(sqrt(2.0) / 2, Pt(1.0, 0.0).turned(45.0).y, 1e-12)
    }
}
