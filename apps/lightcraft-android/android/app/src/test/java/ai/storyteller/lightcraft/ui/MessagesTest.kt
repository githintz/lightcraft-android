package ai.storyteller.lightcraft.ui

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How long messages stay, and what a new one does to the one on screen. */
class MessagesTest {
    private class Seen(val text: String, val ms: Long)

    /** Sends [texts] (text, pause after it) and returns what was shown and for how long; "!" ends one with something to tap. */
    private fun run(time: Long, texts: List<Pair<String, Long>>, closes: (String) -> Long? = { null }): List<Seen> = runBlocking {
        val seen = ArrayList<Seen>()
        val c = Channel<UiMessage>(Channel.BUFFERED)
        val job = launch {
            showMessages(c, { time }) { m ->
                val at = System.nanoTime()
                try {
                    closes(m.text)?.let { delay(it) } ?: awaitCancellation()
                } finally {
                    seen += Seen(m.text, (System.nanoTime() - at) / 1_000_000)
                }
            }
        }
        for ((t, pause) in texts) {
            c.send(if (t.endsWith("!")) UiMessage(t, "Undo") {} else UiMessage(t))
            delay(pause)
        }
        c.close()
        job.join()
        seen
    }

    @Test
    fun `a new message takes the place of the one on screen`() {
        val seen = run(600, listOf("one" to 100L, "two" to 100L, "three" to 0L))
        assertEquals(listOf("one", "two", "three"), seen.map { it.text })
        assertTrue("${seen[0].ms}", seen[0].ms < 400)
        assertTrue("${seen[1].ms}", seen[1].ms < 400)
        assertTrue("${seen[2].ms}", seen[2].ms in 500..1_500)
    }

    @Test
    fun `one that is closed makes room at once`() {
        val seen = run(5_000, listOf("one" to 200L, "two" to 0L)) { 50L }
        assertEquals(listOf("one", "two"), seen.map { it.text })
        assertTrue(seen.all { it.ms < 1_000 })
    }

    @Test
    fun `what can be tapped stays long enough to be tapped`() {
        val seen = run(5_000, listOf("gone!" to 50L, "other" to 0L)) { if (it == "other") 10L else null }
        assertTrue("${seen[0].ms}", seen[0].ms >= Messages.ACTION_LEAST - 200)
    }

    @Test
    fun `a few words stay two seconds and a long text as long as it takes to read`() {
        assertEquals(2_000L, Messages.time(UiMessage("Auto settings")))
        assertEquals(6_000L, Messages.time(UiMessage("x".repeat(400))))
        assertTrue(Messages.time(UiMessage("Deleted", "Undo") {}) > 6_000L)
    }
}
