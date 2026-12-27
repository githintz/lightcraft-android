package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.ai.AiParts
import ai.storyteller.lightcraft.ai.PartWords
import ai.storyteller.lightcraft.ai.SegInput
import ai.storyteller.lightcraft.core.PartsFinder
import ai.storyteller.lightcraft.core.PartsPerson
import ai.storyteller.lightcraft.core.partsEdge
import ai.storyteller.lightcraft.core.partsHas
import ai.storyteller.lightcraft.engine.Engine
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max

/** "Which part?": what can be selected of the people on a photo, and what is chosen of it. */
class PartsPage(
    /** The parts go into a new mask (null), are added to the edited one or taken from it (`add`, `subtract`). */
    val op: String?,
    /** The people, from the left. */
    val people: List<PartsPerson>,
    /** Where each of them is on the photo as shown (0–1); null: outside its crop. */
    val places: List<Pair<Double, Double>?>,
) {
    /** Whose parts: 0 everyone's, else the first from the left is 1. */
    var who by mutableIntStateOf(0)

    /** The parts chosen, as tapped. */
    var chosen by mutableStateOf<List<String>>(emptyList())

    /** Each part becomes a mask of its own. */
    var each by mutableStateOf(false)

    /** What is chosen, red, in the photo's shape as shown. */
    var red by mutableStateOf<ImageBitmap?>(null)
    var showRed by mutableStateOf(true)
    var making by mutableStateOf(false)

    val there: Set<String> by derivedStateOf { (if (who == 0) people else listOfNotNull(people.getOrNull(who - 1))).flatMapTo(LinkedHashSet()) { it.parts } }
}

/** Masks for parts of a person: finding them on the photo, choosing them, making the masks. */
class PartsDesk(private val vm: AppViewModel) {
    private var finder: PartsFinder? = null
    private var of: ULong? = null
    private var job: Job? = null
    private var drawing: Job? = null

    /** Look for the people on the edited photo and open the page. Their models are on the phone. */
    fun open(op: String?) {
        val ed = vm.editor ?: return
        val e = vm.engine ?: return
        if (job?.isActive == true) return
        ed.placing = null
        ed.maskPicker = null
        job = vm.viewModelScope.launch {
            vm.aiBusy = "Looking for people…"
            try {
                val began = System.nanoTime()
                val f = finder.takeIf { of == ed.photoId } ?: run {
                    forget()
                    if (vm.remover.memoryTight()) e.trimMemory()
                    val img = withContext(e.viewRenders) { e.session.renderSegmentInput(ed.photoId, partsEdge()) }
                    val me = currentCoroutineContext()
                    vm.finding { AiParts.find(vm.getApplication(), SegInput(img.width.toInt(), img.height.toInt(), img.rgba)) { me.ensureActive() } }.also {
                        finder = it
                        of = ed.photoId
                    }
                }
                val people = withContext(Dispatchers.Default) { f.people() }
                Log.i(TAG, "${people.size} people looked at in ${(System.nanoTime() - began) / 1_000_000} ms")
                if (vm.editor !== ed || ed.tool != MainTool.MASKING) return@launch
                if (people.none { it.parts.isNotEmpty() }) return@launch vm.say("No person found in this photo.")
                val places = e.command { people.map { p -> partsPlace(ed.photoId, p.rect).takeIf { it.size == 2 }?.let { it[0] to it[1] } } }
                if (ed.showMaskOverlay) vm.toggleMaskOverlay()
                ed.partsPage = PartsPage(op, people, places)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.w(TAG, "looking for parts", t)
                vm.say(vm.remover.problem(t))
            } finally {
                vm.aiBusy = null
            }
        }
    }

    /** What was found on [photo] is used for [kinds] of a preset too, without looking again. */
    fun hand(e: Engine, photo: ULong, kinds: List<String>) {
        val f = finder.takeIf { of == photo } ?: return
        kinds.filter { partsHas(it) && !e.session.hasSelection(photo, it) }.takeIf { it.isNotEmpty() }?.let { e.session.setParts(photo, f, it) }
    }

