package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.ai.PartWords
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

private val chip = Color(0xFF2A2A2A)
private val chipLine = Color(0xFF5A5A5A)
private val quiet = Color(0xFFB4B4B4)

/** "Which part?" over the photo: the X, and whether the chosen parts are shown red. */
@Composable
fun PartsBar(vm: AppViewModel, page: PartsPage, modifier: Modifier) = Row(modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
    BarButton(MdIcon.Close, "Close without a mask", size = 48.dp, tint = Lc.barIcon) { vm.parts.close() }
    Spacer(Modifier.weight(1f))
    BarButton(LcIcon.MaskOverlay, if (page.showRed) "Hide the red" else "Show the red", size = 48.dp, tint = if (page.showRed) Lc.barIconOn else Lc.barIcon) { page.showRed = !page.showRed }
}

/** The chosen parts in red, and a number on each person when there are several (a tap: only theirs). */
@Composable
fun PartsOverlay(vm: AppViewModel, page: PartsPage, imageSize: IntSize, zoom: () -> Float, modifier: Modifier) {
    val text = rememberTextMeasurer()
    val size by rememberUpdatedState(imageSize)
    val numbers = if (page.people.size > 1) page.places else emptyList()
    Canvas(
        modifier.semantics { contentDescription = "The photo" }.pointerInput(page) {
            detectTapGestures { at ->
                val photo = fittedRect(this.size, size)
                val near = numbers.withIndex().mapNotNull { (i, p) -> p?.let { i + 1 to (Offset(photo.left + (it.first * photo.width).toFloat(), photo.top + (it.second * photo.height).toFloat()) - at).getDistance() } }
                    .minByOrNull { it.second }
                if (near != null && near.second <= 26.dp.toPx() / zoom()) vm.parts.whose(near.first)
            }
        },
    ) {
        val photo = fittedRect(IntSize(this.size.width.toInt(), this.size.height.toInt()), imageSize)
        page.red?.takeIf { page.showRed }?.let {
            drawImage(it, dstOffset = IntOffset(photo.left.roundToInt(), photo.top.roundToInt()), dstSize = IntSize(photo.width.roundToInt(), photo.height.roundToInt()))
        }
        val z = zoom()
        numbers.forEachIndexed { i, p ->
            if (p == null) return@forEachIndexed
            val at = Offset(photo.left + (p.first * photo.width).toFloat(), photo.top + (p.second * photo.height).toFloat())
            val on = page.who == 0 || page.who == i + 1
            val r = 13.dp.toPx() / z
            drawCircle(if (on) Lc.primaryBlue else Color.Black.copy(alpha = 0.45f), r, at)
            drawCircle(Color.White, r, at, style = Stroke(1.8.dp.toPx() / z))
            val n = text.measure("${i + 1}", TextStyle(color = Color.White, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = (13f / z).sp))
            drawText(n, topLeft = at - Offset(n.size.width / 2f, n.size.height / 2f))
        }
    }
}

/**
 * The page's panel: whose parts (when there are several people), the parts found, and the button that
 * makes the mask. Upright under the photo, at most [most] high; sideways beside it ([most] null).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PartsPanel(vm: AppViewModel, page: PartsPage, most: Dp?, modifier: Modifier) {
    val several = page.people.size > 1
    Column(modifier.background(Lc.panel.copy(alpha = 1f)).then(if (most != null) Modifier.heightIn(max = most) else Modifier)) {
        Row(Modifier.fillMaxWidth().height(50.dp).padding(start = 16.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (several) "Which part, of whom?" else "Which part?",
                color = Lc.panelText, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            val any = page.chosen.isNotEmpty() || page.who != 0
            Box(Modifier.height(44.dp).clip(RoundedCornerShape(8.dp)).clickable(enabled = any, role = Role.Button) { vm.parts.clear() }.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                Text("Clear", color = if (any) Lc.highlight else chipLine, fontFamily = Inter, fontSize = 14.5.sp)
            }
        }
        Column(Modifier.weight(1f, fill = most == null).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            if (several) {
                FlowRow(Modifier.padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip("Everyone", page.who == 0, one = true) { if (page.who != 0) vm.parts.whose(0) }
                    page.people.indices.forEach { i -> Chip("${i + 1}", page.who == i + 1, one = true, spoken = "Person ${i + 1}") { vm.parts.whose(i + 1) } }
                }
            }
            for ((title, names) in PartWords.offered(page.there)) {
                Text(title, color = quiet, fontFamily = Inter, fontSize = 13.sp, modifier = Modifier.padding(bottom = 7.dp).semantics { heading() })
                FlowRow(Modifier.padding(bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    names.forEach { n -> Chip(PartWords.title(n), n in page.chosen, one = false) { vm.parts.tap(n) } }
                }
            }
            PartWords.leftOut(page.there, several && page.who == 0).takeIf { it.isNotEmpty() }?.let {
                Text(it, color = quiet, fontFamily = Inter, fontSize = 13.5.sp, lineHeight = 19.sp, modifier = Modifier.padding(bottom = 12.dp))
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF333333)))
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (page.op == null) {
                Row(
                    Modifier.height(46.dp).clip(RoundedCornerShape(8.dp)).toggleable(page.each, role = Role.Switch) { page.each = it },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    LcSwitch(page.each, behind = Lc.panel.copy(alpha = 1f))
                    Text("A mask for each", color = Lc.panelText, fontFamily = Inter, fontSize = 14.sp, lineHeight = 17.sp, modifier = Modifier.widthIn(max = with(LocalDensity.current) { 68.sp.toDp() }))
                }
            }
            val n = page.chosen.size
            Box(
                Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(9.dp)).background(if (n > 0) Lc.primaryBlue else Color(0xFF2F2F2F))
                    .clickable(enabled = n > 0 && !page.making, role = Role.Button) { vm.parts.make() },
                contentAlignment = Alignment.Center,
            ) {
                if (page.making) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                else Text(
                    when {
                        n == 0 -> "Tap a part"
                        page.op == "add" -> "Add to the mask"
                        page.op != null -> "Take away"
                        page.each && n > 1 -> "Make $n masks"
                        else -> "Make the mask"
                    },
                    color = if (n > 0) Color.White else Color(0xFFA8A8A8), fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1,
                )
            }
        }
    }
}

/** A part or a person to choose; [one]: one of several, not a mark of its own. */
@Composable
private fun Chip(label: String, on: Boolean, one: Boolean, spoken: String? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier.height(40.dp).widthIn(min = 44.dp).clip(shape).background(if (on) Lc.primaryBlue else chip).border(1.dp, if (on) Lc.primaryBlue else chipLine, shape)
            .then(if (one) Modifier.selectable(on, role = Role.RadioButton, onClick = onClick) else Modifier.toggleable(on, role = Role.Checkbox) { onClick() })
            .then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (on && !one) {
            MdIcon(MdIcon.Check, null, tint = Color.White, size = 16.dp)
            Spacer(Modifier.width(6.dp))
        }
        Text(label, color = if (on) Color.White else Lc.panelText, fontFamily = Inter, fontSize = 14.5.sp, maxLines = 1)
    }
}
