package ai.storyteller.lightcraft.ui

import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import ai.storyteller.lightcraft.engine.DeviceAccess
import ai.storyteller.lightcraft.engine.DevicePhoto
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId

/** The Gallery tab's kinds of photo (its filter's): `jpg` (JPEGs, PNGs and the like) and `raw`. */
val deviceKindsAll = setOf("jpg", "raw")

/** Raw files, by their extension (the filter's Raws; everything else is with the JPEGs). */
private val rawExtensions = setOf(
    "dng", "cr2", "cr3", "crw", "nef", "nrw", "arw", "srf", "sr2", "raf", "orf", "rw2", "rwl", "raw", "pef", "ptx",
    "srw", "3fr", "fff", "iiq", "dcr", "kdc", "erf", "mef", "mos", "mrw", "x3f", "gpr",
)

/** A gallery photo's kind: `raw` or `jpg`. */
fun deviceKind(p: DevicePhoto): String =
    if (p.name.substringAfterLast('.', "").lowercase() in rawExtensions || p.mime == "image/x-adobe-dng" || p.mime == "image/dng") "raw" else "jpg"

/** Import's question when the library has albums, as the reference's (no title): the library, or an album too. */
@Composable
fun DeviceImportSheet(onDismiss: () -> Unit, onLibrary: () -> Unit, onAlbum: () -> Unit) {
    LcSheet(onDismiss) {
        SheetRow(LcIcon.Import, "Import into LightCraft") {
            onDismiss()
            onLibrary()
        }
        SheetRow(LcIcon.Photos, "Import & add to LightCraft album") { onAlbum() }
        Spacer(Modifier.height(8.dp))
    }
}

/** Another app's photo, by the system's picker: the one picked opens in the editor, as a gallery photo. */
@Composable
fun rememberPhotoBrowser(vm: AppViewModel): () -> Unit {
    val browse = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { vm.openPickedPhoto(it) } }
    // Android types some raws (Canon's CR3, for one) as plain data, not images: the system's
    // picker lists them only when it is asked for that too
    return { runCatching { browse.launch(arrayOf("image/*", "application/octet-stream")) } }
}

