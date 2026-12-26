package ai.storyteller.lightcraft.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import kotlinx.coroutines.delay

/**
 * Search: trips and days by name or date, cameras, and photos by their file's name, as it is typed.
 * What a photo says of itself (keywords, captions, people) is searched when the words are sent.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchPage(vm: AppViewModel, onClose: () -> Unit) {
    var text by remember { mutableStateOf(TextFieldValue(vm.filter.text, TextRange(vm.filter.text.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    BackHandler(onBack = onClose)
    val q = text.text.trim()
    val found by produceState<Pair<String, LibraryFound>?>(null, q, vm.skAlbums) {
        if (q.isEmpty()) {
            value = null
        } else {
            delay(120)
            value = q to vm.findInLibrary(q)
        }
    }
    fun go(then: () -> Unit) {
        if (q.isNotEmpty()) vm.keepSearch(q)
        onClose()
        then()
    }
    fun send() = go {
        vm.showView(LibraryView.ALL)
        vm.updateFilter(LibraryFilter(text = q))
    }
    Box(
        Modifier.fillMaxSize().background(Lk.back).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime)),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(60.dp).padding(start = 2.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                BarButton(LkIcon.Back, "Close search", size = 48.dp, tint = Lk.text, onClick = onClose)
                Row(Modifier.weight(1f).height(46.dp).clip(RoundedCornerShape(23.dp)).background(Lk.card).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    LkIcon(LkIcon.Search, null, tint = Lk.dim, size = 20.dp)
                    Box(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        if (text.text.isEmpty()) LkText("Trip, day, camera or file name", size = 16, color = Lk.dim, lines = 1)
                        BasicTextField(
                            value = text,
                            onValueChange = { text = it },
                            singleLine = true,
                            textStyle = TextStyle(color = Lk.text, fontFamily = Inter, fontSize = 16.sp),
                            cursorBrush = SolidColor(Lk.main),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { if (q.isEmpty()) onClose() else send() }),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "Search" },
                        )
                    }
                    if (text.text.isNotEmpty()) BarButton(LkIcon.Close, "Clear", size = 44.dp, iconSize = 18.dp, tint = Lk.dim) { text = TextFieldValue("") }
                }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp)) {
                val f = found
                if (q.isEmpty()) Suggestions(vm, onSearch = { text = TextFieldValue(it, TextRange(it.length)) }, go = ::go)
                else if (f != null) {
                    if (f.second.trips.isNotEmpty()) {
                        LkLabel("Trips", Modifier.padding(top = 10.dp, bottom = 4.dp))
                        f.second.trips.take(8).forEach { t -> FoundRow(vm, t.cover, t.name, tripLine(vm, t)) { go { vm.showTrip(t) } } }
                    }
                    if (f.second.days.isNotEmpty()) {
                        LkLabel("Days", Modifier.padding(top = 14.dp, bottom = 4.dp))
                        f.second.days.take(8).forEach { d -> FoundRow(vm, d.photos.firstOrNull(), dayTitle(d), dayLine(vm, d)) { go { vm.showDay(d) } } }
                    }
                    if (f.second.cameras.isNotEmpty()) {
                        LkLabel("Cameras", Modifier.padding(top = 14.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            f.second.cameras.take(4).forEach { (c, n) ->
                                LkChip("${cameraName(c)} · ${"%,d".format(n)}", false) {
                                    go {
                                        vm.showView(LibraryView.ALL)
                                        vm.updateFilter(LibraryFilter(camera = c))
                                    }
                                }
                            }
                        }
                    }
                    if (f.second.photos.isNotEmpty()) {
                        LkLabel("Photos", Modifier.padding(top = 14.dp, bottom = 8.dp))
                        val shown = f.second.photos.take(12)
                        shown.chunked(4).forEach { row ->
                            Row(Modifier.fillMaxWidth().padding(bottom = 2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                row.forEach { p ->
                                    PhotoPicture(p, vm, Modifier.weight(1f).aspectRatio(1f).clickable(role = Role.Button) { go { vm.openEditor(p) } })
                                }
                                repeat(4 - row.size) { Box(Modifier.weight(1f)) }
                            }
                        }
                    }
                    if (f.second.none) LkText("No trip, day, camera or file is called “$q”.", Modifier.padding(top = 18.dp), color = Lk.dim)
                    val n = f.second.photoCount
                    LkButton(
                        if (n > 0) "Show all photos for “$q”" else "Look in keywords and captions too",
                        Modifier.fillMaxWidth().padding(vertical = 18.dp),
                        filled = false,
                        icon = LkIcon.Search,
                        onClick = ::send,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Suggestions(vm: AppViewModel, onSearch: (String) -> Unit, go: (() -> Unit) -> Unit) {
    if (vm.searches.isNotEmpty()) {
        LkLabel("Lately", Modifier.padding(top = 10.dp))
        vm.searches.forEach { s ->
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { onSearch(s) }.heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                LkIcon(LkIcon.Clock, null, tint = Lk.dim)
                LkText(s, lines = 1)
            }
        }
    }
    LkLabel("Quick ways", Modifier.padding(top = 14.dp))
    val today = remember { LocalDate.now() }
    fun show(f: LibraryFilter) = go {
        vm.showView(LibraryView.ALL)
        vm.updateFilter(f)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        takenChoices(today).drop(1).take(2).forEach { (l, from, until) -> LkChip(l, false) { show(LibraryFilter(from = from, until = until)) } }
        val last = today.withDayOfMonth(1).minusMonths(1)
        LkChip(LibraryPlan.monthName(last), false) { show(LibraryFilter(from = last.toString(), until = last.plusMonths(1).minusDays(1).toString())) }
        val year = today.year - 1
        LkChip("$year", false) { show(LibraryFilter(from = "$year-01-01", until = "$year-12-31")) }
        vm.desk.cameras.take(3).forEach { (c, _) -> LkChip(cameraName(c), false) { show(LibraryFilter(camera = c)) } }
        LkChip("Panoramas", false) { show(LibraryFilter(kind = "panorama")) }
        LkChip("Last edited", false) {
            go {
                vm.showView(LibraryView.ALL)
                vm.updateFilter(LibraryFilter(edited = true))
                vm.sortBy("editDate", true)
            }
        }
    }
}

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
