package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.rawAddOn
import ai.storyteller.lightcraft.search.PhotoSearch
import ai.storyteller.lightcraft.shutterkeep.BatchSaveWorker
import ai.storyteller.lightcraft.shutterkeep.Awake
import ai.storyteller.lightcraft.shutterkeep.CloudLibrary
import ai.storyteller.lightcraft.shutterkeep.EditSync
import ai.storyteller.lightcraft.shutterkeep.ImportWorker
import ai.storyteller.lightcraft.shutterkeep.LibrarySettings
import ai.storyteller.lightcraft.shutterkeep.LibraryWorker
import ai.storyteller.lightcraft.shutterkeep.MergeWorker
import ai.storyteller.lightcraft.shutterkeep.Shutterkeep
import android.text.format.DateUtils
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** What the Shutterkeep library is doing, in a word or two for the line under Photos (null: not linked). */
@Composable
fun statusWord(vm: AppViewModel): String? {
    val context = LocalContext.current
    val link by remember { Shutterkeep.state(context) }.collectAsState()
    val library by remember { CloudLibrary.status(context) }.collectAsState()
    return when {
        vm.engine == null -> "opening"
        !link.linked -> null
        library.refreshing -> if (library.total > 0) "updating, ${library.done * 100 / library.total} %" else "updating"
        library.problem != null -> "not up to date"
        link.waiting > 0 -> "sending ${link.waiting}"
        library.lastMs > 0 -> "up to date"
        else -> null
    }
}

@Composable
private fun Group(label: String, content: @Composable ColumnScope.() -> Unit) {
    LkLabel(label, Modifier.padding(start = 18.dp, top = 20.dp, bottom = 8.dp))
    LkCard(Modifier.padding(horizontal = 14.dp), content)
}