    fun tap(name: String) = change { it.chosen = PartWords.tapped(it.chosen, name) }

    fun clear() = change {
        it.chosen = emptyList()
        it.who = 0
    }

    /** The parts of [who] only (again, or 0: everyone's). */
    fun whose(who: Int) = change {
        it.who = if (it.who == who) 0 else who
        it.chosen = it.chosen.filter { c -> c in it.there }
    }

    private fun change(block: (PartsPage) -> Unit) {
        val ed = vm.editor ?: return
        val p = ed.partsPage?.takeIf { !it.making } ?: return
        block(p)
        draw(ed, p)
    }

    /** The chosen parts, red, as the photo is shown now. */
    private fun draw(ed: EditorState, p: PartsPage) {
        drawing?.cancel()
        val f = finder ?: return
        val e = vm.engine ?: return
        val (names, who) = p.chosen to p.who
        if (names.isEmpty()) {
            p.red = null
            return
        }
        drawing = vm.viewModelScope.launch {
            val image = ed.image ?: return@launch
            val k = RED_EDGE.toFloat() / max(image.width, image.height).coerceAtLeast(1)
            val (w, h) = (image.width * k).toInt().coerceAtLeast(1) to (image.height * k).toInt().coerceAtLeast(1)
            val red = runCatching {
                withContext(Dispatchers.Default) {
                    val a = e.session.partsShown(ed.photoId, f, names, who, w.toUInt(), h.toUInt())
                    val px = IntArray(w * h) { i -> (((a[i].toInt() and 0xFF) * RED_ALPHA).toInt() shl 24) or RED }
                    Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
                }
            }.onFailure { if (it is CancellationException) throw it else Log.w(TAG, "showing the parts", it) }.getOrNull()
            if (ed.partsPage === p && p.chosen == names && p.who == who) p.red = red
        }
    }

    /** The page's X, and Back: no mask. */
    fun close() {
        drawing?.cancel()
        vm.editor?.partsPage = null
    }

    /** The chosen parts as one mask or, with "A mask for each", as several: one step. */
    fun make() {
        val ed = vm.editor ?: return
        val p = ed.partsPage?.takeIf { it.chosen.isNotEmpty() && !it.making } ?: return
        val f = finder ?: return close()
        val into = if (p.op != null) ed.selectedMask ?: return close() else null
        p.making = true
        vm.viewModelScope.launch {
            val parts = runCatching {
                withContext(Dispatchers.Default) { p.chosen.mapNotNull { n -> f.component(n, p.who).ifEmpty { null }?.let(::JSONObject) } }
            }.getOrElse {
                p.making = false
                Log.w(TAG, "making masks of parts", it)
                return@launch vm.say(vm.remover.problem(it))
            }
            if (vm.editor !== ed || ed.partsPage !== p) return@launch
            if (parts.isEmpty()) return@launch close()
            val titles = parts.map { it.optString("name") }
            val masks = if (p.each && into == null) parts.map { listOf(it) } else listOf(parts)
            val list = JSONArray(masks.map { m -> JSONObject().put("name", PartWords.maskName(m.map { it.optString("name") })).put("components", JSONArray(m)) })
            val params = JSONObject().put("masks", list)
            if (into != null) params.put("id", into.toLong()).put("op", p.op)
            Log.i(TAG, "a mask of ${titles.joinToString(", ")}")
            close()
            if (into == null) ed.maskPart = 0
            vm.maskMade(ed, params, lastPart = into != null)
        }
    }

    /** Another photo, or the editor closed: what was found is let go. */
    fun forget() {
        finder?.destroy()
        finder = null
        of = null
    }

    private companion object {
        const val TAG = "Parts"
        const val RED_EDGE = 1000
        const val RED_ALPHA = 0.55f
        const val RED = 0xFF2D2D
    }
}
