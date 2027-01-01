package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.shutterkeep.HandMerge
import ai.storyteller.lightcraft.shutterkeep.MergeFit
import ai.storyteller.lightcraft.shutterkeep.MergeWant
import ai.storyteller.lightcraft.shutterkeep.PhotoStacks
import ai.storyteller.lightcraft.shutterkeep.StackMerge
import ai.storyteller.lightcraft.shutterkeep.StackPending
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.githin.nikontransfer.cloud.AutoMerge
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.MergeChoice
import com.githin.nikontransfer.cloud.MergeChoices
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.Closeable
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/** Where merges by hand come from and go to ([HandMerge]; a stand-in when screens are drawn for a test). */
interface MergeSource {
    suspend fun offer(photos: Collection<Long>): MergeChoices?
    suspend fun choose(photos: Collection<Long>, around: Collection<Long>): HandMerge.Chosen
    suspend fun again(key: String): HandMerge.Chosen
    fun table(): Table
    fun merged(photos: Collection<Long>, hdr: Boolean): List<StackMerge>
    fun start(c: HandMerge.Chosen, shots: List<HandMerge.Shot>, how: MergeChoices, onServer: Boolean, preview: ByteArray?, note: String?)
    fun stop(key: String)
    fun retry(key: String)
    fun undo(m: StackMerge)

    interface Table : Closeable {
        suspend fun look(shots: List<HandMerge.Shot>, how: MergeChoices, removed: Boolean): HandMerge.Look
    }

    class Library(private val app: Context) : MergeSource {
        override suspend fun offer(photos: Collection<Long>) = HandMerge.offer(app, photos)
        override suspend fun choose(photos: Collection<Long>, around: Collection<Long>) = HandMerge.choose(app, photos, around)
        override suspend fun again(key: String) = HandMerge.again(app, key)
        override fun table() = HandMerge.Table(app).let { t ->
            object : Table {
                override suspend fun look(shots: List<HandMerge.Shot>, how: MergeChoices, removed: Boolean) = t.look(shots, how, removed)
                override fun close() = t.close()
            }
        }
        override fun merged(photos: Collection<Long>, hdr: Boolean) = HandMerge.merged(photos, hdr)
        override fun start(c: HandMerge.Chosen, shots: List<HandMerge.Shot>, how: MergeChoices, onServer: Boolean, preview: ByteArray?, note: String?) = HandMerge.start(app, c.album, shots, how, onServer, preview, note)
        override fun stop(key: String) = HandMerge.stop(app, key)
        override fun retry(key: String) = HandMerge.retry(app, key)
        override fun undo(m: StackMerge) = HandMerge.undo(app, m)
    }
}

/** The page where chosen photos are merged: which of them, to what and how, and how it would look. */
class MergePageState(internal val table: MergeSource.Table, /** The merge that is made again; null: photos chosen just now. */ val again: StackMerge?) {
    var chosen by mutableStateOf<HandMerge.Chosen?>(null)
        internal set
    /** Why there is nothing to choose here at all. */
    var refused by mutableStateOf<String?>(null)
        internal set
    /** Every photo on the page, and those left out (by entry). */
    var shots by mutableStateOf<List<HandMerge.Shot>>(emptyList())
        internal set
    var out by mutableStateOf<Set<String>>(emptySet())
        internal set
    /** Shots of the bracket not chosen, until that is answered. */
    var missing by mutableStateOf<List<HandMerge.Shot>>(emptyList())
        internal set
    var want by mutableStateOf(MergeWant.HDR)
        internal set
    var movement by mutableStateOf(AutoMerge.LOW)
        internal set
    var showRemoved by mutableStateOf(false)
        internal set
    var shape by mutableStateOf("auto")
        internal set
    var edges by mutableStateOf(MergeSet.CROP)
        internal set
    var onServer by mutableStateOf(false)
        internal set

