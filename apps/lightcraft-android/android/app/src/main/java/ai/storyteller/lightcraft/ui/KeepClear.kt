package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.ai.AiFeature
import ai.storyteller.lightcraft.ai.AiModels
import ai.storyteller.lightcraft.ai.SegInput
import ai.storyteller.lightcraft.core.GlowClear
import ai.storyteller.lightcraft.core.ViewGeometry
import android.app.Application
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** The slider that keeps Glow and Halation off the subject. */
const val KEEP_CLEAR = "effects.clear"

/** "What stays clear", open over Effects: things tapped to add them or leave them out, or painted. */
@Stable
class ClearPage {
    var painting by mutableStateOf(false)
    var leaveOut by mutableStateOf(false)

    /** The brush's radius, a share of the photo's long edge. */
    var size by mutableFloatStateOf(0.03f)

    /** A tapped thing is being found, or the subject again. */
    var working by mutableStateOf(false)
}

/** What the line under Keep subject clear says, and its button (null: none). [found]: null while nobody looked. */
internal fun clearLine(found: GlowClear?, looking: Boolean, value: Double): Pair<String, String?> = when {
    looking -> "Finding the subject…" to null
    found == null -> "Finds the person by itself" to null
    !found.any -> "No subject found in this photo" to "Choose it"
    value > 0 -> "Hold the photo to compare" to "Change"
    else -> "Subject found" to "Change"
}

/** Effects › Keep subject clear: finding the subject, and changing what stays clear of Glow and Halation. */
@Stable
class KeepClear(private val vm: AppViewModel) {
    private val app: Application get() = vm.getApplication()
    private var reading: Job? = null
    private var finding: Job? = null

    /** The page was closed just now: the sliders show the end of their list again, where it was opened. */
    var returned = false

    /** The subject is being looked for. */
    var looking by mutableStateOf(false)
        private set

    private fun lit(ed: EditorState) = (ed.control("effects.glow")?.value ?: 0.0) + (ed.control("effects.halation")?.value ?: 0.0) > 0

    private fun amount(ed: EditorState) = ed.control(KEEP_CLEAR)?.value ?: 0.0

    /** Whether holding the photo shows it without the slider. */
    fun compares(ed: EditorState) = ed.tool == MainTool.EDIT && ed.section == EditSection.EFFECTS && ed.effectsTab == "effects" && ed.clearPage == null && lit(ed) && amount(ed) > 0 && ed.clear?.any == true

    /** [ed]'s settings may have changed: what stays clear is read again, and looked for when nobody did and the model is here. */
    fun poke(ed: EditorState) {
        val e = vm.engine ?: return
        if (!lit(ed) || ed.adjusting != null) return
        reading?.cancel()
        reading = vm.viewModelScope.launch {
            val now = runCatching { e.command { glowClear(ed.photoId) } }.getOrElse { return@launch }
            if (vm.editor !== ed) return@launch
            ed.clear = now
            if (now == null && AiModels.ready(app, AiFeature.SUBJECT)) find(ed)
        }
    }

    private fun find(ed: EditorState) {
        val e = vm.engine ?: return
        if (finding?.isActive == true) return
        finding = vm.viewModelScope.launch {
            looking = true
            val page = ed.clearPage
            page?.working = true
            try {
                val img = withContext(e.viewRenders) { e.session.renderSegmentInput(ed.photoId, 512u) }
                val seg = vm.finding { it.subject(SegInput(img.width.toInt(), img.height.toInt(), img.rgba)) }
                if (vm.editor !== ed) return@launch
                // (an edit only when there is something to clear, or it was asked for again: else it is known, no more)
                val put = page != null || amount(ed) > 0
                val now = e.command {
                    setSelection(ed.photoId, "subject", seg)
                    if (put) execute("glow.clearFound", JSONObject().put("seg", JSONObject(seg)).toString())
                    glowClear(ed.photoId)
                }
                if (vm.editor !== ed) return@launch
                ed.clear = now
                if (put) vm.readAgain()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.w(TAG, "finding the subject", t)
                vm.say(vm.remover.problem(t))
            } finally {
                page?.working = false
                looking = false
            }
        }
    }

    /** The slider was let go: the first time, its model is asked for. */
    fun moved() {
        val ed = vm.editor ?: return
        vm.onControlChangeFinished()
        if (amount(ed) <= 0 || ed.clear != null || AiModels.ready(app, AiFeature.SUBJECT)) return
        val need = "%.1f MB".format(java.util.Locale.ROOT, AiModels.missing(app, AiFeature.SUBJECT) / 1_000_000.0)
        vm.aiPrompt = AiPrompt(
            AiFeature.SUBJECT, null, then = { vm.editor?.let(::poke) },
            title = "Keep subject clear",
            text = "To find the subject, LightCraft needs a small model ($need). It is the one Select Subject uses, downloaded once and kept on this device.",
            refused = { if (vm.editor === ed && amount(ed) > 0) vm.undo() },
        )
    }

