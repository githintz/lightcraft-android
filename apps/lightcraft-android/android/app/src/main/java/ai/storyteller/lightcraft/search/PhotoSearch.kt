package ai.storyteller.lightcraft.search

import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.shutterkeep.CloudLibrary
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/**
 * Finding photos by words, all on the phone: the model's files ([SearchFiles]), what it saw in each
 * photo ([SeenList], filled by [LookWorker]) and what words are nearest to.
 */
object PhotoSearch {
    private const val TAG = "PhotoSearch"

    /** Why nothing is being done though there is something to do. */
    enum class Wait { CHARGER, WIFI, NETWORK, COOLER }

    data class State(
        val on: Boolean = false,
        /** Everything is downloaded. */
        val ready: Boolean = false,
        /** Bytes of the download here so far (0 before it began), while it isn't. */
        val got: Long = 0,
        /** Photos looked at, of all that can be. */
        val seen: Int = 0,
        val of: Int = 0,
        val working: Boolean = false,
        val paused: Boolean = false,
        val waits: Wait? = null,
        val problem: String? = null,
        /** The offer on the search page was put away. */
        val offered: Boolean = false,
        val onlyCharging: Boolean = true,
        val inLibrary: Boolean = true,
    ) {
        /** Words can be looked for now, in the photos seen so far. */
        val usable: Boolean get() = on && ready && seen > 0
        val done: Boolean get() = ready && of > 0 && seen >= of
    }

    private val state = MutableStateFlow(State())
    @Volatile private var loaded = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun prefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences("photo_search", Context.MODE_PRIVATE)

    fun state(context: Context): StateFlow<State> {
        if (!loaded) synchronized(this) {
            if (!loaded) {
                val p = prefs(context)
                state.value = State(
                    on = p.getBoolean("on", false), ready = SearchFiles.ready(context), got = SearchFiles.here(context),
                    seen = p.getInt("seen", 0), of = p.getInt("of", 0), paused = p.getBoolean("paused", false),
                    offered = p.getBoolean("offered", false), onlyCharging = p.getBoolean("onlyCharging", true), inLibrary = p.getBoolean("inLibrary", true),
                )
                loaded = true
            }
        }
        return state.asStateFlow()
    }

    fun now(context: Context): State = state(context).value

    internal fun update(context: Context, change: (State) -> State) {
        state(context)
        val before = state.value
        state.update(change)
        val s = state.value
        if (s.copy(got = 0, working = false, waits = null, problem = null) == before.copy(got = 0, working = false, waits = null, problem = null)) return
        prefs(context).edit().putBoolean("on", s.on).putInt("seen", s.seen).putInt("of", s.of).putBoolean("paused", s.paused)
            .putBoolean("offered", s.offered).putBoolean("onlyCharging", s.onlyCharging).putBoolean("inLibrary", s.inLibrary).apply()
    }

    fun turn(context: Context, on: Boolean) {
        update(context) { it.copy(on = on, offered = true, paused = false, problem = null) }
        if (on) LookWorker.start(context) else {
            LookWorker.stop(context)
            closeWords()
        }
    }

    fun putAway(context: Context) = update(context) { it.copy(offered = true) }

    fun pause(context: Context, on: Boolean) {
        update(context) { it.copy(paused = on, problem = null) }
        if (on) LookWorker.stop(context) else LookWorker.start(context)
    }

    fun setOnlyCharging(context: Context, on: Boolean) {
        update(context) { it.copy(onlyCharging = on) }
        LookWorker.start(context)
    }

    fun setInLibrary(context: Context, on: Boolean) {
        update(context) { it.copy(inLibrary = on) }
        if (on) LookWorker.start(context)
    }

    /** New photos may have come: they are looked at. */
    fun nudge(context: Context) {
        val s = now(context)
        if (s.on && !s.paused) LookWorker.start(context, now = false)
    }

    /** The files and the list gone from this phone (the library keeps its packs), and searching by words off. */
    suspend fun forget(context: Context) {
        update(context) { it.copy(on = false, offered = true, paused = false) }
        LookWorker.stop(context)
        LookWorker.running.withLock {
            withContext(Dispatchers.IO) {
                closeWords()
                synchronized(this@PhotoSearch) {
                    list?.close()
                    list = null
                    SearchFiles.dir(context).deleteRecursively()
                }
                prefs(context).edit().remove("packs").apply()
            }
        }
        update(context) { it.copy(ready = false, got = 0, seen = 0, of = 0, waits = null, problem = null) }
    }

    @Volatile private var list: SeenList? = null

    fun list(context: Context): SeenList = list ?: synchronized(this) {
        list ?: run {
            SearchFiles.dir(context).mkdirs()
            SeenList(SearchFiles.list(context)).also { list = it }
        }
    }

    /** The packs of the library whose rows are here. */
    internal fun packs(context: Context): Set<String> = prefs(context).getStringSet("packs", null)?.toSet().orEmpty()
    internal fun keepPacks(context: Context, ids: Set<String>) = prefs(context).edit().putStringSet("packs", ids).apply()

    /** What [p] is known by in the list: its file's content id, or (not in the library) a name of its own on this phone. */
    fun keyOf(context: Context, p: PhotoInfo): String = CloudLibrary.records(context).forPhoto(p.id.toLong())?.content?.takeIf { it.length == 64 } ?: ownKey(p)

    fun ownKey(p: PhotoInfo): String =
        MessageDigest.getInstance("SHA-256").digest("here|${p.id}|${p.fileName}|${p.captured}".toByteArray()).joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------------------------- words

    private val reading = Mutex()
    private var reader: WordReader? = null
    private var closing: Job? = null
    private val known = object : LinkedHashMap<String, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, FloatArray>?) = size > 40
    }

    /** What the model makes of [words]. It stays open for a while, for the next ones. */
    suspend fun words(context: Context, words: String): FloatArray = reading.withLock {
        val key = words.lowercase().trim().replace(Regex("\\s+"), " ")
        known[key]?.let { return@withLock it }
        closing?.cancel()
        withContext(Dispatchers.Default) {
            val r = reader ?: WordReader(SearchFiles.file(context, SearchFiles.WORDS), SearchFiles.file(context, SearchFiles.PIECES), threads()).also { reader = it }
            Vectors.unit(r.read(key)).also { known[key] = it }
        }.also { later() }
    }

    /** Open it before the first word is sent (the search page came up). */
    fun warmUp(context: Context) {
        if (!now(context).usable) return
        scope.launch { runCatching { words(context, "photo") }.onFailure { Log.w(TAG, "words: $it") } }
    }

    private fun later() {
        closing = scope.launch {
            delay(CLOSE_AFTER_MS)
            closeNow()
        }
    }

    private suspend fun closeNow() = reading.withLock {
        reader?.close()
        reader = null
    }

    /** Give its memory back (the phone runs short, or it isn't needed any more). */
    fun closeWords() {
        scope.launch { closeNow() }
    }

    internal fun threads() = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)

    private const val CLOSE_AFTER_MS = 90_000L
}
