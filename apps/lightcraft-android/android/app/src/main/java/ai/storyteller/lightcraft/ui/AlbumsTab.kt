package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.AlbumInfo
import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.engine.DeviceAccess
import ai.storyteller.lightcraft.engine.DevicePhoto
import ai.storyteller.lightcraft.shutterkeep.SkAlbums
import ai.storyteller.lightcraft.shutterkeep.SkDay
import ai.storyteller.lightcraft.shutterkeep.SkTrip
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

/** The picture of photo [id] (an album's cover), by LightCraft's id. */
@Composable
fun AlbumPicture(vm: AppViewModel, id: Long?, modifier: Modifier) {
    val photo by produceState<PhotoInfo?>(null, id, vm.engine != null) { value = id?.let { vm.photoInfo(it.toULong()) } }
    Box(modifier.background(Lk.raised), contentAlignment = Alignment.Center) {
        val p = photo
        if (p != null) PhotoPicture(p, vm, Modifier.fillMaxSize(), description = null) else LkIcon(LkIcon.Albums, null, tint = Lk.outline)
    }
}

/** "Sat 26 December", or the folder's own name; with its year when that isn't this one. */
fun dayTitle(d: SkDay, today: LocalDate = LocalDate.now()): String =
    LibraryPlan.dayName(d).let { n -> if (d.day != null && d.day.year != today.year) n.replaceFirst(d.day.month.getDisplayName(TextStyle.FULL, Locale.getDefault()), d.day.month.getDisplayName(TextStyle.FULL, Locale.getDefault()) + " " + d.day.year) else n }

/** "15 photos · Winter in the Alps". */
fun dayLine(vm: AppViewModel, d: SkDay): String =
    (listOf(LibraryPlan.photoCount(vm.tiles(d))) + vm.skAlbums?.tripsOf(d.album).orEmpty().map { it.name }).joinToString(" · ")

/** The albums' pages, as they are chosen between. */
internal val albumPageNames = listOf("trips" to "All", "days" to "Days", "mine" to "Mine", "phone" to "Phone")

/** What the Albums tab can do besides showing: its + and the phone's photos. */
class AlbumActions(
    val onSearch: () -> Unit,
    val onNewAlbum: () -> Unit,
    val onPickPhotos: () -> Unit,
    val onPickFiles: () -> Unit,
    val onCamera: () -> Unit,
    val onAllowPhotos: () -> Unit,
    val onLink: () -> Unit,
)

/** The + over the albums: a trip, an album, a folder. */
@Composable
internal fun NewAlbumButton(vm: AppViewModel, actions: AlbumActions) {
    var adding by remember { mutableStateOf(false) }
    Box {
        BarButton(LkIcon.Plus, "New trip or album", size = 48.dp, tint = Lk.text) { adding = true }
        LkMenu(adding, { adding = false }) {
            if (vm.skAlbums != null) item(LkIcon.Calendar, "New trip") { vm.tripDays = TripDaysEdit(null) }
            item(LkIcon.Albums, "New album", onClick = actions.onNewAlbum)
            item(LkIcon.Folder, "New folder for albums") { vm.albumDialog = AlbumDialog("create", folder = true) }
        }
    }
}

/** The albums beside the photos on a wide window, narrow, their lists in rows. */
@Composable
fun AlbumsPane(vm: AppViewModel, lists: HomeLists, actions: AlbumActions, modifier: Modifier = Modifier, onAll: () -> Unit) {
    Column(modifier) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            LkText("Albums", Modifier.weight(1f).semantics { heading() }, size = 18, weight = FontWeight.SemiBold)
            NewAlbumButton(vm, actions)
        }
        LkSegments(albumPageNames, vm.albumsPage, Modifier.fillMaxWidth().padding(horizontal = 10.dp).padding(bottom = 8.dp)) { vm.showAlbumsPage(it) }
        AlbumRow({ Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(Lk.raised), contentAlignment = Alignment.Center) { LkIcon(LkIcon.Photos, null, tint = Lk.dim) } }, "All photos", vm.allTiles?.let { "%,d".format(it.toLong()) }.orEmpty(), on = vm.view.isLibrary && !vm.phoneFolderOpen, pane = true, onClick = onAll)
        AlbumLists(vm, lists, true, actions)
    }
}

