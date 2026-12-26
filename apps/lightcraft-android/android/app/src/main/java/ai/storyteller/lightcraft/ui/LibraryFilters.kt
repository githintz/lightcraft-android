package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.Facet
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The library's sheets: rounded, from the bottom, pulled down to close; on a wide window at the side,
 * the whole height, so the photos stay in view. [top] and [foot] stay while [content] scrolls.
 */
@Composable
fun LkSheet(onDismiss: () -> Unit, top: (@Composable ColumnScope.() -> Unit)? = null, foot: (@Composable ColumnScope.() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val side = LocalSideSheets.current
    val drag = rememberSheetDrag(onDismiss)
    LcOverlay(onDismiss, if (side) Alignment.CenterEnd else Alignment.BottomCenter) {
        val shape = if (side) RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp) else RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
        Column(
            Modifier
                .then(if (side) Modifier.width(384.dp).fillMaxHeight() else Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(top = 24.dp).widthIn(max = 560.dp).fillMaxWidth())
                .onSizeChanged { drag.height = it.height }
                .then(if (side) Modifier else Modifier.offset { IntOffset(0, drag.offset.roundToInt()) })
                .clip(shape)
                .background(Lk.card)
                // taps between its rows stay on the sheet
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .windowInsetsPadding(if (side) WindowInsets.safeDrawing else WindowInsets.navigationBars),
        ) {
            if (side) Spacer(Modifier.height(16.dp)) else LkGrab()
            top?.invoke(this)
            Column(
                Modifier.weight(1f, fill = side).fillMaxWidth().then(if (side) Modifier else Modifier.nestedScroll(drag.connection)).verticalScroll(rememberScrollState()),
                content = content,
            )
            foot?.invoke(this)
        }
    }
}

