package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.ViewGeometry
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val areaRed = Color(0x80FF3B3B)
private val soft = Color(0xFFB4B4B4)
private val seat = Color(0xFF101010)
private val seatOn = Color(0xFF3B3B3B)
private val caution = Color(0xFFF5B04C)
private val tickRed = Color(0xFFE5383B)

/** What of the photo is on the screen, as its corners on it (0–1). */
private fun ViewMap.corners(r: Rect) = listOf(photo(r.topLeft), photo(r.topRight), photo(r.bottomRight), photo(r.bottomLeft))

/**
 * Remove › Objects over the photo: a tap or a circle chooses a thing, a brush adds to it or rubs
 * out; what is chosen is red. A ring stands where something was removed.
 */
@Composable
fun ObjectOverlay(vm: AppViewModel, ed: EditorState, geometry: ViewGeometry, imageSize: IntSize, zoom: () -> Float, visible: () -> Rect, modifier: Modifier) {
    val o = ed.objects
    var trail by remember { mutableStateOf<List<Offset>>(emptyList()) }
    val rings = if (o.area != null || o.working != null) emptyList() else ed.spots.mapIndexedNotNull { i, s -> if (s.patch != null) ObjectRemover.ringAt(s)?.let { i to it } else null }
    val shownRings by rememberUpdatedState(rings)
    val pulse = if (o.working != null) {
        val t = rememberInfiniteTransition(label = "removing")
        t.animateFloat(1f, 0.35f, infiniteRepeatable(tween(600), RepeatMode.Reverse), label = "removing")
    } else {
        null
    }
    val plan = o.plan
    val shownPlan by rememberUpdatedState(plan)
    val sweep = if (o.looking != null) {
        val t = rememberInfiniteTransition(label = "looking")
        t.animateFloat(-0.35f, 1.35f, infiniteRepeatable(tween(1600)), label = "looking")
    } else {
        null
    }
    val shape = o.shape
    Canvas(
        modifier.semantics { contentDescription = if (plan != null) "The photo. Tap a tick to keep something, a ring to remove it" else "The photo. Tap something or circle it to choose it" }.pointerInput(geometry, imageSize) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val map = ViewMap(geometry, fittedRect(size, imageSize))
                val z = zoom()
                val slop = viewConfiguration.touchSlop / z
                val path = mutableListOf(down.position)
                var moved = false
                val painting = o.area != null && o.tool != PickTool.PICK
                val found = shownPlan != null
                while (true) {
                    val ev = awaitPointerEvent()
                    val c = ev.changes.firstOrNull() ?: break
                    // a second finger: the photo moves, and nothing is chosen
                    if (ev.changes.count { it.pressed } > 1 || c.isConsumed) {
                        trail = emptyList()
                        return@awaitEachGesture
                    }
                    if (!c.pressed) break
                    if (!moved && (c.position - down.position).getDistance() > slop) moved = true
                    if (moved) {
                        if ((c.position - path.last()).getDistance() > 3f / z) {
                            path += c.position
                            if (o.working == null && o.looking == null && (painting || !found)) trail = path.toList()
                        }
                        c.consume()
                    }
                }
                trail = emptyList()
                if (o.working != null || o.looking != null) return@awaitEachGesture
                val on = path.map { map.photo(it) }
                if (painting) {
                    vm.remover.paint(on)
                    return@awaitEachGesture
                }
                val list = shownPlan
                if (list != null) {
                    // a tick, or the thing itself
                    val near = list.things.indices.minByOrNull { i -> (list.things[i].at.let { (x, y) -> map.screen(x, y) } - down.position).getDistance() }
                    val hit = near?.takeIf { i -> (list.things[i].at.let { (x, y) -> map.screen(x, y) } - down.position).getDistance() <= 22.dp.toPx() / z }
                    if (!moved) (hit ?: list.thingAt(on[0]))?.let { vm.remover.tick(it) }
                    return@awaitEachGesture
                }
                val ring = if (moved) null else shownRings.minByOrNull { (_, p) -> (map.screen(p.first, p.second) - down.position).getDistance() }
                    ?.takeIf { (_, p) -> (map.screen(p.first, p.second) - down.position).getDistance() <= 22.dp.toPx() / z }
                if (ring != null) vm.remover.ring(ring.first) else vm.remover.pick(if (moved) on else on.take(1), map.corners(visible()))
            }
        },
    ) {
        val map = ViewMap(geometry, fittedRect(IntSize(size.width.toInt(), size.height.toInt()), imageSize))
        val z = zoom()
        if (shape != null) {
            val path = Path().apply {
                fillType = PathFillType.EvenOdd
                for (l in shape.outlines) {
                    for (i in 0 until l.size / 2) map.screen(l[2 * i], l[2 * i + 1]).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) }
                    close()
                }
            }
            val k = pulse?.value ?: 1f
            drawPath(path, areaRed.copy(alpha = areaRed.alpha * k))
            drawPath(path, Color.White.copy(alpha = k), style = Stroke(1.5.dp.toPx() / z, join = StrokeJoin.Round))
        }
        if (plan != null && o.working == null && !o.brushing) {
            plan.things.forEachIndexed { i, t ->
                val at = map.screen(t.at.first, t.at.second)
                val r = 14.dp.toPx() / z
                val ticked = i in plan.on
                drawCircle(Color.Black.copy(alpha = 0.35f), r + 1.5.dp.toPx() / z, at)
                drawCircle(if (ticked) tickRed else Color.Black.copy(alpha = 0.4f), r, at)
                drawCircle(Color.White, r - 1.dp.toPx() / z, at, style = Stroke(2.dp.toPx() / z))
                if (ticked) {
                    val s = 1.dp.toPx() / z
                    val mark = Path().apply { moveTo(at.x - 5.5f * s, at.y + 0.3f * s); lineTo(at.x - 1.7f * s, at.y + 4.1f * s); lineTo(at.x + 5.8f * s, at.y - 3.8f * s) }
                    drawPath(mark, Color.White, style = Stroke(2.2f * s, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
        }
        sweep?.value?.let { k ->
            val photo = fittedRect(IntSize(size.width.toInt(), size.height.toInt()), imageSize)
            val (x, w) = photo.left + photo.width * k to photo.width * 0.3f
            clipRect(photo.left, photo.top, photo.right, photo.bottom) {
                drawRect(
                    Brush.horizontalGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.22f), Color.Transparent), x - w / 2, x + w / 2),
                    photo.topLeft, photo.size,
                )
            }
        }
        for ((i, p) in rings) {
            val at = map.screen(p.first, p.second)
            val r = 8.dp.toPx() / z
            drawCircle(Color.Black.copy(alpha = 0.35f), r + 2.dp.toPx() / z, at)
            drawCircle(Color.White, r, at, style = Stroke(2.dp.toPx() / z))
            if (i == o.ring) drawCircle(Color.White, 3.5.dp.toPx() / z, at)
        }
        if (trail.isNotEmpty()) {
            val path = Path().apply {
                moveTo(trail[0].x, trail[0].y)
                trail.drop(1).forEach { lineTo(it.x, it.y) }
            }
            if (o.area != null && o.tool != PickTool.PICK) {
                val ink = if (o.tool == PickTool.PAINT) areaRed else Color.White.copy(alpha = 0.5f)
                drawPath(path, ink, style = Stroke(2 * map.radius(o.brush.toDouble()), cap = StrokeCap.Round, join = StrokeJoin.Round))
            } else {
                drawPath(path, Color.White.copy(alpha = 0.16f))
                drawPath(path, Color.White, style = Stroke(3.dp.toPx() / z, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

/** Remove's panel: Objects or Spots, and what each needs. */
@Composable
fun RemoveSheet(vm: AppViewModel, ed: EditorState, modifier: Modifier) {
    val o = ed.objects
    val r = vm.remover
    val sideways = LocalSheetLimit.current == null
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.then(if (sideways) Modifier.fillMaxSize() else Modifier.widthIn(max = 512.dp).fillMaxWidth()).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = if (sideways) 16.dp else 12.dp, bottom = 12.dp).heightIn(min = if (sideways) 0.dp else 168.dp),
            verticalArrangement = Arrangement.spacedBy(if (sideways) 14.dp else 8.dp),
        ) {
            val shape = o.shape
            val download = r.download
            val plan = o.plan
            if (r.objects && (o.working != null || o.looking != null)) {
                o.looking?.let { Looking(r, it) } ?: if (plan != null) WorkingFound(r, o) else Working(r)
                if (sideways) Aside("Everything happens on this device.")
                return@Column
            }
            if (r.objects && plan != null && download != null) {
                Getting(r, download)
                return@Column
            }
            if (r.objects && plan != null) {
                Found(r, o, plan)
                if (sideways) Aside(if (plan.kind == FindKind.PEOPLE) "Tap a tick to keep someone. Paint adds what was missed, Rub out takes away." else "Tap a tick to keep a line. Paint adds what was missed, Rub out takes away.")
                return@Column
            }
            if (r.objects && shape != null) {
                Chosen(r, o, shape)
                if (sideways) Aside("Paint a little past the edges. Two fingers zoom and move the photo. Paint over a shadow too, or it stays.")
                return@Column
            }
            Seats(listOf("Objects", "Spots"), if (r.objects) 0 else 1, Modifier.fillMaxWidth()) { r.choose(it == 0) }
            val gone = o.done?.let { d -> ed.spots.count { it.patch in d.patches } } ?: 0
            when {
                !r.objects -> SpotsPanel(vm, ed)
                download != null -> Getting(r, download)
                o.ring != null && ed.spots.getOrNull(o.ring!!)?.patch != null -> {
                    Result(r, o, ed.spots[o.ring!!].patch!!)
                    if (sideways) Aside("Tap or circle the next thing you want gone. Hold the eye to compare.")
                }
                gone > 0 -> {
                    Lines("${o.done!!.kind.count(gone)} removed", if (gone == 1) "Tap the white ring to change it." else "Tap a white ring to change just one.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Wide(if (gone == 1) "Put it back" else "Put all back", Modifier.weight(1f)) { r.putAllBack() }
                        Wide("Done", Modifier.weight(1f), filled = true) { r.doneSeen() }
                    }
                    if (sideways) Aside("Hold the eye to compare with the photo as it was.")
                }
                else -> {
                    val nothing = o.nothing
                    if (nothing != null) Lines(nothing.none, nothing.noneHint) else Lines("Tap or circle something to remove it", "Or let LightCraft find them for you:")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Wide(FindKind.PEOPLE.button, Modifier.weight(1f), icon = LcIcon.People) { r.find(FindKind.PEOPLE) }
                        Wide(FindKind.LINES.button, Modifier.weight(1f), icon = LcIcon.PowerLines) { r.find(FindKind.LINES) }
                    }
                    if (sideways) Aside(if (ed.spots.any { it.patch != null }) "Tap a white ring to change or put back what you removed." else "For small things, zoom in with two fingers first.")
                }
            }
        }
    }
}

/** What is chosen will go: the ways to choose, a hint or the brush's size, and Remove. */
@Composable
private fun Chosen(r: ObjectRemover, o: ObjectState, shape: AreaShape) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Seats(PickTool.entries.map { it.label }, o.tool.ordinal, Modifier.weight(1f), size = 14) { o.tool = PickTool.entries[it] }
        Box(Modifier.height(44.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { r.clear() }.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
            Text("Clear", color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
    }
    if (o.tool == PickTool.PICK) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (shape.big) CautionSign()
            Text(
                if (shape.big) "A big area. It looks right in the whole photo, but can look soft when you zoom in."
                else "Missing a part? Tap that too. Paint over its shadow, or the shadow stays.",
                color = Lc.panelText, fontFamily = Inter, fontSize = 14.sp, lineHeight = 19.sp,
            )
        }
    } else {
        DevelopSlider(
            brushControl("brush.objects", "Size", 2.0, 100.0, 25.0, o.brush * 1000.0),
            onChange = { o.brush = (it / 1000).toFloat() }, onFinished = {}, onReset = { o.brush = 0.025f },
        )
    }
    Wide(if (shape.things > 1) "Remove ${shape.things} things" else "Remove", Modifier.fillMaxWidth(), filled = true, enabled = shape.things > 0) { r.remove() }
}

