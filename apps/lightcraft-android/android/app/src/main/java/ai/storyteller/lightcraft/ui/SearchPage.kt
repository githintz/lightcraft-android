package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.search.PhotoSearch
import ai.storyteller.lightcraft.search.SearchFiles
import ai.storyteller.lightcraft.shutterkeep.LibrarySettings
import ai.storyteller.lightcraft.shutterkeep.SkTrip
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import kotlinx.coroutines.launch

/** What can be typed, for someone who hasn't yet. */
private val ideas = listOf("sunset over the sea", "fog in the forest", "lake with mountains", "snow december 2025", "stars")

/**
 * Search: one field for what is in a photo, trips, days, cameras and file names. What it finds is a
 * view of the library like any other, so photos are opened, chosen and edited from here. [panes]:
 * what narrows it is beside it ([NarrowPane]).
 */
@Composable
fun FoundPage(vm: AppViewModel, list: LazyListState, panes: Boolean) {
    val desk = vm.search
    val context = LocalContext.current
    val state by remember { PhotoSearch.state(context) }.collectAsState()
    // photos looked at meanwhile are found too
    LaunchedEffect(state.usable, state.seen / 1000, state.done) { if (!desk.empty) desk.again() }
    LaunchedEffect(desk.result.typed, desk.newestFirst, desk.like) { list.requestScrollToItem(0) }
    // what fits less well is folded away until it is asked for
    LaunchedEffect(desk.text, desk.like) { if (FoundPlan.LESS !in vm.folded) vm.toggleFold(FoundPlan.LESS) }
    val r = desk.result
    val grid = vm.grid.takeIf { vm.gridReady }
    val shown = grid != null && grid.photos.isNotEmpty()
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().imePadding()) {
            if (vm.selecting) Box(Modifier.fillMaxWidth().height(SELECT_BAR)) { SelectTop(vm) }
            else if (desk.like != null) LkHeader("More like this", onBack = desk::close)
            else SearchField(vm)
            if (!vm.selecting && !desk.empty) Limits(vm, panes)
            if (desk.busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Lk.main, trackColor = Lk.back) else Spacer(Modifier.height(2.dp))
            val above: List<Pair<String, @Composable () -> Unit>> = buildList {
                if (!vm.selecting) {
                    if (state.on && !state.done) add("progress" to { Progress(state) })
                    if (desk.like != null) add("source" to { Source(vm) })
                    else if (desk.empty) add("ideas" to { Ideas(vm, state) })
                    else {
                        r.names?.takeIf { it.trips.isNotEmpty() || it.days.isNotEmpty() || it.cameras.isNotEmpty() }?.let { add("names" to { Names(vm, it) }) }
                        // (what is typed now isn't answered yet: nothing is said of it)
                        if (r.typed == desk.text.trim() && !desk.busy) {
                            val near = grid?.sections?.any { it.key == FoundPlan.NEAR } == true
                            when {
                                r.problem != null -> add("problem" to { Notice(r.problem, "Try again in a moment.") })
                                r.ask.words.isNotEmpty() && r.looked && (near || !shown) -> if (r.names?.none != false) add("weak" to { Weak(vm, r.ask.words) })
                                r.ask.words.isNotEmpty() && !r.looked && !shown -> add("off" to { NotLooking(vm, state, r) })
                                !shown -> add("none" to { Notice("No photos like that", "Take something away above, or type something else.") })
                            }
                        }
                    }
                    if (desk.like != null && r.problem != null) add("problem" to { Notice(r.problem, "Its small picture may not be on this phone yet.") })
                }
            }
            PhotoGrid(vm, list, Modifier.weight(1f), aboveCount = above.size, heading = { FoundHeading(vm, it) }) {
                above.forEach { (key, what) -> item(key = "above:$key", contentType = key) { what() } }
            }
        }
        if (vm.selecting && vm.selected.size == 1 && state.usable && vm.addTarget == null) {
            Row(
                Modifier.align(Alignment.BottomCenter).padding(14.dp).height(44.dp).clip(CircleShape).background(Lk.raised).clickable(role = Role.Button) { vm.moreLikeSelected() }.padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LkIcon(LkIcon.Search, null, tint = Lk.main, size = 20.dp)
                LkText("More like this", weight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun SearchField(vm: AppViewModel) {
    val desk = vm.search
    var text by remember { mutableStateOf(TextFieldValue(desk.text, TextRange(desk.text.length))) }
    // (a suggestion or an earlier search fills it)
    if (text.text != desk.text) text = TextFieldValue(desk.text, TextRange(desk.text.length))
    val focus = remember { FocusRequester() }
    val keys = LocalFocusManager.current
    LaunchedEffect(Unit) { if (desk.empty) runCatching { focus.requestFocus() } }
    Row(Modifier.fillMaxWidth().height(60.dp).padding(start = 2.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        BarButton(LkIcon.Back, "Close search", size = 48.dp, tint = Lk.text, onClick = desk::close)
        Row(Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(23.dp)).background(Lk.card).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            LkIcon(LkIcon.Search, null, tint = Lk.dim, size = 20.dp)
            Box(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                if (text.text.isEmpty()) LkText("Describe it, or trip, day, camera or file", size = 16, color = Lk.dim, lines = 1)
                BasicTextField(
                    value = text,
                    onValueChange = {
                        val changed = it.text != text.text
                        text = it
                        if (changed) desk.type(it.text)
                    },
                    singleLine = true,
                    textStyle = TextStyle(color = Lk.text, fontFamily = Inter, fontSize = 16.sp),
                    cursorBrush = SolidColor(Lk.main),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        keys.clearFocus()
                        desk.keep()
                        desk.again()
                    }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "Search" },
                )
            }
            if (text.text.isNotEmpty()) BarButton(LkIcon.Close, "Clear", size = 44.dp, iconSize = 18.dp, tint = Lk.dim) { desk.type("") }
        }
    }
}

/** What narrows the search: read from the words (with a cross), and what can be chosen. */
@Composable
private fun Limits(vm: AppViewModel, panes: Boolean) {
    val desk = vm.search
    val f = vm.filter
    val ask = desk.result.ask.takeIf { desk.result.typed == desk.text.trim() }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (desk.like != null) {
            LkChip("Not edited yet", f.edited == false) { vm.updateFilter(f.copy(edited = if (f.edited == false) null else false)) }
            LkChip("Picks", f.flag == "pick") { vm.updateFilter(f.copy(flag = if (f.flag == "pick") null else "pick")) }
            val home = desk.like?.let { tripOf(vm, it.id.toLong()) }
            if (home != null) LkChip("Only in ${home.name}", desk.trip == home.id) { desk.lookIn(if (desk.trip == home.id) null else home.id) }
            return@Row
        }
        vm.skAlbums?.trips?.firstOrNull { it.id == desk.trip }?.let { t -> LkChip(t.name, true, end = LkIcon.Close) { desk.lookIn(null) } }
        ask?.tripName?.takeIf { desk.trip == null }?.let { n -> LkChip(n, true, end = LkIcon.Close) { desk.drop(n) } }
        ask?.time?.takeIf { f.from == null }?.let { t -> LkChip(t, true, end = LkIcon.Close) { desk.drop(t) } }
        if (!panes) Marks(vm)
        YearChip(vm)
        if (!panes) TripChip(vm)
        CameraChip(vm)
    }
}

