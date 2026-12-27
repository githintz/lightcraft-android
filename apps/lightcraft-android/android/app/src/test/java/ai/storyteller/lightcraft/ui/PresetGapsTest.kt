package ai.storyteller.lightcraft.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PresetGapsTest {
    @Test
    fun `what an import left out reads as plain words`() {
        val said = listOf(
            "Glow" to "Glow",
            "Mask: AI mask (people)" to "a mask of something on a person, such as glasses or jewellery",
            "Mask: AI mask (9)" to "a mask LightCraft doesn't know",
            "Mask: LocalGrain" to "Grain in a mask",
            "Mask: depth range" to "a mask (depth range)",
            "Profile “Moody 3” (not imported yet)" to "the colour profile “Moody 3”",
            "Temperature, Tint (custom white balance of a photo: not kept in a look)" to "the photo's own white balance",
            "SDRBrightness" to "SDRBrightness",
            "GrainFrequency" to "Grain Frequency",
            "Spot: ellipse spot" to "a spot removal",
        )
        for ((raw, plain) in said) assertEquals(plain, PresetGaps.plain(raw))
    }
}
