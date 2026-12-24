package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.ViewGeometry
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.hypot
import kotlinx.coroutines.delay

/** A gradient about to be drawn on the photo: its kind (`linear`, `radial`), and `add` or `subtract` for a part of the chosen mask. */
data class MaskPlacing(val kind: String, val op: String?)

/** The tools' blue over the photo. */
private val toolBlue = Color(0xFF1473E6)
private val drawnTint = Color(0xFF4A8DF0)

internal fun ViewMap.screen(units: PhotoUnits, p: Pt): Offset = units.back(p).let { (x, y) -> screen(x, y) }

/** The screen's dp in long edges of the photo, [zoom] times in. */
internal fun androidx.compose.ui.unit.Density.dpOnPhoto(map: ViewMap, zoom: Float): Double =
    1.dp.toPx() / (map.radius(1.0) * zoom.coerceAtLeast(1f)).coerceAtLeast(1e-6f).toDouble()

/** A gradient's lines and dots, its turn handle on [side]; [screen] is where a point of the photo is, [dp] the screen's there. */
internal fun DrawScope.drawGradient(g: GradientShape, screen: (Pt) -> Offset, dp: Double, side: Int, handles: Boolean = true) {
    val shade = Color.Black.copy(alpha = 0.5f)
    val grips = g.grips(dp, side).associate { it.first to screen(it.second) }
    when (g) {
        is RadialShape -> {
            fun ellipse(k: Double) = Path().apply {
                for (i in 0..72) {
                    val t = Math.toRadians(i * 5.0)
                    val p = screen(g.at(g.rx * k * Math.cos(t), g.ry * k * Math.sin(t)))
                    if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
                }
                close()
            }
            val edge = ellipse(1.0)
            drawPath(edge, shade, style = Stroke(3.dp.toPx()))
            drawPath(edge, Color.White, style = Stroke(1.5.dp.toPx()))
            if (handles) {
                if (g.feather in 1.0..99.0) drawPath(ellipse(1 - g.feather / 100), Color.White.copy(alpha = 0.8f), style = Stroke(1.dp.toPx(), pathEffect = dashes()))
                drawLine(Color.White, screen(g.at(0.0, -side * g.ry)), grips.getValue(Grip.TURN), 1.dp.toPx())
            }
        }
        is LinearShape -> {
            val a = screen(g.start)
            val b = screen(g.end)
            val d = b - a
            val len = hypot(d.x, d.y).coerceAtLeast(1e-3f)
            val along = Offset(-d.y / len, d.x / len) * (size.width + size.height)
            val mid = (a + b) / 2f
            drawLine(Color.White, a - along, a + along, 1.5.dp.toPx())
            drawLine(Color.White.copy(alpha = 0.7f), mid - along, mid + along, 1.dp.toPx())
            drawLine(Color.White, b - along, b + along, 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.3.dp.toPx())))
        }
    }
    if (!handles) return
    grips.forEach { (grip, at) ->
        when (grip) {
            Grip.TURN -> drawTurnHandle(at)
            Grip.FEATHER -> {
                drawCircle(toolBlue, 5.dp.toPx(), at)
                drawCircle(Color.White, 5.dp.toPx(), at, style = Stroke(1.5.dp.toPx()))
            }
            else -> {
                drawCircle(if (grip == Grip.MOVE) Color.White else Color.Black.copy(alpha = 0.6f), 7.dp.toPx(), at)
                drawCircle(Color.White, 7.dp.toPx(), at, style = Stroke(2.dp.toPx()))
            }
        }
    }
}

private operator fun Offset.times(f: Float) = Offset(x * f, y * f)

private fun DrawScope.dashes() = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))

/** The blue disc that turns a gradient: an arrow going round on it. */
private fun DrawScope.drawTurnHandle(at: Offset) {
    val r = 12.dp.toPx()
    drawCircle(toolBlue, r, at)
    drawCircle(Color.White, r, at, style = Stroke(1.8.dp.toPx()))
    val a = 5.2.dp.toPx()
    val w = Stroke(1.7.dp.toPx(), cap = StrokeCap.Round)
    drawArc(Color.White, 20f, 285f, false, Offset(at.x - a, at.y - a), Size(2 * a, 2 * a), style = w)
    // its point, at the arc's end (305 degrees round)
    val tip = at + Offset((a * Math.cos(Math.toRadians(305.0))).toFloat(), (a * Math.sin(Math.toRadians(305.0))).toFloat())
    val k = 3.4.dp.toPx()
    drawLine(Color.White, tip, tip + Offset(0.15f * k, -k), 1.7.dp.toPx(), StrokeCap.Round)
    drawLine(Color.White, tip, tip + Offset(-k, 0.1f * k), 1.7.dp.toPx(), StrokeCap.Round)
}