@Composable
private fun Marks(vm: AppViewModel) {
    val f = vm.filter
    LkChip("Picks", f.flag == "pick") { vm.updateFilter(f.copy(flag = if (f.flag == "pick") null else "pick")) }
    LkChip("Edited", f.edited == true) { vm.updateFilter(f.copy(edited = if (f.edited == true) null else true)) }
}

/** A chip that opens a list, and once one is chosen names it, with a cross. */
@Composable
private fun ChoiceChip(label: String, chosen: String?, onClear: () -> Unit, items: @Composable LkMenuScope.() -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        LkChip(chosen ?: label, chosen != null, end = if (chosen != null) LkIcon.Close else LkIcon.Down) { if (chosen != null) onClear() else open = true }
        LkMenu(open, { open = false }, items)
    }
}

@Composable
private fun YearChip(vm: AppViewModel) {
    val f = vm.filter
    val years by produceState(emptyList<Int>(), vm.photosLoaded) { value = vm.years() }
    val now = f.from?.let { from -> if (from.endsWith("-01-01") && f.until == from.take(4) + "-12-31") from.take(4) else LibraryPlan.monthName(LocalDate.parse(from)) }
    ChoiceChip("Year", now, { vm.updateFilter(f.copy(from = null, until = null)) }) {
        years.forEach { y -> item(LkIcon.Calendar, "$y") { vm.updateFilter(f.copy(from = "$y-01-01", until = "$y-12-31")) } }
    }
}

