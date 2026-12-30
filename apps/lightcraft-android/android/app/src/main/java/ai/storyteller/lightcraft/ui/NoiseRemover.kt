package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.ai.AiFeature
import ai.storyteller.lightcraft.ai.AiModels
import ai.storyteller.lightcraft.ai.AiNoise
import ai.storyteller.lightcraft.core.NoiseInfo
import ai.storyteller.lightcraft.core.NoiseStage
import ai.storyteller.lightcraft.engine.Engine
import ai.storyteller.lightcraft.shutterkeep.BatchSaveWorker
import ai.storyteller.lightcraft.shutterkeep.Shutterkeep
import android.app.Application
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Amount noise removal starts with. */
const val NOISE_START = 75.0

/** Noise is being removed, or waits for its turn. */
val NoiseInfo.busy: Boolean get() = stage == NoiseStage.WAITING || stage == NoiseStage.CLEANING

/** What the switch shows: on, unless it can't do anything for this photo. */
val NoiseInfo.on: Boolean get() = stage != NoiseStage.OFF && stage != NoiseStage.NOT_RAW && stage != NoiseStage.NOT_THIS

/** The line under "Remove noise". [format]: the file's kind ("JPEG"); [waits]: the original is still on its way. */
internal fun noiseLine(info: NoiseInfo?, raw: Boolean, format: String, waits: Boolean): String = when {
    !raw -> "Only for RAW photos. This is a ${format.ifBlank { "finished picture" }}: use Smooth."
    info == null -> ""
    info.stage == NoiseStage.NOT_THIS -> "Only for RAW photos as the camera took them. This one was put together from several: use Smooth."
    info.on && waits -> "The original is on its way. You can go on editing"
    else -> when (info.stage) {
        NoiseStage.NO_MODEL -> "Needs a small download on this phone first"
        NoiseStage.WAITING, NoiseStage.CLEANING -> "You can go on editing"
        NoiseStage.READY -> "Hold the photo to see it before"
        NoiseStage.FAILED -> "Not done: ${info.why}"
        else -> info.iso?.let { "This photo: ISO %,d".format(it.toInt()) } ?: "Takes the grain out and keeps the detail"
    }
}

/** What came of removing the noise of several photos: [changed] have the setting; [saving]: their files are being made. */
class NoiseRun(val ids: List<Long>, val changed: Int, val saving: Boolean, val charger: Boolean, val linked: Boolean, val mark: ULong)

/** Detail › Noise › Remove noise, for the open photo and for several. */
@Stable
class NoiseRemover(private val vm: AppViewModel) {
    private val app: Application get() = vm.getApplication()
    private var job: Job? = null
    private var of: EditorState? = null
    private var asked = false
    private var again = false

    /** The several photos last done, until its card is closed. */
    var run by mutableStateOf<NoiseRun?>(null)
        private set

    fun closeRun() {
        run = null
    }

    /**
     * [ed]'s settings, its file or the model may have changed: look, and carry on until there is nothing
     * more to do. [retry]: try again what failed.
     */
    fun poke(ed: EditorState, retry: Boolean = false) {
        val e = vm.engine ?: return
        if (!ed.info.raw) return
        again = again || retry
        asked = true
        if (of === ed && job?.isActive == true) return
        job?.cancel()
        of = ed
        job = vm.viewModelScope.launch {
            while (vm.editor === ed) {
                asked = false
                val waits = ed.cloud != null
                val retryNow = again && !waits
                if (retryNow) again = false
                val i = runCatching { e.command { noisePump(ed.photoId, retryNow, !waits) } }.getOrNull() ?: break
                if (vm.editor !== ed) break
                val drawn = ed.noise?.generation
                ed.noise = i
                if (i.on && i.amount > 0 && drawn != i.generation) vm.redraw(part = i.busy)
                if (i.busy && !waits) delay(PUMP_MS) else if (!asked) break
            }
        }
    }

    /** The editor closed. */
    fun stop() {
        job?.cancel()
        of = null
        val e = vm.engine ?: return
        vm.viewModelScope.launch { runCatching { e.command { noiseStop() } } }
    }

    fun set(on: Boolean) {
        val ed = vm.editor ?: return
        if (!ed.info.raw || ed.noise?.stage == NoiseStage.NOT_THIS) return
        if (on && !AiModels.ready(app, AiFeature.NOISE)) return vm.askForModel(AiFeature.NOISE) { set(true) }
        vm.setNoise(on, null)
        again = true
        if (on) vm.setFullQuality(true)
    }

