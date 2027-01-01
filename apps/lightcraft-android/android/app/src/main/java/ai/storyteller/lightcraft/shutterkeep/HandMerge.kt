package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.core.rawAddOn
import android.content.Context
import android.util.Log
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.DriveSync
import com.githin.nikontransfer.cloud.HandMerges
import com.githin.nikontransfer.cloud.MERGE_LEASE_MS
import com.githin.nikontransfer.cloud.MergeChoice
import com.githin.nikontransfer.cloud.MergeChoices
import com.githin.nikontransfer.cloud.MergeDecision
import com.githin.nikontransfer.cloud.MergeFinder
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeServer
import com.githin.nikontransfer.cloud.MergeSet
import com.githin.nikontransfer.cloud.MergeShot
import com.githin.nikontransfer.cloud.MergeState
import com.githin.nikontransfer.cloud.MergeWork
import com.githin.nikontransfer.cloud.ServerWake
import com.githin.nikontransfer.cloud.serverBusy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** The three things photos can be merged to. */
enum class MergeWant { HDR, PANORAMA, HDR_PANORAMA }

/** Why photos can't be merged as asked, known before anything is made. */
object MergeFit {
    fun want(c: MergeChoices) = when {
        c.kind == MergeKind.HDR -> MergeWant.HDR
        c.bracket >= 2 -> MergeWant.HDR_PANORAMA
        else -> MergeWant.PANORAMA
    }

    /** Photos per bracket of [shots], when they are the same bracket over and over. */
    fun bracket(shots: List<MergeShot>): Int =
        MergeFinder.period(shots.sortedWith(MergeFinder.ORDER).map { it.ev ?: return 0 }).takeIf { it in 2..MergeFinder.MAX_BRACKET } ?: 0

    /** What keeps [shots] from being merged to [want]; null: nothing known before trying. */
    fun problem(want: MergeWant, shots: List<MergeShot>): String? {
        val evs = shots.map { it.ev }
        val known = evs.filterNotNull()
        val even = known.size == shots.size && known.isNotEmpty() && known.max() - known.min() < 0.5
        val sides = bracket(shots)
        return when {
            shots.size < 2 -> "Keep at least 2 photos."
            want == MergeWant.HDR -> when {
                sides >= 2 -> "These are brackets of different parts of a view. HDR panorama joins them."
                shots.size > MergeFinder.MAX_BRACKET -> "An HDR takes ${MergeFinder.MAX_BRACKET} photos at most."
                even -> "These shots are all equally bright. An HDR needs darker and lighter shots of one view."
                else -> null
            }
            want == MergeWant.PANORAMA -> when {
                sides >= 2 -> "These are brackets. HDR panorama joins them and keeps the bright and the dark parts."
                shots.size > MergeFinder.MAX_PANORAMA -> "A panorama takes ${MergeFinder.MAX_PANORAMA} photos at most."
                else -> null
            }
            even -> "These shots are all equally bright. An HDR panorama needs darker and lighter shots of each part."
            sides < 2 -> "An HDR panorama needs the same darker and lighter shots of each part."
            shots.size > MergeFinder.MAX_PANORAMA * sides -> "An HDR panorama takes ${MergeFinder.MAX_PANORAMA} brackets at most."
            else -> null
        }
    }

    /** What the engine said when it couldn't, in plain words. */
    fun said(message: String?, want: MergeWant): String = when {
        message == null -> "These photos couldn't be merged."
        "too wide for a perspective" in message -> "The view is too wide for Flat. Choose Automatic or Wide."
        "could not align" in message || "overlap" in message -> if (want == MergeWant.HDR) "These photos show different places." else "These photos don't overlap, so they can't be joined."
        "same size" in message -> "These photos have different sizes, so they can't be merged."
        else -> MergeWorker.plain(message)
    }

    const val SAME_VIEW = "These shots show the same view, so there is nothing to join side by side."
}

/**
 * Merging photos chosen in LightCraft (`docs/STORAGE.md` › Merging by hand): which photos of the
 * library they are, what they look like, a preview with the user's choices, and starting, stopping
 * and undoing the merge. What was tapped shows at once; the library hears of it as soon as it can.
 */
object HandMerge {
    /** A photo of a merge: LightCraft's id, its library entry, and how it was taken. */
    class Shot(val photo: Long, val entry: String, val name: String, val how: MergeShot)

    enum class Server { NONE, OLD, READY }