/** The Albums page's list: trips and the other albums, days, the albums made here, or the phone's own photos. [pane]: narrow, in rows. */
@Composable
internal fun AlbumLists(vm: AppViewModel, lists: HomeLists, pane: Boolean, actions: AlbumActions) {
    val list = lists.albums(vm.albumsPage)
    when (vm.albumsPage) {
        "trips" -> TripList(vm, list, pane, actions)
        "days" -> DayList(vm, lists, pane, actions)
        "mine" -> MineList(vm, list, pane, actions)
        else -> PhoneList(vm, list, pane, actions)
    }
}

/** Things in rows of as many as fit, each at least [least] wide (a pane: one below the other). */
private fun <T> LazyListScope.covers(list: List<T>, across: Int, key: (T) -> Any, cell: @Composable RowScope.(T) -> Unit) {
    items(list.chunked(across), key = { key(it.first()) }) { row ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            row.forEach { cell(it) }
            repeat(across - row.size) { Box(Modifier.weight(1f)) }
        }
    }
}

/** An album as a square picture with its name and what is in it, as in Shutterkeep; [trip]: with a folder's mark. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RowScope.Cover(title: String, lines: List<String>, trip: Boolean = false, badge: String? = null, onLongClick: (() -> Unit)? = null, onClick: () -> Unit, picture: @Composable (Modifier) -> Unit) {
    Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).combinedClickable(role = Role.Button, onLongClickLabel = onLongClick?.let { "Options" }, onLongClick = onLongClick, onClick = onClick)) {
        Box {
            picture(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(10.dp)))
            if (trip) Box(Modifier.padding(6.dp).background(Lk.shade, CircleShape).padding(5.dp)) { LkIcon(LkIcon.Folder, null, tint = Lk.onShade, size = 16.dp) }
            badge?.let { LkText(it, Modifier.align(Alignment.BottomStart).padding(6.dp).background(Lk.shade, RoundedCornerShape(9.dp)).padding(horizontal = 8.dp, vertical = 3.dp), size = 12, color = Lk.onShade, weight = FontWeight.SemiBold) }
        }
        LkText(title, Modifier.padding(top = 6.dp, start = 2.dp), weight = FontWeight.SemiBold, lines = 2)
        lines.forEachIndexed { i, l -> LkText(l, Modifier.padding(start = 2.dp, bottom = if (i == lines.lastIndex) 2.dp else 0.dp), size = 13, color = Lk.dim, lines = 1) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumRow(picture: @Composable () -> Unit, title: String, line: String, on: Boolean = false, pane: Boolean = false, inset: Dp = 0.dp, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = if (pane) 8.dp else 0.dp).clip(RoundedCornerShape(if (pane) 12.dp else 0.dp)).background(if (on) Lk.fill else Color.Transparent)
            .combinedClickable(role = Role.Button, onLongClickLabel = onLongClick?.let { "Options" }, onLongClick = onLongClick, onClick = onClick)
            .heightIn(min = if (pane) 54.dp else 62.dp).padding(start = (if (pane) 6.dp else 14.dp) + inset, end = if (pane) 8.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        picture()
        Column(Modifier.weight(1f)) {
            LkText(title, size = if (pane) 14 else 15, color = if (on) Lk.onFill else Lk.text, weight = FontWeight.Medium, lines = 1)
            if (line.isNotEmpty()) LkText(line, size = if (pane) 12 else 13, color = Lk.dim, lines = 1)
        }
        if (!pane) LkIcon(LkIcon.Next, null, tint = Lk.dim, size = 18.dp)
    }
}

/** Trips and days before the library was read, or without one. */
@Composable
private fun NoAlbums(vm: AppViewModel, actions: AlbumActions, what: String) {
    val linked = vm.linkedLibrary
    if (linked) LkEmpty("Reading your $what…", "They come from your Shutterkeep library. The first time this takes a moment.", Modifier.fillMaxWidth())
    else LkEmpty("Your $what come from Shutterkeep", "Link LightCraft to your library, and its trips, days and photos show here.", Modifier.fillMaxWidth(), "Link to Shutterkeep" to actions.onLink)
}