    /** The open photo's noise is on and its model isn't here: asked for. */
    fun getModel() = vm.askForModel(AiFeature.NOISE) { vm.editor?.let { poke(it, retry = true) } }

    fun resetAmount() = vm.setNoise(true, NOISE_START)

    /** Waits until [ed]'s photo is cleaned, before it is saved from the editor (its view stays quick meanwhile). */
    suspend fun finish(ed: EditorState) {
        poke(ed)
        while (vm.editor === ed && of === ed && job?.isActive == true && (ed.noise == null || ed.noise?.busy == true)) delay(PUMP_MS)
        if (ed.noise?.stage == NoiseStage.NO_MODEL) throw IllegalStateException("removing the noise needs a small download first: Detail › Noise")
    }

    /** What the pill over the photo says while the part on the screen is being cleaned (null: nothing). */
    fun pill(ed: EditorState): String? =
        "Cleaning what you see…".takeIf { ed.noise?.let { it.busy && !it.shown } == true && ed.cloud == null && AiNoise.showsParts && ed.zoom > 1.01f && !ed.showingBefore }

    /** The ring at the top was tapped. */
    fun tell(ed: EditorState) {
        val i = ed.noise ?: return
        val text = if (i.total == 0u) "Getting ready to clean the photo" else "Cleaning the whole photo: ${i.done.toInt() * 100 / i.total.toInt()} %"
        ed.barPill = text
        vm.viewModelScope.launch {
            delay(1800)
            if (ed.barPill == text) ed.barPill = null
        }
    }

    // ------------------------------------------------------------------ several photos

    /** Remove the noise of the chosen photos, and with [save] make their files, with [charger] once the phone is charging. */
    fun onSelected(amount: Double, save: Boolean, charger: Boolean) {
        val e = vm.engine ?: return
        val ids = vm.selected.toList()
        if (ids.isEmpty()) return
        // (the files need the model; the setting alone doesn't, but this is the moment to ask)
        if (!AiModels.ready(app, AiFeature.NOISE)) return vm.askForModel(AiFeature.NOISE) { onSelected(amount, save, charger) }
        vm.viewModelScope.launch {
            runCatching {
                e.command {
                    val raws = ids.filter { photo(it)?.raw == true }
                    raws to setNoise(raws, true, amount)
                }
            }
                .onSuccess { (raws, set) ->
                    val photos = raws.map { it.toLong() }
                    if (save && photos.isNotEmpty()) withContext(Dispatchers.IO) { BatchSaveWorker.start(app, photos, vm.exportChoice.json(), charger) }
                    run = NoiseRun(photos, raws.size, save, charger, Shutterkeep.linked(app), set.mark)
                    vm.selectionChanged(raws)
                }
                .onFailure { vm.say(it.message) }
        }
    }

    fun undoRun() {
        val r = run ?: return
        val e = vm.engine ?: return
        run = null
        vm.viewModelScope.launch {
            if (r.saving) withContext(Dispatchers.IO) { BatchSaveWorker.drop(app, r.ids) }
            val undone = runCatching { e.command { undoAt(r.mark) } }.getOrDefault(false)
            if (!undone) vm.say("Can't undo that now: other changes came after it")
            vm.selectionChanged(r.ids.map { it.toULong() })
        }
    }

    // ------------------------------------------------------------------ what is kept

    suspend fun kept(e: Engine): Long = runCatching { e.command { noiseCache() } }.getOrNull()?.bytes?.toLong() ?: 0L

    fun keepAtMost(gigabytes: Int, then: () -> Unit) {
        val e = vm.engine ?: return
        app.getSharedPreferences("library", Application.MODE_PRIVATE).edit().putInt("noiseGb", gigabytes).apply()
        vm.viewModelScope.launch {
            runCatching { e.command { noiseLimit(gigabytes.toUInt()) } }
            then()
        }
    }

    fun clearKept(then: () -> Unit) {
        val e = vm.engine ?: return
        vm.viewModelScope.launch {
            runCatching { e.command { noiseClear() } }.onFailure { vm.say(it.message) }
            then()
        }
    }

    fun deleteModel(then: () -> Unit) {
        val e = vm.engine ?: return
        vm.viewModelScope.launch {
            withContext(Dispatchers.IO) { AiModels.delete(app, AiFeature.NOISE) }
            runCatching { e.command { noiseModelChanged() } }
            then()
        }
    }

    private companion object {
        const val PUMP_MS = 200L
    }
}