    fun open() {
        val ed = vm.editor ?: return
        val e = vm.engine ?: return
        ed.clearPage = ClearPage()
        vm.viewAgain()
        vm.viewModelScope.launch { runCatching { e.command { viewGeometry(ed.photoId) } }.onSuccess { ed.geometry = it } }
    }

    fun close() {
        val ed = vm.editor ?: return
        if (ed.clearPage == null) return
        ed.clearPage = null
        returned = true
        vm.forgetTapped()
        vm.viewAgain()
    }

    fun again() {
        val ed = vm.editor ?: return
        if (ed.clearPage?.working != false) return
        if (!AiModels.ready(app, AiFeature.SUBJECT)) return vm.askForModel(AiFeature.SUBJECT) { again() }
        find(ed)
    }

    /** What the photo is at [at] (its own 0–1): a mark's thing is taken away or put back; anything else is found, and added or left out. */
    fun tap(at: Pair<Double, Double>, part: UInt?) {
        val ed = vm.editor ?: return
        val e = vm.engine ?: return
        val page = ed.clearPage?.takeIf { !it.working } ?: return
        if (part != null) return change("glow.clearToggle", JSONObject().put("part", part.toLong()))
        if (at.first !in 0.0..1.0 || at.second !in 0.0..1.0) return
        if (!AiModels.ready(app, AiFeature.OBJECT)) return vm.askForModel(AiFeature.OBJECT) { tap(at, null) }
        page.working = true
        vm.viewModelScope.launch {
            try {
                val out = e.command { glowClearAt(ed.photoId, at.first, at.second) }
                val img = withContext(e.viewRenders) { e.session.renderSegmentInput(ed.photoId, 1024u) }
                val seg = vm.finding { it.objectAt(page, SegInput(img.width.toInt(), img.height.toInt(), img.rgba), listOf(at), emptyList()) }
                if (ed.clearPage === page) change("glow.clearTap", JSONObject().put("x", at.first).put("y", at.second).put("seg", JSONObject(seg)).put("leaveOut", out))
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Log.w(TAG, "finding what was tapped", t)
                vm.say(vm.remover.problem(t))
            } finally {
                page.working = false
            }
        }
    }

    fun paint(path: List<Pair<Double, Double>>) {
        val page = vm.editor?.clearPage ?: return
        val points = JSONArray(path.map { (x, y) -> JSONArray().put(x).put(y) })
        change("glow.clearPaint", JSONObject().put("points", points).put("size", page.size.toDouble()).put("leaveOut", page.leaveOut))
    }

    private fun change(command: String, params: JSONObject) = vm.clearChanged(command, params)

    private companion object {
        const val TAG = "KeepClear"
    }
}

/** Under Glow and Halation, once one of them is on: the slider, what it found, and Change. */
@Composable
internal fun KeepClearRow(vm: AppViewModel, ed: EditorState) {
    val c = ed.control(KEEP_CLEAR) ?: return
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().hiddenWhileDragging().padding(horizontal = 16.dp, vertical = 2.dp).height(1.dp).background(Lc.panelButtonBorder))
        DevelopSlider(c, onChange = { vm.onControlChange(c, it) }, onFinished = vm.clear::moved, onReset = { vm.resetControl(c) }, label = "Keep subject clear")
        val (line, button) = clearLine(ed.clear, vm.clear.looking, c.value)
        Row(Modifier.fillMaxWidth().hiddenWhileDragging().heightIn(min = 44.dp).padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (vm.clear.looking) {
                CircularProgressIndicator(Modifier.size(14.dp), color = Lc.selected, strokeWidth = 2.dp)
                Spacer(Modifier.width(9.dp))
            }
            Text(
                line, color = Lc.panelTextSoft, fontFamily = Inter, fontSize = 13.sp, lineHeight = 17.sp,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (button != null) {
                Box(Modifier.height(44.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { vm.clear.open() }.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                    Text(button, color = Lc.highlight, fontFamily = Inter, fontWeight = FontWeight.Medium, fontSize = 14.sp, maxLines = 1)
                }
            }
        }
    }
}

