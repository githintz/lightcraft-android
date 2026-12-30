package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.engine.DeviceAccess
import ai.storyteller.lightcraft.engine.DeviceMedia
import ai.storyteller.lightcraft.shutterkeep.Shutterkeep
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch

/** Where LightCraft's documentation lives. */
const val HELP_URL = "https://github.com/storytold/lightcraft"

/** Where each list of the library was, kept while the editor is open. */
class HomeLists {
    val photos = LazyListState()
    val device = LazyListState()
    private var album = LazyListState()
    private var albumOf = ""

    /** The list of the trip or album [key]: from its top when another one opens. */
    fun album(key: String): LazyListState {
        if (key != albumOf) {
            albumOf = key
            album = LazyListState()
        }
        return album
    }
}

/** How tall the bar is that says how many photos are chosen. */
val SELECT_BAR = 56.dp

private val edges: WindowInsets
    @Composable get() = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)

/**
 * The library: Photos, Albums, Edits and Settings. On a phone the tabs are along the bottom; from
 * 600 dp of width they are at the side; from 840 dp the trips and albums stay open beside the photos
 * and sheets open at the side. It goes by the window, so half a tablet's screen gets the phone's layout.
 */
@Composable
fun LibraryHome(vm: AppViewModel, snackbar: SnackbarHostState, lists: HomeLists, onPickPhotos: () -> Unit, onPickFiles: () -> Unit, onCamera: () -> Unit) {
    val context = LocalContext.current
    var sheet by remember { mutableStateOf<String?>(null) }
    var naming by remember { mutableStateOf(false) }
    var deviceNaming by remember { mutableStateOf(false) }
    var askingDelete by remember { mutableStateOf(false) }
    // what Settings has open (kept here: the status sheet and the link buttons lead there)
    var setting by remember { mutableStateOf<String?>(null) }

    // the trips and days: in the albums, the headings and the search
    val link by remember { Shutterkeep.state(context) }.collectAsState()
    LaunchedEffect(link.linked, vm.engine != null) { vm.watchTrips() }

    // the phone's own photos: allowed, refused, or refused for good (then only the phone's settings help)
    var refused by remember { mutableStateOf(false) }
    val askAccess = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        vm.refreshDevice()
        val activity = context as? Activity
        refused = vm.deviceAccess == DeviceAccess.NONE && activity != null && DeviceMedia.permissions().none { activity.shouldShowRequestPermissionRationale(it) }
    }
    val openSettings = {
        runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))) }
        Unit
    }
    val browse = rememberPhotoBrowser(vm)
    val phonePage = vm.homeTab == "albums" && vm.albumsPage == "phone"
    LifecycleResumeEffect(phonePage) {
        if (phonePage) vm.refreshDevice()
        onPauseOrDispose {}
    }

    fun openSetting(page: String) {
        vm.showHomeTab("settings")
        setting = page
    }
    val actions = AlbumActions(
        onSearch = { vm.search.open() },
        onNewAlbum = { naming = true },
        onPickPhotos = onPickPhotos,
        onPickFiles = onPickFiles,
        onCamera = onCamera,
        onAllowPhotos = { if (refused) openSettings() else askAccess.launch(DeviceMedia.permissions()) },
        onLink = { openSetting("shutterkeep") },
    )
    val onDeviceDelete = { if (vm.deviceSelected.size > AppViewModel.DELETE_BATCH || !vm.deviceDeleteUnasked) askingDelete = true else vm.startDeviceDelete() }
    val select = SelectActions(
        onSheet = { sheet = it },
        onDeviceImport = { if (vm.importAsksAlbum) sheet = "deviceImport" else vm.importDeviceSelected() },
        onDeviceDelete = onDeviceDelete,
        onDelete = { if (vm.inPlainAlbum()) sheet = "albumRemove" else vm.deleteSelected() },
    )

    BoxWithConstraints(Modifier.fillMaxSize().background(Lk.back)) {
        val layout = LibraryLayout.of(maxWidth.value)
        val panes = layout == LibraryLayout.PANES
        // a phone held sideways has no height to give away: headers and chips share one line
        val low = maxHeight < 480.dp
        // while a finger still chooses photos nothing beside them moves; the tools come when it lifts
        var down by remember { mutableStateOf(false) }
        var tools by remember { mutableStateOf(false) }
        LaunchedEffect(vm.selecting, down) { if (!vm.selecting) tools = false else if (!down) tools = true }

        // from the outside in: all photos; then a tab's own page, an open album, a search, a choice of photos
        val home = vm.homeTab == "photos" || panes && vm.homeTab == "albums" && vm.view.isLibrary && !vm.phoneFolderOpen
        BackHandler(enabled = !home) { vm.showHomeTab("photos") }
        BackHandler(enabled = home && vm.filter.active && !vm.selecting) { vm.updateFilter(LibraryFilter()) }
        BackHandler(enabled = vm.phoneFolderOpen) { vm.closePhoneFolder() }
        BackHandler(enabled = !vm.view.isLibrary) { if (vm.search.open) vm.search.close() else vm.closeAlbum() }
        BackHandler(enabled = vm.selecting) { vm.endSelecting() }

        CompositionLocalProvider(LocalLibraryLook provides true, LocalSideSheets provides panes) {
            val page: @Composable BoxScope.() -> Unit = {
                val error = vm.loadError
                when {
                    error != null -> LkEmpty("LightCraft couldn't start", error, Modifier.align(Alignment.Center))
                    vm.phoneFolderOpen -> PhoneFolderPage(vm, lists.device, panes, refused, actions.onAllowPhotos, openSettings, browse, onGrid = { sheet = "device" })
                    vm.search.open -> FoundPage(vm, lists.album(vm.view.key), panes)
                    !vm.view.isLibrary -> AlbumPage(vm, lists.album(vm.view.key), panes, onFilters = { sheet = "filters" }, onShutterkeep = { vm.openShutterkeep(context) })
                    vm.homeTab == "edits" -> EditsTab(vm, actions.onSearch)
                    vm.homeTab == "settings" -> SettingsTab(vm, setting, { setting = it })
                    vm.homeTab == "albums" && !panes -> AlbumsTab(vm, actions)
                    else -> PhotosPage(vm, lists.photos, low && layout != LibraryLayout.PHONE, actions, onSheet = { sheet = it })
                }
                if (vm.importing) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter), color = Lk.main, trackColor = Lk.bar)
            }
            Column(Modifier.fillMaxSize().pointerInput(Unit) {
                awaitPointerEventScope { while (true) down = awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed } }
            }) {
                Spacer(Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars).background(if (vm.selecting && !panes) Lk.fill else Lk.back))
                Row(Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(edges)) {
                    if (layout != LibraryLayout.PHONE) SideTabs(vm, panes, low) { setting = null; vm.showHomeTab(it) }
                    if (panes && vm.search.open) NarrowPane(vm, Modifier.width(268.dp))
                    else if (panes && vm.homeTab in setOf("photos", "albums")) {
                        AlbumsTab(vm, actions, Modifier.width(268.dp).fillMaxHeight().background(Lk.bar), pane = true) { vm.showHomeTab("photos") }
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            page()
                            if (vm.selecting && vm.batchBusy == null && vm.batchRun == null && vm.addTarget == null && !vm.onDevice) MergeOffer(vm, Modifier.align(Alignment.BottomCenter))
                            vm.batchBusy?.takeIf { vm.batchRun == null }?.let { Busy(it, Modifier.align(Alignment.BottomCenter)) }
                            vm.batchRun?.let { BatchCard(vm, it, Modifier.align(Alignment.BottomCenter)) }
                            vm.noise.run?.takeIf { vm.batchRun == null && !vm.selecting }?.let { NoiseCard(vm, it, Modifier.align(Alignment.BottomCenter)) }
                            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)) { LcToast(it) }
                        }
                        if (vm.selecting && !panes && vm.addTarget == null) SelectTools(vm, select)
                    }
                    if (panes && tools && vm.selecting && !vm.onDevice && vm.addTarget == null && vm.view.kind != "deleted") {
                        SelectPanel(vm, select, Modifier.width(316.dp).fillMaxHeight().background(Lk.card))
                    }
                }
                if (panes && vm.selecting && vm.addTarget == null && (vm.onDevice || vm.view.kind == "deleted")) SelectTools(vm, select)
                val tabs = layout == LibraryLayout.PHONE && !vm.selecting && !vm.search.open
                if (tabs) BottomTabs(vm) { setting = null; vm.showHomeTab(it) }
                Spacer(Modifier.fillMaxWidth().windowInsetsBottomHeight(WindowInsets.navigationBars).background(if (tabs || vm.selecting && !panes) Lk.bar else Lk.back))
            }

            vm.choosing?.let { ChoosePage(vm, it) }

            AlbumMenus(vm, onPicked = {}, onNewAlbum = { naming = true })
            OverlayHost(sheet) { shown ->
                val close = { sheet = null }
                when (shown) {
                    "filters", "view" -> FilterViewSheet(vm, shown, close)
                    "status" -> StatusSheet(vm, close) { close(); openSetting("shutterkeep") }
                    "add" -> LkSheet(close) { AddRows(actions, close); Spacer(Modifier.height(10.dp)) }
                    "rate" -> LkSheet(close) { RateChoices(vm) }
                    "preset" -> PresetSheet(vm, close)
                    "noise" -> NoiseSheet(vm, close)
                    "more" -> MoreForSelected(vm, close, select)
                    "album" -> AddToAlbumSheet(vm, onDismiss = close, onNewAlbum = { naming = true })
                    "move" -> AddToAlbumSheet(vm, onDismiss = close, onNewAlbum = { naming = true }, move = true)
                    "albumRemove" -> AlbumRemoveSheet(vm, onDismiss = close)
                    "device" -> DeviceViewSheet(vm, close)
                    "deviceImport" -> DeviceImportSheet(onDismiss = close, onLibrary = { vm.importDeviceSelected() }, onAlbum = { sheet = "deviceAlbum" })
                    "deviceAlbum" -> AddToAlbumSheet(vm, onDismiss = close, onNewAlbum = { deviceNaming = true }) { vm.importDeviceSelected(it) }
                }
            }
            if (sheet == "info") BatchInfoPage(vm) { sheet = null }
        }
    }
    if (naming) NameDialog("New album", "Create", onDismiss = { naming = false }) { name ->
        naming = false
        vm.createAlbum(name)
    }
    if (deviceNaming) NameDialog("New album", "Import", onDismiss = { deviceNaming = false }) { name ->
        deviceNaming = false
        vm.importDeviceSelectedToNewAlbum(name)
    }
    DuplicateDialog(vm)
    DeviceDeletionHost(vm, askingDelete) { askingDelete = false }
    // a tap on the Photos tab while it shows, another filter or another order: from the top
    LaunchedEffect(vm.toTop) { if (vm.toTop > 0) (if (vm.view.isLibrary) lists.photos else lists.album(vm.view.key)).requestScrollToItem(0) }
}

