package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.ai.AiFeature
import ai.storyteller.lightcraft.ai.AiModels
import ai.storyteller.lightcraft.ai.AiPeople
import ai.storyteller.lightcraft.ai.AiRemove
import ai.storyteller.lightcraft.ai.AiSelect
import ai.storyteller.lightcraft.ai.SegInput
import ai.storyteller.lightcraft.core.SpotInfo
import ai.storyteller.lightcraft.engine.Engine
import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** How a finger chooses what goes: a tap or a circle finds the thing, a brush adds to it or takes away. */
enum class PickTool(val label: String) { PICK("Pick"), PAINT("Paint"), RUB("Rub out") }

/** An area as the screen draws it. */
class AreaShape(val outlines: List<DoubleArray>, val things: Int, val big: Boolean) {
    companion object {
        /** More of the photo than this looks right as a whole, but soft up close. */
        /** More of the photo than this in one piece is drawn soft. */
        const val BIG = 0.08

        fun of(a: ObjectArea) = AreaShape(a.outlines(), a.things(), a.share > BIG)
    }
}

/** A result shown for a removed object: its pixels, which try it was, and the spot as the engine keeps it. */
data class RemovedResult(val patch: String, val attempt: Int, val spot: String)

/** Remove › Objects on the photo being edited. */
@Stable
class ObjectState {
    var tool by mutableStateOf(PickTool.PICK)

    /** What is chosen (null: nothing), and how it is drawn. */
    var area by mutableStateOf<ObjectArea?>(null)
    var shape by mutableStateOf<AreaShape?>(null)

    /** The brush, as a fraction of the photo's long edge. */
    var brush by mutableFloatStateOf(0.025f)

    /** The model is at work: how far (0–1). */
    var working by mutableStateOf<Float?>(null)

    /** What is being looked for, what was found and which of it goes, that nothing was found, and what a go removed. */
    var looking by mutableStateOf<FindKind?>(null)
    var plan by mutableStateOf<RemovePlan?>(null)
    var nothing by mutableStateOf<FindKind?>(null)
    var done by mutableStateOf<FoundDone?>(null)

    /** The brush is out over what was found. */
    var brushing by mutableStateOf(false)

    /** Which of the things being removed it is at, of how many. */
    var at by mutableStateOf<Pair<Int, Int>?>(null)

    /** Stop was tapped: what is done already is kept. */
    internal var stopping = false

    /** The spot whose ring is chosen. */
    var ring by mutableStateOf<Int?>(null)

    /** The results made for a removed object while this photo is open, by the pixels of each. */
    val results = mutableStateMapOf<String, List<RemovedResult>>()

    internal var frame: LookFrame? = null
    internal var job: Job? = null
}

/** The part of the photo the finding model reads, kept while taps fall into it. */
internal class LookFrame(val at: LookAt, val image: SegInput, val width: Int, val height: Int, val left: Int, val top: Int)

/** What has to be on the phone for a part of Remove. */
enum class RemoveNeed(val title: String, val text: String, internal val features: List<AiFeature>) {
    OBJECTS("Remove whole objects", "LightCraft can take a thing out of a photo and draw what was behind it.", listOf(AiFeature.REMOVE)),

    // (nobody can be removed without what draws the place behind them)
    PEOPLE("Find people", "LightCraft can look for the people in a photo, so that you only choose who goes.", listOf(AiFeature.PEOPLE, AiFeature.REMOVE)),
    LINES("Find power lines", "LightCraft can look for power lines, so that you only choose which go.", listOf(AiFeature.SKY)),
}

/** Long edge of the picture power lines are looked for in: wires are thin. */
private val LINES_EDGE = 1600u

/** How long a new try of a download shows at least (ms). */
private const val AGAIN_SHOWS_MS = 800L

/** Getting what a part of Remove needs. */
class RemoveDownload(val need: RemoveNeed, val total: Long) {
    var done by mutableStateOf(0L)
    var error by mutableStateOf<String?>(null)
    internal var job: Job? = null
}

