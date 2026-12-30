package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoInfo
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** A page's top that slides away as its photos scroll up, and back as they scroll down. */
class SlideAway {
    /** How much of it is away (px), and how tall it is. */
    var gone by mutableFloatStateOf(0f)
        private set
    internal var height = 0f
        set(value) {
            field = value
            if (gone > value) gone = value
        }

    /** While photos are chosen it stays as it is. */
    internal var held = false

    val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (held) return Offset.Zero
            val next = (gone - available.y).coerceIn(0f, height)
            val used = gone - next
            gone = next
            return Offset(0f, used)
        }
    }

    /** All of it in place again. */
    suspend fun show() = animate(gone, 0f, animationSpec = tween(150)) { v, _ -> gone = v }
}

/**
 * [top] over [body], sliding away with [slide]; [body] takes the room it leaves. While photos are
 * chosen [over] covers what shows of the top, at least [pin] of it, and [list] is scrolled by what
 * that adds, so the photo under the finger stays there.
 */
@Composable
fun SlidingPage(
    slide: SlideAway,
    modifier: Modifier = Modifier,
    list: LazyListState? = null,
    pin: Dp = 0.dp,
    over: @Composable () -> Unit = {},
    top: @Composable () -> Unit,
    body: @Composable () -> Unit,
) {
    val least = with(LocalDensity.current) { pin.roundToPx() }
    val was = remember { intArrayOf(least) }
    slide.held = least > 0
    SideEffect {
        if (was[0] == least) return@SideEffect
        val shows = (slide.height - slide.gone).roundToInt()
        val by = maxOf(shows, least) - maxOf(shows, was[0])
        was[0] = least
        if (by != 0 && list != null) list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset + by)
    }
    Layout(
        modifier = modifier.clipToBounds().nestedScroll(slide.connection),
        content = {
            Box { top() }
            Box { body() }
            Box { over() }
        },
    ) { m, c ->
        val head = m[0].measure(c.copy(minWidth = c.maxWidth, minHeight = 0))
        slide.height = head.height.toFloat()
        val shows = head.height - slide.gone.roundToInt()
        val y = maxOf(shows, least)
        val bar = m[2].measure(Constraints.fixed(c.maxWidth, if (least > 0) y else 0))
        val rest = m[1].measure(c.copy(minWidth = c.maxWidth, minHeight = (c.maxHeight - y).coerceAtLeast(0), maxHeight = (c.maxHeight - y).coerceAtLeast(0)))
        layout(c.maxWidth, c.maxHeight) {
            head.place(0, shows - head.height)
            rest.place(0, y)
            bar.place(0, 0)
        }
    }
}

/** The gap between the photos of a grid. */
const val GRID_GAP = 2f

/** How many photos past the screen have their pictures read ahead while scrolling. */
private const val PREFETCH_AHEAD = 60

/** Where the photo under the fingers is to stay while a pinch changes the grid's rows. */
private class PinchAnchor(val photo: Int, val y: Float)

/** The list's item [y] px down the screen (a heading held at the top before what is under it). */
private fun LazyListState.itemAt(y: Float): Int? {
    val at = y + layoutInfo.viewportStartOffset
    val under = layoutInfo.visibleItemsInfo.filter { at >= it.offset && at < it.offset + it.size }
    return (under.firstOrNull { it.contentType == "heading" } ?: under.firstOrNull())?.index
}

/**
 * Two fingers pinch the photos a step larger or smaller, as they move: [step] is told +1 (larger) or
 * −1 with where the fingers' middle is, and says whether there was such a step. One finger still scrolls.
 */
internal fun Modifier.pinchSteps(step: (Int, Offset) -> Boolean): Modifier = composed {
    val haptics = LocalHapticFeedback.current
    val onStep by rememberUpdatedState(step)
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var pinch: PinchSteps? = null
            do {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                if (ev.changes.count { it.pressed } >= 2) {
                    val p = pinch ?: PinchSteps().also { pinch = it }
                    val by = p.moved(ev.calculateZoom())
                    if (by != 0 && onStep(by, ev.calculateCentroid(useCurrent = true))) haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    ev.changes.forEach { it.consume() }
                } else if (pinch != null) {
                    // the finger that stays doesn't scroll what the two just sized
                    ev.changes.forEach { it.consume() }
                }
            } while (ev.changes.any { it.pressed })
        }
    }
}

