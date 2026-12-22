package ai.storyteller.lightcraft.shutterkeep

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pictures fetched because their tiles are on screen, [parallel] at a time, in [scope] (the app's,
 * not a tile's). Tiles come and go while a picture downloads (a scroll, the grid drawn again):
 * - asking for a picture already being fetched waits for that fetch, and gets its answer;
 * - one nobody waits for any more is dropped if it hasn't begun; begun, it is finished and kept;
 * - one that takes longer than [slowMs] stops holding its turn, so a stalled connection can't
 *   keep every other tile grey.
 */
class TileAsks<K : Any>(
    private val scope: CoroutineScope,
    private val parallel: Int,
    private val slowMs: Long = 15_000,
    private val fetch: suspend (K) -> Boolean,
) {
    private class Ask {
        val answer = CompletableDeferred<Boolean>()
        var waiting = 0
        var begun = false
    }

    private val asks = LinkedHashMap<K, Ask>()
    private var turns = 0

    /** Whether any tile waits for a picture (work in the background lets them go first). */
    val busy: Boolean get() = synchronized(this) { asks.isNotEmpty() }

    /** Fetch [key]'s picture, or wait for the fetch under way: whether it is on the phone now. */
    suspend fun ask(key: K): Boolean {
        val a = synchronized(this) { asks.getOrPut(key) { Ask() }.also { it.waiting++ } }
        begin()
        try {
            return a.answer.await()
        } finally {
            synchronized(this) { if (--a.waiting == 0 && !a.begun) asks.remove(key) }
        }
    }

    private fun begin() {
        while (true) {
            val (key, a) = synchronized(this) {
                if (turns >= parallel) return
                val next = asks.entries.firstOrNull { !it.value.begun } ?: return
                next.value.begun = true
                turns++
                next.key to next.value
            }
            var holding = true
            fun giveBack() {
                synchronized(this) { if (holding) { holding = false; turns-- } }
                begin()
            }
            val slow = scope.launch { delay(slowMs); giveBack() }
            scope.launch {
                var got = false
                try {
                    got = fetch(key)
                } catch (_: Exception) {
                    // (not now: the tile asks again)
                } finally {
                    slow.cancel()
                    synchronized(this@TileAsks) { asks.remove(key) }
                    a.answer.complete(got)
                    giveBack()
                }
            }
        }
    }
}