    /** Photos chosen to be merged, in the order they were taken. */
    class Chosen(
        val album: String,
        val shots: List<Shot>,
        /** What fits them; null: nothing seems to. */
        val fits: MergeChoices?,
        /** Shots of the same bracket that weren't chosen. */
        val missing: List<Shot>,
        /** Shutterkeep found the whole bracket and waits for an answer about it. */
        val asked: Boolean,
        val server: Server,
        /** The choices the merge was made with (made again). */
        val last: MergeChoices? = null,
    )

    /** These photos can't be merged at all, and why. */
    class Refused(message: String) : Exception(message)

    private const val TAG = "HandMerge"
    private val facts = ConcurrentHashMap<String, MergeShot>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val order = Mutex()
    private val news = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** What went wrong with something tapped a moment ago. */
    fun news(): SharedFlow<String> = news

    // ------------------------------------------------------------------ which photos

    /** How [photos] were taken, read from the start of their files once. A photo that isn't in the library throws [Refused]. */
    private suspend fun shots(context: Context, photos: Collection<Long>): List<Shot> {
        val records = CloudLibrary.records(context)
        val stacks = CloudLibrary.stacks().value
        val made = stacks?.merges.orEmpty().associateBy { it.photo }
        val entries = photos.map { id ->
            val raw = stacks?.pairOf(id)?.raw ?: id
            val r = records.forPhoto(raw) ?: throw Refused("Only photos in your Shutterkeep library can be merged. One of these is on this device only.")
            if (id in made) throw Refused("${r.name.substringBeforeLast('.')} is a merge already. Open it and tap Make it again to change it.")
            raw to r
        }.distinctBy { it.first }
        val turns = Semaphore(READS)
        return CloudLibrary.reading(context) { sync ->
            coroutineScope {
                entries.map { (photo, r) ->
                    async {
                        val how = facts[r.entry] ?: turns.withPermit { MergeChoice.read(sync, r.entry) }.also { facts[r.entry] = it }
                        Shot(photo, r.entry, how.name, how)
                    }
                }.awaitAll()
            }.sortedWith { a, b -> MergeFinder.ORDER.compare(a.how, b.how) }
        }
    }

    /** What the button over the grid offers for [photos]; null when they don't seem to belong together (or can't be read now). */
    suspend fun offer(context: Context, photos: Collection<Long>): MergeChoices? = withContext(Dispatchers.IO) {
        try {
            val how = shots(context, photos).map { it.how }
            MergeChoice.suggest(how)?.takeIf { how.all { s -> s.taken > 0 } && MergeChoice.together(how) && MergeFit.problem(MergeFit.want(it), how) == null }
        } catch (e: Refused) {
            null
        } catch (e: CloudException) {
            null
        } catch (e: java.io.IOException) {
            null
        }
    }

    /** [photos] to be merged; [around]: photos of the same album taken near them, looked at for shots left out. */
    suspend fun choose(context: Context, photos: Collection<Long>, around: Collection<Long>): Chosen = withContext(Dispatchers.IO) {
        val chosen = shots(context, photos)
        if (chosen.size < 2) throw Refused("Choose at least 2 photos.")
        val how = chosen.map { it.how }
        val fits = MergeChoice.suggest(how)
        // (a panorama has no bracket to complete: the photos beside it aren't read, which took the longest)
        val near = if (around.isEmpty() || fits?.kind == MergeKind.PANORAMA && fits.bracket < 2) emptyList() else try {
            shots(context, around)
        } catch (e: Refused) {
            emptyList()
        }
        CloudLibrary.reading(context) { sync ->
            val album = sync.manifest.effectiveParent(chosen.first().entry) ?: throw Refused("One of these photos is no longer in the library.")
            val book = MergeWorker.book(sync)
            val records = CloudLibrary.records(context).all()
            // (a set found is as Shutterkeep sees it; without one the photos beside them tell)
            val larger = HandMerges(book).look(MergeKind.HDR, chosen.map { it.entry }).larger
            val left = when {
                fits?.kind == MergeKind.PANORAMA && fits.bracket < 2 -> emptyList()
                larger != null -> larger.photos.filter { id -> chosen.none { it.entry == id } }.mapNotNull { records[it]?.takeIf { r -> !r.removed }?.photo }.let { shots(context, it) }
                else -> MergeChoice.missing(how, near.filter { it.how.taken > 0 }.map { it.how }).mapNotNull { m -> near.firstOrNull { it.entry == m.id } }
            }
            Chosen(album, chosen, fits, left, larger != null && left.isNotEmpty(), server(book.server()))
        }
    }