/** Remove's Objects: choosing things on the photo, removing them on the phone, and what becomes of each. */
@Stable
class ObjectRemover(private val vm: AppViewModel) {
    private val app: Application get() = vm.getApplication()
    private val prefs = vm.getApplication<Application>().getSharedPreferences("library", Application.MODE_PRIVATE)

    /** Objects or Spots, as last used. */
    var objects by mutableStateOf(prefs.getBoolean("removeObjects", true))
        private set

    /** The first time: asking to download what something needs. */
    var asking by mutableStateOf<RemoveNeed?>(null)
        private set
    var download by mutableStateOf<RemoveDownload?>(null)
        private set

    /** How much there is to download. */
    fun missing(need: RemoveNeed): Long = need.features.sumOf { AiModels.missing(app, it) }

    fun choose(objects: Boolean) {
        val ed = vm.editor
        if (ed?.objects?.working != null) return
        this.objects = objects
        prefs.edit().putBoolean("removeObjects", objects).apply()
        if (ed != null) {
            clear()
            ed.selectedSpot = null
        }
    }

    // ------------------------------------------------------------------ the download

    /** Whether removing can start; else asks for the download. */
    private fun ready(need: RemoveNeed = RemoveNeed.OBJECTS): Boolean {
        if (need.features.all { AiModels.ready(app, it) }) return true
        if (download == null) asking = need
        return false
    }

    fun notNow() {
        val need = asking
        asking = null
        if (need == RemoveNeed.OBJECTS && vm.editor?.objects?.plan == null) choose(false)
    }

    fun get(need: RemoveNeed) {
        asking = null
        val again = download?.error != null
        val d = RemoveDownload(need, missing(need))
        download = d
        d.job = vm.viewModelScope.launch {
            val began = SystemClock.elapsedRealtime()
            runCatching {
                var before = 0L
                for (f in need.features) {
                    val there = f.bytes - AiModels.missing(app, f)
                    AiModels.download(app, f) { done, _ -> d.done = before + (done - there).coerceAtLeast(0) }
                    before += f.bytes - there
                }
            }
                .onSuccess {
                    download = null
                    val ed = vm.editor
                    if (!objects || ed?.tool != MainTool.REMOVE) return@onSuccess
                    when (need) {
                        RemoveNeed.OBJECTS -> vm.say(if (ed.objects.plan == null) "Ready. Tap something to remove it." else "Ready.")
                        RemoveNeed.PEOPLE -> find(FindKind.PEOPLE)
                        RemoveNeed.LINES -> find(FindKind.LINES)
                    }
                }
                .onFailure {
                    if (it is CancellationException) return@onFailure
                    Log.w(TAG, "the download stopped", it)
                    // a new try that fails at once has to be seen to have been one
                    if (again) delay((AGAIN_SHOWS_MS - (SystemClock.elapsedRealtime() - began)).coerceAtLeast(0))
                    d.error = AiModels.whyStopped(it)
                }
        }
    }

    fun cancelGet() {
        val d = download ?: return
        download = null
        vm.viewModelScope.launch {
            d.job?.cancel()
            d.job?.join()
            withContext(Dispatchers.IO) { d.need.features.forEach { AiModels.forgetBegun(app, it) } }
        }
        if (d.need == RemoveNeed.OBJECTS && vm.editor?.objects?.plan == null) choose(false)
    }

    // ------------------------------------------------------------------ choosing

    /**
     * A tap ([path] of one point), or a circle or a stroke over something, on the photo (0–1); [view]:
     * the corners of what is on the screen, for a closer look when it is zoomed in.
     */
    fun pick(path: List<Pair<Double, Double>>, view: List<Pair<Double, Double>>) {
        val ed = vm.editor ?: return
        val o = ed.objects
        if (path.isEmpty() || o.working != null || o.job?.isActive == true || !ready()) return
        if (path.size == 1 && (path[0].first !in 0.0..1.0 || path[0].second !in 0.0..1.0)) return
        o.ring = null
        o.nothing = null
        o.done = null
        run(ed, "Finding it…") { e ->
            val none = o.area ?: none(ed)
            val found = find(e, ed, path, view, none)
            if (found == null) {
                vm.say("Nothing found there. Try drawing a circle around it.")
            } else {
                show(o, none + found)
                o.tool = PickTool.PICK
            }
        }
    }

