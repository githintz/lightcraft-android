package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.AlbumFolders
import com.githin.nikontransfer.cloud.CullFlag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CullStateTest {
    @get:Rule val tmp = TemporaryFolder()

    private val photoOf = mapOf("drive.1" to 1L, "drive.2" to 2L)

    @Test
    fun `a pick made here is saved to the library and not taken back`() {
        val s = CullState(null)
        assertTrue(s.noteLocal("drive.1", "pick", 3, now = 100))
        val folders = AlbumFolders()
        assertTrue(s.putInto(folders))
        s.sent(folders)
        val m = folders.cullMarks().getValue("drive.1")
        assertEquals(CullFlag.PICK, m.flag)
        assertEquals(3, m.rating)
        assertTrue(s.out.isEmpty())
        // the same values coming back at the next refresh are not taken again
        assertTrue(s.incoming(folders.cullMarks(), photoOf::get).isEmpty())
        // and LightCraft reporting the same values again queues nothing
        assertFalse(s.noteLocal("drive.1", "pick", 3, now = 200))
    }

    @Test
    fun `a change made in Shutterkeep comes in once`() {
        val s = CullState(null)
        val folders = AlbumFolders()
        folders.setFlag(listOf("drive.2"), CullFlag.REJECT, 50)
        val todo = s.incoming(folders.cullMarks(), photoOf::get)
        assertEquals(listOf(2L), todo.map { it.second })
        s.took(todo.single().first)
        assertTrue(s.incoming(folders.cullMarks(), photoOf::get).isEmpty())
        // after it was applied in LightCraft, the edit records report it: no echo back
        assertFalse(s.noteLocal("drive.2", "reject", 0, now = 60))
        assertTrue(s.out.isEmpty())
    }

    @Test
    fun `the later change wins`() {
        val s = CullState(null)
        s.noteLocal("drive.1", "pick", 0, now = 100)
        val folders = AlbumFolders()
        folders.setFlag(listOf("drive.1"), CullFlag.REJECT, 200)
        assertFalse(s.putInto(folders))
        s.sent(folders)
        assertEquals(CullFlag.REJECT, folders.cullMarks().getValue("drive.1").flag)
        // the library's later Reject now comes to LightCraft
        assertEquals(1, s.incoming(folders.cullMarks(), photoOf::get).size)
    }

    @Test
    fun `a waiting change is not overwritten by an older library mark`() {
        val s = CullState(null)
        val folders = AlbumFolders()
        folders.setRating("drive.1", 2, 10)
        s.noteLocal("drive.1", "none", 5, now = 100)
        assertTrue(s.incoming(folders.cullMarks(), photoOf::get).isEmpty())
        assertTrue(s.putInto(folders))
        assertEquals(5, folders.cullMarks().getValue("drive.1").rating)
    }

    @Test
    fun `photos LightCraft doesn't have and empty marks are left out`() {
        val s = CullState(null)
        val folders = AlbumFolders()
        folders.setFlag(listOf("drive.9"), CullFlag.PICK, 10)
        folders.setFlag(listOf("drive.1"), CullFlag.PICK, 10)
        folders.setFlag(listOf("drive.1"), CullFlag.NONE, 20)
        assertTrue(s.incoming(folders.cullMarks(), photoOf::get).isEmpty())
    }

    @Test
    fun `kept on the phone`() {
        val f = tmp.newFile("cull.json").also { it.delete() }
        val s = CullState(f)
        assertTrue(s.fresh)
        s.noteLocal("drive.1", "reject", 1, now = 100)
        s.took(com.githin.nikontransfer.cloud.CullMark("drive.2", CullFlag.PICK, 4, modified = 50))
        s.save()
        val again = CullState(f)
        assertFalse(again.fresh)
        assertEquals(Mark("reject", 1, 100), again.out["drive.1"])
        assertEquals(Mark("pick", 4, 50), again.agreed["drive.2"])
        again.forget(listOf("drive.1", "drive.2"))
        assertTrue(again.out.isEmpty() && again.agreed.isEmpty())
    }
}