    /** The photos of the merge [key] and what it was made with, to make it again. */
    suspend fun again(context: Context, key: String): Chosen = withContext(Dispatchers.IO) {
        val (s, server) = CloudLibrary.reading(context) { sync -> MergeWorker.book(sync).let { it.state().sets[key] to it.server() } }
        if (s == null) throw Refused("This merge isn't in the library any more.")
        val of = CloudLibrary.photosByEntry(context)
        val photos = s.used.mapNotNull(of)
        if (photos.size < s.used.size) throw Refused("Some of the photos it was made from are no longer here.")
        val shots = shots(context, photos)
        Chosen(s.album, shots, MergeChoice.suggest(shots.map { it.how }) ?: choices(s), emptyList(), false, server(server), choices(s))
    }

    private fun choices(s: MergeSet) = MergeChoices(s.kind, s.bracket, s.deghost, s.shape?.takeIf { it in listOf("cylindrical", "perspective") } ?: "auto", s.edges ?: MergeSet.CROP)

    private fun server(s: MergeServer?) = if (s?.on != true) Server.NONE else if (s.hand) Server.READY else Server.OLD

    /** Merges on show that [photos] are in already, of the same kind: a new one takes their place. */
    fun merged(photos: Collection<Long>, hdr: Boolean): List<StackMerge> =
        CloudLibrary.stacks().value?.merges.orEmpty().filter { m -> m.hdr == hdr && m.shots.any { it in photos } }

    // ------------------------------------------------------------------ what is shown before the library knows

    private class Base(val merges: List<StackMerge>, val pending: List<StackPending>, val gone: Set<Long>)

    /** As the library's records have it; over it what was tapped since. */
    private var base: Base? = null
    private val starting = LinkedHashMap<String, StackPending>()
    private val stopping = HashSet<String>()
    private val undone = HashMap<String, Long>()
    private val stopped: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The merge [key] was stopped here: whoever makes it on this phone leaves off. */
    internal fun stopped(key: String) = key in stopped

    @Synchronized
    private fun over(s: PhotoStacks): PhotoStacks {
        val b = base ?: Base(s.merges, s.pending, s.gone).also { base = it }
        return s.with(
            b.merges.filter { it.key !in undone },
            b.pending.filter { it.key !in starting && it.key !in stopping && it.key !in undone } + starting.values.filter { it.key !in stopping },
            b.gone + undone.values,
        )
    }

    @Synchronized
    private fun <T> tapped(change: () -> T): T = change()

    /** [s] with the merges of [state], as [sync] has them, under what was tapped here since. */
    internal fun laidOver(s: PhotoStacks, state: MergeState, sync: DriveSync, photoOf: (String) -> Long?): PhotoStacks {
        // (files of merges undone or replaced, while LightCraft's own list still has them)
        val old = state.sets.values.flatMap { x -> if (x.decision == MergeDecision.SKIP) listOfNotNull(x.result) else if (x.work == MergeWork.DONE) x.replaces.filter { it != x.result } else emptyList() }
        val gone = old.filter { sync.manifest.get(it)?.trashed == true }.mapNotNullTo(HashSet(), photoOf)
        tapped { base = Base(PhotoStacks.mergesOf(state, photoOf), PhotoStacks.pendingOf(state, photoOf), gone) }
        return over(s)
    }

    /** The library's records changed ([sync], held by the caller): shown at once. */
    internal fun changed(context: Context, sync: DriveSync) {
        runCatching {
            val state = MergeWorker.stateOf(sync)
            val of = CloudLibrary.photosByEntry(context)
            CloudLibrary.restack(context) { laidOver(it, state, sync, of) }
        }.onFailure { Log.w(TAG, "showing the merges", it) }
    }

    private fun show(context: Context) = CloudLibrary.restack(context, ::over)

    /** Unlinked: nothing of the old library is left. */
    internal fun forget() = tapped {
        base = null
        starting.clear()
        stopping.clear()
        undone.clear()
        facts.clear()
    }

    // ------------------------------------------------------------------ start, stop, undo