@Composable
private fun Working(r: ObjectRemover) {
    Column(Modifier.fillMaxWidth().height(96.dp), verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, trackColor = Color.White.copy(alpha = 0.25f), strokeWidth = 2.5.dp)
            Text("Removing…", color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        }
        Text("A few seconds. You can zoom in meanwhile.", color = soft, fontFamily = Inter, fontSize = 14.sp)
    }
    Wide("Stop", Modifier.fillMaxWidth()) { r.stop() }
}

@Composable
private fun Lines(first: String, second: String) = Column(Modifier.padding(top = 6.dp, bottom = 2.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
    Text(first, color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
    Text(second, color = soft, fontFamily = Inter, fontSize = 14.sp, lineHeight = 20.sp)
}

/** Looking for people or power lines. */
@Composable
private fun Looking(r: ObjectRemover, kind: FindKind) {
    Column(Modifier.fillMaxWidth().height(96.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, trackColor = Color.White.copy(alpha = 0.25f), strokeWidth = 2.5.dp)
            Text(kind.looking, color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        }
    }
    Wide("Stop", Modifier.fillMaxWidth()) { r.stop() }
}

/** Removing what was found, one after the other. */
@Composable
private fun WorkingFound(r: ObjectRemover, o: ObjectState) {
    val at = o.at
    Column(Modifier.fillMaxWidth().height(96.dp), verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, trackColor = Color.White.copy(alpha = 0.25f), strokeWidth = 2.5.dp)
            Text(if (at == null) "Removing…" else "Removing ${at.first} of ${at.second}", color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        }
        val part = at?.let { (it.first - 1f) / it.second } ?: 0f
        LinearProgressIndicator(progress = { maxOf(part, o.working ?: 0f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(4.dp), color = Lc.toolChosen, trackColor = Color(0xFF3A3A3A), gapSize = 0.dp, drawStopIndicator = {})
    }
    Wide("Stop", Modifier.fillMaxWidth()) { r.stop() }
}

/** What was found: how much of it, why some isn't ticked, the brush, and Remove. */
@Composable
private fun Found(r: ObjectRemover, o: ObjectState, plan: RemovePlan) {
    val big = plan.big
    if (o.brushing) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Seats(listOf(PickTool.PAINT.label, PickTool.RUB.label), if (o.tool == PickTool.RUB) 1 else 0, Modifier.weight(1f), size = 14) { o.tool = if (it == 1) PickTool.RUB else PickTool.PAINT }
            Quiet("Back") { r.brushing(false) }
        }
        DevelopSlider(
            brushControl("brush.objects", "Size", 2.0, 100.0, 25.0, o.brush * 1000.0),
            onChange = { o.brush = (it / 1000).toFloat() }, onFinished = {}, onReset = { o.brush = 0.025f },
        )
    } else {
        Row(Modifier.fillMaxWidth().height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${plan.kind.count(plan.things.size)} found", color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
            Box(Modifier.height(44.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { r.allOrNone() }.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                Text(if (plan.all) "Choose none" else "Choose all", color = Color(0xFF6CB0FF), fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button) { r.clear() }.semantics { contentDescription = "Close without removing" }, contentAlignment = Alignment.Center) {
                MdIcon(MdIcon.Close, null, tint = Lc.panelText)
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (big) CautionSign()
            Text(if (big) "A big area. It looks right in the whole photo, but can look soft when you zoom in." else plan.hint, color = Lc.panelText, fontFamily = Inter, fontSize = 14.sp, lineHeight = 19.sp)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!o.brushing) Wide("Paint", icon = MdIcon.Brush) { r.brushing(true) }
        val n = plan.on.size
        val text = if (n > 0) "Remove ${plan.kind.count(n)}" else if (plan.onlyPainted) "Remove what is red" else plan.kind.nobody
        Wide(text, Modifier.weight(1f), filled = true, enabled = o.area?.isEmpty == false) { r.removeFound() }
    }
}

/** The chosen ring's object: its results, another try, and the way back. */
@Composable
private fun Result(r: ObjectRemover, o: ObjectState, patch: String) {
    val all = o.results[patch]
    val at = all?.indexOfFirst { it.patch == patch }?.coerceAtLeast(0) ?: 0
    val n = all?.size ?: 1
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF2A2A2A)), verticalAlignment = Alignment.CenterVertically) {
            Arrow(MdIcon.ChevronLeft, "The result before", at > 0) { r.step(-1) }
            Text("Result ${at + 1} of $n", color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.weight(1f))
            Arrow(MdIcon.ChevronRight, "The next result", at < n - 1) { r.step(1) }
        }
        Wide("Try again", icon = MdIcon.RotateRight) { r.again() }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Wide("Change the area", Modifier.weight(1.12f), size = 14) { r.change() }
        Wide("Put it back", Modifier.weight(1f), size = 14) { r.putBack() }
    }
}

