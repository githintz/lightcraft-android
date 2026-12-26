package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Photos one by one, to pick and reject: up is a pick, down a reject, sideways the next or the one
 * before; or the buttons. On a wide window what is known of the photo and the buttons are beside it.
 */
@Composable
fun ChoosePage(vm: AppViewModel, c: AppViewModel.Choosing) {
    BackHandler { vm.endChoosing() }
    Box(Modifier.fillMaxSize().background(Lk.back).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}.windowInsetsPadding(WindowInsets.safeDrawing)) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val beside = maxWidth > maxHeight
            if (beside) Row(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Top(vm, c)
                    Photo(vm, c, Modifier.weight(1f).fillMaxWidth())
                    if (this@BoxWithConstraints.maxHeight > 480.dp) Strip(vm, c)
                }
                Column(Modifier.width(284.dp).fillMaxHeight().background(Lk.card).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Facts(vm, c)
                    Stars(vm, c, Modifier.fillMaxWidth())
                    Buttons(c, vm, stacked = true)
                    // (the top has it too)
                    if (this@BoxWithConstraints.maxHeight > 480.dp) LkButton("Edit this photo", Modifier.fillMaxWidth(), filled = false, icon = LkIcon.Edits) { edit(vm, c) }
                }
            } else Column(Modifier.fillMaxSize()) {
                Top(vm, c)
                Photo(vm, c, Modifier.weight(1f).fillMaxWidth())
                Stars(vm, c, Modifier.fillMaxWidth().padding(top = 4.dp))
                Buttons(c, vm, stacked = false)
                Strip(vm, c)
            }
        }
    }
}

private fun edit(vm: AppViewModel, c: AppViewModel.Choosing) {
    c.ids.getOrNull(c.at)?.let(vm::shownPhoto)?.let { vm.openEditor(it) }
}

@Composable
private fun Top(vm: AppViewModel, c: AppViewModel.Choosing) {
    val p = c.ids.getOrNull(c.at)?.let(vm::shownPhoto)
    LkHeader("${c.at + 1} of ${"%,d".format(c.ids.size)}", p?.fileName ?: c.title, onBack = { vm.endChoosing() }) {
        BarButton(LkIcon.Undo, "Undo the last mark", size = 48.dp, tint = if (c.undo.isEmpty()) Lk.outline else Lk.text, enabled = c.undo.isNotEmpty()) { vm.undoChoice() }
        LkButton("Edit", Modifier.padding(end = 10.dp), filled = false, height = 36.dp) { edit(vm, c) }
    }
}

/** What a swipe would do, and how sure (0 to 1). */
private fun meant(o: Offset, reach: Float): Pair<String, Float>? = when {
    abs(o.y) > abs(o.x) && o.y < 0 -> "pick" to (-o.y / reach).coerceAtMost(1f)
    abs(o.y) > abs(o.x) && o.y > 0 -> "reject" to (o.y / reach).coerceAtMost(1f)
    else -> null
}