    var look by mutableStateOf<HandMerge.Look?>(null)
        internal set
    var making by mutableStateOf(true)
        internal set
    var problem by mutableStateOf<String?>(null)
        internal set
    /** Something that may work a moment later (no connection). */
    var hitch by mutableStateOf(false)
        internal set
    /** The middle shot is shown instead of the merge. */
    var comparing by mutableStateOf(false)
    /** A panorama as high as its place, to look along. */
    var large by mutableStateOf(false)
    /** The question before a merge is replaced. */
    var asking by mutableStateOf<Question?>(null)

    class Question(val title: String, val text: String, val yes: String)

    /** The last look without marks, and what it is of: it goes with the merge. */
    internal var clean: Pair<String, HandMerge.Look>? = null
    internal var job: Job? = null
    /** What was tapped while the photos were still being looked at: it stays as tapped ("want", "shape"…). */
    internal val tapped = HashSet<String>()

    val used: List<HandMerge.Shot> get() = shots.filter { it.entry !in out }
    val brackets: Int get() = MergeFit.bracket(used.map { it.how })
    val wide: Boolean get() = want != MergeWant.HDR
    val ready: Boolean get() = chosen != null && !making && problem == null

    val how: MergeChoices
        get() = MergeChoices(
            if (wide) MergeKind.PANORAMA else MergeKind.HDR,
            if (want == MergeWant.HDR_PANORAMA) brackets else 0,
            if (want == MergeWant.PANORAMA) AutoMerge.LOW else movement,
            shape, edges,
        )

    internal val print: String get() = how.let { h -> (used.map { it.entry } + listOf(h.kind.tag, "${h.bracket}", h.movement) + if (wide) listOf(shape, edges) else emptyList()).joinToString(",") }

    /** Each shot's exposure against the middle one, by entry. */
    val stops: Map<String, String> get() = shots.map { it.entry }.zip(MergeChoice.stops(shots.map { it.how })).mapNotNull { (e, s) -> s?.let { e to it } }.toMap()
}

/** What the library's screens know and do about merges by hand. */
class MergeDesk(private val vm: AppViewModel, private val scope: CoroutineScope, private val say: (String, String?, (() -> Unit)?) -> Unit, var source: MergeSource) {
    var page by mutableStateOf<MergePageState?>(null)
        private set

    /** What the chosen photos would make, when they belong together: offered over the grid. */
    var offer by mutableStateOf<MergeChoices?>(null)
        private set
    private var offered: Job? = null

    /** The merge whose progress is looked at. */
    var status by mutableStateOf<String?>(null)
    var pending by mutableStateOf<List<StackPending>>(emptyList())
        private set

    /** The merge asked about before it is undone. */
    var undoing by mutableStateOf<StackMerge?>(null)

    fun canMerge(): Boolean = vm.linkedLibrary && !vm.onDevice && vm.view.kind != "deleted" && vm.selected.size > 1

    /** The choice of photos changed: whether they belong together, once a finger has come to rest. */
    fun consider(photos: Set<ULong>) {
        offered?.cancel()
        offer = null
        if (!canMerge()) return
        offered = scope.launch {
            delay(350)
            val list = vm.photos.filter { it.id in photos }
            if (list.size != photos.size || !close(list)) return@launch
            offer = source.offer(photos.map { it.toLong() })
        }
    }

    /** Taken within a short while of each other (nothing is read of photos that weren't). */
    private fun close(list: List<PhotoInfo>): Boolean {
        if (list.size !in 2..MOST) return false
        val at = list.map { taken(it) ?: return false }.sorted()
        return at.zipWithNext().all { (a, b) -> ChronoUnit.SECONDS.between(a, b) <= GAP_S }
    }

    private fun taken(p: PhotoInfo): LocalDateTime? = p.captured?.let { runCatching { LocalDateTime.parse(it.take(19)) }.getOrNull() }

    /** The photos taken just before and after [list], where shots of its bracket may be. */
    private fun around(list: List<PhotoInfo>): List<Long> {
        val at = list.mapNotNull(::taken).ifEmpty { return emptyList() }
        val from = at.min().minusSeconds(NEAR_S)
        val to = at.max().plusSeconds(NEAR_S)
        val ids = list.mapTo(HashSet()) { it.id }
        return vm.photos.filter { it.id !in ids && taken(it)?.let { t -> t >= from && t <= to } == true }.take(MOST).map { it.id.toLong() }
    }