    /** Merge [shots] of [album] as [c] says. Their tile stands in the album from now on. */
    fun start(context: Context, album: String, shots: List<Shot>, c: MergeChoices, onServer: Boolean, preview: ByteArray?, note: String?) {
        val app = context.applicationContext
        val photos = shots.map { it.photo }
        val over = merged(photos, c.kind == MergeKind.HDR).map { it.photo }
        val key = MergeSet.keyOf(c.kind, shots.map { it.entry })
        tapped {
            stopped -= key
            stopping -= key
            starting[key] = StackPending(key, c.kind == MergeKind.HDR, photos, over.firstOrNull() ?: photos[photos.size / 2], over, StackPending.State.WAITING, onServer, preview = preview)
        }
        show(app)
        does(app, { "Not started: $it" }, { starting -= key }) {
            val (server, busy) = CloudLibrary.withLibrary(app) { sync ->
                val b = MergeWorker.book(sync)
                HandMerges(b).begin(album, shots.map { it.entry }, c, onServer, preview, note, MERGE_LEASE_MS)
                sync.save()
                tapped { starting -= key }
                changed(app, sync)
                b.state().let { it.server?.start to it.serverBusy(System.currentTimeMillis()) }
            }
            if (!onServer) MergeWorker.schedule(app)
            else if (server != null && !busy) try {
                ServerWake().wake(server)
            } catch (e: CloudException) {
                Log.w(TAG, "starting the server", e)
                news.tryEmit("Your server didn't start: ${e.message}. It looks again tonight.")
            }
            // (the server tells nobody: looked for while LightCraft is open, and after its time by the phone)
            if (onServer) MergeWorker.schedule(app)
        }
    }

    /** Stop the merge [key], or take it off the list: nothing of it stays. */
    fun stop(context: Context, key: String) {
        val app = context.applicationContext
        tapped {
            stopped += key
            stopping += key
        }
        show(app)
        does(app, { "Not stopped: $it" }, { stopping -= key }) {
            val done = CloudLibrary.withLibrary(app) { sync ->
                val was = HandMerges(MergeWorker.book(sync)).stop(key)
                if (was) sync.save()
                // (only then: until the list is made anew it still has the merge, which would flash up again)
                changed(app, sync)
                tapped { stopping -= key }
                !was
            }
            if (done) news.tryEmit("It was done already. Open it to undo the merge.")
            File(MergeWorker.cacheDir(app), key).deleteRecursively()
        }
    }

    /** Try the merge [key] again that didn't work. */
    fun retry(context: Context, key: String) {
        val app = context.applicationContext
        tapped {
            stopped -= key
            stopping -= key
            base?.pending?.firstOrNull { it.key == key }?.let { starting[key] = it.to(StackPending.State.WAITING) }
        }
        show(app)
        does(app, { "Not started: $it" }, { starting -= key }) {
            CloudLibrary.withLibrary(app) { sync ->
                val b = MergeWorker.book(sync)
                val s = b.state().sets[key]
                if (s != null) {
                    val at = maxOf(System.currentTimeMillis(), s.decisionAt + 1, s.workAt + 1)
                    // (here from now on, whoever it failed on)
                    b.writeSet(key, s.copy(decisionAt = at, onPhone = true, work = MergeWork.MERGING, workAt = at, workUntil = at + MERGE_LEASE_MS, progress = null, error = null, coveredBy = null))
                    sync.save()
                }
                tapped { starting -= key }
                changed(app, sync)
            }
            MergeWorker.schedule(app)
        }
    }

    /** Undo the merge [m]: it goes to the trash, and its photos take their places again. */
    fun undo(context: Context, m: StackMerge) {
        val app = context.applicationContext
        tapped { undone[m.key] = m.photo }
        show(app)
        does(app, { "Not undone: $it" }, { undone -= m.key }) {
            CloudLibrary.withLibrary(app) { sync ->
                HandMerges(MergeWorker.book(sync)).undo(m.key)
                sync.save()
                tapped { undone -= m.key }
                changed(app, sync)
            }
            ImportWorker.start(app, force = true)
        }
    }