    private fun none(ed: EditorState): ObjectArea = ed.geometry.let { g -> ObjectArea.none(g?.width ?: ed.info.width.toDouble(), g?.height ?: ed.info.height.toDouble()) }

    private suspend fun find(e: Engine, ed: EditorState, path: List<Pair<Double, Double>>, view: List<Pair<Double, Double>>, none: ObjectArea): ObjectArea? {
        val o = ed.objects
        val (at, corners) = e.command {
            fun on(p: Pair<Double, Double>) = removalPoint(ed.photoId, p.first, p.second).let { if (it.size == 2) it[0] to it[1] else p }
            path.map(::on) to view.map(::on)
        }
        val want = LookAt.of(corners.ifEmpty { listOf(0.0 to 0.0, 1.0 to 1.0) }).takeIf { w -> at.all { w.holds(it) || path.size > 1 } } ?: LookAt.ALL
        val look = o.frame?.takeIf { f -> close(f.at, want) && at.all { f.at.holds(it) } } ?: frame(e, ed, want).also { o.frame = it }
        val on = at.map(look.at::within)
        // a loop is a box around the thing; a stroke along something thin is points on it
        val (l, r) = on.minOf { it.first } to on.maxOf { it.first }
        val (t, b) = on.minOf { it.second } to on.maxOf { it.second }
        val loop = isLoop(on.map { (x, y) -> x * look.image.width to y * look.image.height })
        val points = if (loop) emptyList() else listOf(on.first(), on[on.size / 2], on.last()).distinct()
        val pixels = vm.finding { it.objectPixels(look, look.image, points, if (loop) doubleArrayOf(l, t, r, b) else null) }
        val model = withContext(Dispatchers.Default) {
            val whole = if (look.at.whole) pixels else ByteArray(look.width * look.height).also { all ->
                for (y in 0 until look.image.height) System.arraycopy(pixels, y * look.image.width, all, (look.top + y) * look.width + look.left, look.image.width)
            }
            ObjectArea(none.width, none.height, e.session.removalSelection(ed.photoId, whole, look.width.toUInt(), look.height.toUInt(), none.width.toUInt(), none.height.toUInt()))
        }
        // (most of what was looked at is what stands behind things, not a thing)
        val sensible = !model.isEmpty && model.share < MOST_OF_PHOTO && pixels.count { it.toInt() != 0 } < MOST_OF_LOOK * pixels.size
        if (path.size == 1) return model.takeIf { sensible }
        // stroked along: what was found has to be under the stroke, else the stroke itself
        if (!loop) return withContext(Dispatchers.Default) {
            val under = path.count { (x, y) -> model.at(x, y) }
            if (sensible && under > 0.6 * path.size) model else none(ed).painted(path, o.brush.toDouble(), rub = false)
        }
        // circled: what was found must be about what is inside, else the inside itself
        return withContext(Dispatchers.Default) {
            val inside = ObjectArea.inside(path, none)
            if (sensible && circled(model, inside)) model else inside.takeIf { !it.isEmpty }
        }
    }

    /** [want] can be answered from a picture of [have]: about as close. */
    private fun close(have: LookAt, want: LookAt): Boolean {
        val k = (want.right - want.left) / (have.right - have.left)
        return have == want || (k in 0.7..1.4 && !have.whole && !want.whole)
    }