/** The brush at [at], radius [r]: a ring where it ends, a dashed one where its soft edge begins. */
internal fun DrawScope.drawBrushRings(at: Offset, r: Float, feather: Float, erase: Boolean, fill: Boolean = false) {
    val (inner, outer) = brushRings(r, feather)
    val color = if (erase) Color(0xFFE04A4A) else drawnTint
    if (fill) {
        drawCircle(color.copy(alpha = 0.28f), outer, at)
        drawCircle(color.copy(alpha = 0.3f), inner, at)
    }
    drawCircle(Color.Black.copy(alpha = 0.45f), outer, at, style = Stroke(3.5.dp.toPx()))
    drawCircle(Color.White, outer, at, style = Stroke(1.8.dp.toPx()))
    if (inner > 2.dp.toPx() && outer - inner > 2.dp.toPx()) drawCircle(Color.White, inner, at, style = Stroke(1.3.dp.toPx(), pathEffect = dashes()))
}

/** The brush in the middle of the photo, while its Size or Feather changes and a moment after. */
@Composable
fun BrushRing(ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, modifier: Modifier) {
    var shown by remember { mutableStateOf(false) }
    val before = remember { ed.maskBrushTouched }
    LaunchedEffect(ed.maskBrushTouched) {
        if (ed.maskBrushTouched == before) return@LaunchedEffect
        shown = true
        delay(1200)
        shown = false
    }
    if (!shown) return
    Canvas(modifier) {
        val map = ViewMap(geometry, fittedRect(IntSize(size.width.toInt(), size.height.toInt()), imageSize))
        drawBrushRings(center, map.radius(ed.maskBrushSize.toDouble()), ed.maskBrushFeather, ed.maskErase, fill = true)
    }
}

/** A new gradient going on the photo: drag to draw it, or tap for one of the usual size there. Two fingers still move the photo. */
@Composable
fun PlaceShapeOverlay(vm: AppViewModel, placing: MaskPlacing, geometry: ViewGeometry, imageSize: IntSize, zoom: () -> Float, modifier: Modifier) {
    var drawn by remember(placing) { mutableStateOf<GradientShape?>(null) }
    val currentGeometry by rememberUpdatedState(geometry)
    val currentSize by rememberUpdatedState(imageSize)
    Canvas(
        modifier.pointerInput(placing) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val g = currentGeometry
                val map = ViewMap(g, fittedRect(size, currentSize))
                val units = PhotoUnits(g.width, g.height)
                fun at(p: Offset) = units.of(map.photo(p))
                val from = at(down.position)
                val right = at(down.position + Offset(1f, 0f)) - from
                var shape: GradientShape? = null
                while (true) {
                    val ev = awaitPointerEvent()
                    val c = ev.changes.firstOrNull() ?: break
                    // a second finger: the photo's
                    if (ev.changes.count { it.pressed } > 1 || c.isConsumed) {
                        drawn = null
                        return@awaitEachGesture
                    }
                    if (!c.pressed) break
                    c.consume()
                    // shorter than this it's a tap
                    val far = (c.position - down.position).getDistance() * zoom() > 16.dp.toPx()
                    shape = if (far) drawnShape(placing.kind, from, at(c.position), right) else null
                    drawn = shape
                }
                drawn = null
                vm.placeShape(units, shape ?: placedShape(placing.kind, from, right, zoom().coerceAtLeast(1f).toDouble()))
            }
        },
    ) {
        val shape = drawn ?: return@Canvas
        val map = ViewMap(geometry, fittedRect(IntSize(size.width.toInt(), size.height.toInt()), imageSize))
        val units = PhotoUnits(geometry.width, geometry.height)
        drawOnZoomed(zoom()) { drawGradient(shape, { map.screen(units, it) }, dpOnPhoto(map, 1f), 1, handles = false) }
    }
}

/** Hold it to see the photo without its edits, where a finger on the photo does something else. */
@Composable
fun EyeButton(vm: AppViewModel, ed: EditorState, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(if (ed.showingBefore) toolBlue else Color(0xB8141414))
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    vm.showBefore(true, eye = true)
                    try {
                        do {
                            val ev = awaitPointerEvent()
                            ev.changes.forEach { it.consume() }
                        } while (ev.changes.any { it.pressed })
                    } finally {
                        vm.showBefore(false)
                    }
                }
            }
            .semantics {
                contentDescription = "Hold to see it without edits"
                role = Role.Button
                // (a screen reader's tap: on, and off again)
                onClick {
                    vm.showBefore(!ed.showingBefore, eye = true)
                    true
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        MdIcon(MdIcon.Visibility, null, tint = Color.White, size = 22.dp)
    }
}
