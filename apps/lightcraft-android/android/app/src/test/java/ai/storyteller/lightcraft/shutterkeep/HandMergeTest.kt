package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.MergeChoices
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeShot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandMergeTest {
    /** Shots a second apart, each [stops] brighter than the first. */
    private fun shots(vararg stops: Int?) = stops.mapIndexed { i, s ->
        MergeShot("e$i", "DSC_$i.NEF", 1_000_000L + i * 1000, s?.let { 0.01 * Math.pow(2.0, it.toDouble()) }, 8.0, 100, 24.0, null, "NIKON Z 8")
    }

    @Test
    fun `an HDR needs darker and lighter shots of one view`() {
        assertNull(MergeFit.problem(MergeWant.HDR, shots(-2, 0, 2)))
        assertNull(MergeFit.problem(MergeWant.HDR, shots(0, 2)))
        assertEquals("Keep at least 2 photos.", MergeFit.problem(MergeWant.HDR, shots(0)))
        assertTrue("equally bright" in MergeFit.problem(MergeWant.HDR, shots(0, 0, 0))!!)
        assertTrue("HDR panorama" in MergeFit.problem(MergeWant.HDR, shots(-2, 0, 2, -2, 0, 2))!!)
        assertTrue("9 photos" in MergeFit.problem(MergeWant.HDR, shots(0, 1, 2, 3, 4, 5, 6, 7, 8, 9))!!)
        // (a file that doesn't say how it was taken: found out by trying)
        assertNull(MergeFit.problem(MergeWant.HDR, shots(null, null, null)))
    }

    @Test
    fun `a panorama takes one shot of each part, an HDR panorama the same bracket of each`() {
        assertNull(MergeFit.problem(MergeWant.PANORAMA, shots(0, 0, 0)))
        assertTrue("brackets" in MergeFit.problem(MergeWant.PANORAMA, shots(-2, 0, 2, -2, 0, 2))!!)
        assertTrue("30 photos" in MergeFit.problem(MergeWant.PANORAMA, shots(*Array(31) { 0 }))!!)
        assertNull(MergeFit.problem(MergeWant.HDR_PANORAMA, shots(-2, 0, 2, -2, 0, 2)))
        assertNotNull(MergeFit.problem(MergeWant.HDR_PANORAMA, shots(-2, 0, 2)))
        assertTrue("equally bright" in MergeFit.problem(MergeWant.HDR_PANORAMA, shots(0, 0, 0, 0))!!)
        assertNotNull(MergeFit.problem(MergeWant.HDR_PANORAMA, shots(-2, 0, 2, -2, 0)))
        assertEquals(3, MergeFit.bracket(shots(-2, 0, 2, -2, 0, 2)))
        assertEquals(0, MergeFit.bracket(shots(0, 0, 0, 0)))
    }

    @Test
    fun `the choices say which of the three it is`() {
        assertEquals(MergeWant.HDR, MergeFit.want(MergeChoices(MergeKind.HDR)))
        assertEquals(MergeWant.PANORAMA, MergeFit.want(MergeChoices(MergeKind.PANORAMA)))
        assertEquals(MergeWant.HDR_PANORAMA, MergeFit.want(MergeChoices(MergeKind.PANORAMA, 3)))
    }

    @Test
    fun `what the engine says is told in plain words`() {
        assertEquals("These photos don't overlap, so they can't be joined.", MergeFit.said("could not align at least two photos for a panorama", MergeWant.PANORAMA))
        assertTrue("Flat" in MergeFit.said("the field of view (150°) is too wide for a perspective projection", MergeWant.PANORAMA))
        assertTrue("different sizes" in MergeFit.said("HDR merge needs photos of the same size", MergeWant.HDR))
    }
}