    /** Photo [ed] as the finding model reads it: [part] of it, as sharp as there is. */
    private suspend fun frame(e: Engine, ed: EditorState, part: LookAt): LookFrame = withContext(e.viewRenders) {
        val k = if (part.whole) 1.0 else 1.0 / max(part.right - part.left, part.bottom - part.top)
        val img = e.session.renderSegmentInput(ed.photoId, (LOOK_EDGE * k).roundToInt().coerceAtMost(MOST_EDGE).toUInt())
        val (w, h) = img.width.toInt() to img.height.toInt()
        if (part.whole) return@withContext LookFrame(part, SegInput(w, h, img.rgba), w, h, 0, 0)
        val (x0, y0) = (part.left * w).toInt().coerceIn(0, w - 1) to (part.top * h).toInt().coerceIn(0, h - 1)
        val (cw, ch) = ((part.right * w).roundToInt() - x0).coerceIn(1, w - x0) to ((part.bottom * h).roundToInt() - y0).coerceIn(1, h - y0)
        val cut = ByteArray(cw * ch * 4)
        for (y in 0 until ch) System.arraycopy(img.rgba, ((y0 + y) * w + x0) * 4, cut, y * cw * 4, cw * 4)
        LookFrame(LookAt(x0.toDouble() / w, y0.toDouble() / h, (x0 + cw).toDouble() / w, (y0 + ch).toDouble() / h), SegInput(cw, ch, cut), w, h, x0, y0)
    }

    /** A brush stroke along [path] (0–1): adds to what is chosen, or rubs it out. */
    fun paint(path: List<Pair<Double, Double>>) {
        val ed = vm.editor ?: return
        val o = ed.objects
        if (o.plan != null) return brush(ed, path)
        val area = o.area ?: return
        if (o.working != null || path.isEmpty()) return
        val rub = o.tool == PickTool.RUB
        val before = o.job
        o.job = vm.viewModelScope.launch {
            before?.join()
            val now = o.area ?: area
            val painted = withContext(Dispatchers.Default) { now.painted(path, o.brush.toDouble(), rub) }
            if (vm.editor === ed && o.area === now) show(o, painted)
        }
    }

    private suspend fun show(o: ObjectState, area: ObjectArea) {
        val shape = withContext(Dispatchers.Default) { AreaShape.of(area) }
        o.area = area
        o.shape = shape
    }

    /** Nothing chosen any more (nor a ring). */
    fun clear() {
        val o = vm.editor?.objects ?: return
        o.job?.cancel()
        o.area = null
        o.shape = null
        o.ring = null
        o.working = null
        o.looking = null
        o.plan = null
        o.nothing = null
        o.done = null
        o.brushing = false
        o.tool = PickTool.PICK
    }

    // ------------------------------------------------------------------ finding people and power lines

    /** Look for all of [kind] in the photo; nothing changes yet. */
    fun find(kind: FindKind) {
        val ed = vm.editor ?: return
        val o = ed.objects
        if (o.working != null || o.job?.isActive == true || !ready(if (kind == FindKind.PEOPLE) RemoveNeed.PEOPLE else RemoveNeed.LINES)) return
        clear()
        o.looking = kind
        run(ed, null) { e ->
            try {
                val began = System.nanoTime()
                if (memoryTight()) e.trimMemory()
                val none = none(ed)
                val img = withContext(e.viewRenders) { e.session.renderSegmentInput(ed.photoId, if (kind == FindKind.LINES) LINES_EDGE else AiPeople.EDGE) }
                val picture = SegInput(img.width.toInt(), img.height.toInt(), img.rgba)
                val me = currentCoroutineContext()
                val found = if (kind == FindKind.PEOPLE) {
                    val seen = vm.finding { AiPeople.look(app, picture) { me.ensureActive() } }
                    withContext(Dispatchers.Default) { e.session.findPeople(ed.photoId, picture.rgba, img.width, img.height, seen, none.width.toUInt(), none.height.toUInt()) }
                } else {
                    val scene = vm.finding { it.scene(picture) }
                    val bytes = ByteBuffer.allocate(scene.sky.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(scene.sky) }.array()
                    withContext(Dispatchers.Default) {
                        e.session.findLines(ed.photoId, picture.rgba, img.width, img.height, bytes, scene.ground, AiSelect.SKY_SIDE.toUInt(), none.width.toUInt(), none.height.toUInt())
                    }
                }
                Log.i(TAG, "${kind.name.lowercase()}: ${found.size} found in ${(System.nanoTime() - began) / 1_000_000} ms")
                if (vm.editor !== ed) return@run
                if (found.isEmpty()) {
                    o.nothing = kind
                } else {
                    show(o, withContext(Dispatchers.Default) { RemovePlan(kind, none.width, none.height, found) })
                }
            } finally {
                o.looking = null
            }
        }
    }