@Composable
private fun TripList(vm: AppViewModel, list: LazyListState, pane: Boolean, actions: AlbumActions) {
    val a = vm.skAlbums ?: return NoAlbums(vm, actions, "trips")
    val none: @Composable () -> Unit = { LkEmpty("No trips yet", "A trip keeps the days of one journey together.", Modifier.fillMaxWidth(), "New trip" to { vm.tripDays = TripDaysEdit(null) }) }
    if (a.trips.isEmpty() && a.loose.isEmpty()) return none()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val across = (maxWidth.value / 176f).toInt().coerceAtLeast(2)
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp)) {
            fun heading(key: String, text: String, n: Int) = item(key = key) {
                LkText("$text · %,d".format(n), Modifier.padding(start = 16.dp, top = if (pane) 14.dp else 4.dp, bottom = if (pane) 4.dp else 10.dp).semantics { heading() }, weight = FontWeight.SemiBold)
            }
            if (a.trips.isEmpty()) item(key = "none") { none() } else heading("h:trips", "Trips", a.trips.size)
            if (pane) items(a.trips, key = { it.id }) { t ->
                AlbumRow({ AlbumPicture(vm, t.cover, Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))) }, t.name, listOf(LibraryPlan.tripSpan(t), "%,d".format(vm.tiles(t.days))).filter { it.isNotEmpty() }.joinToString(" · "), on = vm.view.trip == t.id, pane = true, onLongClick = { vm.tripMenu = t }) { vm.showTrip(t) }
            } else covers(a.trips, across, { it.id }) { t ->
                Cover(t.name, LibraryPlan.tripLines(t, vm.tiles(t.days)), trip = true, badge = if (t.growing) "Adding new days" else null, onLongClick = { vm.tripMenu = t }, onClick = { vm.showTrip(t) }) { m -> AlbumPicture(vm, t.cover, m) }
            }
            // the rest of the library's albums, as Shutterkeep lists them below its folders
            if (a.loose.isNotEmpty()) heading("h:loose", "Not in a trip", a.loose.size)
            if (pane) items(a.loose, key = { "l:${it.album}" }) { d ->
                AlbumRow({ AlbumPicture(vm, d.photos.firstOrNull(), Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))) }, LibraryPlan.looseTitle(d), LibraryPlan.looseLine(d, vm.tiles(d)), on = vm.view.day == d.album && vm.view.trip == null, pane = true, onLongClick = { vm.dayMenu = d to null }) { vm.showDay(d) }
            } else covers(a.loose, across, { "l:${it.album}" }) { d ->
                Cover(LibraryPlan.looseTitle(d), LibraryPlan.looseLines(d, vm.tiles(d)), onLongClick = { vm.dayMenu = d to null }, onClick = { vm.showDay(d) }) { m -> AlbumPicture(vm, d.photos.firstOrNull(), m) }
            }
        }
    }
}