@Composable
private fun TripChip(vm: AppViewModel) {
    val desk = vm.search
    val trips = vm.skAlbums?.trips.orEmpty()
    if (trips.isEmpty() || desk.trip != null || desk.result.ask.trip != null) return
    ChoiceChip("Trip", null, {}) { trips.forEach { t -> item(LkIcon.Albums, t.name) { desk.lookIn(t.id) } } }
}

@Composable
private fun CameraChip(vm: AppViewModel) {
    val f = vm.filter
    val cameras = vm.desk.cameras
    if (cameras.size < 2 && f.camera == null) return
    ChoiceChip("Camera", f.camera?.let(::cameraName), { vm.updateFilter(f.copy(camera = null)) }) {
        cameras.take(12).forEach { (c, _) -> item(LkIcon.Camera, cameraName(c)) { vm.updateFilter(f.copy(camera = c)) } }
    }
}

private fun tripOf(vm: AppViewModel, photo: Long): SkTrip? = vm.skAlbums?.trips?.firstOrNull { t -> t.days.any { photo in it.photos } }

/** "Looks like this · 106" with the order it is in, or a heading that folds. */
@Composable
private fun FoundHeading(vm: AppViewModel, s: GridSection) {
    if (vm.selecting) return SectionHeading(vm, s)
    val folds = s.key == FoundPlan.LESS
    val folded = s.key in vm.folded
    Row(
        Modifier.fillMaxWidth().background(Lk.back).then(if (folds) Modifier.clickable(role = Role.Button, onClickLabel = if (folded) "Show the photos" else "Fold the photos away") { vm.toggleFold(s.key) } else Modifier)
            .height(52.dp).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LkText(s.title.orEmpty(), Modifier.weight(1f, fill = false).semantics { heading() }, weight = FontWeight.SemiBold, lines = 1)
                if (s.key != FoundPlan.NEAR && s.key != FoundPlan.ALL) LkText(" · %,d".format(s.photos.size), size = 14, color = Lk.dim, lines = 1)
            }
            s.sub?.let { LkText(it, size = 13, color = Lk.dim, lines = 1) }
        }
        if (s.key == FoundPlan.GOOD) {
            var open by remember { mutableStateOf(false) }
            val newest = vm.search.newestFirst
            Box {
                Row(Modifier.height(44.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Change the order") { open = true }.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LkText(if (newest) "Newest first" else "Best first", size = 14, color = Lk.main, weight = FontWeight.SemiBold, lines = 1)
                    LkIcon(LkIcon.Down, null, tint = Lk.main, size = 16.dp)
                }
                LkMenu(open, { open = false }) {
                    item(LkIcon.Search, "Best first", on = !newest) { vm.search.order(false) }
                    item(LkIcon.Clock, "Newest first", on = newest) { vm.search.order(true) }
                }
            }
        }
        if (folds) Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { LkIcon(LkIcon.Up, null, Modifier.rotate(if (folded) 180f else 0f), tint = Lk.dim, size = 20.dp) }
    }
}