    private suspend fun show(o: ObjectState, plan: RemovePlan) {
        val area = withContext(Dispatchers.Default) { plan.area() }
        val shape = withContext(Dispatchers.Default) { AreaShape.of(area) }
        o.plan = plan
        o.area = area
        o.shape = shape
    }

    /** The plan changed by [step], one after the other. */
    private fun change(ed: EditorState, step: (RemovePlan) -> RemovePlan) {
        val o = ed.objects
        if (o.plan == null || o.working != null) return
        val before = o.job
        o.job = vm.viewModelScope.launch {
            before?.join()
            val now = o.plan ?: return@launch
            val next = withContext(Dispatchers.Default) { step(now) }
            if (vm.editor === ed && o.plan === now) show(o, next)
        }
    }

    /** The tick of the [i]th thing found: it goes, or it stays. */
    fun tick(i: Int) = vm.editor?.let { ed -> change(ed) { it.toggled(i) } } ?: Unit

    fun allOrNone() = vm.editor?.let { ed -> change(ed) { it.allOrNone() } } ?: Unit

    private fun brush(ed: EditorState, path: List<Pair<Double, Double>>) {
        val o = ed.objects
        if (path.isEmpty() || !o.brushing) return
        val (radius, rub) = o.brush.toDouble() to (o.tool == PickTool.RUB)
        change(ed) { it.painted(path, radius, rub) }
    }

    /** The brush out over what was found, or away again. */
    fun brushing(on: Boolean) {
        val o = vm.editor?.objects ?: return
        o.brushing = on
        o.tool = if (on) PickTool.PAINT else PickTool.PICK
    }

    /** What is ticked goes, each by itself, as one step of the photo's edit. */
    fun removeFound() {
        val ed = vm.editor ?: return
        val o = ed.objects
        val plan = o.plan ?: return
        val area = o.area?.takeIf { !it.isEmpty } ?: return
        if (o.working != null || o.job?.isActive == true) return
        // (a line in the sky needs nothing drawn)
        val drawn = plan.kind == FindKind.PEOPLE || plan.onlyPainted || plan.chosen().any { !it.sky }
        if (drawn && !ready()) return
        o.stopping = false
        o.at = null
        o.job = work(ed) { e ->
            val began = System.nanoTime()
            val job = withContext(Dispatchers.Default) { e.session.removalBeginFound(ed.photoId, plan.chosen(), area.on, area.width.toUInt(), area.height.toUInt()) }
            fun tell(p: Float) {
                val (done, all) = job.count().map { it.toInt() }
                o.at = min(done + 1, all) to all
                o.working = p
            }
            tell(0f)
            try {
                AiRemove.run(app, job, ::tell)
            } catch (t: CancellationException) {
                if (o.stopping && job.count().first() > 0u) withContext(NonCancellable) { keep(e, ed, plan.kind, job) }
                throw t
            }
            keep(e, ed, plan.kind, job)
            Log.i(TAG, "${plan.kind.name.lowercase()}: ${job.count().last()} removed in ${(System.nanoTime() - began) / 1_000_000} ms")
        }
    }