    /** The page for the photos chosen in the grid. */
    fun open() {
        val list = vm.photos.filter { it.id in vm.selected }
        open(null, offer) { source.choose(list.map { it.id.toLong() }, around(list)) }
    }

    fun makeAgain(m: StackMerge) = open(m) { source.again(m.key) }

    /** [likely]: what the photos seem to make, shown until they have been looked at. */
    private fun open(again: StackMerge?, likely: MergeChoices? = null, read: suspend () -> HandMerge.Chosen) {
        page?.let(::shut)
        val p = MergePageState(source.table(), again)
        likely?.let { p.want = MergeFit.want(it) }
        page = p
        p.job = scope.launch {
            try {
                val c = read()
                p.shots = c.shots
                p.missing = c.missing
                (c.last ?: c.fits)?.let {
                    if ("want" !in p.tapped) p.want = MergeFit.want(it)
                    if ("shape" !in p.tapped) p.shape = it.shape
                    if ("edges" !in p.tapped) p.edges = it.edges
                    if ("movement" !in p.tapped) p.movement = it.movement
                }
                p.chosen = c
                refresh(p, 0)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                p.making = false
                p.refused = plain(e)
            }
        }
    }

    private fun plain(e: Exception) = when (e) {
        is HandMerge.Refused -> e.message
        is CloudException.Transient, is java.io.IOException -> "Your library can't be reached. Check your connection."
        else -> e.message
    } ?: "These photos couldn't be read."

    /** The preview made again for what is chosen now. */
    private fun refresh(p: MergePageState, after: Long = 120) {
        p.job?.cancel()
        p.comparing = false
        p.hitch = false
        p.problem = MergeFit.problem(p.want, p.used.map { it.how })
        if (p.problem != null) {
            p.making = false
            return
        }
        p.making = true
        p.job = scope.launch {
            delay(after)
            val print = p.print
            val marks = p.showRemoved && p.want == MergeWant.HDR && p.movement != AutoMerge.NONE
            try {
                val made = p.clean?.takeIf { it.first == print && !marks }?.second ?: p.table.look(p.used, p.how, marks)
                if (!marks) p.clean = print to made
                p.look = made
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                p.hitch = e !is HandMerge.Refused
                p.problem = plain(e)
            }
            p.making = false
        }
    }

    fun tryAgain(p: MergePageState) = if (p.chosen == null) p.again?.let(::makeAgain) ?: open() else refresh(p, 0)

    fun toggle(p: MergePageState, s: HandMerge.Shot) {
        p.out = if (s.entry in p.out) p.out - s.entry else p.out + s.entry
        refresh(p, 400)
    }

    fun want(p: MergePageState, w: MergeWant) { p.want = w; changed(p, "want") }
    fun movement(p: MergePageState, m: String) { p.movement = m; changed(p, "movement") }
    fun showRemoved(p: MergePageState, on: Boolean) { p.showRemoved = on; changed(p, "showRemoved") }
    fun shape(p: MergePageState, s: String) { p.shape = s; changed(p, "shape") }
    fun edges(p: MergePageState, e: String) { p.edges = e; changed(p, "edges") }

    /** A choice was tapped. Before the photos are known there is nothing to preview: the look at them goes on (it was cancelled here, for good). */
    private fun changed(p: MergePageState, what: String) {
        if (p.chosen == null) p.tapped += what else refresh(p)
    }
    fun onServer(p: MergePageState, on: Boolean) { p.onServer = on }

    /** The shots left out by mistake: with ([all]) or without them. */
    fun missing(p: MergePageState, all: Boolean) {
        if (all) {
            p.shots = (p.shots + p.missing).sortedWith { a, b -> com.githin.nikontransfer.cloud.MergeFinder.ORDER.compare(a.how, b.how) }
        }
        p.missing = emptyList()
        if (all) refresh(p, 0)
    }

