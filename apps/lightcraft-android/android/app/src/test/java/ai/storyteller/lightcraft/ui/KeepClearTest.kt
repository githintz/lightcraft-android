package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.ai.AiSelect
import ai.storyteller.lightcraft.core.GlowClear
import ai.storyteller.lightcraft.core.GlowClearPart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepClearTest {
    private val somebody = GlowClear(true, listOf(GlowClearPart(0u, 0.5, 0.5, true)))

    @Test
    fun `a subject is sure, and more than a speck`() {
        fun photo(sure: Float, places: Int) = FloatArray(10_000) { if (it < places) sure else 0.02f }
        assertTrue(AiSelect.standsOut(photo(0.9f, 400)))
        assertFalse("an empty scene", AiSelect.standsOut(photo(0.2f, 4_000)))
        assertFalse("a stalk", AiSelect.standsOut(photo(0.9f, 14)))
    }

    @Test
    fun `the line under the slider says how it stands`() {
        assertEquals("Finds the person by itself" to null, clearLine(null, looking = false, value = 0.0))
        assertEquals("Finding the subject…" to null, clearLine(null, looking = true, value = 40.0))
        assertEquals("Subject found" to "Change", clearLine(somebody, looking = false, value = 0.0))
        assertEquals("Hold the photo to compare" to "Change", clearLine(somebody, looking = false, value = 40.0))
        // nobody there, or everything taken away by hand
        assertEquals("No subject found in this photo" to "Choose it", clearLine(GlowClear(false, somebody.parts), looking = false, value = 40.0))
    }
}