@Composable
private fun DayList(vm: AppViewModel, lists: HomeLists, pane: Boolean, actions: AlbumActions) {
    val a = vm.skAlbums ?: return NoAlbums(vm, actions, "days")
    if (a.years.isEmpty()) return LkEmpty("No days yet", "Photos backed up from Shutterlink come in an album for each day.", Modifier.fillMaxWidth())
    val year = LibraryPlan.daysYear(a.years, vm.daysYear)
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = if (pane) 10.dp else 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        a.years.forEach { y -> LkChip(y.year?.toString() ?: "No date", y === year) { vm.daysYear = y.year } }
    }
    LazyColumn(Modifier.fillMaxSize(), lists.albums("days ${year.year}"), contentPadding = PaddingValues(bottom = 24.dp)) {
        year.days.groupBy { it.day?.month }.forEach { (month, days) ->
            if (month != null) item(key = "m:$month") { LkLabel(month.getDisplayName(TextStyle.FULL_STANDALONE, Locale.getDefault()), Modifier.padding(start = 14.dp, top = 12.dp, bottom = 2.dp)) }
            items(days, key = { it.album }) { d ->
                val size = if (pane) 40.dp else 50.dp
                AlbumRow({ AlbumPicture(vm, d.photos.firstOrNull(), Modifier.size(size).clip(RoundedCornerShape(10.dp))) }, LibraryPlan.dayName(d), dayLine(vm, d), on = vm.view.day == d.album && vm.view.trip == null, pane = pane, onLongClick = { vm.dayMenu = d to null }) { vm.showDay(d) }
            }
        }
    }
}

/** The albums made here, each folder's under it. */
private fun tree(all: List<AlbumInfo>, sort: String, up: Boolean): List<Pair<AlbumInfo, Int>> {
    val order: Comparator<AlbumInfo> = when (sort) {
        "title" -> compareBy { it.name.lowercase() }
        "count" -> compareBy { it.count }
        else -> compareBy { it.id }
    }
    val by = all.groupBy { it.parent }
    fun under(parent: ULong?, depth: Int): List<Pair<AlbumInfo, Int>> =
        by[parent].orEmpty().sortedWith(if (up) order else order.reversed()).flatMap { a -> listOf(a to depth) + if (depth < 8) under(a.id, depth + 1) else emptyList() }
    return under(null, 0)
}

@Composable
private fun MineList(vm: AppViewModel, list: LazyListState, pane: Boolean, actions: AlbumActions) {
    val o = vm.overview
    val albums = remember(o?.albums, vm.albumSort, vm.albumSortUp) { tree(o?.albums.orEmpty(), vm.albumSort, vm.albumSortUp) }
    val size = if (pane) 40.dp else 44.dp
    LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = 24.dp)) {
        if (albums.isEmpty()) item { LkEmpty("No albums of your own yet", "Put any photos together: hold one, choose more, then More › Add to an album.", Modifier.fillMaxWidth(), "New album" to actions.onNewAlbum) }
        items(albums, key = { it.first.id.toLong() }) { (a, depth) ->
            AlbumRow(
                {
                    if (a.folder) Box(Modifier.size(size).clip(RoundedCornerShape(9.dp)).background(Lk.raised), contentAlignment = Alignment.Center) { LkIcon(LkIcon.Folder, null, tint = Lk.dim) }
                    else AlbumPicture(vm, a.cover?.toLong(), Modifier.size(size).clip(RoundedCornerShape(9.dp)))
                },
                a.name,
                if (a.folder) "Folder" else LibraryPlan.photoCount(a.count.toInt()),
                on = vm.view.albumId == a.id,
                pane = pane,
                inset = 18.dp * depth,
                onLongClick = { vm.albumMenu = a },
            ) { if (a.folder) vm.albumMenu = a else vm.showView(LibraryView.album(a.id, a.name)) }
        }
        if (albums.size > 1) item {
            Row(Modifier.padding(start = if (pane) 10.dp else 14.dp, top = 4.dp)) { LkChip("Sort these albums", false) { vm.albumDialog = AlbumDialog("sort") } }
        }
        item {
            LkText("These albums are only in LightCraft on this phone. Trips and days are shared with Shutterkeep.", Modifier.padding(horizontal = 16.dp, vertical = 12.dp), size = 13, color = Lk.dim)
            val n = o?.deleted?.toInt() ?: 0
            LkCard(Modifier.padding(horizontal = if (pane) 8.dp else 14.dp)) {
                LkRow(LkIcon.Trash, "Deleted", if (n == 0) "Nothing in it" else "${LibraryPlan.photoCount(n)}, until you delete them for good", first = true) { vm.showView(LibraryView.DELETED) }
            }
        }
    }
}

