package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.NoiseInfo
import ai.storyteller.lightcraft.core.NoiseStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What Remove noise says, for one photo and for several. */
class NoiseWordsTest {
    private fun info(stage: NoiseStage, iso: UInt? = 12800u, why: String = "") = NoiseInfo(stage, 75.0, iso, 0u, 0u, false, 1uL, why)

    @Test fun `the line under the switch says how it stands`() {
        assertEquals("Only for RAW photos. This is a JPEG: use Smooth.", noiseLine(null, false, "JPEG", false))
        assertEquals("This photo: ISO 12,800", noiseLine(info(NoiseStage.OFF), true, "NEF", false))
        assertEquals("Takes the grain out and keeps the detail", noiseLine(info(NoiseStage.OFF, null), true, "NEF", false))
        assertEquals("This photo: ISO 12,800", noiseLine(info(NoiseStage.OFF), true, "NEF", true))
        assertEquals("The original is on its way. You can go on editing", noiseLine(info(NoiseStage.WAITING), true, "NEF", true))
        assertEquals("You can go on editing", noiseLine(info(NoiseStage.CLEANING), true, "NEF", false))
        assertEquals("Hold the photo to see it before", noiseLine(info(NoiseStage.READY), true, "NEF", false))
        assertEquals("Not done: the disk is full", noiseLine(info(NoiseStage.FAILED, why = "the disk is full"), true, "NEF", false))
        assertTrue(noiseLine(info(NoiseStage.NOT_THIS), true, "DNG", false).endsWith("use Smooth."))
    }

    @Test fun `the switch is on only where it does something`() {
        val on = NoiseStage.entries.filter { info(it).on }
        assertEquals(listOf(NoiseStage.NO_MODEL, NoiseStage.WAITING, NoiseStage.CLEANING, NoiseStage.READY, NoiseStage.FAILED), on)
        assertFalse(info(NoiseStage.READY).busy)
        assertTrue(info(NoiseStage.WAITING).busy)
    }

    @Test fun `several photos are counted in words`() {
        assertEquals("From 16 RAW photos. The other 2 aren't RAWs and stay as they are.", noiseFrom(16, 2))
        assertEquals("From 1 RAW photo. The other one isn't a RAW and stays as it is.", noiseFrom(1, 1))
        assertEquals("From 3 RAW photos.", noiseFrom(3, 0))
        assertEquals("Only for RAW photos: none of the chosen ones is.", noiseFrom(0, 4))
    }

    @Test fun `the card follows the files`() {
        fun run(n: Int, saving: Boolean, charger: Boolean, linked: Boolean = true) = NoiseRun(List(n) { it.toLong() }, n, saving, charger, linked, 1uL)
        assertEquals("16 photos changed" to "Each one is cleaned when you open or save it.", noiseCard(run(16, false, false), 0))
        assertEquals("Starts on the charger" to "The setting is on all 16 photos already. The files are made once the phone is charging.", noiseCard(run(16, true, true), 16))
        assertEquals("Saving 1 of 16", noiseCard(run(16, true, false), 16).first)
        assertEquals("Saving 16 of 16", noiseCard(run(16, true, false), 1).first)
        assertEquals("16 files saved" to "They are in the Edited folder of their album.", noiseCard(run(16, true, true), 0))
        assertEquals("1 file saved" to "In Pictures/LightCraft.", noiseCard(run(1, true, false, linked = false), 0))
    }

    @Test fun `what is kept is told in the unit that fits`() {
        assertEquals("Nothing kept", noiseKept(0, 2))
        assertEquals("77 MB of 2 GB used", noiseKept(77_400_000, 2))
        assertEquals("1.2 of 2 GB used", noiseKept(1_200_000_000, 2))
    }
}
