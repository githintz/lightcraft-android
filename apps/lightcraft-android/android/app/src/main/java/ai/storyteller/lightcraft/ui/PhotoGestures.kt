package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoFlag
import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

/** What one finger swiping over the fitted photo does. */
internal enum class PhotoSwipe { NEIGHBOUR, AWAY, STARS, FLAG }

/**
 * What a swipe that has gone [dx], [dy] px does, begun [across] the photo's view (0 left, 1 right):
 * sideways, the next photo; down, back to the grid; and, with the photo [marking] (alone on the screen),
 * up or down at its left its stars and at its right its flag. Null: nothing yet.
 */
internal fun photoSwipe(dx: Float, dy: Float, across: Float, marking: Boolean): PhotoSwipe? = when {
    abs(dx) >= abs(dy) -> PhotoSwipe.NEIGHBOUR
    marking && across < 1 / 3f -> PhotoSwipe.STARS
    marking && across > 2 / 3f -> PhotoSwipe.FLAG
    dy > 0 -> PhotoSwipe.AWAY
    else -> null
}

/** The stars a swipe [up] dp takes a photo with [from] stars to: one every 36 dp. */
internal fun swipedStars(from: Int, up: Float): Int = (from + (up / 36f).roundToInt()).coerceIn(0, 5)

private val flagSteps = listOf(PhotoFlag.REJECT, PhotoFlag.UNFLAGGED, PhotoFlag.PICK)

/** The flag a swipe [up] dp takes a photo flagged [from] to: Reject, none and Pick, one every 48 dp. */
internal fun swipedFlag(from: PhotoFlag, up: Float): PhotoFlag = flagSteps[(flagSteps.indexOf(from).coerceAtLeast(0) + (up / 48f).roundToInt()).coerceIn(0, 2)]

/** The stars or the flag a swipe is about to give the photo. */
internal data class SwipeMark(val stars: Int? = null, val flag: PhotoFlag? = null)

/** [mark] in the middle of the photo while the finger is down. */
@Composable
internal fun SwipeMarkCard(mark: SwipeMark, modifier: Modifier) {
    val text = mark.stars?.let { if (it == 0) "No stars" else if (it == 1) "1 star" else "$it stars" }
        ?: when (mark.flag) {
            PhotoFlag.PICK -> "Pick"
            PhotoFlag.REJECT -> "Reject"
            else -> "No flag"
        }
    Column(
        modifier.background(Lc.pill, RoundedCornerShape(14.dp)).padding(horizontal = 22.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(if (mark.stars != null) 6.dp else 22.dp)) {
            if (mark.stars != null) {
                for (n in 1..5) LcIcon(if (n <= mark.stars) LcIcon.StarFilled else LcIcon.Star, null, tint = if (n <= mark.stars) Lc.star else Color.White.copy(alpha = 0.5f), size = 30.dp)
            } else {
                listOf(PhotoFlag.REJECT to LcIcon.FlagRejectSolid, PhotoFlag.UNFLAGGED to LcIcon.FlagNone, PhotoFlag.PICK to LcIcon.FlagPickSolid).forEach { (flag, icon) ->
                    LcIcon(icon, null, tint = Color.White.copy(alpha = if (flag == mark.flag) 1f else 0.3f), size = 30.dp)
                }
            }
        }
        Text(text, color = Color.White, fontFamily = Inter, fontSize = 16.sp)
    }
}

/**
 * Waits for [down]'s finger to rest: true once it has been held still for as long as a long press;
 * false when it lifts or moves first, or another finger comes.
 */
internal suspend fun AwaitPointerEventScope.rests(down: PointerInputChange): Boolean = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
    while (true) {
        val ev = awaitPointerEvent(PointerEventPass.Initial)
        val c = ev.changes.firstOrNull { it.id == down.id }
        if (c == null || !c.pressed || ev.changes.size > 1 || (c.position - down.position).getDistance() > viewConfiguration.touchSlop) break
    }
    false
} ?: true

/** [onHeld] while a finger rests on it (true, then false); the finger then does nothing else. A tap or a swipe passes. */
internal fun Modifier.held(key: Any?, onHeld: (Boolean) -> Unit): Modifier = pointerInput(key) {
    awaitEachGesture {
        if (!rests(awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial))) return@awaitEachGesture
        try {
            onHeld(true)
            do {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                ev.changes.forEach { it.consume() }
            } while (ev.changes.any { it.pressed })
        } finally {
            onHeld(false)
        }
    }
}

/**
 * A panel pulled down: it follows the finger, and past 56 dp or with a flick it closes ([onClose]).
 * A list in it scrolls first: only a pull that begins with the list at its top moves the panel.
 */
@Composable
internal fun Modifier.pulledDown(onClose: () -> Unit): Modifier {
    val close by rememberUpdatedState(onClose)
    val density = LocalDensity.current
    var pull by remember { mutableFloatStateOf(0f) }
    val connection = remember(density) { PanelPull(density, { pull }, { pull = it }) { close() } }
    // (the panel's parts that don't scroll pass their drags on as a list at its top does)
    return nestedScroll(connection).scrollable(rememberScrollableState { 0f }, Orientation.Vertical).graphicsLayer { translationY = pull }
}

/** See [pulledDown]. */
internal class PanelPull(density: Density, private val pull: () -> Float, private val move: (Float) -> Unit, private val close: () -> Unit) : NestedScrollConnection {
    private val far = with(density) { 56.dp.toPx() }
    private val flick = with(density) { 500.dp.toPx() }
    private val some = with(density) { 16.dp.toPx() }

    /** The list has scrolled under this finger: it is the list's. */
    private var scrolled = false

    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput || pull() <= 0f || available.y >= 0f) return Offset.Zero
        // pushed up again: the panel goes back before its list moves
        val back = maxOf(available.y, -pull())
        move(pull() + back)
        return Offset(0f, back)
    }

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput) return Offset.Zero
        if (consumed.y != 0f && pull() <= 0f) scrolled = true
        if (scrolled || available.y <= 0f) return Offset.Zero
        move(pull() + available.y)
        return Offset(0f, available.y)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        scrolled = false
        val pulled = pull()
        if (pulled <= 0f) return Velocity.Zero
        if (pulled > far || (available.y > flick && pulled > some)) {
            close()
            move(0f)
        } else {
            animate(pulled, 0f) { v, _ -> move(v) }
        }
        return available
    }
}

/** The rows under a panel swiped: [onUp] opens the last one, [onDown] closes the open one. */
@Composable
internal fun Modifier.swipedRows(onUp: () -> Unit, onDown: () -> Unit): Modifier {
    val up by rememberUpdatedState(onUp)
    val down by rememberUpdatedState(onDown)
    return pointerInput(Unit) {
        var gone = 0f
        detectVerticalDragGestures(onDragStart = { gone = 0f }, onDragEnd = {
            if (gone < -24.dp.toPx()) up() else if (gone > 24.dp.toPx()) down()
        }) { change, by ->
            change.consume()
            gone += by
        }
    }
}