    /** What [job] has removed so far goes into the edit. */
    private suspend fun keep(e: Engine, ed: EditorState, kind: FindKind, job: ai.storyteller.lightcraft.core.RemovalJob) {
        val o = ed.objects
        val at = e.command { removalKeep(ed.photoId, job, null) }
        val made = e.command {
            val now = spots(ed.photoId)
            at.mapNotNull { i -> now[i.toInt()].patch?.let { p -> removalResult(ed.photoId, i)?.let { r -> RemovedResult(p, removalAttempt(ed.photoId, i)?.toInt() ?: 0, r) } } }
        }
        made.forEach { o.results[it.patch] = listOf(it) }
        o.plan = null
        o.area = null
        o.shape = null
        o.brushing = false
        o.tool = PickTool.PICK
        o.ring = null
        o.done = FoundDone(kind, made.map { it.patch }.toSet())
        kept(ed)
    }

    /** Everything the last go removed is back, as one step. */
    fun putAllBack() {
        val ed = vm.editor ?: return
        val o = ed.objects
        val done = o.done ?: return
        if (o.working != null || o.job?.isActive == true) return
        run(ed, null) { e ->
            e.command {
                beginAdjustment("Put Back")
                try {
                    spots(ed.photoId).indices.filter { spots(ed.photoId)[it].patch in done.patches }.reversed()
                        .forEach { execute("spot.delete", JSONObject().put("index", it).toString()) }
                } finally {
                    endAdjustment()
                }
            }
            o.done = null
            o.ring = null
            vm.spotsChanged(ed)
            vm.say("They are back.")
        }
    }

    fun doneSeen() {
        vm.editor?.objects?.let {
            it.done = null
            it.ring = null
        }
    }

    // ------------------------------------------------------------------ removing

    /** Remove what is chosen: a step of its own in the photo's edit. */
    fun remove() {
        val ed = vm.editor ?: return
        val o = ed.objects
        val area = o.area?.takeIf { !it.isEmpty } ?: return
        if (o.working != null || o.job?.isActive == true || !ready()) return
        o.job = work(ed) { e ->
            val job = withContext(Dispatchers.Default) { e.session.removalBegin(ed.photoId, area.on, area.width.toUInt(), area.height.toUInt(), 0u, null) }
            AiRemove.run(app, job) { p -> o.working = p }
            val at = e.command { removalKeep(ed.photoId, job, null) }
            for (i in at) e.command { removalResult(ed.photoId, i)?.let { r -> spots(ed.photoId)[i.toInt()].patch?.let { p -> RemovedResult(p, 0, r) } } }?.let { o.results[it.patch] = listOf(it) }
            o.area = null
            o.shape = null
            o.ring = at.lastOrNull()?.toInt()
            kept(ed)
        }
    }

    /** Remove what the chosen ring removed another way; the results before it stay behind the arrows. */
    fun again() {
        val ed = vm.editor ?: return
        val o = ed.objects
        val i = o.ring ?: return
        val old = ed.spots.getOrNull(i)?.patch ?: return
        if (o.working != null || o.job?.isActive == true || !ready()) return
        o.job = work(ed) { e ->
            val none = none(ed)
            val sofar = results(e, ed, i, old)
            val next = sofar.maxOf { it.attempt } + 1
            val job = withContext(Dispatchers.Default) {
                val area = e.session.removalArea(ed.photoId, i.toUInt(), none.width.toUInt(), none.height.toUInt()) ?: error("what was removed isn't on this device")
                e.session.removalBegin(ed.photoId, area, none.width.toUInt(), none.height.toUInt(), next.toUInt(), i.toUInt())
            }
            AiRemove.run(app, job) { p -> o.working = p }
            val new = e.command {
                // (an undo meanwhile may have moved the spots)
                if (spots(ed.photoId).getOrNull(i)?.patch != old) return@command null
                removalKeep(ed.photoId, job, i.toUInt())
                val patch = spots(ed.photoId).getOrNull(i)?.patch ?: return@command null
                removalResult(ed.photoId, i.toUInt())?.let { RemovedResult(patch, next, it) }
            }
            if (new != null) {
                val all = sofar.filter { it.patch != new.patch } + new
                all.forEach { o.results[it.patch] = all }
            }
            kept(ed)
        }
    }

