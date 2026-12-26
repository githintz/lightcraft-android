package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.DevelopControl
import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.SliderTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the editor's and the grid's touch controls decide, apart from the screen. */
class GestureLogicTest {
    private fun control(id: String, min: Double, max: Double, step: Double, decimals: Int) =
        DevelopControl(id, id, "", "", min, max, 0.0, step, decimals.toUByte(), 0.0, SliderTrack.Plain)

    @Test
    fun `a swipe goes to the next photo, back to the grid, or marks the photo alone on the screen`() {
        assertEquals(PhotoSwipe.NEIGHBOUR, photoSwipe(-30f, 12f, 0.5f, marking = true))
        assertEquals(PhotoSwipe.AWAY, photoSwipe(4f, 30f, 0.1f, marking = false))
        assertEquals(PhotoSwipe.AWAY, photoSwipe(4f, 30f, 0.5f, marking = true))
        assertEquals(PhotoSwipe.STARS, photoSwipe(4f, 30f, 0.1f, marking = true))
        assertEquals(PhotoSwipe.FLAG, photoSwipe(4f, -30f, 0.9f, marking = true))
        // up in the middle: nothing, unless it turns sideways
        assertNull(photoSwipe(4f, -30f, 0.5f, marking = true))
    }

    @Test
    fun `a swipe up gives stars and Pick, down takes them away`() {
        assertEquals(2, swipedStars(2, 10f))
        assertEquals(4, swipedStars(2, 72f))
        assertEquals(5, swipedStars(4, 400f))
        assertEquals(0, swipedStars(2, -200f))
        assertEquals(PhotoFlag.PICK, swipedFlag(PhotoFlag.UNFLAGGED, 50f))
        assertEquals(PhotoFlag.UNFLAGGED, swipedFlag(PhotoFlag.PICK, -50f))
        assertEquals(PhotoFlag.REJECT, swipedFlag(PhotoFlag.PICK, -300f))
    }

    @Test
    fun `a slider moves finer the higher the finger is`() {
        assertEquals(1f, sliderSpeed(-80f), 0f)
        assertEquals(1f, sliderSpeed(40f), 0f)
        assertEquals(0.55f, sliderSpeed(120f), 0.001f)
        assertEquals(0.1f, sliderSpeed(900f), 0.001f)
    }

    @Test
    fun `a typed value is read as it is shown, and kept in range`() {
        val exposure = control("light.exposure", -5.0, 5.0, 0.01, 2)
        assertEquals(0.35, exposure.typed("+ 0.35")!!, 1e-9)
        assertEquals(-1.5, exposure.typed("−1,5")!!, 1e-9)
        assertEquals(5.0, exposure.typed("50")!!, 1e-9)
        assertEquals(24.0, control("light.contrast", -100.0, 100.0, 1.0, 0).typed("23.7")!!, 1e-9)
        assertEquals(5600.0, control("wb.temp", 2000.0, 50000.0, 1.0, 0).typed("5600K")!!, 1e-9)
        listOf("", "-", "abc", "1.2.3").forEach { assertNull(exposure.typed(it)) }
    }

    @Test
    fun `a finger across the grid chooses what is between, and lets go of what it leaves`() {
        val order = ('a'..'h').toList()
        val s = AcrossSelection(order, 2, setOf('h'))
        assertEquals(setOf('h', 'c'), s.to(2))
        assertEquals(setOf('h', 'c', 'd', 'e'), s.to(4))
        assertEquals(setOf('h', 'a', 'b', 'c'), s.to(0))
        // begun on a chosen photo it takes away
        assertEquals(setOf('a', 'e'), AcrossSelection(order, 1, setOf('a', 'b', 'c', 'e')).to(3))
    }

    @Test
    fun `the photo under a finger is found in rows of every kind`() {
        val aspects = listOf(1.5, 0.75, 1.5)
        val full = rowWidths(GridRow(0, 3, 90f), { aspects[it] }, full = true, square = null, inner = 348f, gap = 4f)
        assertEquals(348f, full.sum() + 8f, 0.01f)
        assertEquals(0, cellAt(full[0] - 1, full, 4f))
        assertEquals(1, cellAt(full[0] + 6, full, 4f))
        assertEquals(2, cellAt(1000f, full, 4f))
        val last = rowWidths(GridRow(1, 2, 100f), { aspects[it] }, full = false, square = null, inner = 348f, gap = 4f)
        assertEquals(listOf(75f), last)
        assertTrue(rowWidths(GridRow(0, 3, 90f), { aspects[it] }, full = false, square = 110f, inner = 348f, gap = 4f).all { it == 110f })
    }
}