@Composable
private fun PhonePicture(vm: AppViewModel, p: DevicePhoto?, modifier: Modifier) {
    val thumb by produceState<ImageBitmap?>(p?.let { vm.peekDeviceThumbnail(it) }, p?.id) { p?.let { c -> vm.deviceThumbnail(c)?.let { value = it } } }
    Box(modifier.background(Lk.raised), contentAlignment = Alignment.Center) {
        thumb?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) } ?: LkIcon(LkIcon.Phone, null, tint = Lk.outline)
    }
}

/** The phone's own folders, and the other ways photos come in. */
@Composable
private fun PhoneList(vm: AppViewModel, list: LazyListState, pane: Boolean, actions: AlbumActions) {
    LaunchedEffect(Unit) { vm.refreshDevice() }
    val folders = remember(vm.devicePhotos) { vm.devicePhotos.groupBy { it.album }.toList().sortedByDescending { it.second.size } }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val across = (maxWidth.value / 176f).toInt().coerceAtLeast(2)
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(top = 6.dp, bottom = 24.dp)) {
            when (vm.deviceAccess) {
                DeviceAccess.NONE -> item { LkEmpty("The phone's own photos", "LightCraft may look at them once you allow it. They stay where they are: only photos you edit are copied into LightCraft.", Modifier.fillMaxWidth(), "Allow" to actions.onAllowPhotos) }
                DeviceAccess.PARTIAL -> item {
                    Row(Modifier.padding(start = 16.dp, end = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        LkText("LightCraft sees only the photos you chose.", Modifier.weight(1f), size = 13, color = Lk.dim)
                        LkButton("Choose more", filled = false, height = 40.dp, onClick = actions.onAllowPhotos)
                    }
                }
                else -> Unit
            }
            if (vm.devicePhotos.isNotEmpty()) {
                val all: List<Pair<String?, List<DevicePhoto>>> = if (folders.size > 1) listOf<Pair<String?, List<DevicePhoto>>>(null to vm.devicePhotos) + folders else folders
                fun name(f: String?) = if (f == null) "All of them" else f.ifBlank { "Other" }
                if (pane) items(all, key = { "f:${it.first}" }) { (f, list) ->
                    AlbumRow({ PhonePicture(vm, list.firstOrNull(), Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))) }, name(f), "%,d".format(list.size), on = vm.phoneFolderOpen && vm.deviceAlbum == f, pane = true) { vm.openPhoneFolder(f) }
                } else covers(all, across, { "f:${it.first}" }) { (f, list) ->
                    Cover(name(f), listOf(LibraryPlan.photoCount(list.size)), onClick = { vm.openPhoneFolder(f) }) { m -> PhonePicture(vm, list.firstOrNull(), m) }
                }
            }
            item {
                LkCard(Modifier.padding(horizontal = if (pane) 8.dp else 14.dp)) { AddRows(actions) }
            }
        }
    }
}

/** Photos from elsewhere into LightCraft. */
@Composable
fun AddRows(actions: AlbumActions, then: () -> Unit = {}) {
    fun after(go: () -> Unit): () -> Unit = {
        then()
        go()
    }
    LkRow(LkIcon.Photos, "Add photos", "From the phone's photo picker", first = true, onClick = after(actions.onPickPhotos))
    LkRow(LkIcon.Folder, "Add files", "RAW and DNG from any folder", onClick = after(actions.onPickFiles))
    LkRow(LkIcon.Camera, "Take a photo", onClick = after(actions.onCamera))
}

// ------------------------------------------------------------------------------------------ menus

/** What an ⋮ menu's block can add: rows, each closing the menu before it does its thing. */
class LkMenuScope(private val close: () -> Unit) {
    @Composable
    fun item(icon: LkIcon, label: String, sub: String? = null, on: Boolean = false, color: Color = Lk.text, onClick: () -> Unit) {
        DropdownMenuItem(
            text = {
                Column {
                    LkText(label, color = color)
                    sub?.let { LkText(it, size = 12, color = Lk.dim) }
                }
            },
            leadingIcon = { LkIcon(icon, null, tint = if (color == Lk.text) Lk.dim else color, size = 20.dp) },
            trailingIcon = if (on) ({ LkIcon(LkIcon.Check, "On", tint = Lk.main, size = 18.dp) }) else null,
            onClick = {
                close()
                onClick()
            },
        )
    }
}

