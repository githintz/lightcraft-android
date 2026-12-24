package ai.storyteller.lightcraft.ui

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayDensityTest {
    @Test
    fun `a handle keeps its size on the screen however far in the photo is`() {
        val screen = Density(3f)
        for (zoom in listOf(1f, 2.5f, 8f)) {
            // what the overlay draws is scaled by the zoom with the photo
            val drawn = with(screen.onZoomed(zoom)) { 7.dp.toPx() } * zoom
            assertEquals(21f, drawn, 0.01f)
        }
        // never larger than on the unzoomed photo
        assertEquals(3f, screen.onZoomed(0.5f).density, 0f)
    }
}