/** Trips, days and cameras called that. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Names(vm: AppViewModel, f: LibraryFound) {
    var all by remember(f) { mutableStateOf(false) }
    fun go(then: () -> Unit) {
        vm.search.keep()
        then()
    }
    Column(Modifier.padding(horizontal = 14.dp)) {
        val rows: List<@Composable () -> Unit> = f.trips.take(8).map<SkTrip, @Composable () -> Unit> { t -> { FoundRow(vm, t.cover, t.name, "Trip · " + tripLine(vm, t)) { go { vm.showTrip(t) } } } } +
            f.days.take(8).map { d -> { FoundRow(vm, d.photos.firstOrNull(), dayTitle(d), dayLine(vm, d)) { go { vm.showDay(d) } } } }
        if (rows.isNotEmpty()) LkLabel(if (f.days.isEmpty()) "Trips" else if (f.trips.isEmpty()) "Days" else "Trips and days", Modifier.padding(top = 8.dp, bottom = 4.dp))
        rows.take(if (all) rows.size else NAMES).forEach { it() }
        if (!all && rows.size > NAMES) LkButton("Show all ${rows.size}", Modifier.padding(vertical = 4.dp), filled = false, height = 38.dp) { all = true }
        if (f.cameras.isNotEmpty()) {
            LkLabel("Cameras", Modifier.padding(top = 8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                f.cameras.take(4).forEach { (c, n) ->
                    LkChip("${cameraName(c)} · ${"%,d".format(n)}", false) {
                        go {
                            vm.search.type("")
                            vm.updateFilter(vm.filter.copy(camera = c))
                        }
                    }
                }
            }
        }
    }
}

/** This many trips and days before the photos; the rest on a tap. */
private const val NAMES = 3

@Composable
private fun FoundRow(vm: AppViewModel, cover: Long?, title: String, line: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        AlbumPicture(vm, cover, Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)))
        Column(Modifier.weight(1f)) {
            LkText(title, lines = 1)
            LkText(line, size = 13, color = Lk.dim, lines = 1)
        }
        LkIcon(LkIcon.Next, null, tint = Lk.dim, size = 18.dp)
    }
}

@Composable
private fun Notice(title: String, text: String, more: @Composable ColumnScope.() -> Unit = {}) {
    LkCard(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
        Column(Modifier.padding(14.dp)) {
            LkText(title, Modifier.semantics { heading() }, weight = FontWeight.SemiBold)
            LkText(text, Modifier.padding(top = 4.dp), size = 14, color = Lk.dim)
            more()
        }
    }
}

/** The photos are looked at for their keywords, captions and people, as they were before: the engine does that. */
private fun inKeywords(vm: AppViewModel, words: String) {
    vm.search.keep()
    vm.showView(LibraryView.ALL)
    vm.updateFilter(LibraryFilter(text = words))
}

@Composable
private fun Weak(vm: AppViewModel, words: String) = Notice("Nothing fits “$words” well", "Try fewer or simpler words. For a person or a place, search for the trip or the day.") {
    LkButton("Look in keywords and captions", Modifier.padding(top = 12.dp), filled = false, height = 40.dp) { inKeywords(vm, words) }
}

/** Words that no name has, while pictures can't be looked through (yet). */
@Composable
private fun NotLooking(vm: AppViewModel, state: PhotoSearch.State, r: SearchResult) {
    val context = LocalContext.current
    Column {
        if (r.names?.none != false) {
            Notice("Nothing is called “${r.typed}”", if (state.on && !state.usable) "Once your photos have been looked at, you find them by what’s in them too." else "No trip, day, camera or file has that name.") {
                LkButton("Look in keywords and captions", Modifier.padding(top = 12.dp), filled = false, height = 40.dp) { inKeywords(vm, r.ask.words) }
            }
        }
        if (!state.on) Offer(state, onLater = null) { PhotoSearch.turn(context, true) }
    }
}

/** What turning it on means. [onLater] null: it was asked for by typing, so there is nothing to put away. */
@Composable
private fun Offer(state: PhotoSearch.State, onLater: (() -> Unit)?, onYes: () -> Unit) {
    LkCard(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            LkText("Find photos by what’s in them", Modifier.semantics { heading() }, size = 17, weight = FontWeight.SemiBold)
            LkText("Type “sunset over the sea” or “fog in the forest”, without ever adding a keyword.", Modifier.padding(top = 4.dp, bottom = 10.dp), size = 14, color = Lk.dim)
            listOf(
                LkIcon.Save to if (state.ready) "Everything it needs is on this phone." else "One download of ${megabytes(SearchFiles.bytes)}. Mobile data is fine if you allow it.",
                LkIcon.Bolt to "Then your phone looks at your photos once, while it’s charging.",
                LkIcon.Phone to "It all happens on your phone. Nothing you search for is sent anywhere.",
            ).forEach { (icon, line) ->
                Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LkIcon(icon, null, tint = Lk.main, size = 20.dp)
                    LkText(line, Modifier.weight(1f), size = 14)
                }
            }
            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                onLater?.let { LkButton("Not now", Modifier.weight(1f), filled = false, onClick = it) }
                LkButton(if (state.ready) "Turn it on" else "Download", Modifier.weight(1f), onClick = onYes)
            }
        }
    }
}