    /** [what], one after another in the order they were tapped; [back] when it couldn't be done. */
    private fun does(app: Context, failed: (String) -> String, back: () -> Unit, what: suspend () -> Unit) {
        scope.launch {
            order.withLock {
                try {
                    what()
                } catch (e: Exception) {
                    Log.w(TAG, "a merge by hand", e)
                    tapped(back)
                    show(app)
                    news.tryEmit(failed(if (e is CloudException.Transient || e is java.io.IOException) "no connection to your library" else e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }

    // ------------------------------------------------------------------ the preview

    /** A merge as it would look: a small JPEG, and what is known of it ("−2 to +2 EV"). */
    class Look(val jpeg: ByteArray, val note: String?)

    /**
     * Where previews are made: a LightCraft library of its own, open while the page is, so that
     * another choice needs no download. Nothing of it is saved anywhere.
     */
    class Table(context: Context) : Closeable {
        private val app = context.applicationContext
        private val dir = File(MergeWorker.cacheDir(app), "try-${System.nanoTime()}-${count.incrementAndGet()}")
        private val turn = Mutex()
        private var session: ai.storyteller.lightcraft.core.MobileSession? = null
        private val small = HashMap<String, Long>()
        private val whole = HashMap<String, Long>()
        private var closed = false
        private var highEfficiency = false

        /** [shots] merged as [c] says, small; [removed]: what was removed shown in red. Throws [Refused] when they don't fit. */
        suspend fun look(shots: List<Shot>, c: MergeChoices, removed: Boolean): Look = withContext(Dispatchers.IO) {
            turn.withLock {
                currentCoroutineContext().ensureActive()
                val want = MergeFit.want(c)
                try {
                    make(shots, c, removed, small = true)
                } catch (e: Refused) {
                    throw e
                } catch (e: CloudException) {
                    throw e
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    // (only a photo that couldn't be read is worth all of the files)
                    if (e.message?.contains("/${MergeWorker.SMALL}/") != true) throw Refused(MergeFit.said(e.message, want))
                    MergeWorker.log("by hand: the camera's small pictures don't do: ${MergeWorker.plain(e.message)}")
                    runCatching { make(shots, c, removed, small = false) }.getOrElse {
                        if (it is kotlinx.coroutines.CancellationException || it is CloudException || it is Refused) throw it
                        throw Refused(MergeFit.said(it.message, want))
                    }
                }
            }
        }

        private suspend fun make(shots: List<Shot>, c: MergeChoices, removed: Boolean, small: Boolean): Look {
            val ids = files(shots, small)
            currentCoroutineContext().ensureActive()
            val set = MergeSet(
                c.kind, "", shots.map { it.entry }, c.bracket, shape = c.shape.takeIf { c.kind == MergeKind.PANORAMA },
                movement = c.movement, edges = c.edges.takeIf { c.kind == MergeKind.PANORAMA },
            )
            val png = File(dir, "preview.png")
            val began = System.currentTimeMillis()
            val info = Json.parseToJsonElement(open().execute(MergeWorker.command(set), MergeWorker.params(set, ids, png, showRemoved = removed).toString())).jsonObject
            if (c.kind == MergeKind.PANORAMA && MergeWorker.panoramaTooNarrow(info, ids.size)) throw Refused(MergeFit.SAME_VIEW)
            val jpeg = png.takeIf { it.isFile }?.let { MergeWorker.toJpeg(it.readBytes(), EDGE, 85) } ?: throw Refused("These photos couldn't be merged.")
            png.delete()
            MergeWorker.log("by hand: a preview of ${shots.size} photos in ${System.currentTimeMillis() - began} ms")
            return Look(jpeg, MergeWorker.note(set, info, highEfficiency))
        }

        private fun open() = session ?: run {
            check(!closed) { "closed" }
            dir.mkdirs()
            ai.storyteller.lightcraft.core.MobileSession.open(File(dir, "library").absolutePath, false).also { session = it }
        }

        /** The files of [shots] in this table's library, downloaded the first time ([small]: the camera's small pictures where they do). */
        private suspend fun files(shots: List<Shot>, small: Boolean): List<Long> {
            val had = if (small) this.small else whole
            val new = shots.filter { it.entry !in had }
            if (new.isNotEmpty()) {
                val turns = Semaphore(READS)
                val got = coroutineScope {
                    new.map { s ->
                        async {
                            turns.withPermit {
                                val name = "%s-%s".format(java.util.Locale.ROOT, s.entry.hashCode().toUInt().toString(16), MergeWorker.safeName(s.name))
                                val f = File(File(dir, if (small) MergeWorker.SMALL else "originals"), name)
                                val part = if (small) CloudLibrary.downloadForPreview(app, s.entry, f) else null
                                if (part?.highEfficiency == true && rawAddOn() == null) highEfficiency = true
                                // (not laid out for that: all of it)
                                if (part == null && !f.isFile) CloudLibrary.downloadForMerge(app, s.entry, f)
                                s to f
                            }
                        }
                    }.awaitAll()
                }
                for ((s, f) in got) had[s.entry] = MergeWorker.importOne(open(), f)
            }
            return shots.map { had.getValue(it.entry) }
        }

        /** The page is closed: once the preview being made is through, nothing of it stays. */
        override fun close() {
            scope.launch {
                turn.withLock {
                    closed = true
                    session?.destroy()
                    session = null
                    dir.deleteRecursively()
                }
            }
        }
    }

    private val count = AtomicInteger()
    private const val READS = 4
    private const val EDGE = 1024
}