/** The marks on what stays clear and what doesn't, a finger's taps, and its brush. The red itself is the engine's, in the photo. */
@Composable
fun ClearOverlay(vm: AppViewModel, ed: EditorState, page: ClearPage, geometry: ViewGeometry, imageSize: IntSize, zoom: () -> Float, modifier: Modifier) {
    var trail by remember { mutableStateOf<List<Offset>>(emptyList()) }
    val parts = ed.clear?.parts.orEmpty()
    val shown by rememberUpdatedState(parts)
    Canvas(
        modifier.semantics { contentDescription = if (page.painting) "The photo. Paint over what should stay clear" else "The photo. Tap something to add it or leave it out" }
            .pointerInput(page, geometry, imageSize) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val map = ViewMap(geometry, fittedRect(size, imageSize))
                    val z = zoom()
                    val slop = viewConfiguration.touchSlop / z
                    val path = mutableListOf(down.position)
                    var moved = false
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull() ?: break
                        // a second finger: the photo moves, and nothing is painted
                        if (ev.changes.count { it.pressed } > 1 || c.isConsumed) {
                            trail = emptyList()
                            return@awaitEachGesture
                        }
                        if (!c.pressed) break
                        if (!moved && (c.position - down.position).getDistance() > slop) moved = true
                        if (moved) {
                            if ((c.position - path.last()).getDistance() > 3f / z) {
                                path += c.position
                                if (page.painting) trail = path.toList()
                            }
                            c.consume()
                        }
                    }
                    trail = emptyList()
                    if (page.painting) return@awaitEachGesture vm.clear.paint(path.map(map::photo))
                    if (moved) return@awaitEachGesture
                    fun far(p: ai.storyteller.lightcraft.core.GlowClearPart) = (map.screen(p.x, p.y) - down.position).getDistance()
                    vm.clear.tap(map.photo(down.position), shown.minByOrNull(::far)?.takeIf { far(it) <= 24.dp.toPx() / z }?.part)
                }
            },
    ) {
        val map = ViewMap(geometry, fittedRect(IntSize(size.width.toInt(), size.height.toInt()), imageSize))
        val z = zoom()
        if (!page.painting) for (p in parts) {
            val at = map.screen(p.x, p.y)
            val r = 14.dp.toPx() / z
            drawCircle(Color.Black.copy(alpha = 0.35f), r + 1.5.dp.toPx() / z, at)
            drawCircle(if (p.clear) Lc.primaryBlue else Color.Black.copy(alpha = 0.4f), r, at)
            drawCircle(Color.White, r - 1.dp.toPx() / z, at, style = Stroke(2.dp.toPx() / z))
            if (p.clear) {
                val s = 1.dp.toPx() / z
                val mark = Path().apply { moveTo(at.x - 5.5f * s, at.y + 0.3f * s); lineTo(at.x - 1.7f * s, at.y + 4.1f * s); lineTo(at.x + 5.8f * s, at.y - 3.8f * s) }
                drawPath(mark, Color.White, style = Stroke(2.2f * s, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
        if (trail.isNotEmpty()) {
            val path = Path().apply {
                moveTo(trail[0].x, trail[0].y)
                trail.drop(1).forEach { lineTo(it.x, it.y) }
            }
            drawPath(path, if (page.leaveOut) Color.White.copy(alpha = 0.4f) else RED, style = Stroke(2 * map.radius(page.size.toDouble()), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

private val RED = Color(0x8CFF2D2D)

/** "What stays clear": in the panel's place, upright at most [most] high (null: beside the photo). */
@Composable
fun ClearPanel(vm: AppViewModel, ed: EditorState, page: ClearPage, most: Dp?, modifier: Modifier) {
    Column(
        modifier.background(Lc.panel.copy(alpha = 1f)).then(if (most != null) Modifier.heightIn(max = most) else Modifier).verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val sides = Modifier.padding(horizontal = 16.dp)
        Row(sides, verticalAlignment = Alignment.CenterVertically) {
            Text("What stays clear", color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, modifier = Modifier.weight(1f).semantics { heading() })
            if (page.working) CircularProgressIndicator(Modifier.size(18.dp), color = Lc.selected, strokeWidth = 2.dp)
        }
        val how = when {
            page.painting && page.leaveOut -> "Paint over what should have the light again."
            page.painting -> "Paint over what should stay clear."
            ed.clear?.any == true -> "Tap something to add it or leave it out."
            else -> "Tap something in the photo, or paint over it."
        }
        Text("Red stays free of Glow and Halation. $how", color = Lc.panelTextSoft, fontFamily = Inter, fontSize = 14.sp, lineHeight = 20.sp, modifier = sides)
        if (page.painting) {
            Row(sides, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Wide("Add", Modifier.weight(1f), on = !page.leaveOut) { page.leaveOut = false }
                Wide("Leave out", Modifier.weight(1f), on = page.leaveOut) { page.leaveOut = true }
            }
            DevelopSlider(
                brushControl("clear.size", "Size", 2.0, 100.0, 30.0, page.size.toDouble() * 1000),
                onChange = { page.size = (it / 1000).toFloat() }, onFinished = {}, onReset = { page.size = 0.03f },
            )
            Wide("Done painting", sides.fillMaxWidth(), filled = true) { page.painting = false }
        } else {
            Row(sides, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Wide("Find again", Modifier.weight(1f), enabled = !page.working) { vm.clear.again() }
                Wide("Paint", Modifier.weight(1f), enabled = !page.working) { page.painting = true }
            }
            Wide("Done", sides.fillMaxWidth(), filled = true) { vm.clear.close() }
        }
    }
}

@Composable
private fun Wide(text: String, modifier: Modifier, filled: Boolean = false, on: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(9.dp)
    Box(
        modifier.height(46.dp).clip(shape).background(if (filled) Lc.primaryBlue else if (on) Color(0xFF1A1A1A) else Color.Transparent)
            .then(if (filled) Modifier else Modifier.border(1.dp, if (on) Lc.primaryBlue else Color(0xFF5A5A5A), shape))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (filled) Color.White else Lc.panelText.copy(alpha = if (enabled) 1f else 0.45f), fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1)
    }
}
