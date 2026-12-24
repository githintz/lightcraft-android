package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.engineVersion
import ai.storyteller.lightcraft.shutterkeep.CloudLibrary
import ai.storyteller.lightcraft.shutterkeep.EditSync
import ai.storyteller.lightcraft.shutterkeep.LibrarySettings
import ai.storyteller.lightcraft.shutterkeep.LibraryWorker
import ai.storyteller.lightcraft.shutterkeep.MergeWorker
import ai.storyteller.lightcraft.shutterkeep.LinkDialog
import ai.storyteller.lightcraft.shutterkeep.Shutterkeep
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A page's row text and its notes under it, sampled from the reference's preferences. */
private val pageText = Color(0xFFEBEBEB)
private val pageNote = Color(0xFF8D8D8D)

/**
 * A page from the menu drawer, as the reference's (Preferences, Local storage, About): over the
 * whole screen at once (no motion, as its), a 56 dp bar with back (55.9 dp) and the title at
 * 75.9 dp, then the page on black. Back returns to the drawer.
 */
@Composable
fun DrawerPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onBack)
    val config = LocalConfiguration.current
    if (config.screenWidthDp > config.screenHeightDp) {
        PageDialog(title, onBack, content)
        return
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(Lc.canvas)
            // taps stay on the page
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
    ) {
        Column(Modifier.fillMaxWidth().background(Lc.bar)) {
            StatusStrip()
            Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                BarButton(MdIcon.ArrowBack, "Back", size = 55.9.dp, tint = Lc.text, onClick = onBack)
                Spacer(Modifier.width(20.dp))
                Text(title, color = Lc.text, fontFamily = Inter, fontSize = 18.sp, modifier = Modifier.semantics { heading() })
            }
        }
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/**
 * Sideways the reference shows these pages as a 500 × 420.3 dp card (9.7 dp corners) in the middle
 * of the screen, over the dimmed drawer: the title 68 dp in, close (×), a 2 dp line, then the rows.
 */
@Composable
private fun PageDialog(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.32f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onBack),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .width(500.dp)
                .height(420.3.dp)
                .clip(RoundedCornerShape(9.7.dp))
                .background(Lc.bar)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {},
        ) {
            Box(Modifier.fillMaxWidth().height(56.dp)) {
                Text(title, color = Lc.text, fontFamily = Inter, fontSize = 18.sp, modifier = Modifier.align(Alignment.CenterStart).padding(start = 68.dp).semantics { heading() })
                Box(Modifier.align(Alignment.CenterStart).offset(x = 406.4.dp)) {
                    BarButton(MdIcon.Close, "Close", size = 48.dp, iconSize = 22.5.dp, tint = Lc.text, onClick = onBack)
                }
            }
            Box(Modifier.fillMaxWidth().height(2.dp).background(Lc.divider))
            CompositionLocalProvider(LocalInDialog provides true) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 8.dp), content = content)
            }
        }
    }
}

/** In [PageDialog]: the groups span the card. */
private val LocalInDialog = staticCompositionLocalOf { false }

/** A group of a page's rows: `#1d1d1d` on black, 500 dp at most, 7.8 dp from the one above. */
@Composable
private fun PageGroup(content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(7.8.dp))
    val margin = if (LocalInDialog.current) 0.dp else 12.6.dp
    Column(Modifier.padding(horizontal = margin).widthIn(max = 500.dp).fillMaxWidth().background(Lc.bar), content = content)
}

/** A setting with a switch, and what it does under it (the reference's: 16 sp, its note 13 sp). */
@Composable
private fun PageSwitch(label: String, note: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(start = 13.7.dp, end = 12.7.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = pageText, fontFamily = Inter, fontSize = 16.sp, modifier = Modifier.weight(1f).padding(end = 12.dp))
            LcSwitch(checked)
        }
        note?.let {
            Text(it, color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp, modifier = Modifier.padding(bottom = 12.dp))
        }
    }
}

/** A heading in a group, in capitals (`IMAGE QUALITY`). */
@Composable
private fun PageHeading(text: String) {
    Text(text.uppercase(Locale.ROOT), color = pageText, fontFamily = Inter, fontSize = 16.sp, modifier = Modifier.fillMaxWidth().padding(start = 13.7.dp, top = 14.dp, bottom = 6.dp))
}