/** Import's question about photos the library has already, as the reference's: them, then import them anyway or skip them. */
@Composable
fun DuplicateDialog(vm: AppViewModel) {
    val q = vm.duplicateQuestion ?: return
    val n = q.photos.size
    AlertDialog(
        onDismissRequest = { q.answer(null) },
        containerColor = Lc.dialog,
        title = { Text(if (n == 1) "This photo is in LightCraft already" else "These $n photos are in LightCraft already", fontFamily = Inter, color = Lc.text, fontSize = 18.sp) },
        text = {
            LazyVerticalGrid(GridCells.Adaptive(64.dp), Modifier.heightIn(max = 260.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(q.photos, key = { it.id }) { p ->
                    val thumb by produceState(vm.peekDeviceThumbnail(p), p.id) { vm.deviceThumbnail(p)?.let { value = it } }
                    Box(Modifier.aspectRatio(1f).background(Lc.cell)) { thumb?.let { Image(it, p.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) } }
                }
            }
        },
        confirmButton = { TextButton(onClick = { q.answer(true) }) { Text("Import duplicate", fontFamily = Inter, color = Lc.selected) } },
        dismissButton = {
            TextButton(onClick = { q.answer(if (q.all) null else false) }) { Text(if (q.all) "Cancel" else "Skip import", fontFamily = Inter, color = Lc.text) }
        },
    )
}

/**
 * Deleting gallery photos, as the reference's: its question first (how many; they can't be brought
 * back; Don't ask again, unless there are more than a batch), then the system's request for each
 * batch, then what came of it.
 */
@Composable
fun DeviceDeletionHost(vm: AppViewModel, asking: Boolean, onAsked: () -> Unit) {
    val n = vm.deviceSelected.size
    var dontAsk by remember(asking) { mutableStateOf(false) }
    if (asking) {
        val many = n > AppViewModel.DELETE_BATCH
        AlertDialog(
            onDismissRequest = onAsked,
            containerColor = Lc.dialog,
            title = { Text(if (n == 1) "Delete 1 photo from this phone?" else "Delete $n photos from this phone?", fontFamily = Inter, color = Lc.text, fontSize = 18.sp) },
            text = {
                Column {
                    Text(if (n == 1) "The original of this photo is deleted from your phone." else "The originals of these $n photos are deleted from your phone.", fontFamily = Inter, color = Lc.textDim)
                    Text("They can't be brought back.", fontFamily = Inter, color = Lc.text, modifier = Modifier.padding(top = 8.dp))
                    if (many) {
                        Text("Your phone asks you to confirm each batch of up to ${AppViewModel.DELETE_BATCH}.", fontFamily = Inter, color = Lc.textDim, modifier = Modifier.padding(top = 8.dp))
                    } else {
                        Row(Modifier.padding(top = 8.dp).fillMaxWidth().toggleable(dontAsk, role = Role.Checkbox) { dontAsk = it }, verticalAlignment = Alignment.CenterVertically) {
                            MdIcon(if (dontAsk) MdIcon.CheckBox else MdIcon.CheckBoxOutline, null, tint = if (dontAsk) Lc.check else Lc.text)
                            Text("Don't ask again", fontFamily = Inter, color = Lc.text, modifier = Modifier.padding(start = 10.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onAsked()
                    if (dontAsk) vm.stopAskingBeforeDelete(true)
                    vm.startDeviceDelete()
                }) { Text("Continue", fontFamily = Inter, color = Lc.reject) }
            },
            dismissButton = { TextButton(onClick = onAsked) { Text("Cancel", fontFamily = Inter, color = Lc.text) } },
        )
    }
    val d = vm.deviceDeletion ?: return
    val request = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r -> vm.deleteBatchAnswered(r.resultCode == android.app.Activity.RESULT_OK) }
    if (!d.done) {
        LaunchedEffect(d, d.batch, d.answers) {
            vm.nextDeleteRequest()?.let { sender ->
                runCatching { request.launch(IntentSenderRequest.Builder(sender).build()) }.onFailure { vm.deleteBatchAnswered(false) }
            }
        }
        return
    }
    // cancelled at once (one batch, nothing gone): nothing to tell
    if (d.stopped && d.deleted == 0 && d.batches.size == 1) {
        LaunchedEffect(d) { vm.closeDeviceDeletion() }
        return
    }
    AlertDialog(
        onDismissRequest = { vm.closeDeviceDeletion() },
        containerColor = Lc.dialog,
        title = { Text(if (d.stopped) "Deletion stopped" else "Deletion complete", fontFamily = Inter, color = Lc.text, fontSize = 18.sp) },
        text = {
            Column {
                Text("${d.deleted} of ${d.uris.size} photos deleted.", fontFamily = Inter, color = Lc.text)
                if (d.stopped) {
                    Text("Stopped after ${d.batch} of ${d.batches.size} batches.", fontFamily = Inter, color = Lc.textDim, modifier = Modifier.padding(top = 6.dp))
                } else if (d.deleted < d.uris.size) {
                    Text("${d.uris.size - d.deleted} couldn't be deleted.", fontFamily = Inter, color = Lc.caution, modifier = Modifier.padding(top = 6.dp))
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.closeDeviceDeletion() }) { Text("Done", fontFamily = Inter, color = Lc.selected) } },
    )
}

/** The gallery's photos under a heading ([label] null: not segmented). */
class DeviceGroup(val key: String, val label: String?, val photos: List<DevicePhoto>)

/** [photos] (in their order) under a heading for each year, month, day or hour taken ([unit]; `none`: one group), in [zone]. */
fun deviceGroups(photos: List<DevicePhoto>, unit: String, zone: ZoneId = ZoneId.systemDefault()): List<DeviceGroup> {
    if (photos.isEmpty()) return emptyList()
    if (unit !in listOf("year", "month", "day", "hour")) return listOf(DeviceGroup("", null, photos))
    return byDate(photos, zone, unit) { it.taken }.map { (key, run) -> DeviceGroup(key, if (key.isEmpty()) "No date" else segmentLabel(key), run) }
}

/** [items] in runs by the day (ISO, in [zone]) of their time [millis], in their order. */
fun <T> byDay(items: List<T>, zone: ZoneId, millis: (T) -> Long): List<Pair<String, List<T>>> = byDate(items, zone, "day", millis)

/** [items] in runs by the year, month, day or hour ([unit]; ISO keys, in [zone]) of their time [millis]; no time: an empty key. */
fun <T> byDate(items: List<T>, zone: ZoneId, unit: String, millis: (T) -> Long): List<Pair<String, List<T>>> {
    val out = mutableListOf<Pair<String, List<T>>>()
    var key: String? = null
    var run = mutableListOf<T>()
    for (item in items) {
        val ms = millis(item)
        val k = if (ms <= 0) "" else Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime().toString().let { t ->
            when (unit) {
                "year" -> t.take(4)
                "month" -> t.take(7)
                "hour" -> t.take(13)
                else -> t.take(10)
            }
        }
        if (k != key) {
            key?.let { out += it to run }
            key = k
            run = mutableListOf()
        }
        run += item
    }
    key?.let { out += it to run }
    return out
}

/**
 * The Gallery tab: the phone's photos under their headings in the library's grid; a tap opens one
 * in the editor. Without access, why it's needed and a button to allow it; nothing to show, why.
 */
@Composable
fun DeviceGallery(vm: AppViewModel, list: LazyListState, denied: Boolean, onAllow: () -> Unit, onSettings: () -> Unit, onBrowse: () -> Unit) {
    if (vm.deviceAccess == DeviceAccess.NONE) {
        DeviceEmpty(
            "No access to photos",
            "LightCraft needs access to the photos on your phone to edit them.",
            if (denied) "Change permissions" to onSettings else "Allow" to onAllow,
            big = true,
        )
        return
    }
    val shown = vm.shownDevicePhotos
    when {
        shown.isNotEmpty() -> DeviceGrid(vm, shown, list)
        vm.devicePhotos.isNotEmpty() && vm.deviceFiltered -> DeviceEmpty("Nothing matches", "Try another filter.", "Clear filter" to { vm.clearDeviceFilter() })
        vm.deviceAccess == DeviceAccess.PARTIAL -> DeviceEmpty(
            "No photos found",
            "This folder is empty, or LightCraft can see only a few of your photos.",
            "Change permissions" to onSettings,
            second = "Select photos" to onAllow,
        )
        vm.deviceAlbum != null -> DeviceEmpty("No photos found", "There are no photos in this folder.", "Browse device" to onBrowse)
        else -> DeviceEmpty("No photos found", "There are no photos on this phone.", "Browse device" to onBrowse)
    }
}

/** The gallery's grid: justified rows under each heading, as the library's; pinched larger or smaller. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeviceGrid(vm: AppViewModel, photos: List<DevicePhoto>, list: LazyListState) {
    val groups = remember(photos, vm.deviceSegment) { deviceGroups(photos, vm.deviceSegment) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // as large as the library's own photos are, at their own shapes
        val inner = maxWidth.value
        val columns = PhotoSteps.columns(vm.photoStep, inner)
        val target = if (columns == 1) inner * 1.6f else inner / columns * 0.75f
        val rows = remember(groups, inner, target) { groups.map { g -> justify(g.photos.map { it.aspect }, inner, target = target, gap = GRID_GAP) } }
        // which photo a finger is on, for one held and dragged across them (as the library's grid)
        val order = remember(groups) { groups.flatMap { g -> g.photos.map { it.id } } }
        val where = remember(order) { HashMap<Long, Int>(order.size * 2).also { m -> order.forEachIndexed { i, id -> m[id] = i } } }
        val rowOf = remember(groups, rows) { HashMap<String, Pair<Int, GridRow>>().also { m -> groups.forEachIndexed { gi, g -> rows[gi].forEach { m["row:${g.photos[it.start].id}"] = gi to it } } } }
        val density = LocalDensity.current
        fun photoAt(o: Offset): Int? {
            val (gi, r) = rowOf[list.keyAt(o.y) as? String ?: return null] ?: return null
            val shown = groups[gi].photos
            val widths = rowWidths(r, { shown[it].aspect }, r.height < target - 0.01f, null, inner, GRID_GAP)
            return where[shown[r.start + cellAt(o.x / density.density, widths, GRID_GAP)].id]
        }
        val across = remember { arrayOfNulls<AcrossSelection<Long>>(1) }
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(GRID_GAP.dp),
            modifier = Modifier.fillMaxSize().selectAcross(
                list,
                ::photoAt,
                begin = { i ->
                    val s = AcrossSelection(order, i, if (vm.selecting) vm.deviceSelected else emptySet())
                    across[0] = s
                    vm.chooseDevice(s.to(i))
                },
                across = { i -> across[0]?.let { vm.chooseDevice(it.to(i)) } },
            ).pinchSteps { by, _ -> vm.stepPhotos(by) },
        ) {
            groups.forEachIndexed { gi, g ->
                g.label?.let { label ->
                    stickyHeader(key = "g:$gi:${g.key}", contentType = "heading") {
                        // choosing, a tap on a heading chooses its photos (or, all chosen, none of them)
                        GroupHeading(label, g.photos.size, if (vm.selecting) ({ vm.toggleDeviceGroup(g.photos) }) else null)
                    }
                }
                items(rows[gi], key = { r -> "row:${g.photos[r.start].id}" }, contentType = { "row" }) { r ->
                    val full = r.height < target - 0.01f
                    Row(Modifier.fillMaxWidth().height(r.height.dp), horizontalArrangement = Arrangement.spacedBy(GRID_GAP.dp)) {
                        for (i in r.start until r.end) {
                            val p = g.photos[i]
                            val aspect = p.aspect.coerceIn(0.25, 4.0).toFloat()
                            val size = if (full) Modifier.weight(aspect) else Modifier.width((aspect * r.height).dp)
                            DeviceCell(vm, p, size.fillMaxHeight())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupHeading(label: String, count: Int, onClick: (() -> Unit)?) {
    Row(
        Modifier.fillMaxWidth().background(Lc.canvas).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(top = 2.dp, bottom = 1.5.dp).height(36.5.dp).padding(start = 12.2.dp, end = 8.3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Lc.text, fontFamily = Inter, fontSize = 17.sp, modifier = Modifier.weight(1f).semantics { heading() })
        Text("$count", color = Lc.textDim, fontFamily = Inter, fontSize = 17.sp)
    }
}

/** A gallery photo: a tap opens it (choosing, toggles it); a long press starts choosing with it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeviceCell(vm: AppViewModel, p: DevicePhoto, modifier: Modifier) {
    val thumb by produceState(vm.peekDeviceThumbnail(p), p.id) { vm.deviceThumbnail(p)?.let { value = it } }
    val chosen = vm.selecting && p.id in vm.deviceSelected
    Box(
        // (a finger held on it is the grid's: [selectAcross])
        modifier.background(Lc.cell).clickable(role = Role.Button) { if (vm.selecting) vm.toggleDevice(p) else vm.openDevicePhoto(p) }
            .semantics {
                selected = chosen
                onLongClick("Select") {
                    if (!vm.selecting) vm.startDeviceSelecting(p) else vm.toggleDevice(p)
                    true
                }
            },
    ) {
        thumb?.let { Image(it, contentDescription = p.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        // choosing: the library's ring at the top left, filled when chosen
        if (vm.selecting) {
            Box(
                Modifier.align(Alignment.TopStart).padding(6.dp).size(22.dp).clip(CircleShape)
                    .background(if (chosen) Lc.selected else Color.Black.copy(alpha = 0.25f))
                    .border(1.5.dp, Color.White, CircleShape),
                contentAlignment = Alignment.Center,
            ) { if (chosen) MdIcon(MdIcon.Check, "Selected", tint = Color.White, size = 16.dp) }
        }
    }
}

/** Nothing to show on the Gallery tab, and why: a title, a line, and what to do (a button, and maybe a second). */
@Composable
private fun DeviceEmpty(title: String, body: String, action: Pair<String, () -> Unit>, second: Pair<String, () -> Unit>? = null, big: Boolean = false) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (big) {
                LcIcon(LcIcon.Phone, null, tint = Lc.text, size = 100.dp, weight = 0.3f)
                Spacer(Modifier.height(16.dp))
            }
            Text(title, color = Lc.text, fontFamily = Inter, fontSize = 17.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            Text(body, color = Lc.text, fontFamily = Inter, fontSize = 14.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            Box(
                Modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(Lc.primary).clickable(role = Role.Button, onClick = action.second).padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(action.first, color = Color.White, fontFamily = Inter, fontWeight = FontWeight.Medium, fontSize = 15.sp)
            }
            second?.let { (label, onClick) ->
                Text(
                    label,
                    color = Lc.selected,
                    fontFamily = Inter,
                    fontSize = 15.sp,
                    modifier = Modifier.padding(top = 8.dp).clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 12.dp),
                )
            }
        }
    }
}