/** A camera as people call it: "Z 8" for "NIKON Z 8". */
fun cameraName(c: String): String = c.removePrefix("NIKON ").removePrefix("Nikon ").trim().ifEmpty { c }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Choices(label: String, content: @Composable () -> Unit) {
    LkLabel(label, Modifier.padding(start = 16.dp, top = 12.dp))
    FlowRow(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

/** What is shown (Filters) and how (View), on one sheet; every choice applies at once. */
@Composable
fun FilterViewSheet(vm: AppViewModel, first: String, onDismiss: () -> Unit) {
    var page by remember { mutableStateOf(first) }
    // people, places and keywords, listed on a page of their own
    var facets by remember { mutableStateOf<String?>(null) }
    val f = vm.filter
    LkSheet(
        onDismiss,
        top = {
            if (facets != null) FacetHead(facets!!) { facets = null }
            else LkSegments(listOf("filters" to "Filters", "view" to "View"), page, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) { page = it }
        },
        foot = {
            LkLine()
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LkButton("Clear", filled = false, enabled = f.active) { vm.updateFilter(LibraryFilter()) }
                val n = vm.photos.size
                LkButton(if (page == "view" && facets == null) "Done" else if (n == 0) "No photos" else "Show ${LibraryPlan.photoCount(n)}", Modifier.weight(1f), onClick = onDismiss)
            }
        },
    ) {
        when {
            facets != null -> FacetList(vm, facets!!) { facets = null }
            page == "view" -> ViewChoices(vm)
            else -> FilterChoices(vm) { facets = "all" }
        }
    }
}

@Composable
private fun FilterChoices(vm: AppViewModel, onFacets: () -> Unit) {
    val f = vm.filter
    var dates by remember { mutableStateOf(false) }
    if (f.text.isNotBlank()) Choices("Searched for") { LkChip("“${f.text}”", true, icon = LkIcon.Close) { vm.updateFilter(f.copy(text = "")) } }
    Choices("Marks") {
        listOf(null to "Any", "pick" to "Picks", "none" to "No mark", "reject" to "Rejects").forEach { (v, l) -> LkChip(l, f.flag == v) { vm.updateFilter(f.copy(flag = v)) } }
    }
    Choices("Stars, at least") {
        (0..5).forEach { n -> LkChip(if (n == 0) "Any" else "$n★", f.rating == n) { vm.updateFilter(f.copy(rating = n, ratingOp = "atLeast")) } }
    }
    Choices("Edits") {
        listOf(null to "Any", true to "Edited", false to "Not edited").forEach { (v, l) -> LkChip(l, f.edited == v) { vm.updateFilter(f.copy(edited = v)) } }
    }
    Choices("Type") {
        listOf(null to "Any", "raw" to "RAW", "image" to "JPEG", "hdr" to "HDR", "panorama" to "Panorama").forEach { (v, l) -> LkChip(l, f.kind == v) { vm.updateFilter(f.copy(kind = v)) } }
    }
    val cameras = vm.overview?.cameras.orEmpty()
    if (cameras.isNotEmpty()) {
        Choices("Camera") {
            LkChip("Any", f.camera == null) { vm.updateFilter(f.copy(camera = null)) }
            val some = cameras.sortedByDescending { it.count }.take(6).map { it.name }
            (if (f.camera == null || f.camera in some) some else some + f.camera).forEach { c -> LkChip(cameraName(c), f.camera == c) { vm.updateFilter(f.copy(camera = c)) } }
        }
    }
    val today = remember { LocalDate.now() }
    Choices("Taken") {
        val known = takenChoices(today)
        known.forEach { (l, from, until) -> LkChip(l, f.from == from && f.until == until) { vm.updateFilter(f.copy(from = from, until = until)) } }
        val own = known.none { it.second == f.from && it.third == f.until }
        LkChip(if (own) spanText(f.from, f.until) else "Dates…", own) { dates = true }
    }
    val o = vm.overview
    if (o != null && (o.people.isNotEmpty() || o.places.isNotEmpty() || o.keywords.isNotEmpty())) {
        val on = listOfNotNull(f.person, f.place, f.keyword)
        LkCard(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            LkRow(LkIcon.Info, "People, places and keywords", if (on.isEmpty()) "From the photos' own details" else on.joinToString(" · "), first = true, onClick = onFacets)
        }
    }
    Spacer(Modifier.height(14.dp))
    if (dates) DatesDialog(f, onDismiss = { dates = false }) { from, until ->
        dates = false
        vm.updateFilter(f.copy(from = from, until = until))
    }
}

private val shortDay = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault())
private fun dayText(d: String?): String? = d?.let { runCatching { LocalDate.parse(it).format(shortDay) }.getOrNull() }

/** "3 Mar 2023 to 9 Mar 2023", "Since 1 Dec 2026". */
fun spanText(from: String?, until: String?): String {
    val a = dayText(from)
    val b = dayText(until)
    return when {
        a != null && b != null -> if (a == b) a else "$a to $b"
        a != null -> "Since $a"
        b != null -> "Until $b"
        else -> "Any time"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DatesDialog(f: LibraryFilter, onDismiss: () -> Unit, onDone: (String?, String?) -> Unit) {
    fun ms(d: String?) = d?.let { runCatching { LocalDate.parse(it).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull() }
    fun day(ms: Long?) = ms?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString() }
    val state = rememberDateRangePickerState(initialSelectedStartDateMillis = ms(f.from), initialSelectedEndDateMillis = ms(f.until))
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onDone(day(state.selectedStartDateMillis), day(state.selectedEndDateMillis ?: state.selectedStartDateMillis)) }, enabled = state.selectedStartDateMillis != null) { Text("Show these", fontFamily = Inter) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", fontFamily = Inter) } },
    ) { DateRangePicker(state, Modifier.weight(1f), title = { LkText("Taken between", Modifier.padding(start = 24.dp, top = 16.dp), size = 14, color = Lk.dim) }) }
}