    fun close() {
        page?.let(::shut)
        page = null
    }

    private fun shut(p: MergePageState) {
        p.job?.cancel()
        p.table.close()
    }

    /** Merge tapped: asks first when a merge would be replaced. */
    fun merge(p: MergePageState) {
        if (!p.ready) return
        val c = p.chosen ?: return
        val photos = p.used.map { it.photo }
        val over = source.merged(photos, !p.wide)
        if (over.isEmpty()) return go(p, c)
        scope.launch {
            val edited = over.any { vm.photoInfo(it.photo.toULong())?.edited == true }
            val name = if (p.wide) "panorama" else "HDR"
            val edit = if (edited) ", together with your edit of it" else ""
            val n = photos.size
            p.asking = if (p.again != null && over.all { it.key == p.again.key }) MergePageState.Question(
                "Make this $name again?",
                "The new one takes the place of the old one, which goes to the trash$edit. Your $n photos stay as they are.",
                "Make it again",
            ) else MergePageState.Question(
                "Replace the $name you have?",
                (over.singleOrNull()?.let { "Some of these photos are already in ${if (p.wide) "a" else "an"} $name of ${it.count}." } ?: "Some of these photos are already in ${over.size} merges.") +
                    " ${if (over.size == 1) "It stays" else "They stay"} until the new one is saved, then ${if (over.size == 1) "it goes" else "they go"} to the trash$edit. Your photos stay as they are.",
                "Replace it",
            )
        }
    }

    fun replace(p: MergePageState) {
        p.asking = null
        p.chosen?.let { go(p, it) }
    }

    private fun go(p: MergePageState, c: HandMerge.Chosen) {
        val clean = p.clean?.takeIf { it.first == p.print }?.second
        val key = MergeSet.keyOf(p.how.kind, p.used.map { it.entry })
        source.start(c, p.used, p.how, p.onServer && c.server == HandMerge.Server.READY, clean?.jpeg, clean?.note)
        close()
        vm.endSelecting()
        if (vm.editor != null) vm.closeEditor()
        say("Merging. You can go on working.", "Stop") { source.stop(key) }
    }

    fun stop(key: String) {
        status = null
        val was = pending.firstOrNull { it.key == key }?.state
        source.stop(key)
        say(if (was == StackPending.State.MERGING) "Stopped. Nothing was changed." else "Taken off the list. Nothing was changed.", null, null)
    }

    fun retry(key: String) {
        status = null
        source.retry(key)
    }

    /** Undo the merge asked about; the photo open is then the middle one of its shots. */
    fun undo() {
        val m = undoing ?: return
        undoing = null
        val middle = m.shots.getOrNull(m.shots.size / 2)
        source.undo(m)
        if (vm.editor?.photoId == m.photo.toULong()) if (middle != null) vm.openPart(middle.toULong()) else vm.closeEditor()
        say("Merge undone", if (m.shots.size > 1) "Merge again" else null) { open(null) { source.choose(m.shots, emptyList()) } }
    }

    /** The merges as they stand now: says when one of those on show is done, or couldn't be made. */
    fun follow(s: PhotoStacks) {
        val before = pending
        pending = s.pending
        for (p in before) {
            val now = s.pending.firstOrNull { it.key == p.key }
            val name = if (p.hdr) "HDR" else "panorama"
            if (now?.state == StackPending.State.FAILED && p.state != StackPending.State.FAILED) say("Your $name couldn't be merged", "Why") { status = p.key }
            if (now == null) s.merges.firstOrNull { it.key == p.key }?.let { m -> say("Your $name is ready", "Open") { vm.openPart(m.photo.toULong()) } }
        }
        if (status != null && s.pending.none { it.key == status }) status = null
    }

    private companion object {
        /** Photos looked at for an offer, and those near them. */
        const val MOST = 60
        const val GAP_S = 45L
        const val NEAR_S = 40L
    }
}