private class HomeTab(val id: String, val label: String, val icon: LkIcon)

private val tabList = listOf(
    HomeTab("photos", "Photos", LkIcon.Photos),
    HomeTab("albums", "Albums", LkIcon.Albums),
    HomeTab("edits", "Edits", LkIcon.Edits),
    HomeTab("settings", "Settings", LkIcon.Gear),
)

/** A tab: its icon in a pill while it is on, its name, and on Edits how many picks wait. */
@Composable
private fun TabButton(t: HomeTab, on: Boolean, badge: Int, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.selectable(on, role = Role.Tab, onClick = onClick).semantics { if (badge > 0) contentDescription = "${t.label}, $badge to edit" },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box {
            Box(Modifier.size(56.dp, 28.dp).background(if (on) Lk.fill else Color.Transparent, CircleShape), contentAlignment = Alignment.Center) {
                LkIcon(t.icon, null, tint = if (on) Lk.onFill else Lk.dim)
            }
            if (badge > 0) {
                Box(Modifier.align(Alignment.TopEnd).padding(end = 4.dp).height(16.dp).background(Lk.edited, CircleShape).padding(horizontal = 5.dp), contentAlignment = Alignment.Center) {
                    LkText(if (badge > 99) "99+" else "$badge", size = 10, color = Lk.onEdited, weight = FontWeight.Bold, lines = 1)
                }
            }
        }
        LkText(t.label, Modifier.padding(top = 2.dp), size = 12, color = if (on) Lk.text else Lk.dim, weight = if (on) FontWeight.SemiBold else FontWeight.Normal, lines = 1)
    }
}