internal fun megabytes(b: Long) = "%,d MB".format(kotlin.math.ceil(b / 1e6).toLong())

/** How far getting ready is, and what it waits for. */
@Composable
internal fun Progress(s: PhotoSearch.State, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val far = if (!s.ready) s.got.toFloat() / SearchFiles.bytes else if (s.of > 0) s.seen.toFloat() / s.of else 0f
    val counted = if (!s.ready) "${megabytes(s.got)} of ${megabytes(SearchFiles.bytes)}" else if (s.of > 0) "%,d of %,d, newest first".format(s.seen, s.of) else "Counting them"
    val title = when {
        s.paused -> "Paused"
        s.problem != null && !s.working -> if (s.ready) "It stopped" else "The download stopped"
        s.waits == PhotoSearch.Wait.CHARGER -> "Waiting for the charger"
        s.waits == PhotoSearch.Wait.WIFI -> "Waiting for Wi-Fi"
        s.waits == PhotoSearch.Wait.NETWORK -> "Waiting for a network"
        s.waits == PhotoSearch.Wait.COOLER -> "Letting your phone cool down"
        s.ready -> "Looking at your photos"
        else -> "Downloading what it needs"
    }
    LkCard(modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
        Column(Modifier.padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                LkIcon(if (s.ready) LkIcon.Bolt else LkIcon.Save, null, tint = Lk.main, size = 20.dp)
                Column(Modifier.weight(1f)) {
                    LkText(title, size = 14, weight = FontWeight.SemiBold)
                    LkText(s.problem?.takeIf { !s.working && !s.paused } ?: counted, size = 13, color = Lk.dim)
                }
                val (label, go) = when {
                    s.paused -> "Go on" to { PhotoSearch.pause(context, false) }
                    s.problem != null && !s.working -> "Try again" to { PhotoSearch.pause(context, false) }
                    s.waits == PhotoSearch.Wait.CHARGER -> "Start now" to { PhotoSearch.setOnlyCharging(context, false) }
                    s.waits == PhotoSearch.Wait.WIFI -> "Use mobile data" to {
                        LibrarySettings.set(context, LibrarySettings.get(context).copy(mobileData = true))
                        PhotoSearch.pause(context, false)
                    }
                    else -> "Pause" to { PhotoSearch.pause(context, true) }
                }
                Box(Modifier.height(44.dp).clip(CircleShape).clickable(role = Role.Button, onClick = go).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                    LkText(label, size = 14, color = Lk.main, weight = FontWeight.SemiBold, lines = 1)
                }
            }
            LinearProgressIndicator({ far.coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 6.dp, end = 6.dp).height(4.dp), color = Lk.main, trackColor = Lk.line, drawStopIndicator = {})
        }
    }
}