@Composable
fun LkMenu(open: Boolean, onDismiss: () -> Unit, content: @Composable LkMenuScope.() -> Unit) {
    DropdownMenu(expanded = open, onDismissRequest = onDismiss, containerColor = Lk.raised, shape = RoundedCornerShape(14.dp)) { LkMenuScope(onDismiss).content() }
}

// ------------------------------------------------------------------------------- an album's own page

/** The first of a trip's days to the last: "24 to 26 Dec · 3 days · 33 photos". */
private fun albumLine(vm: AppViewModel): String {
    val n = LibraryPlan.photoCount(if (vm.gridReady) vm.grid.counts.all else 0)
    val t = vm.shownTrip
    val session = vm.shownSession
    val d = vm.view.day?.let { vm.skAlbums?.day(it) }
    return when {
        !vm.gridReady -> "Opening…"
        session != null -> listOfNotNull(LibraryPlan.sessionDay(session), n, session.state.label).joinToString(" · ")
        t != null && vm.view.day == null -> listOf(SkAlbums.span(t.first, t.last), if (t.days.size == 1) "1 day" else "${t.days.size} days", n).filter { it.isNotEmpty() }.joinToString(" · ")
        d != null -> (listOf(n) + vm.skAlbums?.tripsOf(d.album).orEmpty().map { it.name }).joinToString(" · ")
        else -> n
    }
}

/** A trip, a day, an album or Deleted: its name, what is still to do in it, and its photos. [pane]: the albums are beside it. */
@Composable
fun AlbumPage(vm: AppViewModel, list: LazyListState, pane: Boolean, onFilters: () -> Unit, onShutterkeep: () -> Unit, modifier: Modifier = Modifier) {
    val v = vm.view
    val slide = remember(v.key) { SlideAway() }
    LaunchedEffect(slide, vm.toTop) { slide.show() }
    val day = v.day?.let { vm.skAlbums?.day(it) }
    val counts = vm.grid.counts.takeIf { vm.gridReady } ?: MarkCounts()
    SlidingPage(
        slide,
        modifier,
        list = list,
        pin = if (vm.selecting) SELECT_BAR else 0.dp,
        over = { if (vm.selecting) SelectTop(vm) },
        top = {
            Column(Modifier.background(Lk.back)) {
                LkHeader(if (day != null && v.trip == null) dayTitle(day) else v.name, albumLine(vm), onBack = if (pane) null else ({ vm.closeAlbum() })) {
                    vm.shownTrip?.takeIf { v.day == null }?.let { t -> BarButton(LkIcon.Search, "Search in ${t.name}", size = 48.dp, tint = Lk.text) { vm.search.open(t) } }
                    if (v.kind != "deleted") BarButton(LkIcon.Choose, "Choose photos", size = 48.dp, tint = Lk.text, enabled = vm.photos.isNotEmpty()) { vm.startSelecting() }
                    AlbumMenu(vm, onFilters, onShutterkeep)
                }
                if (v.kind != "deleted") MarkTabs(vm, counts)
            }
        },
    ) {
        when {
            !vm.gridReady -> Box(Modifier.fillMaxSize())
            vm.photos.isEmpty() -> LkEmpty(
                when {
                    v.kind == "deleted" -> "Nothing in Deleted"
                    counts.all == 0 -> "No photos here yet"
                    vm.filter.quick == QuickFilter.TO_EDIT -> if (counts.picks == 0) "No picks yet" else "Every pick is edited"
                    else -> "No photos like that here"
                },
                when {
                    v.kind == "deleted" -> "Photos you delete wait here until you delete them for good."
                    counts.all == 0 && v.kind == "album" -> "Hold a photo anywhere, choose more, then More › Add to an album."
                    counts.all == 0 -> "They show here once LightCraft has read them from the library."
                    vm.filter.quick == QuickFilter.TO_EDIT && counts.picks == 0 -> "Choose photos goes through them one by one: swipe up for a pick."
                    vm.filter.quick == QuickFilter.TO_EDIT -> "Nothing left to do here."
                    else -> "Another tab, or other filters, may show some."
                },
                Modifier.fillMaxWidth(),
            )
            else -> {
                val whole = v.kind != "deleted" && !vm.filter.active && !vm.selecting
                val sets = if (whole) vm.setsToCheck else emptyList()
                PhotoGrid(vm, list, aboveCount = if (!whole) 0 else if (sets.isEmpty()) 1 else 2) {
                    if (whole) item(key = "actions", contentType = "actions") { AlbumButtons(vm, counts) }
                    if (sets.isNotEmpty()) item(key = "sets", contentType = "sets") { SetsCard(vm, sets) }
                }
            }
        }
    }
}