@Composable
private fun BottomTabs(vm: AppViewModel, onTab: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Lk.bar).windowInsetsPadding(edges).height(62.dp)) {
        tabList.forEach { t -> TabButton(t, vm.homeTab == t.id, if (t.id == "edits") vm.desk.counts.toEdit else 0, Modifier.weight(1f).fillMaxHeight()) { onTab(t.id) } }
    }
}

@Composable
private fun SideTabs(vm: AppViewModel, panes: Boolean, low: Boolean, onTab: (String) -> Unit) {
    Column(Modifier.width(76.dp).fillMaxHeight().background(Lk.bar), verticalArrangement = if (low) Arrangement.SpaceEvenly else Arrangement.spacedBy(6.dp)) {
        if (!low) Spacer(Modifier.height(10.dp))
        // (with the albums beside the photos the two are one)
        tabList.filter { !panes || it.id != "albums" }.forEach { t ->
            TabButton(t, vm.homeTab == t.id || panes && t.id == "photos" && vm.homeTab == "albums", if (t.id == "edits") vm.desk.counts.toEdit else 0, Modifier.fillMaxWidth().height(62.dp)) { onTab(t.id) }
        }
    }
}

/** What is being done to several photos, over the foot of the grid. */
@Composable
private fun Busy(text: String, modifier: Modifier) {
    Row(modifier.padding(12.dp).clip(RoundedCornerShape(14.dp)).background(Lk.raised).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(20.dp), color = Lk.main, strokeWidth = 2.dp)
        LkText(text, size = 14)
    }
}

