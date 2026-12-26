package ai.storyteller.lightcraft.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Photos chosen by a finger dragged across the grid from [anchor], in the grid's [order]: everything between
 * is added to [base] (what was chosen before), or, begun on a photo already chosen, taken out of it. Going
 * back lets go of what the finger has left again.
 */
internal class AcrossSelection<T>(private val order: List<T>, private val anchor: Int, private val base: Set<T>) {
    private val add = order[anchor] !in base

    fun to(index: Int): Set<T> {
        val range = order.subList(minOf(anchor, index), maxOf(anchor, index) + 1)
        return if (add) base + range else base - range.toSet()
    }
}

/** Which of a row's photos is at [x], [widths] wide with [gap] between them (a gap or past the end: the nearest). */
internal fun cellAt(x: Float, widths: List<Float>, gap: Float): Int {
    var right = 0f
    widths.forEachIndexed { i, w ->
        right += w + gap
        if (x < right - gap / 2) return i
    }
    return widths.lastIndex
}

/** How wide the photos of [row] are ([aspects] all the segment's), in a grid [inner] wide. */
internal fun rowWidths(row: GridRow, aspects: (Int) -> Double, full: Boolean, square: Float?, inner: Float, gap: Float): List<Float> {
    val shapes = (row.start until row.end).map { aspects(it).coerceIn(0.25, 4.0).toFloat() }
    if (full) {
        val room = inner - gap * (shapes.size - 1)
        val sum = shapes.sum()
        return shapes.map { it / sum * room }
    }
    return shapes.map { square ?: (it * row.height) }
}

/** The key of the list's item under [y] and how far down it is, a heading held at the top before what is under it. */
internal fun LazyListState.keyAt(y: Float): Any? {
    val at = y + layoutInfo.viewportStartOffset
    val under = layoutInfo.visibleItemsInfo.filter { at >= it.offset && at < it.offset + it.size }
    return (under.firstOrNull { it.contentType == "heading" } ?: under.firstOrNull())?.key
}

/**
 * Press and hold a photo, then drag across the grid to choose all between; near its top or foot the
 * grid scrolls along. [at] says which photo (by its place in the grid) is under a point; [begin] is told
 * the one held and [across] each one reached.
 */
@Composable
internal fun Modifier.selectAcross(list: LazyListState, at: (Offset) -> Int?, begin: (Int) -> Unit, across: (Int) -> Unit): Modifier {
    val photoAt by rememberUpdatedState(at)
    val start by rememberUpdatedState(begin)
    val reach by rememberUpdatedState(across)
    val haptics = LocalHapticFeedback.current
    return pointerInput(list) {
        val edge = 72.dp.toPx()
        val fastest = 16.dp.toPx()
        coroutineScope {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (!rests(down)) return@awaitEachGesture
                var last = photoAt(down.position) ?: return@awaitEachGesture
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                start(last)
                var finger = down.position
                var moved = false
                fun reachFinger() {
                    val i = photoAt(Offset(finger.x, finger.y.coerceIn(0f, size.height - 1f))) ?: return
                    if (i != last) {
                        last = i
                        reach(i)
                    }
                }
                val scrolling = launch {
                    while (true) {
                        withFrameNanos { }
                        val into = when {
                            !moved -> 0f
                            finger.y < edge -> (finger.y - edge) / edge
                            finger.y > size.height - edge -> (finger.y - (size.height - edge)) / edge
                            else -> 0f
                        }.coerceIn(-1f, 1f)
                        if (into != 0f) {
                            list.scrollBy(into * fastest)
                            reachFinger()
                        }
                    }
                }
                try {
                    do {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        ev.changes.firstOrNull { it.id == down.id }?.let { finger = it.position }
                        if ((finger - down.position).getDistance() > viewConfiguration.touchSlop) moved = true
                        ev.changes.forEach { it.consume() }
                        if (moved) reachFinger()
                    } while (ev.changes.any { it.pressed })
                } finally {
                    scrolling.cancel()
                }
            }
        }
    }
}