/**
 * The grid of [vm]'s view: headings that stay at the top and fold, the photos square or at their own
 * shape, pinched larger or smaller a step at a time, held and dragged over to choose, and a handle at
 * the side to jump through the years. [above]: [aboveCount] items of the page's own before the photos.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhotoGrid(vm: AppViewModel, list: LazyListState, modifier: Modifier = Modifier, aboveCount: Int = 0, onTop: () -> Unit = {}, heading: @Composable (GridSection) -> Unit = { SectionHeading(vm, it) }, above: LazyListScope.() -> Unit = {}) {
    val grid = vm.grid
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxSize()) {
        val width = maxWidth.value
        val columns = PhotoSteps.columns(vm.photoStep, width)
        // one photo across is as wide as the screen: at its own shape, nothing of it cut off
        val own = vm.ownShape || columns == 1
        val square = (width - GRID_GAP * (columns - 1)) / columns
        val cell = if (!own) square else if (columns == 1) width * 1.6f else square * 0.75f
        val rows = remember(grid.sections, vm.folded, columns, own, width, aboveCount) { GridRows(grid.sections, vm.folded, aboveCount, columns, cell, width, GRID_GAP, own) }
        val shown by rememberUpdatedState(rows)

        // a pinch: the photo under the fingers stays there; the window turned or its panes changed: the first photo does
        val anchor = remember { arrayOfNulls<PinchAnchor>(1) }
        val before = remember { arrayOfNulls<GridRows>(1) }
        SideEffect {
            val a = anchor[0]
            val old = before[0]
            anchor[0] = null
            before[0] = rows
            if (a != null) {
                val (item, tall) = rows.itemOfPhoto(a.photo)
                list.requestScrollToItem(item, -(a.y - with(density) { tall.dp.toPx() } / 2f).roundToInt())
            } else if (old != null && old !== rows && old.photos == rows.photos && (old.columns != rows.columns || old.cell != rows.cell) && list.firstVisibleItemIndex > aboveCount) {
                list.requestScrollToItem(rows.itemOfPhoto(old.firstPhotoAt(list.firstVisibleItemIndex)).first)
            }
        }

        // the pictures of the rows coming up, read from the phone ahead of the scroll
        LaunchedEffect(list, grid) {
            var before = -1
            snapshotFlow { list.firstVisibleItemIndex to list.layoutInfo.visibleItemsInfo.size }.distinctUntilChanged().collectLatest { (first, n) ->
                val r = shown
                val order = grid.photos
                if (order.isEmpty()) return@collectLatest
                val from = r.firstPhotoAt(first)
                val to = r.firstPhotoAt(first + n).coerceAtLeast(from)
                val down = first >= before
                before = first
                vm.prefetchTiles(
                    if (down) order.subList(to.coerceAtMost(order.size), (to + PREFETCH_AHEAD).coerceAtMost(order.size))
                    else order.subList((from - PREFETCH_AHEAD).coerceAtLeast(0), from.coerceAtMost(order.size)).asReversed(),
                )
            }
        }

        fun photoAt(o: Offset): Int? = list.itemAt(o.y)?.let { shown.photoAt(it, o.x / density.density) }
        val across = remember { arrayOfNulls<AcrossSelection<ULong>>(1) }
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(GRID_GAP.dp),
            modifier = Modifier.fillMaxSize().selectAcross(
                list,
                ::photoAt,
                begin = { i ->
                    val s = AcrossSelection(vm.photos.map { it.id }, i, if (vm.selecting) vm.selected else emptySet())
                    across[0] = s
                    vm.chooseSelected(s.to(i))
                },
                across = { i -> across[0]?.let { vm.chooseSelected(it.to(i)) } },
            ).pinchSteps { by, at ->
                // between two photos, or on a heading: the first photo under it
                val photo = photoAt(at) ?: shown.firstPhotoAt(list.itemAt(at.y) ?: list.firstVisibleItemIndex)
                vm.stepPhotos(by).also { if (it) anchor[0] = PinchAnchor(photo, at.y) }
            },
        ) {
            above()
            grid.sections.forEachIndexed { si, s ->
                if (s.title != null) {
                    stickyHeader(key = "h:${s.key}", contentType = "heading") { heading(s) }
                }
                items(rows.rows(si), key = { "r:${s.photos[rows.row(si, it).start].id}" }, contentType = { "row" }) { i ->
                    val r = rows.row(si, i)
                    val fills = rows.fills(r)
                    Row(Modifier.fillMaxWidth().height(r.height.dp), horizontalArrangement = Arrangement.spacedBy(GRID_GAP.dp)) {
                        for (at in r.start until r.end) {
                            val p = s.photos[at]
                            val aspect = p.aspect.coerceIn(0.25, 4.0).toFloat()
                            val size = if (fills) Modifier.weight(aspect) else Modifier.width(if (own) (aspect * r.height).dp else square.dp)
                            PhotoTile(p, vm, size.fillMaxHeight(), small = columns > 4 && width / columns < 80f)
                        }
                    }
                }
            }
        }
        if (!vm.selecting) DateHandleBar(list, grid, rows, onTop, Modifier.align(Alignment.TopEnd).padding(top = if (grid.sections.any { it.title != null }) HEADING_ROOM else 0.dp))
    }
}

/** A heading: what day (month, trip) it is, how many photos, and an arrow that folds them away; choosing, a circle for all of them. */
@Composable
internal fun SectionHeading(vm: AppViewModel, s: GridSection) {
    val folded = s.key in vm.folded
    val chosen = if (vm.selecting) s.photos.count { it.id in vm.selected } else 0
    Row(
        Modifier.fillMaxWidth().background(Lk.back).then(
            if (vm.selecting) Modifier.clickable(role = Role.Checkbox, onClickLabel = if (chosen == s.photos.size) "Choose none of these" else "Choose all of these") { vm.toggleSection(s) }
            else Modifier.clickable(role = Role.Button, onClickLabel = if (folded) "Show the photos" else "Fold the photos away") { vm.toggleFold(s.key) },
        ).height(52.dp).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            LkText(s.title.orEmpty(), Modifier.semantics { heading() }, weight = FontWeight.SemiBold, lines = 1)
            (if (chosen > 0) "$chosen of ${LibraryPlan.photoCount(s.photos.size)}" else s.sub)?.let { LkText(it, size = 13, color = Lk.dim, lines = 1) }
        }
        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            if (vm.selecting) ChoiceMark(chosen == s.photos.size) else LkIcon(LkIcon.Up, null, Modifier.rotate(if (folded) 180f else 0f), tint = Lk.dim, size = 20.dp)
        }
    }
}