@Composable
private fun FacetHead(@Suppress("UNUSED_PARAMETER") of: String, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    Row(Modifier.padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BarButton(LkIcon.Back, "Back", size = 48.dp, tint = Lk.text, onClick = onBack)
        LkText("People, places and keywords", size = 16, weight = FontWeight.SemiBold)
    }
}

@Composable
private fun FacetList(vm: AppViewModel, @Suppress("UNUSED_PARAMETER") of: String, onPicked: () -> Unit) {
    val o = vm.overview ?: return
    val f = vm.filter
    @Composable
    fun group(title: String, facets: List<Facet>, on: String?, pick: (String?) -> LibraryFilter) {
        if (facets.isEmpty()) return
        LkLabel(title, Modifier.padding(start = 16.dp, top = 14.dp, bottom = 6.dp))
        LkCard(Modifier.padding(horizontal = 16.dp)) {
            facets.take(FACETS).forEachIndexed { i, x ->
                LkRow(null, x.name, value = "%,d".format(x.count.toInt()), first = i == 0, trailing = if (x.name == on) ({ LkIcon(LkIcon.Check, "Chosen", tint = Lk.main) }) else null, chevron = false) {
                    vm.updateFilter(pick(if (x.name == on) null else x.name))
                    onPicked()
                }
            }
        }
    }
    group("People", o.people, f.person) { f.copy(person = it) }
    group("Places", o.places, f.place) { f.copy(place = it) }
    group("Keywords", o.keywords, f.keyword) { f.copy(keyword = it) }
    Spacer(Modifier.height(16.dp))
}

/** The most people, places or keywords listed (the search finds the rest). */
private const val FACETS = 60

/** The sizes the sheet names, of the pinch's steps. */
private val sizes = listOf(4 to "Small", 2 to "Medium", 1 to "Large")

@Composable
private fun ViewChoices(vm: AppViewModel) {
    // each order with the direction it reads best in; the date's two are both here
    Choices("Order") {
        LkChip("Newest first", vm.sortKey == "captureDate" && vm.newestFirst) { vm.sortBy("captureDate", true) }
        LkChip("Oldest first", vm.sortKey == "captureDate" && !vm.newestFirst) { vm.sortBy("captureDate", false) }
        LkChip("Last added", vm.sortKey == "importDate") { vm.sortBy("importDate", true) }
        LkChip("Last edited", vm.sortKey == "editDate") { vm.sortBy("editDate", true) }
        LkChip("Name", vm.sortKey == "fileName") { vm.sortBy("fileName", false) }
        LkChip("Stars", vm.sortKey == "rating") { vm.sortBy("rating", true) }
    }
    if (vm.view.trip == null) Choices("Headings") { headingChoices.forEach { (k, l) -> LkChip(l, vm.headings == k) { vm.setGridHeadings(k) } } }
    Choices("Photo size") {
        val near = sizes.minBy { kotlin.math.abs(it.first - vm.photoStep) }.first
        sizes.forEach { (step, l) -> LkChip(l, step == near) { vm.setPhotoStep(step) } }
    }
    LkText("Or pinch the photos with two fingers.", Modifier.padding(start = 16.dp, top = 2.dp), size = 13, color = Lk.dim)
    Choices("Shape") {
        LkChip("Square", !vm.ownShape) { vm.setGridShape(false) }
        LkChip("Own shape", vm.ownShape) { vm.setGridShape(true) }
    }
    Column(Modifier.padding(top = 10.dp, bottom = 6.dp, start = 2.dp, end = 2.dp)) {
        LkSwitchRow(null, "Marks on photos", "Picks, stars and edits", vm.showMarks) { vm.setGridMarks(it) }
        LkSwitchRow(null, "Show the file type", "NEF, JPG or DNG on every photo", vm.showTypes) { vm.setGridTypes(it) }
        LkSwitchRow(null, "Stack HDRs and RAW+JPG", if (vm.stacking) null else "Every file is a photo of its own", vm.stacking) { vm.setStacked(it) }
    }
}