@Composable
private fun Photo(vm: AppViewModel, c: AppViewModel.Choosing, modifier: Modifier) {
    val id = c.ids.getOrNull(c.at) ?: return
    var size by remember { mutableStateOf(IntSize.Zero) }
    val large = remember { BitmapCache(96 shl 20) }
    val p = vm.shownPhoto(id)
    val picture by produceState<ImageBitmap?>(large.peek("$id") ?: p?.let { vm.thumbnails.peek(vm.thumbnailKey(it)) }, id, size) {
        value = large.peek("$id") ?: p?.let { vm.thumbnails.peek(vm.thumbnailKey(it)) ?: vm.thumbnail(it) }
        if (size == IntSize.Zero || large.peek("$id") != null) return@produceState
        // (going through quickly, the grid's pictures do)
        delay(180)
        vm.largePicture(id, size)?.let {
            large.put("$id", it)
            value = it
        }
        // the next one meanwhile
        c.ids.getOrNull(c.at + 1)?.takeIf { large.peek("$it") == null }?.let { next -> vm.largePicture(next, size)?.let { large.put("$next", it) } }
    }
    val drag = remember(id) { Animatable(Offset.Zero, Offset.VectorConverter) }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val now by rememberUpdatedState(c)
    BoxWithConstraints(
        modifier.clipToBounds().onSizeChanged { size = it }.pointerInput(id) {
            val reach = 96.dp.toPx()
            detectDragGestures(
                onDragEnd = {
                    val o = drag.targetValue
                    val m = meant(o, reach)
                    scope.launch {
                        when {
                            m != null && m.second >= 1f -> {
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                drag.animateTo(Offset(0f, if (m.first == "pick") -size.height.toFloat() else size.height.toFloat()), tween(140))
                                vm.chooseFlag(m.first)
                                drag.snapTo(Offset.Zero)
                            }
                            abs(o.x) > abs(o.y) && abs(o.x) > reach * 0.7f && now.at + (if (o.x < 0) 1 else -1) in now.ids.indices -> {
                                drag.animateTo(Offset(if (o.x < 0) -size.width.toFloat() else size.width.toFloat(), 0f), tween(140))
                                now.at += if (o.x < 0) 1 else -1
                                drag.snapTo(Offset.Zero)
                            }
                            else -> drag.animateTo(Offset.Zero, tween(160))
                        }
                    }
                },
                onDragCancel = { scope.launch { drag.animateTo(Offset.Zero) } },
            ) { change, by ->
                change.consume()
                scope.launch { drag.snapTo(drag.value + by) }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        picture?.let {
            Image(it, p?.fileName, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 4.dp).offset { IntOffset(drag.value.x.roundToInt(), drag.value.y.roundToInt()) })
        }
        val reach = with(androidx.compose.ui.platform.LocalDensity.current) { 96.dp.toPx() }
        val m = meant(drag.value, reach)?.takeIf { it.second > 0.15f }
        val flag = p?.flag
        val say = m?.first ?: when (flag) { PhotoFlag.PICK -> "pick"; PhotoFlag.REJECT -> "reject"; else -> null }
        if (say != null) {
            val pick = say == "pick"
            Row(
                Modifier.align(Alignment.TopCenter).padding(top = 14.dp).background(if (pick) Lk.main.copy(alpha = m?.second ?: 1f) else Lk.shade, CircleShape).padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LkIcon(if (pick) LkIcon.Flag else LkIcon.Close, null, tint = if (pick) Lk.onMain else Lk.problem, size = 16.dp, solid = pick)
                LkText(if (pick) "Pick" else "Rejected", size = 14, color = if (pick) Lk.onMain else Lk.problem, weight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun StarRow(stars: Int, modifier: Modifier = Modifier, onStars: (Int) -> Unit) {
    Row(modifier, horizontalArrangement = Arrangement.Center) {
        (1..5).forEach { n ->
            Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { onStars(n) }.semantics { contentDescription = if (n == 1) "1 star" else "$n stars"; selected = n <= stars }, contentAlignment = Alignment.Center) {
                LkIcon(LkIcon.Star, null, tint = if (n <= stars) Lk.stars else Lk.dim, size = 26.dp, solid = n <= stars)
            }
        }
    }
}

@Composable
private fun Stars(vm: AppViewModel, c: AppViewModel.Choosing, modifier: Modifier) {
    val p = c.ids.getOrNull(c.at)?.let(vm::shownPhoto)
    StarRow(p?.rating?.toInt() ?: 0, modifier) { vm.chooseStars(it) }
}

@Composable
private fun Buttons(c: AppViewModel.Choosing, vm: AppViewModel, stacked: Boolean) {
    val skip = { if (c.at < c.ids.lastIndex) c.at++ }
    if (stacked) {
        LkButton("Pick", Modifier.fillMaxWidth(), icon = LkIcon.Flag) { vm.chooseFlag("pick") }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LkButton("Reject", Modifier.weight(1f), filled = false, color = Lk.problem) { vm.chooseFlag("reject") }
            LkButton("Skip", Modifier.weight(1f), filled = false, onClick = skip)
        }
    } else Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        LkButton("Reject", Modifier.weight(1f), filled = false, icon = LkIcon.Close, color = Lk.problem) { vm.chooseFlag("reject") }
        LkButton("Skip", Modifier.weight(0.8f), filled = false, onClick = skip)
        LkButton("Pick", Modifier.weight(1f), icon = LkIcon.Flag) { vm.chooseFlag("pick") }
    }
}

/** The photos around this one, their marks on them. */
@Composable
private fun Strip(vm: AppViewModel, c: AppViewModel.Choosing) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        val side = 52.dp
        val list = rememberLazyListState()
        val half = with(androidx.compose.ui.platform.LocalDensity.current) { ((maxWidth - side) / 2).roundToPx() }
        LaunchedEffect(c.at) { list.animateScrollToItem(c.at, -half) }
        LazyRow(state = list, contentPadding = PaddingValues(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsIndexed(c.ids, key = { _, id -> id.toLong() }) { i, id ->
                val p = vm.shownPhoto(id)
                Box(
                    Modifier.size(side).clip(RoundedCornerShape(8.dp)).then(if (i == c.at) Modifier.border(2.dp, Lk.main, RoundedCornerShape(8.dp)) else Modifier).clickable(role = Role.Button) { c.at = i },
                ) {
                    if (p != null) {
                        PhotoPicture(p, vm, Modifier.fillMaxSize())
                        if (p.flag == PhotoFlag.REJECT) Box(Modifier.fillMaxSize().background(Lk.back.copy(alpha = 0.6f)))
                        if (p.flag != PhotoFlag.UNFLAGGED) Box(Modifier.align(Alignment.BottomEnd).padding(3.dp).size(16.dp).background(Lk.shade, CircleShape), contentAlignment = Alignment.Center) {
                            if (p.flag == PhotoFlag.PICK) LkIcon(LkIcon.Flag, "Pick", size = 10.dp, solid = true) else LkIcon(LkIcon.Close, "Rejected", tint = Lk.problem, size = 10.dp)
                        }
                    }
                    if (i == c.at) Box(Modifier.fillMaxSize().border(2.dp, Lk.main, RoundedCornerShape(8.dp)))
                }
            }
        }
    }
}

/** What is known of the photo, beside it. */
@Composable
private fun Facts(vm: AppViewModel, c: AppViewModel.Choosing) {
    val p: PhotoInfo = c.ids.getOrNull(c.at)?.let(vm::shownPhoto) ?: return
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        LkText(p.fileName, weight = FontWeight.SemiBold, lines = 1)
        val day = p.captured?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        if (day != null) LkText(LibraryPlan.longDay(day, LocalDate.now()) + (p.captured?.drop(11)?.take(5)?.takeIf { it.length == 5 }?.let { ", $it" } ?: ""), size = 13, color = Lk.dim)
        if (p.camera.isNotBlank()) LkText(cameraName(p.camera), size = 13, color = Lk.dim, lines = 1)
        if (p.lens.isNotBlank()) LkText(p.lens, size = 13, color = Lk.dim, lines = 1)
        LkText("${p.width} × ${p.height} · ${p.format}" + if (p.edited) " · edited" else "", size = 13, color = Lk.dim)
    }
    Spacer(Modifier.height(2.dp))
}
