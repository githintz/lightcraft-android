package ai.storyteller.lightcraft.shutterkeep

import com.githin.nikontransfer.cloud.ClientLook
import com.githin.nikontransfer.cloud.LookAnswer.Developed
import com.githin.nikontransfer.cloud.LookJob
import com.githin.nikontransfer.cloud.LookName
import com.githin.nikontransfer.cloud.LookQuestion
import com.githin.nikontransfer.cloud.LookRecipe
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LookDeskTest {
    @get:Rule val temp = TemporaryFolder()
    private val look = LookRecipe(ClientLook("Warm", """{"light":{"contrast":8.0}}""", 80), 2048, 85)
    private fun job(p: String, at: Long = 1, print: String = "x") = LookJob(p, at, print, "raw-$p")
    private fun get(j: LookJob) = LookQuestion.Get(j.photo, j.at, j.print)

    @Test
    fun `photos are done in the order asked for and handed over until they are off the list`() {
        val dir = temp.root.resolve("desk")
        val desk = LookDesk(dir)
        assertTrue(desk.next().isEmpty())
        assertEquals(Developed.UNKNOWN, desk.state(get(job("a"))).first.state)
        desk.take(LookQuestion.Develop(listOf(job("a"), job("b"), job("c")), mapOf("x" to look), mobile = true))
        assertEquals(listOf(job("a") to look, job("b") to look), desk.next(2))
        assertEquals(Developed.WORKING, desk.state(get(job("a"))).first.state)
        desk.done(job("a"), byteArrayOf(1, 2, 3))
        desk.failed(job("b"), "why")
        // (as after LightCraft was closed)
        val again = LookDesk(dir)
        assertTrue(again.asked().mobile)
        val (a, file) = again.state(get(job("a")))
        assertEquals(Developed.READY to 3L, a.state to a.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), file!!.readBytes())
        assertEquals("why", again.state(get(job("b"))).first.error)
        assertEquals(listOf("c"), again.next(5).map { it.first.photo })

        // asked again without a, and for b anew
        again.take(LookQuestion.Develop(listOf(job("b", at = 2), job("c")), mapOf("x" to look)))
        assertNull(again.state(get(job("a"))).second)
        assertEquals(listOf("b", "c"), again.next(5).map { it.first.photo })
        // one developed for a list that is gone isn't kept
        again.done(job("a"), byteArrayOf(9))
        assertEquals(Developed.UNKNOWN, again.state(get(job("a"))).first.state)
        again.take(LookQuestion.Develop(emptyList(), emptyMap()))
        assertFalse(dir.exists())
    }

    @Test
    fun `of a large collection the favourites, some of the user's and all of LightCraft's are listed`() {
        val all = (1..30).map { LookName("lc.$it", "L$it", "Film", favorite = it == 7, own = true) } + (1..5000).map { LookName("u$it", "U$it", "Pack", favorite = it == 4999) }
        val n = Looks.listed(all, max = 100)
        assertEquals(100, n.looks.size)
        assertEquals(5030 - 100, n.more)
        assertEquals(listOf("lc.7", "u4999", "u1"), n.looks.take(3).map { it.id })
        assertEquals(30, n.looks.count { it.own })
        assertEquals(0, Looks.listed(all.take(40)).more)
    }

    @Test
    fun `the size and quality go into the export`() {
        assertEquals("""{"format":"jpeg","quality":85,"longEdge":2048}""", Looks.options(look))
        assertEquals("""{"format":"jpeg","quality":92}""", Looks.options(LookRecipe(look.look, null, 92)))
    }
}
