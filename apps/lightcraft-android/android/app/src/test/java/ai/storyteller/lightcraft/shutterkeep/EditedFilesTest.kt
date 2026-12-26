package ai.storyteller.lightcraft.shutterkeep

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which photos have their edit saved as a file, and the list of those still to be saved. */
class EditedFilesTest {
    @Test
    fun aVersionIsNamedAfterItsPhoto() {
        for (n in listOf("DSC_1234.jpg", "DSC_1234 (Warm).jpg", "DSC_1234 (1).jpg", "DSC_1234 (Warm) (2).tif", "dsc_1234.JPG")) assertEquals(n, "dsc_1234", EditedFiles.stem(n))
        assertEquals("a (b) c", EditedFiles.stem("A (b) c.jpg"))
    }

    @Test
    fun aVersionBelongsToTheAlbumOfItsFolder() {
        assertEquals("Photos/2026/2026-12-26", EditedFiles.albumOf("Photos/2026/2026-12-26/Edited/DSC_1.jpg"))
        assertEquals("Photos/2026/2026-12-26", EditedFiles.albumOf("Photos/2026/2026-12-26/edited/more/DSC_1.jpg"))
        assertNull(EditedFiles.albumOf("Photos/2026/2026-12-26/DSC_1.jpg"))
        assertNull("a file of that name is no folder", EditedFiles.albumOf("Photos/Edited"))
    }

    @Test
    fun theListOfPhotosToSaveIsReadAsWritten() {
        val jobs = listOf(BatchSaveWorker.Job(12, """{"format":"jpeg","quality":90}"""), BatchSaveWorker.Job(-3, "{}"))
        assertEquals(jobs, BatchSaveWorker.parse(BatchSaveWorker.write(jobs)))
        assertEquals("one line each", 2, BatchSaveWorker.write(listOf(BatchSaveWorker.Job(1, "{\n}"), jobs[1])).lines().size)
        assertEquals(emptyList<BatchSaveWorker.Job>(), BatchSaveWorker.parse(""))
        assertEquals("a damaged line is passed over", listOf(jobs[1]), BatchSaveWorker.parse("what is this\n-3 {}\n"))
    }
}