/** A setting that opens more (the reference's: 45.2 dp, 16 sp, its value grey before a chevron). */
@Composable
private fun PageRow(label: String, value: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(45.2.dp).clickable(role = Role.Button, onClick = onClick).padding(start = 13.7.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = pageText, fontFamily = Inter, fontSize = 16.sp, modifier = Modifier.weight(1f))
        value?.let { Text(it, color = pageValue, fontFamily = Inter, fontSize = 16.sp, maxLines = 1, modifier = Modifier.padding(start = 12.dp).widthIn(max = 200.dp)) }
        MdIcon(MdIcon.ChevronRight, null, tint = pageValue, size = 22.dp)
    }
}

private val pageValue = Color(0xFF848484)

/** A row of the raw defaults sheet, as the reference's: 48 dp, the label 16 dp in (17 sp), a tick or a chevron at the end. */
@Composable
private fun OptionRow(label: String, selected: Boolean = false, chevron: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(48.dp).clickable(role = Role.Button, onClick = onClick).padding(start = 16.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = if (selected) Lc.choice else pageText, fontFamily = Inter, fontSize = 17.sp, maxLines = 1, modifier = Modifier.weight(1f))
        when {
            selected -> MdIcon(MdIcon.Check, "Selected", tint = Lc.check)
            chevron -> MdIcon(MdIcon.ChevronRight, null, tint = pageText)
        }
    }
}

/** Preferences: how photos come in, how the grid looks and how photos render. */
@Composable
fun PreferencesPage(vm: AppViewModel, onBack: () -> Unit) {
    var gpu by remember { mutableStateOf<Boolean?>(null) }
    var sub by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { gpu = vm.gpuEnabled() }
    if (sub == "import") {
        ImportOptionsPage(vm) { sub = null }
        return
    }
    DrawerPage("Preferences", onBack) {
        // the reference's rows that open pages come first
        PageGroup { PageRow("Photo import options", null) { sub = "import" } }
        gpu?.let { on ->
            PageGroup {
                PageHeading("Rendering")
                PageSwitch("Render with the GPU", "Faster where the phone's graphics driver can run LightCraft's shaders. Turn it off if photos look wrong.", on) { v ->
                    gpu = v
                    vm.setGpu(v)
                }
            }
        }
    }
}

/**
 * Photo import options, as the reference's: the raw defaults (LightCraft's own, or a preset of
 * yours or LightCraft's, on a sheet as the reference's) and a copyright given to photos that come in
 * without one. The library keeps them; they apply as photos are added.
 */