/** Before anything is typed: what can be, what was lately, and quick ways. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Ideas(vm: AppViewModel, state: PhotoSearch.State) {
    val desk = vm.search
    val context = LocalContext.current
    Column(Modifier.widthIn(max = 720.dp)) {
        if (!state.on && !state.offered) Offer(state, { PhotoSearch.putAway(context) }) { PhotoSearch.turn(context, true) }
        Column(Modifier.padding(horizontal = 14.dp)) {
            if (state.usable) {
                LkLabel("Describe what’s in the photo", Modifier.padding(top = 10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { ideas.forEach { i -> IdeaPill(i) { desk.ask(i) } } }
            }
            if (vm.searches.isNotEmpty()) {
                LkLabel("Lately", Modifier.padding(top = 14.dp))
                vm.searches.forEach { s -> SearchRow(s, LkIcon.Clock) { desk.ask(s) } }
            }
            LkLabel("Quick ways", Modifier.padding(top = 14.dp))
            val today = remember { LocalDate.now() }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                fun show(f: LibraryFilter) {
                    vm.showView(LibraryView.ALL)
                    vm.updateFilter(f)
                }
                takenChoices(today).drop(1).take(2).forEach { (l, from, until) -> LkChip(l, false) { show(LibraryFilter(from = from, until = until)) } }
                val last = today.withDayOfMonth(1).minusMonths(1)
                LkChip(LibraryPlan.monthName(last), false) { show(LibraryFilter(from = last.toString(), until = last.plusMonths(1).minusDays(1).toString())) }
                val year = today.year - 1
                LkChip("$year", false) { show(LibraryFilter(from = "$year-01-01", until = "$year-12-31")) }
                vm.desk.cameras.take(3).forEach { (c, _) -> LkChip(cameraName(c), false) { show(LibraryFilter(camera = c)) } }
                LkChip("Panoramas", false) { show(LibraryFilter(kind = "panorama")) }
                LkChip("Last edited", false) {
                    show(LibraryFilter(edited = true))
                    vm.sortBy("editDate", true)
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun IdeaPill(text: String, onClick: () -> Unit) {
    Box(Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.height(40.dp).background(Lk.card, CircleShape).padding(horizontal = 14.dp), contentAlignment = Alignment.Center) { LkText(text, size = 14, lines = 1) }
    }
}

@Composable
private fun SearchRow(text: String, icon: LkIcon, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        LkIcon(icon, null, tint = Lk.dim)
        LkText(text, lines = 1)
    }
}

/** The photo others like it were looked for. */
@Composable
private fun Source(vm: AppViewModel) {
    val p = vm.search.like ?: return
    val trip = tripOf(vm, p.id.toLong())
    val day = p.captured?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val m = marksOf(p)
    Row(
        Modifier.padding(horizontal = 14.dp, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Lk.card).clickable(role = Role.Button, onClickLabel = "Open it") { vm.openEditor(p) }.padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        PhotoPicture(p, vm, Modifier.size(96.dp).clip(RoundedCornerShape(10.dp)))
        Column(Modifier.weight(1f)) {
            LkText(p.fileName, weight = FontWeight.SemiBold, lines = 1)
            listOfNotNull(trip?.name, day?.let { "${it.dayOfMonth} ${LibraryPlan.monthName(it)}" }).joinToString(" · ").ifEmpty { null }?.let { LkText(it, Modifier.padding(top = 2.dp), size = 13, color = Lk.dim) }
            listOfNotNull(if (m.pick) "Pick" else null, if (m.edited) "edited" else null, if (m.stars > 0) "★".repeat(m.stars) else null).joinToString(" · ").ifEmpty { null }
                ?.let { LkText(it.replaceFirstChar(Char::uppercase), Modifier.padding(top = 2.dp), size = 13, color = Lk.dim) }
        }
    }
}

/** On a wide window, beside what was found: marks, the trips it is from, and other ideas. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NarrowPane(vm: AppViewModel, modifier: Modifier) {
    val desk = vm.search
    val context = LocalContext.current
    val state by remember { PhotoSearch.state(context) }.collectAsState()
    Column(modifier.fillMaxHeight().background(Lk.bar).verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        LkText("Narrow it down", Modifier.padding(start = 16.dp, top = 14.dp, bottom = 6.dp).semantics { heading() }, size = 18, weight = FontWeight.SemiBold)
        LkLabel("Marks", Modifier.padding(start = 14.dp, top = 6.dp))
        FlowRow(Modifier.padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { Marks(vm) }
        LkLabel("Trips in what was found", Modifier.padding(start = 14.dp, top = 12.dp, bottom = 4.dp))
        val trips = if (desk.empty) emptyList() else desk.result.trips
        if (trips.isEmpty()) LkText("None", Modifier.padding(horizontal = 16.dp, vertical = 4.dp), size = 14, color = Lk.dim)
        trips.take(12).forEach { (t, n) ->
            val on = desk.trip == t.id
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp).clip(RoundedCornerShape(12.dp)).background(if (on) Lk.fill else Lk.bar).clickable(role = Role.Button) { desk.lookIn(if (on) null else t.id) }.heightIn(min = 52.dp).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AlbumPicture(vm, t.cover, Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)))
                LkText(t.name, Modifier.weight(1f), color = if (on) Lk.onFill else Lk.text, weight = FontWeight.Medium, lines = 1)
                LkText("%,d".format(n), size = 13, color = Lk.dim)
            }
        }
        if (state.usable) {
            LkLabel("Other ideas", Modifier.padding(start = 14.dp, top = 12.dp))
            Column(Modifier.padding(horizontal = 14.dp)) { ideas.filter { it != desk.text.trim() }.forEach { i -> SearchRow(i, LkIcon.Search) { desk.ask(i) } } }
        }
    }
}

/** In words, how searching by words is doing (its row in Settings). */
fun searchLine(s: PhotoSearch.State): String = when {
    !s.on -> "Find photos by what’s in them"
    s.done -> "Ready"
    s.paused -> "Paused"
    !s.ready -> "Downloading, ${megabytes(s.got)} of ${megabytes(SearchFiles.bytes)}"
    else -> "%,d of %,d photos looked at".format(s.seen, s.of)
}