/** All, Picks, To edit and Edited, each with how many. */
@Composable
private fun MarkTabs(vm: AppViewModel, counts: MarkCounts) {
    val now = vm.filter.quick
    val plain = !vm.filter.active
    Column {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
            listOf(null, QuickFilter.PICKS, QuickFilter.TO_EDIT, QuickFilter.EDITED).forEach { q ->
                val on = if (q == null) plain else now == q
                Column(
                    Modifier.weight(1f).clickableTab(on) { vm.updateFilter(vm.filter.with(q)) }.height(52.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    LkText("%,d".format(counts[q]), size = 16, color = if (on) Lk.text else Lk.dim, weight = FontWeight.SemiBold, lines = 1)
                    LkText(q?.label ?: "All", size = 12, color = if (on) Lk.text else Lk.dim, lines = 1)
                    Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(3.dp).background(if (on) Lk.main else Color.Transparent))
                }
            }
        }
        LkLine()
    }
}

@Composable
private fun AlbumButtons(vm: AppViewModel, counts: MarkCounts) {
    val picks = counts.toEdit > 0
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        LkButton("Choose photos", Modifier.weight(1f), filled = !picks, icon = LkIcon.Flag) { vm.startChoosing() }
        LkButton("Edit picks", Modifier.weight(1f), filled = picks, icon = LkIcon.Edits, enabled = picks) { vm.editPicks() }
    }
}

@Composable
private fun AlbumMenu(vm: AppViewModel, onFilters: () -> Unit, onShutterkeep: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    var emptying by remember { mutableStateOf(false) }
    val v = vm.view
    val trip = vm.shownTrip
    val album = v.albumId?.let { id -> vm.overview?.albums?.firstOrNull { it.id == id } }
    Box {
        BarButton(LkIcon.More, if (trip != null) "Trip options" else "Album options", size = 48.dp, tint = Lk.text) { open = true }
        LkMenu(open, { open = false }) {
            if (v.kind == "deleted") {
                item(LkIcon.Undo, "Restore all") { vm.restoreAll() }
                item(LkIcon.Trash, "Delete all for good", color = Lk.problem) { emptying = true }
                return@LkMenu
            }
            if (trip != null) {
                item(LkIcon.Edits, "Rename") { vm.tripRename = trip }
                item(LkIcon.Calendar, "Add or remove days") { vm.tripDays = TripDaysEdit(trip) }
                item(LkIcon.Refresh, "Add new days automatically", on = trip.growing) { vm.setTripAddsDays(trip, !trip.growing) }
            }
            if (album != null && !album.smart) {
                item(LkIcon.Plus, "Add photos") { vm.startAddingTo(album) }
                item(LkIcon.Edits, "Rename") { vm.albumDialog = AlbumDialog("rename", album) }
            }
            item(LkIcon.Sliders, "Filters and view", onClick = onFilters)
            if (vm.grid.sections.size > 1) item(LkIcon.Up, if (vm.folded.containsAll(vm.grid.sections.map { it.key })) "Open all days" else "Fold all days") { vm.foldAll() }
            if (vm.photos.isNotEmpty()) item(LkIcon.Play, "Slideshow") { vm.startSlideshow() }
            if (v.kind == "shutterkeep") item(LkIcon.Send, "Deliver in Shutterkeep", onClick = onShutterkeep)
            if (trip != null) item(LkIcon.Trash, "Delete trip", "Its photos stay", color = Lk.problem) { vm.deleteTrip(trip) }
            if (album != null) item(LkIcon.Trash, "Delete album", "Its photos stay", color = Lk.problem) { vm.deleteAlbum(album) }
        }
    }
    if (emptying) {
        val n = vm.photos.size
        LkQuestion(if (n == 1) "Delete this photo for good?" else "Delete all $n photos for good?", "They leave this phone. Nothing brings them back.", "Delete", onDismiss = { emptying = false }) {
            emptying = false
            vm.deleteAllPermanently()
        }
    }
}

