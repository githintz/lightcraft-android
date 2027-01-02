package ai.storyteller.lightcraft.shutterkeep

import android.app.NotificationManager
import android.content.Context
import android.os.PowerManager

/**
 * Keeps the phone from falling asleep while LightCraft works in the background: with the screen off
 * the processor stops between two network answers otherwise, and a merge of ten minutes took hours.
 */
internal object Awake {
    /** Longer than any one piece of work: given back by itself should it ever hang. */
    private const val MOST_MS = 60L * 60 * 1000

    suspend fun <T> during(context: Context, what: String, block: suspend () -> T): T {
        val lock = runCatching {
            context.applicationContext.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lightcraft:$what").apply { setReferenceCounted(false); acquire(MOST_MS) }
        }.getOrNull()
        try {
            return block()
        } finally {
            runCatching { lock?.release() }
        }
    }

    /** Whether Android lets LightCraft go on in the background as long as it takes ("Unrestricted" battery use). */
    fun unrestricted(context: Context): Boolean =
        runCatching { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(true)

    /**
     * Notifications of background work whose app was closed stay in the shade as they were. Called as
     * the app starts, when nothing works yet: what goes on then shows its own again.
     */
    fun clearLeftOver(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        for (id in WORKING) runCatching { nm.cancel(id) }
    }

    /** The ongoing notifications of every background work: saves, reading the library, merges, edits for client albums, looks, replacing files, search. */
    private val WORKING = listOf(5101, 5103, 5107, 5108, 5109, 5111, 5112)
}