    /** The results known for spot [i], which shows [patch]. */
    private suspend fun results(e: Engine, ed: EditorState, i: Int, patch: String): List<RemovedResult> =
        ed.objects.results[patch] ?: e.command {
            listOf(RemovedResult(patch, removalAttempt(ed.photoId, i.toUInt())?.toInt() ?: 0, removalResult(ed.photoId, i.toUInt()) ?: error("nothing was removed there")))
        }

    /** The result before (−1) or after (1) the one the chosen ring shows. */
    fun step(by: Int) {
        val ed = vm.editor ?: return
        val o = ed.objects
        val i = o.ring ?: return
        if (o.working != null || o.job?.isActive == true) return
        val patch = ed.spots.getOrNull(i)?.patch ?: return
        val all = o.results[patch] ?: return
        val to = all.getOrNull(all.indexOfFirst { it.patch == patch } + by) ?: return
        run(ed, null) { e ->
            e.command { if (spots(ed.photoId).getOrNull(i)?.patch == patch) removalUse(ed.photoId, i.toUInt(), to.spot) }
            vm.spotsChanged(ed)
            sharpen(e, ed)
        }
    }

    /** The object is back in the photo, and what was removed is chosen again, to change it. */
    fun change() {
        val ed = vm.editor ?: return
        val o = ed.objects
        val i = o.ring ?: return
        if (o.working != null || o.job?.isActive == true) return
        run(ed, null) { e ->
            val none = none(ed)
            val on = withContext(Dispatchers.Default) { e.session.removalArea(ed.photoId, i.toUInt(), none.width.toUInt(), none.height.toUInt()) } ?: return@run
            e.command { execute("spot.delete", JSONObject().put("index", i).toString()) }
            o.ring = null
            show(o, ObjectArea(none.width, none.height, on))
            o.tool = PickTool.PAINT
            vm.spotsChanged(ed)
        }
    }

    /** The object back in the photo. */
    fun putBack() {
        val ed = vm.editor ?: return
        val o = ed.objects
        val i = o.ring ?: return
        if (o.working != null || o.job?.isActive == true) return
        run(ed, null) { e ->
            e.command { execute("spot.delete", JSONObject().put("index", i).toString()) }
            o.ring = null
            vm.spotsChanged(ed)
            vm.say("It is back.")
        }
    }

    /** A tap on the ring of spot [i]: chosen, or (chosen already) let go. */
    fun ring(i: Int) {
        val o = vm.editor?.objects ?: return
        if (o.working != null) return
        o.ring = if (o.ring == i) null else i
    }

    /** Stop: nothing is removed, and what was chosen is still; of several people or lines, those done already are gone. */
    fun stop() {
        val o = vm.editor?.objects ?: return
        o.stopping = true
        o.job?.cancel()
        o.working = null
    }

    /** After a removal: on a preview, its original is used as soon as it is here, and this drawn again on it. */
    private suspend fun kept(ed: EditorState) {
        vm.spotsChanged(ed)
        if (ed.cloud != null) {
            vm.say("Done on the preview. It gets sharper by itself when the full photo is here.")
            vm.setFullQuality(true)
        }
    }

    /**
     * What was removed on [ed]'s preview drawn again on its original, which is here now. Its other
     * results follow when they are chosen.
     */
    suspend fun sharpen(e: Engine, ed: EditorState) {
        val o = ed.objects
        val changed = runCatching {
            AiRemove.sharpen(app, e, ed.photoId) { old, new ->
                vm.viewModelScope.launch {
                    val all = o.results.remove(old) ?: return@launch
                    val spot = e.command { spots(ed.photoId).indexOfFirst { it.patch == new }.takeIf { it >= 0 }?.let { removalResult(ed.photoId, it.toUInt()) } }
                    val now = all.map { if (it.patch == old) RemovedResult(new, it.attempt, spot ?: it.spot) else it }
                    now.forEach { o.results[it.patch] = now }
                    o.done?.takeIf { old in it.patches }?.let { o.done = FoundDone(it.kind, it.patches - old + new) }
                }
            }
        }.onFailure { if (it is CancellationException) throw it else Log.w(TAG, "removed objects weren't drawn again", it) }.getOrDefault(false)
        if (changed) vm.spotsChanged(ed)
    }

