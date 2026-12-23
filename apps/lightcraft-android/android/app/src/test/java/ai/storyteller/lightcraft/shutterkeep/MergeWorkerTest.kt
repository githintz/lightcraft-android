package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeSet
import com.githin.nikontransfer.cloud.MergeWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MergeWorkerTest {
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
}