/** The circle of a photo (or of a day) while photos are chosen: empty, or filled with a tick. */
@Composable
fun ChoiceMark(on: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier.size(22.dp).background(if (on) Lk.main else Lk.shade.copy(alpha = 0.35f), CircleShape).then(if (on) Modifier else Modifier.border(2.dp, Lk.onShade, CircleShape)),
        contentAlignment = Alignment.Center,
    ) { if (on) LkIcon(LkIcon.Check, "Chosen", tint = Lk.onMain, size = 15.dp) }
}

/** The picture of a library photo at a tile's size, as soon as there is one (a small one first). */
@Composable
fun PhotoPicture(photo: PhotoInfo, vm: AppViewModel, modifier: Modifier = Modifier, description: String? = photo.fileName) {
    val key = vm.thumbnailKey(photo)
    val thumb by produceState(vm.thumbnails.peek(key) ?: vm.peekSmall(photo), key, vm.previewVersion) {
        if (vm.thumbnails.peek(key) == null) vm.smallPicture(photo)?.let { value = it }
        if (value == null) launch { vm.fetchedSmall(photo)?.let { if (value == null) value = it } }
        vm.thumbnail(photo)?.let { value = it }
    }
    Box(modifier.background(Lk.card)) {
        thumb?.let { Image(it, contentDescription = description, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
    }
}

/** A photo of a grid, with its marks: edited and stars at the bottom left, its flag at the right, what a stack is at the top. */
@Composable
fun PhotoTile(photo: PhotoInfo, vm: AppViewModel, modifier: Modifier, small: Boolean = false) {
    val marks = vm.grid.marksOf(photo)
    val badge = vm.stackBadges[photo.id]
    val chosen = vm.selecting && photo.id in vm.selected
    val merging = vm.grid.pending[photo.id]
    Box(
        modifier
            .background(if (chosen) Lk.fill else Lk.card)
            .clickable { if (vm.selecting) vm.toggleSelected(photo.id) else if (merging != null) vm.merges.status = merging.key else vm.openEditor(photo) }
            // (a finger held on it is the grid's: [selectAcross])
            .semantics {
                contentDescription = merging?.let { "${if (it.hdr) "HDR" else "Panorama"} of ${it.shots.size} photos, ${pendingWord(it).lowercase()}" } ?: photo.fileName
                selected = chosen
                onLongClick("Choose") {
                    if (vm.selecting) vm.toggleSelected(photo.id) else vm.startSelecting(photo.id)
                    true
                }
            },
    ) {
        Box(if (chosen) Modifier.fillMaxSize().padding(if (small) 5.dp else 9.dp).clip(RoundedCornerShape(8.dp)) else Modifier.fillMaxSize()) {
            // (named by its tile, also before it is there)
            if (merging != null) PendingTile(merging, small) { PhotoPicture(photo, vm, Modifier.fillMaxSize(), description = null) }
            else PhotoPicture(photo, vm, Modifier.fillMaxSize(), description = null)
            if (merging != null) {
                if (!small && badge != null) TileLabel(badge, Modifier.align(Alignment.TopEnd).padding(4.dp))
            } else if (vm.showMarks) {
                if (marks.reject) Box(Modifier.fillMaxSize().background(Lk.back.copy(alpha = 0.6f)))
                TileMarksView(marks, badge.takeIf { !small }, small)
            }
            if (vm.showTypes && !small && !vm.selecting && merging == null) {
                TileLabel(if (badge?.startsWith("RAW+") == true) badge else photo.format, Modifier.align(Alignment.TopStart).padding(4.dp))
            }
        }
        if (vm.selecting) ChoiceMark(chosen, Modifier.padding(6.dp))
    }
}

@Composable
private fun TileLabel(text: String, modifier: Modifier) = Text(
    text,
    color = Lk.onShade,
    fontFamily = Inter,
    fontSize = 11.sp,
    fontWeight = FontWeight.SemiBold,
    maxLines = 1,
    overflow = TextOverflow.Clip,
    modifier = modifier.background(Lk.shade, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
)

@Composable
private fun androidx.compose.foundation.layout.BoxScope.TileMarksView(m: TileMarks, badge: String?, small: Boolean) {
    val dot = if (small) 16.dp else 20.dp
    // (RAW+JPG says nothing to act on: it is among the file types)
    badge?.takeIf { !it.startsWith("RAW+") }?.let { TileLabel(it, Modifier.align(Alignment.TopEnd).padding(4.dp)) }
    Row(Modifier.align(Alignment.BottomStart).padding(4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (m.edited) {
            Box(Modifier.size(dot).background(Lk.edited, CircleShape), contentAlignment = Alignment.Center) { LkIcon(LkIcon.Edits, "Edited", tint = Lk.onEdited, size = dot * 0.6f) }
        }
        if (m.stars > 0 && !small) {
            Text(
                "★".repeat(m.stars),
                color = Lk.stars,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
                modifier = Modifier.background(Lk.shade, RoundedCornerShape(6.dp)).padding(horizontal = 4.dp, vertical = 1.dp).semantics { contentDescription = if (m.stars == 1) "1 star" else "${m.stars} stars" },
            )
        }
    }
    if (m.pick || m.reject) {
        Box(Modifier.align(Alignment.BottomEnd).padding(4.dp).size(dot).background(Lk.shade, CircleShape), contentAlignment = Alignment.Center) {
            if (m.pick) LkIcon(LkIcon.Flag, "Pick", tint = Lk.onShade, size = dot * 0.6f, solid = true) else LkIcon(LkIcon.Close, "Rejected", tint = Lk.problemOnShade, size = dot * 0.6f)
        }
    }
}

/** The handle starts below the heading that stays at the top (its arrow is under it). */
private val HEADING_ROOM = 54.dp

/** How long the handle stays after the last scroll. */
private const val HANDLE_STAYS_MS = 1_400L

/**
 * The handle at the right edge while photos scroll: dragged, it goes through the whole library, the
 * month beside it, the years where they are along the way.
 */
@Composable
private fun DateHandleBar(list: LazyListState, grid: LibraryGrid, rows: GridRows, onTop: () -> Unit, modifier: Modifier) {
    val marks = remember(grid.sections, rows) { DateHandle.marks(grid.sections, rows::itemOf) }
    var held by remember { mutableStateOf(false) }
    var at by remember { mutableFloatStateOf(0f) }
    var shown by remember { mutableStateOf(false) }
    // worth having from a few screens of photos on
    val long by remember(rows) { derivedStateOf { list.layoutInfo.visibleItemsInfo.size.let { it > 0 && rows.items > it * 4 } } }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress || held }.collectLatest { moving ->
            if (moving) shown = true
            else {
                delay(HANDLE_STAYS_MS)
                shown = false
            }
        }
    }
    val haptics = LocalHapticFeedback.current
    val now by rememberUpdatedState(rows)
    BoxWithConstraints(modifier.fillMaxHeight()) {
        val tall = 44.dp
        val apart = 30f / maxHeight.value.coerceAtLeast(1f)
        val way = with(LocalDensity.current) { (maxHeight - tall).toPx() }.coerceAtLeast(1f)
        val place by remember(list, rows) {
            derivedStateOf {
                val n = list.layoutInfo.visibleItemsInfo.size
                val first = list.layoutInfo.visibleItemsInfo.firstOrNull()
                val part = if (first == null || first.size == 0) 0f else (-first.offset).toFloat() / first.size
                ((list.firstVisibleItemIndex + part) / (rows.items - n).coerceAtLeast(1)).coerceIn(0f, 1f)
            }
        }
        val y = if (held) at else place
        AnimatedVisibility(held && long, enter = fadeIn(tween(120)), exit = fadeOut(tween(200))) {
            Box(Modifier.fillMaxHeight().width(180.dp)) {
                remember(marks, rows, apart) { DateHandle.years(marks, rows.items, apart) }.forEach { (year, p) ->
                    Box(Modifier.align(Alignment.TopEnd).padding(end = 48.dp).offset { IntOffset(0, (p * way + 8.dp.toPx()).roundToInt()) }.background(Lk.shade, RoundedCornerShape(13.dp)).padding(horizontal = 11.dp, vertical = 4.dp)) {
                        LkText("$year", size = 13, color = Lk.onShade, weight = FontWeight.SemiBold)
                    }
                }
            }
        }
        AnimatedVisibility((shown || held) && long, Modifier.align(Alignment.TopEnd), enter = fadeIn(tween(120)), exit = fadeOut(tween(250))) {
            Row(Modifier.offset { IntOffset(0, (y * way).roundToInt()) }.height(tall), verticalAlignment = Alignment.CenterVertically) {
                if (held) {
                    val month = DateHandle.under(marks, list.firstVisibleItemIndex)?.month
                    LaunchedEffect(month) { haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick) }
                    if (month != null) Box(Modifier.padding(end = 8.dp).background(Lk.main, CircleShape).padding(horizontal = 16.dp, vertical = 9.dp)) { LkText(month, color = Lk.onMain, weight = FontWeight.SemiBold, lines = 1) }
                }
                Box(
                    Modifier.size(width = 36.dp, height = tall).pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragStart = {
                                at = place
                                held = true
                            },
                            onDragEnd = { held = false },
                            onDragCancel = { held = false },
                        ) { change, dy ->
                            change.consume()
                            at = (at + dy / way).coerceIn(0f, 1f)
                            val r = now
                            val room = (r.items - list.layoutInfo.visibleItemsInfo.size).coerceAtLeast(0)
                            list.requestScrollToItem((at * room).roundToInt())
                            if (at == 0f) onTop()
                        }
                    }.semantics { contentDescription = "Jump to a date" },
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Box(
                        Modifier.size(width = 26.dp, height = tall).background(if (held) Lk.main else Lk.raised, RoundedCornerShape(topStart = 13.dp, bottomStart = 13.dp)),
                        contentAlignment = Alignment.Center,
                    ) { LkIcon(LkIcon.UpDown, null, tint = if (held) Lk.onMain else Lk.dim, size = 18.dp) }
                }
            }
        }
    }
}