@Composable
private fun ImportOptionsPage(vm: AppViewModel, onBack: () -> Unit) {
    LaunchedEffect(Unit) { vm.loadImportDefaults() }
    val d = vm.importDefaults
    val rawPreset = d?.optString("rawPreset")?.takeIf { it.isNotBlank() && it != "null" }
    val presetName = rawPreset?.let { id -> vm.presets.firstOrNull { it.id == id }?.name }
    val copyright = d?.optString("copyright").orEmpty()
    var sheet by remember { mutableStateOf<String?>(null) }
    var editingCopyright by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        DrawerPage("Photo import options", onBack) {
            PageGroup {
                PageRow("Raw defaults", if (rawPreset == null) "LightCraft default" else presetName ?: "Preset") { sheet = "raw" }
                PageRow("Add copyright", copyright.ifBlank { "Off" }) { editingCopyright = true }
            }
            Text(
                "Raw defaults are how raw photos look as they come in; the copyright goes to photos that don't carry one.",
                color = pageNote,
                fontFamily = Inter,
                fontSize = 13.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(horizontal = 26.3.dp, vertical = 10.dp).widthIn(max = 474.dp),
            )
        }
        OverlayHost(sheet) { which ->
            LcSheet({ sheet = null }) {
                if (which == "raw") {
                    // the reference's sheet: its default or a preset (ticked), then Choose preset
                    Spacer(Modifier.height(10.dp))
                    OptionRow("LightCraft default", selected = rawPreset == null) {
                        sheet = null
                        vm.changeImportDefaults(JSONObject().put("rawPreset", "default"))
                    }
                    OptionRow(presetName?.let { "Preset: $it" } ?: "Preset", selected = rawPreset != null) { sheet = "presets" }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF171717)))
                    OptionRow("Choose preset", chevron = true) { sheet = "presets" }
                    Spacer(Modifier.height(8.dp))
                } else {
                    SheetHeading("Presets")
                    vm.presets.groupBy { it.group }.forEach { (group, presets) ->
                        Text(group, color = pageNote, fontFamily = Inter, fontSize = 13.sp, modifier = Modifier.padding(start = 16.dp, top = 10.dp, bottom = 4.dp))
                        presets.forEach { p ->
                            OptionRow(p.name, selected = p.id == rawPreset) {
                                sheet = null
                                vm.changeImportDefaults(JSONObject().put("rawPreset", p.id))
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
    if (editingCopyright) {
        NameDialog("Add copyright", "Done", initial = copyright, allowBlank = true, fieldLabel = "Copyright (empty: none)", onDismiss = { editingCopyright = false }) { text ->
            editingCopyright = false
            vm.changeImportDefaults(JSONObject().put("copyright", text.trim()))
        }
    }
}

/** Local storage, as the reference's page: the phone's space used, then what LightCraft's library takes. */
@Composable
fun StoragePage(vm: AppViewModel, onBack: () -> Unit) {
    var info by remember { mutableStateOf<StorageInfo?>(null) }
    LaunchedEffect(Unit) { info = vm.storageInfo() }
    var details by remember { mutableStateOf(true) }
    DrawerPage("Local storage", onBack) {
        val s = info
        Column(Modifier.padding(horizontal = 32.6.dp).widthIn(max = 460.dp).fillMaxWidth()) {
            Spacer(Modifier.height(27.7.dp))
            Text("Storage used", color = pageNote, fontFamily = Inter, fontSize = 13.sp)
            Spacer(Modifier.height(15.dp))
            Text("Phone storage", color = pageText, fontFamily = Inter, fontSize = 15.sp)
            Spacer(Modifier.height(36.dp))
            Text("SPACE USED", color = pageNote, fontFamily = Inter, fontSize = 13.sp)
            Spacer(Modifier.height(12.dp))
            // the phone's space: used, of which LightCraft's library in blue
            val total = s?.deviceTotal?.coerceAtLeast(1L) ?: 1L
            Box(Modifier.fillMaxWidth().height(7.8.dp).background(Lc.divider)) {
                if (s != null) {
                    Box(Modifier.fillMaxWidth(((s.deviceTotal - s.deviceFree).toFloat() / total).coerceIn(0f, 1f)).height(7.8.dp).background(Lc.textDim))
                    Box(Modifier.fillMaxWidth((s.libraryBytes.toFloat() / total).coerceIn(0f, 1f)).height(7.8.dp).background(Lc.highlight))
                }
            }
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth()) {
                Text(s?.let { "${gb(it.deviceTotal - it.deviceFree)} of ${gb(it.deviceTotal)} used" } ?: "…", color = pageText, fontFamily = Inter, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Text(s?.let { "${gb(it.deviceFree)} free" } ?: "", color = pageText, fontFamily = Inter, fontSize = 15.sp)
            }
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth().height(47.7.dp).clickable(role = Role.Button) { details = !details },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.width(7.8.dp))
                MdIcon(if (details) MdIcon.ExpandMore else MdIcon.ChevronRight, null, tint = pageText, size = 16.dp)
                Spacer(Modifier.width(12.2.dp))
                Text("Details", color = pageText, fontFamily = Inter, fontSize = 15.sp)
            }
            if (details && s != null) {
                DetailRow(Lc.highlight, "LightCraft's library (${s.photos} photos)", gb(s.libraryBytes))
                DetailRow(Lc.textDim, "Everything else", gb((s.deviceTotal - s.deviceFree - s.libraryBytes).coerceAtLeast(0L)))
                DetailRow(Lc.divider, "Free", gb(s.deviceFree))
                Spacer(Modifier.height(12.dp))
                Text(s.libraryPath, color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp)
            }
        }
    }
}

@Composable
private fun DetailRow(colour: Color, label: String, value: String) {
    Row(Modifier.fillMaxWidth().height(34.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.2.dp)) {
        Box(Modifier.size(10.2.dp).background(colour))
        Text(label, color = pageText, fontFamily = Inter, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Text(value, color = pageText, fontFamily = Inter, fontSize = 15.sp)
    }
}

private fun gb(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
    else -> String.format(Locale.ROOT, "%.0f MB", bytes / (1024.0 * 1024))
}

/** About LightCraft, laid out as the reference's page: the app and its version, then what it's made of, in our words. */
@Composable
fun AboutPage(vm: AppViewModel, onBack: () -> Unit) {
    var text by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { text = vm.about() }
    val uri = LocalUriHandler.current
    DrawerPage("About LightCraft", onBack) {
        Column(Modifier.padding(horizontal = 28.7.dp).widthIn(max = 468.dp).fillMaxWidth()) {
            Spacer(Modifier.height(23.8.dp))
            Row(Modifier.fillMaxWidth()) {
                Text("LIGHTCRAFT ANDROID", color = pageText, fontFamily = Inter, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Text("v${engineVersion()}", color = pageText, fontFamily = Inter, fontSize = 13.sp)
            }
            Spacer(Modifier.height(16.dp))
            Text("Open source under the MIT or Apache-2.0 licence. Your photos stay on this phone: LightCraft sends nothing anywhere, unless you link it to Shutterkeep (in the menu). Then only the photos you save to Shutterkeep go, encrypted, to your own storage accounts.", color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp)
            Spacer(Modifier.height(16.dp))
            Text(text, color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp)
            AboutLink("SOURCE CODE", HELP_URL) { runCatching { uri.openUri(HELP_URL) } }
            AboutLink("THIRD-PARTY LICENCES", "$HELP_URL/blob/main/apps/lightcraft-android/README.md") {
                runCatching { uri.openUri("$HELP_URL/blob/main/apps/lightcraft-android/README.md") }
            }
        }
    }
}

@Composable
private fun AboutLink(heading: String, link: String, onClick: () -> Unit) {
    Spacer(Modifier.height(16.dp))
    Text(heading, color = pageNote, fontFamily = Inter, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    Text(
        link.removePrefix("https://"),
        color = Lc.highlight,
        fontFamily = Inter,
        fontSize = 13.sp,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick).padding(vertical = 14.dp),
    )
}

/**
 * Shutterkeep: link LightCraft to the encrypted library Shutterkeep keeps on the user's own
 * storage accounts, so the editor's Share can save edited photos there; then the link, what's
 * waiting to go and the last run's outcome, and Unlink.
 */
@Composable
fun ShutterkeepPage(onRefresh: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val state by remember { Shutterkeep.state(context) }.collectAsState()
    val library by remember { CloudLibrary.status(context) }.collectAsState()
    val status by remember { Shutterkeep.status(context) }.collectAsState()
    val running by remember { Shutterkeep.running(context) }.collectAsState(null)
    var linking by remember { mutableStateOf(false) }
    var confirmUnlink by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var linkedMessage by remember { mutableStateOf<String?>(null) }
    // the library's progress shows in a notification too: ask once, when linked (Android 13+)
    val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(state.linked) {
        if (state.linked && android.os.Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    DrawerPage("Shutterkeep", onBack) {
        Column(Modifier.padding(horizontal = 13.7.dp).widthIn(max = 500.dp).fillMaxWidth()) {
            Spacer(Modifier.height(16.dp))
            Text(
                "Shutterkeep keeps an encrypted library on your own storage accounts (Google Drive). Linked to it, LightCraft shows the library's photos (a photo's original downloads when you open it) and can save edited photos there: Share › Save to Shutterkeep. There's no server in between.",
                color = pageNote, fontFamily = Inter, fontSize = 13.sp, lineHeight = 16.sp,
            )
        }
        PageGroup {
            if (!state.linked) {
                PageRow("Link to Shutterkeep", null) { linking = true }
                PageNote("In Shutterkeep, open Settings › Linked apps › Link an app, then scan or paste the code it shows here.")
            } else {
                PageHeading("Linked library")
                PageNote("Saves go to ${Shutterkeep.FOLDER}/year/day in the library, on ${state.accounts.joinToString().ifEmpty { "its storage accounts" }}.")
                state.skipped.forEach { PageNote("Not used from this phone: $it") }
                if (state.readOnly) PageNote("A newer Shutterkeep changed this library. LightCraft can't save to it until it's updated.", problem = true)
                PageRow("Link with a new code", null) { linking = true }
                PageRow("Unlink", null) { confirmUnlink = true }
            }
        }
        if (state.linked || library.photos > 0) {
            PageGroup {
                PageHeading("Photos from the library")
                PageNote(
                    when {
                        library.refreshing -> library.progress.ifEmpty { "Reading the library…" }
                        library.photos == 0 -> "None yet. New photos in the library show up here on their own."
                        else -> "${"%,d".format(library.photos)} in LightCraft, ${"%,d".format(library.onPhone)} of them on this phone. Opening one downloads its original; new photos in the library show up on their own."
                    },
                )
                if (library.refreshing) {
                    val bar = Modifier.fillMaxWidth().padding(start = 13.7.dp, end = 12.7.dp, bottom = 10.dp)
                    if (library.total > 0) {
                        LinearProgressIndicator(progress = { library.done.toFloat() / library.total }, modifier = bar, color = Lc.selected, trackColor = Lc.bar)
                    } else {
                        LinearProgressIndicator(modifier = bar, color = Lc.selected, trackColor = Lc.bar)
                    }
                }
                library.note?.let { PageNote(it) }
                library.problem?.let { PageNote(it, problem = true) }
                if (state.linked && !androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                    PageNote("Notifications are off for LightCraft, so this progress shows only here.")
                    PageRow("Turn on notifications", null) {
                        context.startActivity(
                            android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }
                if (state.linked && !library.refreshing) PageRow("Refresh", null) { onRefresh() }
            }
            if (state.linked) {
                val settings by remember { LibrarySettings.values(context) }.collectAsState()
                PageGroup {
                    PageHeading("Downloads")
                    PageSwitch(
                        "Use mobile data",
                        if (settings.mobileData) "Pictures, new photos and changes come over any network. Mobile data may cost you, and roaming more."
                        else "Over mobile data LightCraft gets only the photos you open or scroll to. The rest wait for Wi-Fi.",
                        settings.mobileData,
                    ) {
                        LibrarySettings.set(context, settings.copy(mobileData = it))
                        LibraryWorker.schedule(context)
                        // sets waiting for Wi-Fi to be merged go now (or wait for it from now on)
                        MergeWorker.schedule(context)
                        if (it) onRefresh()
                    }
                    PageSwitch(
                        "Small pictures of the whole library",
                        "A small picture of every photo, fetched once (about 6 MB per 1,000 photos), so the grid never shows empty tiles. The sharp picture comes when you scroll to a photo.",
                        settings.smallPictures,
                    ) {
                        LibrarySettings.set(context, settings.copy(smallPictures = it))
                        if (it) onRefresh()
                    }
                    PageSwitch(
                        "Check for new photos in the background",
                        "Every few hours, even when LightCraft is closed${if (settings.mobileData) "" else ", on Wi-Fi"}.",
                        settings.background,
                    ) {
                        LibrarySettings.set(context, settings.copy(background = it))
                        LibraryWorker.schedule(context)
                    }
                }
                PageGroup {
                    PageHeading("HDR and panoramas")
                    PageSwitch(
                        "Merge only while charging",
                        if (settings.mergeCharging) "Sets you chose to merge in Shutterkeep wait for the charger. Their small previews are made at once."
                        else "Sets you chose to merge in Shutterkeep are made right away, also on battery. Each takes a few minutes and uses extra battery. Below ${MergeWorker.LEAST_BATTERY} % they wait for the charger.",
                        settings.mergeCharging,
                    ) {
                        LibrarySettings.set(context, settings.copy(mergeCharging = it))
                        // sets waiting for the charger start now
                        MergeWorker.schedule(context)
                    }
                }
                PageGroup {
                    PageHeading("On this phone")
                    val onPhone by produceState<CloudLibrary.OnPhone?>(null, library.lastMs, library.done) {
                        value = withContext(Dispatchers.IO) { runCatching { CloudLibrary.onPhone(context) }.getOrNull() }
                    }
                    val p = onPhone
                    if (p == null) {
                        PageNote("Counting…")
                    } else {
                        val inCloud = p.photos - p.originals
                        PageNote("Photos from the library: ${"%,d".format(p.photos)}")
                        PageNote("Sharp pictures: ${"%,d".format(p.withPicture)} of ${"%,d".format(inCloud)}")
                        if (p.withSmall > 0) PageNote("Small pictures only (sharp one comes when you scroll to it): ${"%,d".format(p.withSmall)}")
                        PageNote("Originals downloaded: ${"%,d".format(p.originals)}")
                        PageNote("Space used: pictures ${sizeText(p.pictureBytes)}, originals ${sizeText(p.originalBytes)}")
                    }
                    val logScope = androidx.compose.runtime.rememberCoroutineScope()
                    val tiles by CloudLibrary.tilePictures().collectAsState()
                    if (tiles.fetched > 0) PageNote("Fetched while you scrolled: ${"%,d".format(tiles.fetched)} (the last took ${"%.1f".format(tiles.lastTookMs / 1000.0)} s)")
                    tiles.problem?.let {
                        val ago = android.text.format.DateUtils.getRelativeTimeSpanString(tiles.problemMs, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS)
                        PageNote("The last picture that couldn't be fetched, $ago: $it", problem = true)
                    }
                    var gathering by remember { mutableStateOf(false) }
                    PageNote("Tiles staying grey? The log says where each picture came from and what went wrong. It holds file names and dates, never passwords or keys.")
                    PageRow(if (gathering) "Gathering the log…" else "Share the log", null) {
                        if (!gathering) ai.storyteller.lightcraft.engine.AppLog.share(context, logScope) { gathering = it }
                    }
                    if (library.lastMs > 0) {
                        PageNote("Last checked: ${android.text.format.DateUtils.getRelativeTimeSpanString(library.lastMs, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS)}")
                    }
                }
            }
            PageGroup {
                PageHeading("Edits on your other devices")
                val waiting = remember(library) { EditSync.waiting(context) }
                PageNote(
                    "Edits, ratings, flags and labels of these photos reach LightCraft on your other devices linked to this library, and theirs come here " +
                        "(each as a step in the photo's history; when both changed, the later edit wins and the other stays in the history). " +
                        if (waiting > 0) "$waiting waiting for a network." else "All sent.",
                )
            }
        }
        if (state.waiting > 0 || state.saved > 0 || status.message.isNotEmpty() || running != null) {
            PageGroup {
                PageHeading("Saves")
                val progress = running?.progress?.getString("text")
                PageNote(
                    when {
                        progress != null -> progress
                        running != null && state.waiting > 0 -> "Waiting for a network to send ${state.waiting}."
                        else -> "${state.saved} saved, ${state.waiting} waiting."
                    },
                )
                if (status.message.isNotEmpty()) PageNote(status.message, problem = status.problem)
                if (state.waiting > 0 && state.linked) PageRow("Send now", null) { Shutterkeep.schedule(context) }
                if (state.waiting > 0) PageRow("Discard waiting saves", null) { confirmDiscard = true }
            }
        }
    }
    if (linking) {
        LinkDialog(onDismiss = { linking = false }, onLinked = {
            linking = false
            linkedMessage = it
            onRefresh()
        })
    }
    linkedMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { linkedMessage = null },
            title = { Text("Linked") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { linkedMessage = null }) { Text("OK") } },
        )
    }
    if (confirmUnlink) {
        AlertDialog(
            onDismissRequest = { confirmUnlink = false },
            title = { Text("Unlink from Shutterkeep?") },
            text = { Text("LightCraft forgets the link on this phone; the library and what's in it stay. Saves that haven't gone are kept until you link again or discard them. To remove LightCraft from the library too, unlink it in Shutterkeep (Settings › Linked apps).") },
            confirmButton = {
                TextButton(onClick = {
                    confirmUnlink = false
                    Shutterkeep.unlink(context)
                }) { Text("Unlink") }
            },
            dismissButton = { TextButton(onClick = { confirmUnlink = false }) { Text("Cancel") } },
        )
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard ${state.waiting} waiting?") },
            text = { Text("They haven't reached the library. Your photos in LightCraft stay as they are; save them again at any time.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    Shutterkeep.discardWaiting(context)
                }) { Text("Discard") }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Cancel") } },
        )
    }
}

/** A note in a group, under the row it explains (red for a problem). */
@Composable
private fun PageNote(text: String, problem: Boolean = false) {
    Text(
        text,
        color = if (problem) Color(0xFFFF8A80) else pageNote,
        fontFamily = Inter,
        fontSize = 13.sp,
        lineHeight = 16.sp,
        modifier = Modifier.fillMaxWidth().padding(start = 13.7.dp, end = 12.7.dp, bottom = 10.dp),
    )
}

/** A size for the Shutterkeep page: "12 MB", "1.4 GB". */
private fun sizeText(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "${bytes shr 20} MB"
    else -> "${bytes shr 10} KB"
}