@Composable
private fun Arrow(icon: MdIcon, label: String, enabled: Boolean, onClick: () -> Unit) = Box(
    Modifier.width(40.dp).height(44.dp).alpha(if (enabled) 1f else 0.35f).clickable(enabled = enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = label },
    contentAlignment = Alignment.Center,
) { MdIcon(icon, null, tint = Lc.panelText) }

/** The download's progress, or that it stopped. */
@Composable
private fun Getting(r: ObjectRemover, d: RemoveDownload) {
    val error = d.error
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(if (error == null) "Getting what it needs" else "Not here yet", color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text("${d.done / 1_000_000} of ${wholeMegabytes(d.total)}", color = soft, fontFamily = Inter, fontSize = 14.sp)
        }
        LinearProgressIndicator(progress = { (d.done.toFloat() / d.total.coerceAtLeast(1)).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(4.dp), color = Lc.toolChosen, trackColor = Color(0xFF3A3A3A), gapSize = 0.dp, drawStopIndicator = {})
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(error ?: "You can go on editing. Spots work already.", color = soft, fontFamily = Inter, fontSize = 14.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
            if (error != null) Quiet("Go on") { r.get(d.need) }
            Quiet("Cancel") { r.cancelGet() }
        }
    }
}

@Composable
private fun Quiet(text: String, onClick: () -> Unit) = Box(
    Modifier.height(44.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp), contentAlignment = Alignment.Center,
) { Text(text, color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }

internal fun wholeMegabytes(bytes: Long) = "${(bytes + 500_000) / 1_000_000} MB"

/** The first time: what Objects needs. */
@Composable
fun RemoveDownloadDialog(vm: AppViewModel) {
    val r = vm.remover
    val need = r.asking ?: return
    val size = remember(need) { wholeMegabytes(r.missing(need)) }
    AlertDialog(
        onDismissRequest = r::notNow,
        containerColor = Lc.dialog,
        title = { Text(need.title, fontFamily = Inter, fontWeight = FontWeight.SemiBold, color = Lc.panelText, fontSize = 19.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(need.text, color = Lc.panelText, fontFamily = Inter, fontSize = 15.sp, lineHeight = 21.sp)
                Text("It needs one download of $size, kept on this device. Your photos stay on it too.", color = Lc.panelText, fontFamily = Inter, fontSize = 15.sp, lineHeight = 21.sp)
            }
        },
        confirmButton = { Wide("Download", filled = true) { r.get(need) } },
        dismissButton = { Quiet("Not now") { r.notNow() } },
    )
}

/** A choice of a few, side by side. */
@Composable
private fun Seats(labels: List<String>, chosen: Int, modifier: Modifier, size: Int = 15, onPick: (Int) -> Unit) {
    Row(modifier.height(44.dp).clip(RoundedCornerShape(9.dp)).background(seat).padding(3.dp)) {
        labels.forEachIndexed { i, l -> Seat(l, i == chosen, size) { onPick(i) } }
    }
}

@Composable
private fun RowScope.Seat(label: String, on: Boolean, size: Int, onClick: () -> Unit) = Box(
    Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(7.dp)).background(if (on) seatOn else Color.Transparent).selectable(on, role = Role.Tab, onClick = onClick),
    contentAlignment = Alignment.Center,
) { Text(label, color = if (on) Color.White else Color(0xFFC2C2C2), fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = size.sp, maxLines = 1) }