    private fun work(ed: EditorState, block: suspend (Engine) -> Unit): Job = vm.viewModelScope.launch {
        val e = vm.engine ?: return@launch
        val o = ed.objects
        o.working = 0f
        try {
            if (memoryTight()) e.trimMemory()
            block(e)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            Log.w(TAG, "nothing was removed", t)
            vm.say(problem(t))
        } finally {
            o.working = null
        }
    }

    private fun run(ed: EditorState, busy: String?, block: suspend (Engine) -> Unit) {
        val e = vm.engine ?: return
        ed.objects.job = vm.viewModelScope.launch {
            vm.aiBusy = busy
            try {
                block(e)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.w(TAG, "that didn't work", t)
                vm.say(problem(t))
            } finally {
                if (busy != null) vm.aiBusy = null
            }
        }
    }

    internal fun memoryTight(): Boolean {
        val info = android.app.ActivityManager.MemoryInfo()
        app.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(info)
        return info.lowMemory || info.availMem < ROOM
    }

    internal fun problem(t: Throwable): String = when {
        t is OutOfMemoryError || t.message.orEmpty().contains("alloc", ignoreCase = true) -> "Not enough memory for this right now. Close other apps and try again."
        else -> "Couldn't do that: ${t.message ?: t.javaClass.simpleName}"
    }

    companion object {
        private const val TAG = "ObjectRemover"
        private const val LOOK_EDGE = 1024
        private const val MOST_EDGE = 4096

        /** A tap that finds more than this of the photo, or of the part looked at, found the background. */
        private const val MOST_OF_PHOTO = 0.45
        private const val MOST_OF_LOOK = 0.65

        /** Free memory below which the view's own is let go first. */
        private const val ROOM = 1_500_000_000L

        /** Whether [path] goes round something (its ends nearly meet), not along it. */
        internal fun isLoop(path: List<Pair<Double, Double>>): Boolean {
            if (path.size < 4) return false
            val long = path.zipWithNext { a, b -> hypot(b.first - a.first, b.second - a.second) }.sum()
            val (w, h) = path.maxOf { it.first } - path.minOf { it.first } to path.maxOf { it.second } - path.minOf { it.second }
            val gap = hypot(path.last().first - path.first().first, path.last().second - path.first().second)
            return gap < 0.35 * long && min(w, h) > 0.2 * max(w, h)
        }

        /** Whether what the model found ([found]) is the thing circled by [inside]: mostly in it, and not just a bit of it. */
        internal fun circled(found: ObjectArea, inside: ObjectArea): Boolean {
            var both = 0
            var all = 0
            var loop = 0
            for (i in found.on.indices) {
                val f = found.on[i].toInt() != 0
                val n = inside.on[i].toInt() != 0
                if (f) all++
                if (n) loop++
                if (f && n) both++
            }
            return both > 0.6 * all && both > 0.12 * loop
        }

        /** Where a removed object's ring stands: the middle of its dabs, on the one nearest to it. */
        fun ringAt(s: SpotInfo): Pair<Double, Double>? {
            val pts = s.points.chunked(2).filter { it.size == 2 }
            if (pts.isEmpty()) return null
            val (mx, my) = pts.sumOf { it[0] } / pts.size to pts.sumOf { it[1] } / pts.size
            return pts.minBy { hypot(it[0] - mx, it[1] - my) }.let { it[0] to it[1] }
        }
    }
}
