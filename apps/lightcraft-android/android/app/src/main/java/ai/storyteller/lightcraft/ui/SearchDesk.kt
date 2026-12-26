package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.engine.AppLog
import ai.storyteller.lightcraft.search.PhotoSearch
import ai.storyteller.lightcraft.search.SearchAsk
import ai.storyteller.lightcraft.search.SeenList
import ai.storyteller.lightcraft.shutterkeep.PhotoStacks
import ai.storyteller.lightcraft.shutterkeep.SkAlbums
import ai.storyteller.lightcraft.shutterkeep.SkTrip
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

/** What a search shows besides its photos. */
class SearchResult(
    /** What was typed, as it was read; and the words this is for (what is typed next may not be found yet). */
    val typed: String = "",
    val ask: SearchAsk = SearchAsk(),
    /** Trips, days and cameras called that. */
    val names: LibraryFound? = null,
    /** The trips the photos found are from. */
    val trips: List<Pair<SkTrip, Int>> = emptyList(),
    /** The words were looked for in the pictures (not only among names). */
    val looked: Boolean = false,
    val problem: String? = null,
)

/**
 * The search page's state: what is typed, what narrows it, and what was found, which the grid shows
 * as a view of its own (kind `found`). [vm] keeps the photos, the filter and the choice of photos.
 */
class SearchDesk(private val context: Context, private val vm: AppViewModel, private val scope: CoroutineScope) {
    var text by mutableStateOf("")
        private set

    /** A trip chosen to look in (by its id). */
    var trip by mutableStateOf<String?>(null)
        private set

    /** Times and trips read from the words but taken away again. */
    private var off by mutableStateOf<Set<String>>(emptySet())
    var newestFirst by mutableStateOf(false)
        private set

    /** The photo others like it are looked for (null: looking by words). */
    var like by mutableStateOf<PhotoInfo?>(null)
        private set
    var result by mutableStateOf(SearchResult())
        private set
    var busy by mutableStateOf(false)
        private set

    private class Back(val view: LibraryView, val filter: LibraryFilter, val tab: String)

    private var back: Back? = null

    /** The page of words is under the photos like one. */
    private var words = false
    private var job: Job? = null

    val open: Boolean get() = vm.view.kind == "found"

    /** Nothing asked: the page shows what can be. */
    val empty: Boolean get() = like == null && text.isBlank() && trip == null && !vm.filter.active

    /** Open the search page, in [trip] when it was opened from one. */
    fun open(trip: SkTrip? = null) {
        text = ""
        this.trip = trip?.id
        off = emptySet()
        newestFirst = false
        like = null
        words = true
        result = SearchResult()
        show()
        PhotoSearch.warmUp(context)
    }

    private fun show() {
        if (!open) back = Back(vm.view, vm.filter, vm.homeTab)
        vm.showView(LibraryView("found", "Search"))
    }

    /** One step back: from photos like one to the words, else out of the search. */
    fun close() {
        if (like != null && words) {
            vm.endSelecting()
            like = null
            trip = null
            vm.updateFilter(LibraryFilter())
            return
        }
        job?.cancel()
        val b = back
        back = null
        like = null
        vm.leaveSearch(b?.view ?: LibraryView.ALL, b?.filter, b?.tab ?: "photos")
    }

    fun type(s: String) {
        text = s
        // (a date or trip taken away is back when the words change)
        off = off.filterTo(HashSet()) { s.contains(it, ignoreCase = true) }
        again(TYPING_MS)
    }

    /** A suggestion or an earlier search tapped. */
    fun ask(s: String) {
        text = s
        off = emptySet()
        keep()
        again(0)
    }

    fun keep() {
        if (text.isNotBlank()) vm.keepSearch(text.trim())
    }

    fun drop(name: String) {
        off = off + name
        again(0)
    }

    fun lookIn(id: String?) {
        trip = id
        again(0)
    }

    fun order(newest: Boolean) {
        newestFirst = newest
        again(0)
    }

    /** Photos like [p]. */
    fun alike(p: PhotoInfo) {
        if (!open) words = false
        vm.endSelecting()
        like = p
        trip = null
        if (open) vm.updateFilter(LibraryFilter()) else show()
        again(0)
    }

    /** More photos were looked at, or the words changed: looked for again. */
    fun again(after: Long = 0) {
        if (!open) return
        job?.cancel()
        job = scope.launch {
            if (after > 0) delay(after)
            vm.makeGrid()
        }
    }

    // --------------------------------------------------------------------------------- the finding

    /** The places of the photos in the list, kept while neither changes. */
    private class Places(val of: List<PhotoInfo>, val version: Int, val rows: Map<ULong, Int>)

