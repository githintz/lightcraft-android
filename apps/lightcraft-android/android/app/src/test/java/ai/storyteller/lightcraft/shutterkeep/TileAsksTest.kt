package ai.storyteller.lightcraft.shutterkeep

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Pictures asked for by tiles on screen ([TileAsks]). */
class TileAsksTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fetched = CopyOnWriteArrayList<Int>()

    @After
    fun tearDown() = scope.cancel()

    private suspend fun until(what: () -> Boolean) = withTimeout(5_000) { while (!what()) delay(5) }

    @Test
    fun `a tile drawn again while its picture downloads gets it, fetched once`() = runBlocking {
        val arrives = CompletableDeferred<Unit>()
        val asks = TileAsks<Int>(scope, 2) { fetched += it; arrives.await(); true }
        val first = async { asks.ask(1) }
        until { fetched.size == 1 }
        // the grid is drawn again: the first tile's wait ends, a new one asks
        first.cancelAndJoin()
        val again = async { asks.ask(1) }
        delay(50)
        assertFalse(again.isCompleted)
        arrives.complete(Unit)
        assertTrue(withTimeout(5_000) { again.await() })
        assertEquals(listOf(1), fetched)
        until { !asks.busy }
    }

    @Test
    fun `tiles scrolled away before their turn aren't fetched`() = runBlocking {
        val arrives = CompletableDeferred<Unit>()
        val asks = TileAsks<Int>(scope, 1) { fetched += it; arrives.await(); true }
        val shown = async { asks.ask(1) }
        until { fetched.size == 1 }
        val passed = (2..50).map { async { asks.ask(it) } }
        delay(50)
        passed.forEach { it.cancelAndJoin() }
        val last = async { asks.ask(99) }
        delay(20)
        arrives.complete(Unit)
        assertTrue(withTimeout(5_000) { shown.await() && last.await() })
        assertEquals(listOf(1, 99), fetched)
    }

    @Test
    fun `a stalled download doesn't keep the others waiting`() = runBlocking {
        val never = CompletableDeferred<Unit>()
        val asks = TileAsks<Int>(scope, 1, slowMs = 100) { fetched += it; if (it == 1) never.await(); true }
        val stalled = async { asks.ask(1) }
        until { fetched.size == 1 }
        assertTrue(withTimeout(5_000) { asks.ask(2) })
        assertTrue(withTimeout(5_000) { asks.ask(3) })
        assertFalse(stalled.isCompleted)
        never.complete(Unit)
        assertTrue(withTimeout(5_000) { stalled.await() })
    }

    @Test
    fun `a failed fetch answers no, and asking again tries again`() = runBlocking {
        var tries = 0
        val asks = TileAsks<Int>(scope, 1) { if (++tries == 1) throw java.io.IOException("no connection"); true }
        assertFalse(withTimeout(5_000) { asks.ask(1) })
        assertTrue(withTimeout(5_000) { asks.ask(1) })
        assertFalse(asks.busy)
    }
}