/** Settings › Search by words. */
@Composable
fun SearchSettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val s by remember { PhotoSearch.state(context) }.collectAsState()
    var deleting by remember { mutableStateOf(false) }
    val listed by produceState(0L, s.seen, s.ready) { value = SearchFiles.list(context).length() }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(Lk.back).clickable(enabled = false) {}) {
        LkHeader("Search by words", onBack = onBack)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                if (s.on && s.done) {
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Lk.fill).padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        LkIcon(LkIcon.Check, null, tint = Lk.main, size = 24.dp)
                        Column(Modifier.weight(1f)) {
                            LkText("Ready", color = Lk.onFill, weight = FontWeight.SemiBold)
                            LkText("${LibraryPlan.photoCount(s.seen)} · new ones are added by themselves", size = 13, color = Lk.onFill)
                        }
                    }
                } else if (s.on) Progress(s)
                LkLabel("How it works", Modifier.padding(start = 18.dp, top = 16.dp, bottom = 8.dp))
                LkCard(Modifier.padding(horizontal = 14.dp)) {
                    LkSwitchRow(LkIcon.Search, "Search by words", if (s.on || s.ready) null else "One download of ${megabytes(SearchFiles.bytes)}, then it all happens on your phone", s.on, first = true) { PhotoSearch.turn(context, it) }
                    if (s.on) LkSwitchRow(LkIcon.Bolt, "Look only while charging", "For many photos at once. A few new ones are done right away.", s.onlyCharging) { PhotoSearch.setOnlyCharging(context, it) }
                }
                if (s.on) {
                    LkLabel("Your other devices", Modifier.padding(start = 18.dp, top = 20.dp, bottom = 8.dp))
                    LkCard(Modifier.padding(horizontal = 14.dp)) {
                        LkSwitchRow(LkIcon.Cloud, "Keep the list in your library", "Then your tablet doesn’t have to look at every photo again", s.inLibrary, first = true) { PhotoSearch.setInLibrary(context, it) }
                    }
                }
                if (s.got > 0 || listed > 0) {
                    LkLabel("Storage", Modifier.padding(start = 18.dp, top = 20.dp, bottom = 8.dp))
                    LkCard(Modifier.padding(horizontal = 14.dp)) {
                        LkRow(LkIcon.Chip, "What it needs to understand words", value = megabytes(s.got), first = true)
                        LkRow(LkIcon.Photos, "The list of what’s in your photos", value = megabytes(listed))
                        LkRow(LkIcon.Trash, "Delete both from this phone", color = Lk.problem, chevron = false) { deleting = true }
                    }
                }
                LkText("It can’t know names of people or places, and it can miss small things. Trips, days and file names are always searched too.", Modifier.padding(horizontal = 18.dp, vertical = 16.dp), size = 13, color = Lk.dim)
            }
        }
    }
    if (deleting) LkQuestion("Delete both from this phone?", "Searching by words is turned off here. Your photos stay. To use it again, the ${megabytes(SearchFiles.bytes)} are downloaded once more.", "Delete", onDismiss = { deleting = false }) {
        deleting = false
        scope.launch { PhotoSearch.forget(context) }
    }
}