/** Everything about LightCraft on one page, what is used most first. [page]: one of its pages open over it. */
@Composable
fun SettingsTab(vm: AppViewModel, page: String?, onPage: (String?) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    val link by remember { Shutterkeep.state(context) }.collectAsState()
    val library by remember { CloudLibrary.status(context) }.collectAsState()
    val settings by remember { LibrarySettings.values(context) }.collectAsState()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.fillMaxSize()) {
            LkHeader("Settings")
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                    LkCard(Modifier.padding(start = 14.dp, end = 14.dp, top = 4.dp)) {
                        if (link.linked) {
                            val unsent = remember(library, link) { EditSync.waiting(context) }
                            val state = when {
                                library.refreshing -> library.progress.ifEmpty { "Updating" }
                                library.problem != null -> library.problem
                                else -> "Up to date"
                            }
                            LkRow(LkIcon.Cloud, "Linked to Shutterkeep", "$state · " + if (unsent == 0) "all edits sent" else if (unsent == 1) "1 edit waits to be sent" else "$unsent edits wait to be sent", first = true) { onPage("shutterkeep") }
                        } else {
                            LkRow(LkIcon.Link, "Link to Shutterkeep", "Your library's photos, trips and edits, here too", first = true) { onPage("shutterkeep") }
                        }
                    }
                    if (link.linked) Group("Downloads and battery") {
                        LkSwitchRow(LkIcon.Bolt, "Use mobile data", if (settings.mobileData) "Everything comes over any network" else "Over mobile data, only photos you open or scroll to", settings.mobileData, first = true) {
                            LibrarySettings.set(context, settings.copy(mobileData = it))
                            LibraryWorker.schedule(context)
                            // sets waiting for Wi-Fi to be merged go now (or wait for it from now on)
                            MergeWorker.schedule(context)
                            if (it) vm.refreshShutterkeep(force = true)
                        }
                        LkSwitchRow(LkIcon.Photos, "Small pictures of the whole library", "Fetched once, about 6 MB for 1,000 photos, so no tile stays empty", settings.smallPictures) {
                            LibrarySettings.set(context, settings.copy(smallPictures = it))
                            if (it) vm.refreshShutterkeep(force = true)
                        }
                        LkSwitchRow(LkIcon.Clock, "Look for new photos in the background", "Every few hours, also while LightCraft is closed", settings.background) {
                            LibrarySettings.set(context, settings.copy(background = it))
                            LibraryWorker.schedule(context)
                        }
                        LkSwitchRow(LkIcon.Bolt, "Merge HDRs only while charging", if (settings.mergeCharging) "Sets you chose wait for the charger" else "Made right away, down to ${MergeWorker.LEAST_BATTERY} % of battery", settings.mergeCharging) {
                            LibrarySettings.set(context, settings.copy(mergeCharging = it))
                            // sets waiting for the charger start now
                            MergeWorker.schedule(context)
                        }
                        var free by remember { mutableStateOf(Awake.unrestricted(context)) }
                        val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { free = Awake.unrestricted(context) }
                        LkRow(
                            LkIcon.Phone, "Finish work with the screen off",
                            if (free) "Allowed" else "Android may stop merges and saves halfway. Tap to allow LightCraft to finish them",
                            chevron = !free,
                            onClick = if (free) null else ({
                                runCatching { ask.launch(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))) }
                                    .onFailure { runCatching { ask.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
                            }),
                        )
                    }
                    Group("How it looks") {
                        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp)) {
                            LkSegments(LkMode.entries.map { it to it.label }, Lk.mode, Modifier.fillMaxWidth()) { Lk.choose(context, it) }
                            LkText("The editor and other pages for looking closely at photos stay dark.", Modifier.padding(top = 8.dp), size = 13, color = Lk.dim)
                        }
                        LkRow(LkIcon.Palette, "Colour", trailing = { AccentDots() })
                        LkRow(LkIcon.Grid, "Photo grid", "Order, headings, size and shape") { onPage("view") }
                    }
                    Group("Searching") {
                        val search by remember { PhotoSearch.state(context) }.collectAsState()
                        LkRow(LkIcon.Search, "Search by words", searchLine(search), first = true) { onPage("search") }
                    }
                    Group("Editing") {
                        LkRow(LkIcon.Preset, "When photos come in", "How new RAW photos start, and your copyright", first = true) { onPage("import") }
                        LkRow(LkIcon.Photos, "Noise removal", "Cleaned photos kept on this phone, and the model") { onPage("noise") }
                        var gpu by remember { mutableStateOf<Boolean?>(null) }
                        LaunchedEffect(vm.engine) { gpu = vm.gpuEnabled() }
                        gpu?.let { on ->
                            LkSwitchRow(LkIcon.Chip, "Draw with the graphics chip", "Faster. Turn it off if photos look wrong", on) {
                                gpu = it
                                vm.setGpu(it)
                            }
                        }
                    }
                    Group("On this phone") {
                        LkRow(LkIcon.Phone, "Storage", "What LightCraft's library takes", first = true) { onPage("storage") }
                        LkRow(LkIcon.Folder, "This phone's photos", "Edit them, or bring them in") {
                            vm.showHomeTab("albums")
                            vm.showAlbumsPage("phone")
                        }
                        LkRow(LkIcon.Trash, "Deleted", vm.overview?.deleted?.toInt()?.takeIf { it > 0 }?.let { LibraryPlan.photoCount(it) } ?: "Nothing in it") { vm.showView(LibraryView.DELETED) }
                    }
                    Group("Help") {
                        LkRow(LkIcon.Help, "How it works", first = true) { runCatching { uri.openUri(HELP_URL) } }
                        var gathering by remember { mutableStateOf(false) }
                        LkRow(LkIcon.Send, if (gathering) "Gathering the log…" else "Share the log", "File names and dates, never passwords or keys") {
                            if (!gathering) ai.storyteller.lightcraft.engine.AppLog.share(context, scope) { gathering = it }
                        }
                        if (remember { rawAddOn() } != null) LkRow(LkIcon.Camera, "Reads High Efficiency RAWs", "This copy is for personal use only: don't pass it on")
                        LkRow(LkIcon.Info, "About and licences") { onPage("about") }
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
        val back = { onPage(null) }
        when (page) {
            "shutterkeep" -> ShutterkeepPage(onRefresh = { vm.refreshShutterkeep(force = true) }, onBack = back)
            "storage" -> StoragePage(vm, back)
            "search" -> SearchSettingsPage(back)
            "noise" -> NoiseSettingsPage(vm, back)
            "about" -> AboutPage(vm, back)
            "import" -> ImportOptionsPage(vm, back)
        }
    }
    OverlayHost(page?.takeIf { it == "view" }) { FilterViewSheet(vm, "view") { onPage(null) } }
}

