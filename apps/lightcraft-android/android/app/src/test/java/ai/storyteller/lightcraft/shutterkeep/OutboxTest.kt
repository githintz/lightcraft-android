package ai.storyteller.lightcraft.shutterkeep

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

/** The saves waiting for Shutterkeep: kept by day, never half-written, gone once sent. */
class OutboxTest {
    @get:Rule val temp = TemporaryFolder()

    private val day = LocalDate.of(2026, 12, 8)

    @Test
    fun savesWaitByDayInOrderAndKeepTheirBytes() {
        val box = Outbox(File(temp.root, "outbox"))
        val a = box.add("IMG_1.jpg", byteArrayOf(1, 2, 3), day)
        File(temp.root, "outbox").walk().filter { it.isFile }.forEach { it.setLastModified(1_000) }
        a.file.setLastModified(1_000)
        val b = box.add("IMG_2.jpg", byteArrayOf(4), day.plusDays(1))
        b.file.setLastModified(2_000)
        assertEquals(listOf("IMG_1.jpg", "IMG_2.jpg"), box.pending().map { it.name })
        assertEquals(listOf(day, day.plusDays(1)), box.pending().map { it.day })
        assertArrayEquals(byteArrayOf(1, 2, 3), box.pending().first().file.readBytes())
        assertEquals(File(File(temp.root, "outbox"), "2026-12-08"), a.file.parentFile)
        assertEquals(2, box.count())
    }

    @Test
    fun aSecondSaveWithTheSameNameIsKeptToo() {
        val box = Outbox(File(temp.root, "outbox"))
        box.add("IMG_1.jpg", byteArrayOf(1), day)
        val again = box.add("IMG_1.jpg", byteArrayOf(2), day)
        val third = box.add("IMG_1.jpg", byteArrayOf(3), day)
        assertEquals("IMG_1 (2).jpg", again.name)
        assertEquals("IMG_1 (3).jpg", third.name)
        assertEquals(3, box.count())
    }

    @Test
    fun halfWrittenFilesAreNeverSentAndSentOnesGo() {
        val box = Outbox(File(temp.root, "outbox"))
        val a = box.add("IMG_1.jpg", byteArrayOf(1), day)
        File(a.file.parentFile, "IMG_9.jpg.part").writeBytes(byteArrayOf(9))
        assertEquals(listOf("IMG_1.jpg"), box.pending().map { it.name })
        box.remove(a)
        assertFalse(a.file.exists())
        assertTrue("the day folder stays while something is in it", a.file.parentFile!!.exists())
        File(a.file.parentFile, "IMG_9.jpg.part").delete()
        val b = box.add("IMG_2.jpg", byteArrayOf(2), day)
        box.remove(b)
        assertFalse("an empty day folder goes", b.file.parentFile!!.exists())
        assertEquals(0, box.count())
    }

    @Test
    fun namesAreOneSafeFileName() {
        assertEquals("a_b_c.jpg", Outbox.safe("a/b\\c.jpg"))
        assertEquals("photo", Outbox.safe("  "))
        assertEquals("photo", Outbox.safe(".."))
        assertEquals("x_.tif", Outbox.safe("x:.tif"))
        val box = Outbox(File(temp.root, "outbox"))
        val item = box.add("../../escape.jpg", byteArrayOf(1), day)
        assertEquals(File(File(temp.root, "outbox"), "2026-12-08"), item.file.parentFile)
    }

    @Test
    fun clearForgetsEverything() {
        val box = Outbox(File(temp.root, "outbox"))
        box.add("IMG_1.jpg", byteArrayOf(1), day)
        box.clear()
        assertEquals(0, box.count())
        assertTrue(box.pending().isEmpty())
    }
}
