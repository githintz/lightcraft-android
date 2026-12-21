package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.MediaKind
import com.githin.nikontransfer.cloud.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The owner's library has about 85,000 photos: what a refresh does with LightCraft's side of it
 * stays quick at that size (generous limits: a phone is a few times slower than a build machine).
 */
class LargeLibraryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val n = 85_000

    private fun item(i: Int) = MediaItem(
        "drive.%016x".format(i), "DSC_%05d.NEF".format(i), MediaKind.RAW, MediaSource.DRIVE, 25_000_000,
        "c$i", "album${i / 300}", "Photos/2025/2025-06-${i % 28 + 1}/DSC_$i.NEF", null, false, 1,
    )

    private fun ms(block: () -> Unit): Long {
        val t = System.nanoTime()
        block()
        return (System.nanoTime() - t) / 1_000_000
    }

    @Test
    fun aRefreshOfAnUnchangedLargeLibraryIsQuick() {
        val items = (0 until n).map(::item)
        val records = items.mapIndexed { i, it -> CloudRecord(it.id, i.toLong(), it.content, it.name) }.associateBy { it.entry }

        // going through the photos when the library changed
        var plan: CloudPlan? = null
        val planMs = ms { plan = CloudPlanner.plan(items + item(n), records, { true }) }
        println("plan of ${n + 1} photos: $planMs ms")
        assertEquals(listOf(item(n).id), plan!!.add.map { it.id })
        assertTrue("plan took $planMs ms", planMs < 3_000)

        // only another device's edits changed: the photos aren't gone through at all
        val edits = (0 until 200).map { "${DriveSync.EDIT_PREFIX}x$it" }
        assertFalse(CloudPlanner.needsPlan(edits))
        assertTrue(CloudPlanner.needsPlan(edits + "drive.0000000000000001"))

        // LightCraft's record of the library's photos: written and read back
        val file = temp.newFile("photos.json")
        val store = CloudRecords(file)
        val writeMs = ms { store.put(records.values) }
        val readMs = ms { assertEquals(n, CloudRecords(file).all().size) }
        println("records: written $writeMs ms, read $readMs ms")
        assertTrue("records written in $writeMs ms", writeMs < 5_000)
        assertTrue("records read in $readMs ms", readMs < 5_000)

        // edit state of every photo: written once, not photo by photo
        val states = EditStates(temp.newFile("edits.json").also { it.delete() })
        val statesMs = ms {
            for (r in records.values) states.put(r.entry, EditState("s", 1))
            states.flush()
        }
        println("edit states: $statesMs ms")
        assertTrue("edit states took $statesMs ms", statesMs < 5_000)
    }
}
