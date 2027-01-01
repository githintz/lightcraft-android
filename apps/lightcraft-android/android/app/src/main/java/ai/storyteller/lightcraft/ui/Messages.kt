package ai.storyteller.lightcraft.ui

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/** How long the app's messages stay (ms). */
internal object Messages {
    /** One with something to tap ("Undo") stays at least so long when another one comes. */
    const val ACTION_LEAST = 4_000L
    private const val ACTION = 8_000L

    /** As long as it takes to read: 2 seconds for a few words, 6 at most; one with something to tap, 8. */
    fun time(m: UiMessage): Long = if (m.action != null) ACTION else (1_000L + m.text.length * 50L).coerceIn(2_000L, 6_000L)
}

/**
 * Shows the messages coming in, one at a time, each for its [time]: a new one takes the place of the one on
 * screen, so several quick ones never queue up for half a minute. [show] shows one until it is closed or
 * cancelled. Ends with the channel.
 */
internal suspend fun showMessages(messages: ReceiveChannel<UiMessage>, time: (UiMessage) -> Long, show: suspend (UiMessage) -> Unit): Unit = coroutineScope {
    var next: UiMessage? = null
    while (true) {
        val m = next ?: try { messages.receive() } catch (_: ClosedReceiveChannelException) { break }
        next = null
        val showing = async(start = CoroutineStart.UNDISPATCHED) { withTimeoutOrNull(time(m)) { show(m) } }
        val least = if (m.action == null) null else async { withTimeoutOrNull(Messages.ACTION_LEAST) { showing.await() } }
        next = select {
            showing.onAwait { null }
            messages.onReceiveCatching { it.getOrNull() }
        }
        // (a last message without a next one stays its time)
        if (next != null) {
            least?.await()
            showing.cancel()
        } else {
            showing.await()
        }
        least?.cancel()
    }
}