@Composable
private fun Wide(text: String, modifier: Modifier = Modifier, filled: Boolean = false, enabled: Boolean = true, icon: Glyph? = null, size: Int = 15, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier.height(44.dp).alpha(if (enabled) 1f else 0.4f).clip(shape)
            .then(if (filled) Modifier.background(Lc.primaryBlue) else Modifier.border(1.dp, Color(0xFF6E6E6E), shape))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = if (size < 15) 8.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) {
            GlyphIcon(icon, null, tint = Lc.panelText, size = 18.dp)
            Spacer(Modifier.width(8.dp))
        }
        Text(text, color = if (filled) Color.White else Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = size.sp, maxLines = 1)
    }
}

/** Sideways there is room to say more, under a line. */
@Composable
private fun Aside(text: String) {
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(Lc.divider))
    Text(text, color = soft, fontFamily = Inter, fontSize = 14.sp, lineHeight = 20.sp)
}

@Composable
private fun CautionSign() = Canvas(Modifier.size(22.dp)) {
    val w = 1.8.dp.toPx()
    val s = size.width
    drawPath(Path().apply { moveTo(s * 0.5f, s * 0.12f); lineTo(s * 0.93f, s * 0.87f); lineTo(s * 0.07f, s * 0.87f); close() }, caution, style = Stroke(w, join = StrokeJoin.Round))
    drawLine(caution, Offset(s * 0.5f, s * 0.4f), Offset(s * 0.5f, s * 0.62f), w, StrokeCap.Round)
    drawCircle(caution, w * 0.6f, Offset(s * 0.5f, s * 0.75f))
}