/** HDR sets and panoramas found here that wait for an answer, one at a time, as Shutterkeep asks. */
@Composable
private fun SetsCard(vm: AppViewModel, sets: List<ai.storyteller.lightcraft.shutterkeep.CloudLibrary.AskingSet>) {
    var open by remember { mutableStateOf(false) }
    val s = sets.first()
    val hdrs = sets.count { it.hdr }
    val title = when (hdrs) {
        sets.size -> if (hdrs == 1) "1 HDR set to check" else "$hdrs HDR sets to check"
        0 -> if (sets.size == 1) "1 panorama to check" else "${sets.size} panoramas to check"
        else -> "${sets.size} HDR sets and panoramas to check"
    }
    LkCard(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 10.dp)) {
        LkRow(LkIcon.Albums, title, first = true, trailing = { LkIcon(if (open) LkIcon.Up else LkIcon.Down, null, tint = Lk.dim, size = 20.dp) }) { open = !open }
        if (!open) return@LkCard
        Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                s.photos.take(5).forEach { AlbumPicture(vm, it, Modifier.weight(1f).height(58.dp).clip(RoundedCornerShape(8.dp))) }
            }
            val picture by produceState<ImageBitmap?>(null, s.key) { value = vm.decode(s.preview) }
            picture?.let {
                Image(it, "The merge as it would look", contentScale = ContentScale.Fit, modifier = Modifier.padding(top = 10.dp).fillMaxWidth().heightIn(max = 260.dp).clip(RoundedCornerShape(10.dp)))
            }
            LkText(
                "${s.photos.size} photos look like ${if (s.hdr) "an HDR set" else "a panorama"}. This is how it would look." + (s.note?.let { " $it." } ?: ""),
                Modifier.padding(vertical = 10.dp),
                size = 13,
                color = Lk.dim,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LkButton("Not this one", Modifier.weight(1f), filled = false) { vm.answerSet(s, false) }
                LkButton("Merge", Modifier.weight(1f)) { vm.answerSet(s, true) }
            }
        }
    }
}

/** One of the phone's folders: its photos, to edit or bring in. */
@Composable
fun PhoneFolderPage(vm: AppViewModel, list: LazyListState, pane: Boolean, denied: Boolean, onAllow: () -> Unit, onSettings: () -> Unit, onBrowse: () -> Unit, onGrid: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize()) {
        val n = vm.shownDevicePhotos.size
        if (vm.selecting) Box(Modifier.height(SELECT_BAR)) { SelectTop(vm) } else LkHeader(vm.deviceAlbum?.ifBlank { "Other" } ?: "Photos on this phone", LibraryPlan.photoCount(n), onBack = if (pane) null else ({ vm.closePhoneFolder() })) {
            BarButton(LkIcon.Choose, "Choose photos", size = 48.dp, tint = Lk.text, enabled = n > 0) { vm.startDeviceSelectingNone() }
            BarButton(LkIcon.Sliders, "Order and headings", size = 48.dp, tint = Lk.text, onClick = onGrid)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { DeviceGallery(vm, list, denied, onAllow, onSettings, onBrowse) }
    }
}