    private var places: Places? = null
    private class Kept(val key: String, val version: Int, val fits: FloatArray, val mean: Float, val spread: Float)

    private var kept: Kept? = null

    private suspend fun fits(whole: List<PhotoInfo>, key: String, to: suspend () -> FloatArray): FoundPlan.Fits {
        val list = PhotoSearch.list(context)
        val version = list.version
        val at = places?.takeIf { it.of === whole && it.version == version } ?: Places(whole, version, places(whole, list)).also { places = it }
        val k = kept?.takeIf { it.key == key && it.version == version } ?: run {
            val f = list.fits(to())
            val (mean, spread) = SeenList.meanAndSpread(f)
            Kept(key, version, f, mean, spread).also { kept = it }
        }
        return FoundPlan.Fits(k.mean, k.spread) { id -> at.rows[id]?.let(k.fits::getOrNull) }
    }

    private fun places(whole: List<PhotoInfo>, list: SeenList): Map<ULong, Int> {
        val out = HashMap<ULong, Int>(whole.size * 2)
        for (p in whole) list.rowOf(PhotoSearch.keyOf(context, p)).let { if (it >= 0) out[p.id] = it }
        return out
    }

    /** What the grid shows of [list], the library's photos ([whole]: all of them), and what goes with it. */
    internal suspend fun find(list: List<PhotoInfo>, whole: List<PhotoInfo>, stacks: PhotoStacks, filter: LibraryFilter, albums: SkAlbums?, cameras: List<Pair<String, Int>>): Pair<LibraryGrid, SearchResult> {
        val typed = text.trim()
        val source = like
        val inTrip = trip
        val taken = off
        val newest = newestFirst
        val usable = PhotoSearch.now(context).usable
        busy = usable && (typed.isNotEmpty() || source != null)
        try {
            return withContext(Dispatchers.Default) {
                val ask = if (source != null) SearchAsk() else SearchAsk.read(typed, albums?.trips.orEmpty().map { it.id to it.name }, LocalDate.now(), taken)
                val ids = (inTrip ?: ask.trip)?.let { albums?.trip(it) }?.photos
                val f = if (ask.from != null && filter.from == null && filter.until == null) filter.copy(from = ask.from.toString(), until = ask.until.toString()) else filter
                val base = LibraryPlan.make(LibraryView("found", "Search", photoIds = ids?.mapTo(HashSet()) { it.toULong() }), list, stacks, f, GridOrder(headings = "none"), albums)
                if (source != null) {
                    val fits = fits(whole, "photo ${source.id}") {
                        val l = PhotoSearch.list(context)
                        val row = l.rowOf(PhotoSearch.keyOf(context, source))
                        if (row < 0) throw NotSeen()
                        l.vector(row)
                    }
                    val tile = base.under[source.id]?.let { base.under[it] ?: it } ?: source.id
                    val g = FoundPlan.alike(base, tile, fits)
                    return@withContext g to SearchResult(looked = true, trips = FoundPlan.trips(g, albums))
                }
                val names = if (typed.isEmpty()) null else LibrarySearch.find(typed, albums, whole, cameras)
                if (ask.words.isEmpty()) {
                    // nothing asked at all: the page's suggestions
                    val g = if (typed.isEmpty() && inTrip == null && !filter.active) LibraryGrid(base.of, emptyList(), emptyList(), emptyMap(), emptyMap(), emptyMap(), MarkCounts()) else FoundPlan.all(base)
                    return@withContext g to SearchResult(typed, ask, names, FoundPlan.trips(g, albums), looked = true)
                }
                val named = LibrarySearch.called(ask.words, whole)
                val look = usable && !SearchAsk.isFileName(ask.words)
                val fits = if (look) fits(whole, "words " + ask.words.lowercase()) { PhotoSearch.words(context, ask.words) } else null
                val g = FoundPlan.words(base, ask.words, fits, named, newest)
                g to SearchResult(typed, ask, names, FoundPlan.trips(g, albums), looked = look)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSeen) {
            return nothing() to SearchResult(problem = "LightCraft hasn't looked at this photo yet.")
        } catch (e: Throwable) {
            // (also a model the phone has no memory for)
            AppLog.pictures.note("search by words: $e")
            return nothing() to SearchResult(typed, problem = "It couldn't look just now: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            busy = false
        }
    }

    private class NotSeen : Exception()

    private fun nothing() = LibraryGrid(vm.view.key, emptyList(), emptyList(), emptyMap(), emptyMap(), emptyMap(), MarkCounts())

    internal fun show(r: SearchResult) {
        result = r
    }

    private companion object {
        /** After the last letter: a word half typed isn't looked for. */
        const val TYPING_MS = 280L
    }
}
