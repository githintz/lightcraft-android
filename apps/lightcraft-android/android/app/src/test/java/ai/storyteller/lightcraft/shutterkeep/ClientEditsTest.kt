package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.ClientAlbum
import com.githin.nikontransfer.cloud.ClientMade
import com.githin.nikontransfer.cloud.ClientPhoto
import com.githin.nikontransfer.cloud.ClientSettings
import com.githin.nikontransfer.cloud.ClientState
import com.githin.nikontransfer.cloud.ClientStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientEditsTest {
    private fun album(key: String, vararg photos: ClientPhoto, state: ClientState = ClientState.ACTIVE) =
        ClientAlbum(key, 1, ClientSettings("Dolomites", at = 1), ClientStatus(state, 1), photos.associateBy { it.id })

    private fun edit(device: String, at: Long, content: String = "c", edited: Boolean = true) =
        EditRecord("p", content, device, device, at, EditFields("""{"a":$at}""", 0, "none", null, edited), "1")

    @Test
    fun `only photos an open album still waits for are saved, the first asked for first`() {
        val a = album("a", ClientPhoto("p1", 20, null), ClientPhoto("p2", 10, "file"), ClientPhoto("p3", 5, null, on = false), ClientPhoto("p4", 10, null))
            .copy(made = mapOf("p4" to ClientMade("p4", 10, entry = "e4")))
        val b = album("b", ClientPhoto("p5", 7, null))
        val over = album("c", ClientPhoto("p6", 1, null), state = ClientState.ENDED)
        val jobs = ClientEditsWorker.waiting(listOf(a, b, over).associateBy { it.key })
        assertEquals(listOf("b" to "p5", "a" to "p1"), jobs.map { it.album to it.photo.id })
    }

    @Test
    fun `asked for again after its edit changed, a photo is saved again`() {
        val a = album("a", ClientPhoto("p", 30, null)).copy(made = mapOf("p" to ClientMade("p", 10, entry = "old")))
        assertEquals(1, ClientEditsWorker.waiting(mapOf("a" to a)).size)
    }

    @Test
    fun `the newest edit of the file as it is now counts`() {
        val records = listOf(edit("dev-a", 5), edit("dev-b", 9), edit("dev-c", 20, content = "older file"))
        assertEquals("dev-b", ClientEditsWorker.newest(records, "p", "c")?.device)
        assertNull("undone since", ClientEditsWorker.newest(records + edit("dev-d", 30, edited = false), "p", "c"))
        assertNull(ClientEditsWorker.newest(records, "another", "c"))
    }

    @Test
    fun `the variant shown in place of the photo is the one saved`() {
        val warm = VariantRecord("Warm", "", """{"w":1}""")
        val mono = VariantRecord("Mono", "", """{"m":1}""")
        val f = EditFields("""{"w":1}""", 0, "none", null, true, listOf(warm, mono), variant = "Warm", main = "Mono")
        assertEquals(mono.develop to "Mono", ClientEditsWorker.shown(f))
        assertEquals(f.develop to "Warm", ClientEditsWorker.shown(f.copy(main = null)))
        // one more edit asked for by its name
        assertEquals(f.develop to "Warm", ClientEditsWorker.shown(f, "Warm"))
        assertEquals(mono.develop to "Mono", ClientEditsWorker.shown(f, "Mono"))
        assertNull(ClientEditsWorker.shown(f, "Gone"))
        assertEquals(f.develop to null, ClientEditsWorker.shown(EditFields(f.develop, 0, "none", null, true)))
    }

    @Test
    fun `its note adds what was made and changes nothing else of the album`() {
        val a = album("a", ClientPhoto("p1", 20, null), ClientPhoto("p2", 20, null), ClientPhoto("p3", 20, null, on = false))
        val own = ClientEditsWorker.note(a, null, listOf(ClientMade("p1", 20, entry = "e1"), ClientMade("p3", 20, entry = "e3")))
        val next = ClientEditsWorker.note(a, own, listOf(ClientMade("p2", 20, error = "why")))
        assertEquals(setOf("p1", "p2"), next.made.keys)
        val merged = a.merge(ClientAlbum.decode(next.encode())!!)
        assertEquals(a, merged.copy(made = emptyMap()))
        assertEquals("e1", merged.sourceOf(merged.photos.getValue("p1")))
        assertEquals("why", merged.problem(merged.photos.getValue("p2")))
        assertFalse(merged.waiting(merged.photos.getValue("p2")))
        assertTrue(merged.active)
    }
}