/** The accents to choose from, as Shutterkeep's. */
@Composable
private fun AccentDots() {
    val context = LocalContext.current
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        LkAccent.entries.forEach { a ->
            val on = Lk.accent == a
            Box(Modifier.size(38.dp, 44.dp).selectable(on, role = Role.RadioButton) { Lk.choose(context, a) }.semantics { contentDescription = a.label }, contentAlignment = Alignment.Center) {
                if (on) Box(Modifier.size(32.dp).border(2.dp, Lk.inks(a).main, CircleShape))
                Box(Modifier.size(22.dp).background(Lk.inks(a).main, CircleShape))
            }
        }
    }
}

/** What Shutterkeep's library is doing here, and what still waits. */
@Composable
fun StatusSheet(vm: AppViewModel, onDismiss: () -> Unit, onSettings: () -> Unit) {
    val context = LocalContext.current
    val link by remember { Shutterkeep.state(context) }.collectAsState()
    val library by remember { CloudLibrary.status(context) }.collectAsState()
    val saves by remember { Shutterkeep.status(context) }.collectAsState()
    val saving by remember { BatchSaveWorker.left() }.collectAsState(0)
    val unsent = remember(library, link) { EditSync.waiting(context) }
    LkSheet(onDismiss) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            LkText("Shutterkeep", size = 18, weight = FontWeight.SemiBold)
            LkText(
                when {
                    library.refreshing -> library.progress.ifEmpty { "Reading the library" }
                    library.problem != null -> library.problem.orEmpty()
                    library.lastMs > 0 -> "Up to date. Looked ${DateUtils.getRelativeTimeSpanString(library.lastMs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString().replaceFirstChar { it.lowercase() }}"
                    else -> "Not looked yet since LightCraft started"
                },
                Modifier.padding(top = 2.dp, bottom = 12.dp),
                size = 14,
                color = if (library.problem != null && !library.refreshing) Lk.problem else Lk.dim,
            )
            if (library.refreshing) {
                val bar = Modifier.fillMaxWidth().padding(bottom = 14.dp)
                if (library.total > 0) LinearProgressIndicator({ library.done.toFloat() / library.total }, bar, color = Lk.main, trackColor = Lk.line)
                else LinearProgressIndicator(bar, color = Lk.main, trackColor = Lk.line)
            }
        }
        LkLine()
        LkRow(LkIcon.Photos, "Photos", "%,d with their original on this phone".format(library.onPhone), value = "%,d".format(library.photos), first = true)
        LkRow(LkIcon.Edits, "Edits", if (unsent == 0) "All sent to your other devices" else "Waiting for a network", value = if (unsent == 0) null else "$unsent")
        val files = link.waiting + saving
        LkRow(LkIcon.Save, "Files", if (saves.problem) saves.message else if (files == 0) "Nothing waits to be saved" else "On their way to Shutterkeep", value = if (files == 0) null else "$files")
        val picks = vm.desk.counts.toEdit
        LkRow(LkIcon.Flag, "Picks to edit", value = "%,d".format(picks)) {
            onDismiss()
            vm.showQuick(QuickFilter.TO_EDIT)
        }
        library.note?.let { LkText(it, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), size = 13, color = Lk.dim) }
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LkButton("Settings", Modifier.weight(1f), filled = false, onClick = onSettings)
            if (library.refreshing) LkButton("Stop for now", Modifier.weight(1f)) { ImportWorker.cancel(context) }
            else LkButton(if (library.problem != null) "Try again" else "Look again", Modifier.weight(1f)) { vm.refreshShutterkeep(force = true) }
        }
    }
}
