package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.MergeDecision
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeSet
import com.githin.nikontransfer.cloud.MergeStep
import com.githin.nikontransfer.cloud.MergeWork
import com.githin.nikontransfer.cloud.nextStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MergeWorkerTest {
    @get:org.junit.Rule val tmp = org.junit.rules.TemporaryFolder()
    private val path = "/data/user/0/io.github.artcraftandroid.lightcraft/cache/merges/s0011223344556677/originals/00-DSC_4410.NEF"

    private fun set(work: MergeWork, note: String?) = MergeSet(MergeKind.HDR, "album", listOf("a", "b", "c"), work = work, workAt = 1, note = note)

    @Test
    fun `a set given up because a photo couldn't be read is tried once more, not for ever`() {
        val error = "$path: could not read a photo: unsupported raw variant: Nikon High Efficiency NEF (HE / HE★, a JPEG XS-based codec)"
        // as the earlier version noted it
        assertTrue(MergeWorker.triedBeforeCameraJpegs(set(MergeWork.NO_MATCH, error.take(160))))
        // as it is noted now
        val now = MergeWorker.plain(error)
        assertTrue(now, now.startsWith("DSC_4410.NEF: could not read a photo"))
        assertFalse(MergeWorker.triedBeforeCameraJpegs(set(MergeWork.NO_MATCH, now)))
    }

    @Test
    fun `sets that don't fit together stay given up`() {
        assertFalse(MergeWorker.triedBeforeCameraJpegs(set(MergeWork.NO_MATCH, "The photos don't overlap into a wider picture")))
        assertFalse(MergeWorker.triedBeforeCameraJpegs(set(MergeWork.NO_MATCH, null)))
        assertFalse(MergeWorker.triedBeforeCameraJpegs(set(MergeWork.PREVIEWED, path)))
        assertEquals("The merge didn't work", MergeWorker.plain(null))
    }

    @Test
    fun `photos that stitch but show one scene again and again are no panorama`() {
        fun info(sweep: String) = kotlinx.serialization.json.Json.parseToJsonElement("""{"used":[0,1,2],"nativeMegapixels":2.1$sweep}""") as kotlinx.serialization.json.JsonObject
        assertEquals(null, MergeWorker.noPanorama(info(""","sweep":{"fault":null,"wider":[2.1,1.0]}"""), 3))
        assertEquals("The photos show the same scene again", MergeWorker.noPanorama(info(""","sweep":{"fault":"nothingNew","wider":[1.6,1.2]}"""), 3))
        assertEquals("The photos don't overlap into a wider picture", MergeWorker.noPanorama(info(""","sweep":{"fault":"notWider"}"""), 3))
        assertEquals(null, MergeWorker.noPanorama(info(""), 3))
    }

    @Test
    fun `a merge cut off when LightCraft was closed is made again, one on another device isn't`() {
        val begun = set(MergeWork.MERGING, null).copy(workDevice = "me", decision = MergeDecision.MERGE, decisionAt = 1, workAt = 5)
        assertTrue(MergeWorker.cutOff(begun, "me"))
        assertFalse(MergeWorker.cutOff(begun, "other"))
        assertFalse(MergeWorker.cutOff(begun.copy(work = MergeWork.DONE), "me"))
        // as the worker takes it: next in turn, without another "Merge" from the user
        assertEquals(MergeStep.MERGE, begun.copy(work = MergeWork.PREVIEWED).nextStep(null, charging = true))
        assertEquals(null, begun.copy(work = MergeWork.PREVIEWED).nextStep(null, charging = false))
    }

    @Test
    fun `only merges LightCraft was closed during are counted`() {
        val dir = tmp.newFolder("set")
        Tries(dir).apply { begin(); ended() }
        assertEquals(0, Tries(dir).count)
        Tries(dir).begin()
        assertEquals(1, Tries(dir).count)
        Tries(dir).begin()
        assertEquals(2, Tries(dir).count)
        Tries(dir).clear()
        assertEquals(0, Tries(dir).count)
    }

    private fun of(vararg photos: String) = MergeSet(MergeKind.PANORAMA, "al", photos.toList())

    @Test
    fun `a merged file is kept until it's saved, for the same photos only`() {
        val dir = tmp.newFolder("set2")
        val dng = java.io.File(dir, "00-_DSC0690-HDR.dng").apply { writeText("dng") }
        val made = Made.keep(dir, of("a", "b"), dng, byteArrayOf(1, 2), "−2 to +2 EV", 2300)
        assertEquals("_DSC0690-HDR.dng", made.dng.name)
        assertEquals("_DSC0690-HDR.jpg", made.jpeg.name)
        val again = Made.read(dir, of("a", "b"))!!
        assertEquals("dng", again.dng.readText())
        assertEquals("−2 to +2 EV", again.note)
        assertEquals(2300L, again.memory)
        assertEquals(null, Made.read(dir, of("a")))
        assertEquals(null, Made.read(dir, of("a", "b").copy(shape = "flat")))
        assertEquals(null, Made.read(dir, of("a", "b").copy(edges = MergeSet.FILL)))
        assertEquals(null, Made.read(dir, of("a", "b").copy(movement = "high")))
        // its picture saved: only the DNG is left to save, also after LightCraft was closed
        assertFalse(Made.pictured(dir))
        assertEquals(null, again.picture)
        again.pictureSaved("drive.0011")
        assertTrue(Made.pictured(dir))
        assertEquals("drive.0011", Made.read(dir, of("a", "b"))!!.picture)
        // merged again from other photos: that picture isn't this merge's
        dng.writeText("dng 2")
        assertEquals(null, Made.keep(dir, of("a"), dng, byteArrayOf(3), null, null).picture)
    }

    @Test
    fun `a merge waits for the charger unless told otherwise, and never starts on a nearly empty battery`() {
        fun may(charging: Boolean, percent: Int, anyTime: Boolean) = MergeWorker.mayMerge(BatteryNow(charging, percent), anyTime)
        assertTrue(may(charging = true, percent = 5, anyTime = false))
        assertFalse(may(charging = false, percent = 90, anyTime = false))
        assertTrue(may(charging = false, percent = 90, anyTime = true))
        assertTrue(may(charging = false, percent = MergeWorker.LEAST_BATTERY, anyTime = true))
        assertFalse(may(charging = false, percent = MergeWorker.LEAST_BATTERY - 1, anyTime = true))
    }

    @Test
    fun `an album set to any time also waits when the battery is low`() {
        val asked = set(MergeWork.PREVIEWED, null).copy(decision = MergeDecision.MERGE, decisionAt = 2)
        val anyTime = com.githin.nikontransfer.cloud.MergeAlbum("album", hdr = true, panoramas = true, whileCharging = false, modified = 1, device = "")
        // (as the worker asks: the album's choice goes into mayMerge, which knows the battery)
        assertEquals(null, asked.nextStep(anyTime.copy(whileCharging = true), charging = false))
        assertEquals(MergeStep.MERGE, asked.nextStep(anyTime.copy(whileCharging = true), charging = true))
    }
}