// ---------------------------------------------------------------------------------- the Photos tab

/** The line under Photos: what the chips narrowed it to, or how many there are and what Shutterkeep is doing. */
@Composable
private fun photosLine(vm: AppViewModel): String {
    val f = vm.filter
    val n = vm.photos.size
    val count = "%,d".format(n)
    if (!vm.gridReady) return "Opening…"
    if (!f.active) return listOfNotNull(LibraryPlan.photoCount(vm.grid.counts.all), statusWord(vm)).joinToString(" · ")
    if (f.text.isNotBlank()) return "${LibraryPlan.photoCount(n)} for “${f.text}”"
    return when (f.quick) {
        QuickFilter.PICKS -> if (n == 1) "1 pick" else "$count picks"
        QuickFilter.TO_EDIT -> if (n == 1) "1 pick to edit" else "$count picks to edit"
        QuickFilter.EDITED -> "$count edited"
        QuickFilter.HDR -> if (n == 1) "1 HDR" else "$count HDRs"
        QuickFilter.STARRED -> "$count with stars"
        null -> "$count of ${LibraryPlan.photoCount(vm.grid.counts.all)}"
    }
}

@Composable
private fun QuickChips(vm: AppViewModel, onFilters: () -> Unit) {
    val f = vm.filter
    val quick = f.quick
    // more is set than one chip says
    val own = f.narrowed && quick == null
    LkChip("Filters", own, icon = LkIcon.Sliders, onClick = onFilters)
    if (f.text.isNotBlank()) LkChip("“${f.text}”", true, icon = LkIcon.Close) { vm.updateFilter(f.copy(text = "")) }
    QuickFilter.entries.forEach { q -> LkChip(q.label, quick == q) { vm.updateFilter(f.with(if (quick == q) null else q)) } }
}

/** All photos. [oneLine]: title, chips and buttons share a line (a phone held sideways). */
@Composable
private fun PhotosPage(vm: AppViewModel, list: LazyListState, oneLine: Boolean, actions: AlbumActions, onSheet: (String) -> Unit) {
    val slide = remember { SlideAway() }
    val scope = rememberCoroutineScope()
    val empty = vm.gridReady && vm.photos.isEmpty()
    LaunchedEffect(vm.view.key, vm.toTop, empty) { slide.show() }
    val buttons: @Composable RowScope.() -> Unit = {
        BarButton(LkIcon.Search, "Search", size = 48.dp, tint = Lk.text, onClick = actions.onSearch)
        BarButton(LkIcon.Choose, "Choose photos", size = 48.dp, tint = Lk.text, enabled = vm.photos.isNotEmpty()) { vm.startSelecting() }
        BarButton(LkIcon.Plus, "Add photos", size = 48.dp, tint = Lk.text) { onSheet("add") }
    }
    SlidingPage(
        slide,
        list = list,
        pin = if (vm.selecting) SELECT_BAR else 0.dp,
        over = { if (vm.selecting) SelectTop(vm) },
        top = {
            Column(Modifier.background(Lk.back)) {
                if (oneLine) Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    LkText("Photos", size = 18, weight = FontWeight.SemiBold)
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { QuickChips(vm) { onSheet("filters") } }
                    buttons()
                } else {
                    LkHeader("Photos", photosLine(vm), onLine = if (vm.linkedLibrary) ({ onSheet("status") }) else null, actions = buttons)
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { QuickChips(vm) { onSheet("filters") } }
                }
            }
        },
    ) {
        when {
            vm.photos.isNotEmpty() && (vm.gridReady || vm.engine == null) -> PhotoGrid(vm, list, onTop = { scope.launch { slide.show() } })
            !vm.gridReady -> Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Lk.main, trackColor = Lk.line)
                LkText("Opening your library…", Modifier.padding(top = 16.dp), color = Lk.dim)
            }
            vm.filter.active -> LkEmpty(
                if (vm.filter.quick == QuickFilter.TO_EDIT) "No picks to edit" else "No photos like that",
                if (vm.filter.quick == QuickFilter.TO_EDIT) "Picks wait here until they have an edit." else "Other filters may show some.",
                Modifier.fillMaxWidth(),
                "Show all photos" to { vm.updateFilter(LibraryFilter()) },
            )
            vm.linkedLibrary -> LkEmpty("Reading your library…", "Its photos show here as they come in. The first time this takes a few minutes.", Modifier.fillMaxWidth())
            else -> LkEmpty("No photos in LightCraft yet", "Add some from this phone, or link LightCraft to Shutterkeep in Settings to see your library.", Modifier.fillMaxWidth(), "Add photos" to { onSheet("add") })
        }
    }
}
