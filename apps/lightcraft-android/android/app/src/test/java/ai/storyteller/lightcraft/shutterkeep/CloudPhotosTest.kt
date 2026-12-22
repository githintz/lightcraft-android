package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.MediaItem
import com.githin.nikontransfer.cloud.MediaKind
import com.githin.nikontransfer.cloud.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CloudPhotosTest {
    @get:Rule val temp = TemporaryFolder()

    private fun item(id: String, name: String, path: String = "Shutterlink/2026/2026-12-08/$name", content: String = "c-$id", source: MediaSource = MediaSource.DRIVE) =
        MediaItem(id, name, MediaKind.of(name), source, 1000, content, "album", path, null, false, 1)

    private fun record(entry: String, photo: Long, content: String = "c-$entry", local: Boolean = false, removed: Boolean = false) =
        CloudRecord(entry, photo, content, "x.jpg", local, removed)

    @Test
    fun `photos and raws show, videos and LightCraft's own exports don't`() {
        assertTrue(CloudPlanner.shows(item("drive.1", "DSC_0001.NEF")))
        assertTrue(CloudPlanner.shows(item("drive.2", "IMG_0002.JPG")))
        assertFalse(CloudPlanner.shows(item("drive.3", "MOV_0003.MP4")))
        assertFalse(CloudPlanner.shows(item("drive.4", "IMG_0004.jpg", path = "LightCraft/2026/2026-12-08/IMG_0004.jpg")))
        // desktop LightCraft's originals are photos of the library, whatever their folder
        assertTrue(CloudPlanner.shows(item("original.5", "IMG_0005.CR3", path = "C:/Photos/LightCraft/IMG_0005.CR3", source = MediaSource.LIBRARY)))
    }

    @Test
    fun `edited versions in an album's Edited folder are not photos of their own`() {
        assertFalse(CloudPlanner.shows(item("drive.6", "DSC_0006.jpg", path = "Photos/2025/2025-06-13 Venice/Edited/DSC_0006.jpg")))
        assertFalse(CloudPlanner.shows(item("drive.7", "DSC_0007 (1).jpg", path = "Photos/2025/2025-06-13/edited/Instagram/DSC_0007 (1).jpg")))
        // a day album named like the folder is still an album
        assertTrue(CloudPlanner.shows(item("drive.8", "Edited.jpg", path = "Photos/2025/2025-06-13 Edited/Edited.jpg")))
    }

    @Test
    fun `an edited version added before leaves LightCraft even if it was opened here`() {
        val records = mapOf("drive.1" to record("drive.1", 7, local = true), "drive.2" to record("drive.2", 8, local = true))
        val plan = CloudPlanner.plan(emptyList(), records, { true }, edits = setOf("drive.1"))
        assertEquals(listOf(7L), plan.drop.map { it.photo })
        assertEquals(listOf(8L), plan.detach.map { it.photo })
    }

    private fun tidy(left: List<Leftover>, items: List<MediaItem>, records: List<CloudRecord> = emptyList(), gone: Set<Long> = emptySet(), worked: Set<Long> = emptySet()) =
        CloudPlanner.leftovers(left, items.associateBy { it.id }, records.associateBy { it.entry }, { it !in gone }, { it in worked })

    @Test
    fun `second copies of an import cut short leave, and one is followed when none was`() {
        val items = listOf(item("drive.1", "a.NEF"), item("drive.2", "b.NEF"))
        val left = listOf(Leftover(1, "drive.1", false, false), Leftover(2, "drive.2", false, false), Leftover(3, "drive.2", false, false))
        val plan = tidy(left, items, listOf(record("drive.1", 9)))
        assertEquals(listOf(CloudRecord("drive.2", 3, "c-drive.2", "b.NEF")), plan.follow)
        assertEquals(listOf(1L, 2L), plan.drop)
        // followed, it isn't added once more
        assertTrue(CloudPlanner.plan(items, mapOf("drive.1" to record("drive.1", 9), "drive.2" to plan.follow.single()), { true }).add.isEmpty())
    }

    @Test
    fun `a copy that was worked on is never taken out`() {
        val items = listOf(item("drive.1", "a.NEF"))
        val edited = listOf(Leftover(1, "drive.1", true, false))
        // it takes the place of a followed copy nothing was done to
        val swap = tidy(edited, items, listOf(record("drive.1", 9)))
        assertEquals(1L, swap.follow.single().photo)
        assertEquals(listOf(9L), swap.drop)
        // both worked on, or the followed one has its original: both stay
        for (plan in listOf(tidy(edited, items, listOf(record("drive.1", 9)), worked = setOf(9)), tidy(edited, items, listOf(record("drive.1", 9, local = true))))) {
            assertTrue(plan.follow.isEmpty() && plan.drop.isEmpty())
            assertEquals(1, plan.kept)
        }
        // no longer in the library: it stays too
        assertEquals(1, tidy(edited, emptyList()).kept)
    }

    @Test
    fun `a photo deleted here doesn't come back through a copy, only through Undo`() {
        val items = listOf(item("drive.1", "a.NEF"))
        val deleted = listOf(record("drive.1", 9, removed = true))
        assertEquals(LeftoverPlan(drop = listOf(1L)), tidy(listOf(Leftover(1, "drive.1", false, false)), items, deleted))
        assertEquals(LeftoverPlan(drop = listOf(1L)), tidy(listOf(Leftover(1, "drive.1", false, false)), items, listOf(record("drive.1", 9)), gone = setOf(9)))
        val undone = tidy(listOf(Leftover(1, "drive.1", false, false), Leftover(9, "drive.1", false, false)), items, deleted)
        assertEquals(9L, undone.follow.single().photo)
        assertFalse(undone.follow.single().removed)
        assertEquals(listOf(1L), undone.drop)
    }

    @Test
    fun `copies of a photo gone from the library leave unless their original is here`() {
        val plan = tidy(listOf(Leftover(1, "drive.1", false, false), Leftover(2, "drive.2", false, true)), emptyList())
        assertEquals(listOf(1L), plan.drop)
        assertEquals(1, plan.kept)
        assertTrue(plan.follow.isEmpty())
    }

    @Test
    fun `new photos are added, known ones left alone`() {
        val plan = CloudPlanner.plan(listOf(item("drive.1", "a.jpg"), item("drive.2", "b.jpg")), mapOf("drive.1" to record("drive.1", 7)), { true })
        assertEquals(listOf("drive.2"), plan.add.map { it.id })
        assertTrue(plan.drop.isEmpty() && plan.detach.isEmpty() && plan.forget.isEmpty())
    }

    @Test
    fun `a photo gone from the library leaves LightCraft unless it was opened here`() {
        val records = mapOf("drive.1" to record("drive.1", 7), "drive.2" to record("drive.2", 8, local = true))
        val plan = CloudPlanner.plan(emptyList(), records, { true })
        assertEquals(listOf(7L), plan.drop.map { it.photo })
        assertEquals(listOf(8L), plan.detach.map { it.photo })
        assertTrue(plan.add.isEmpty())
    }

    @Test
    fun `a photo deleted in LightCraft is remembered and never added again`() {
        val first = CloudPlanner.plan(listOf(item("drive.1", "a.jpg")), mapOf("drive.1" to record("drive.1", 7)), { it != 7L })
        assertEquals(listOf(7L), first.forget.map { it.photo })
        assertTrue(first.add.isEmpty())
        val later = CloudPlanner.plan(listOf(item("drive.1", "a.jpg")), mapOf("drive.1" to record("drive.1", 7, removed = true)), { false })
        assertEquals(CloudPlan(), later)
    }

    @Test
    fun `a file replaced in the library comes in again unless it was opened here`() {
        val items = listOf(item("drive.1", "a.jpg", content = "new"), item("drive.2", "b.jpg", content = "new"))
        val records = mapOf("drive.1" to record("drive.1", 7, content = "old"), "drive.2" to record("drive.2", 8, content = "old", local = true))
        val plan = CloudPlanner.plan(items, records, { true })
        assertEquals(listOf(7L), plan.drop.map { it.photo })
        assertEquals(listOf("drive.1"), plan.add.map { it.id })
    }

    @Test
    fun `the records are kept across a restart`() {
        val file = File(temp.root, "photos.json")
        val a = CloudRecords(file)
        a.put(listOf(record("drive.1", 7), record("drive.2", 8, local = true)))
        a.put(listOf(record("drive.1", 7, removed = true)))
        val b = CloudRecords(file)
        assertEquals(setOf("drive.1", "drive.2"), b.all().keys)
        assertTrue(b.all().getValue("drive.1").removed)
        assertNull("a removed photo isn't followed", b.forPhoto(7))
        assertTrue(b.forPhoto(8)!!.local)
        b.remove(listOf("drive.2"))
        assertEquals(setOf("drive.1"), CloudRecords(file).all().keys)
    }

    @Test
    fun `a picture's name is the start of its entry's SHA-256`() {
        for (entry in listOf("", "drive.1", "original.é", "drive.0123456789abcdef")) {
            val hex = java.security.MessageDigest.getInstance("SHA-256").digest(entry.toByteArray()).joinToString("") { "%02x".format(it) }
            assertEquals(hex.take(32), previewKey(entry))
        }
    }

    @Test
    fun `records are read while others are written`() {
        val store = CloudRecords(temp.newFile("busy.json").also { it.delete() })
        store.put((0L until 20_000).map { CloudRecord("drive.$it", it, "c$it", "n$it") })
        val writer = kotlin.concurrent.thread {
            synchronized(store) { Thread.sleep(1_500) } // as a write of the whole file holds it
        }
        Thread.sleep(200)
        val t = System.nanoTime()
        assertEquals("drive.7", store.forPhoto(7)!!.entry)
        assertTrue("a tile waited for the write", (System.nanoTime() - t) / 1_000_000 < 500)
        writer.join()
    }
}
