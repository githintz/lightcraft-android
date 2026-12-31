package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.search.PhotoSearch
import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.core.PresetInfo
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Where the tools for chosen photos lead. */
class SelectActions(val onSheet: (String) -> Unit, val onDeviceImport: () -> Unit, val onDeviceDelete: () -> Unit, val onDelete: () -> Unit)

/** Over the page's own top while photos are chosen: how many, all or none, and done. */
@Composable
fun SelectTop(vm: AppViewModel) {
    val device = vm.onDevice
    val n = if (device) vm.deviceSelected.size else vm.selected.size
    val of = if (device) vm.shownDevicePhotos.size else vm.choosable.size
    val target = vm.addTarget
    Column(Modifier.fillMaxSize().background(Lk.back)) {
        Row(Modifier.fillMaxWidth().height(SELECT_BAR).background(Lk.fill).padding(start = 2.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            BarButton(LkIcon.Close, "Done choosing", size = 48.dp, tint = Lk.onFill) { vm.endSelecting() }
            LkText(
                if (n == 0) target?.let { "Add to ${it.name}" } ?: "Tap the photos you want" else "%,d chosen".format(n),
                Modifier.weight(1f).semantics { heading() },
                size = 17,
                color = Lk.onFill,
                weight = FontWeight.SemiBold,
                lines = 1,
            )
            if (target != null) LkButton("Add", height = 38.dp, enabled = n > 0) { vm.addChosenToTarget() }
            else Box(
                Modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).clickable(role = Role.Button) {
                    when {
                        !device -> vm.selectAll()
                        n < of -> vm.selectAllDevice()
                        else -> vm.selectNoDevice()
                    }
                }.padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) { LkText(if (n >= of && of > 0) "None" else "All", color = Lk.onFill, weight = FontWeight.SemiBold) }
        }
        LkText("Hold a photo and drag to choose many.", Modifier.padding(horizontal = 14.dp, vertical = 10.dp), size = 13, color = Lk.dim, lines = 1)
    }
}

@Composable
private fun RowScope.Tool(icon: LkIcon, label: String, enabled: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.weight(1f).fillMaxHeight().clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LkIcon(icon, null, tint = if (enabled) Lk.text else Lk.outline)
        LkText(label, Modifier.padding(top = 4.dp), size = 12, color = if (enabled) Lk.text else Lk.outline, lines = 1)
    }
}

/** What can be done with the chosen photos, along the bottom. */
@Composable
fun SelectTools(vm: AppViewModel, a: SelectActions) {
    val any = vm.selected.isNotEmpty() && vm.batchBusy == null && vm.batchRun == null
    Row(Modifier.fillMaxWidth().background(Lk.bar).height(66.dp)) {
        when {
            vm.onDevice -> {
                val chosen = vm.deviceSelected.isNotEmpty()
                Tool(LkIcon.Save, "Bring in", chosen && !vm.importing, a.onDeviceImport)
                Tool(LkIcon.Share, "Share", chosen) { vm.shareDeviceSelected() }
                Tool(LkIcon.Trash, "Delete", chosen, a.onDeviceDelete)
            }
            vm.view.kind == "deleted" -> {
                Tool(LkIcon.Undo, "Restore", any) { vm.restoreSelected() }
                Tool(LkIcon.Trash, "Delete for good", any) { vm.deleteSelectedPermanently() }
            }
            else -> {
                Tool(LkIcon.Star, "Rate", any) { a.onSheet("rate") }
                Tool(LkIcon.Preset, "Preset", any) { a.onSheet("preset") }
                Tool(LkIcon.Paste, "Paste edit", any && vm.hasCopiedSettings) { vm.pasteToSelected() }
                Tool(LkIcon.Save, "Save", any) { vm.saveAsFiles() }
                Tool(LkIcon.More, "More", any) { a.onSheet("more") }
            }
        }
    }
}

/** Pick, no mark or reject, and stars, for all chosen photos: what they share is shown, and they stay chosen. */
@Composable
fun RateChoices(vm: AppViewModel) {
    val chosen = vm.photos.filter { it.id in vm.selected }
    val flag = chosen.map { it.flag }.distinct().singleOrNull()
    val stars = chosen.map { it.rating.toInt() }.distinct().singleOrNull() ?: 0
    LkSegments(listOf(PhotoFlag.PICK to "Pick", PhotoFlag.UNFLAGGED to "No mark", PhotoFlag.REJECT to "Reject"), flag, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) { f ->
        vm.flagSelected(when (f) { PhotoFlag.PICK -> "pick"; PhotoFlag.REJECT -> "reject"; else -> "none" })
    }
    StarRow(stars, Modifier.fillMaxWidth().padding(bottom = 14.dp)) { vm.rateSelected(if (it == stars) 0 else it) }
}

/** The presets, three side by side under their groups, each as it would look on [photo]. */
private fun LazyListScope.presets(vm: AppViewModel, photo: PhotoInfo?, enabled: Boolean, onPick: (PresetInfo) -> Unit) {
    val mine = vm.presets.filter { it.masksOnly && !it.builtin }
    if (mine.isNotEmpty()) {
        item(key = "masks", contentType = "group") {
            LkLabel(MY_MASKS, Modifier.padding(start = 16.dp, top = 12.dp, bottom = 2.dp))
            LkText("Each photo gets its own mask. Your other edits stay.", Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp), size = 13, color = Lk.dim)
        }
        items(mine, key = { "m:${it.id}" }, contentType = { "mask" }) { p ->
            Row(
                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).fillMaxWidth().height(52.dp).clip(RoundedCornerShape(10.dp)).background(Lk.raised).clickable(enabled = enabled, role = Role.Button) { onPick(p) }.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LkText(p.name, Modifier.weight(1f), lines = 1, weight = FontWeight.Medium)
                LkText(finds(p), size = 13, color = Lk.dim, lines = 1)
            }
        }
    }
    val tiles = vm.presets.filter { !it.masksOnly || it.builtin }
    val groups = (listOf("Favourites" to tiles.filter { it.favorite }) + tiles.groupBy { it.group }.toList()).filter { it.second.isNotEmpty() && it.first !in vm.hiddenPresetGroups }
    groups.forEach { (group, list) ->
        item(key = "g:$group", contentType = "group") { LkLabel(group, Modifier.padding(start = 16.dp, top = 12.dp, bottom = 8.dp)) }
        items(list.chunked(3), key = { "p:$group:${it.first().id}" }, contentType = { "presets" }) { row ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { p -> PresetTile(vm, photo, p, enabled, Modifier.weight(1f)) { onPick(p) } }
                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun PresetTile(vm: AppViewModel, photo: PhotoInfo?, p: PresetInfo, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val key = photo?.let { vm.presetKey(it, p.id) }
    // (its own state for each photo: produceState keeps the old picture when only its key changes)
    val look by androidx.compose.runtime.key(key) { produceState<ImageBitmap?>(key?.let(vm::peekLook), key) { if (photo != null && value == null) value = vm.presetPreview(photo, p.id) } }
    Column(modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled, role = Role.Button, onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.25f).clip(RoundedCornerShape(10.dp)).background(Lk.raised)) {
            look?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        }
        LkText(p.name, Modifier.padding(top = 4.dp, start = 2.dp, bottom = 2.dp), size = 12, lines = 1)
    }
}

/** The photo the presets are shown on: the first of those chosen. */
@Composable
private fun rememberSample(vm: AppViewModel): PhotoInfo? = remember(vm.selected, vm.photos) { vm.photos.firstOrNull { it.id in vm.selected } }

@Composable
fun PresetSheet(vm: AppViewModel, onDismiss: () -> Unit) {
    val sample = rememberSample(vm)
    LkSheet(onDismiss, top = {
        LkText("Preset for ${LibraryPlan.photoCount(vm.selected.size)}", Modifier.padding(horizontal = 16.dp, vertical = 6.dp), size = 17, weight = FontWeight.SemiBold)
        LazyColumn(if (LocalSideSheets.current) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().heightIn(max = 420.dp), contentPadding = PaddingValues(bottom = 12.dp)) {
            presets(vm, sample, true) {
                onDismiss()
                vm.presetOnSelected(it)
            }
        }
    }) {}
}

/** The rest of what can be done with the chosen photos. */
@Composable
private fun MoreRows(vm: AppViewModel, a: SelectActions, then: () -> Unit) {
    val context = LocalContext.current
    val plainAlbum = vm.inPlainAlbum()
    fun go(what: () -> Unit): () -> Unit = {
        then()
        what()
    }
    val merge = vm.merges.canMerge()
    if (merge) LkRow(LkIcon.Stack, "Merge photos", "To an HDR or a panorama", first = true, onClick = go { vm.merges.open() })
    val raws = remember(vm.selected, vm.photos) { vm.photos.any { it.raw && it.id in vm.selected } }
    if (raws) LkRow(LkIcon.Chip, "Remove noise", "From the RAW photos among them", first = !merge) { a.onSheet("noise") }
    LkRow(LkIcon.Share, if (vm.sharingSelected) "Getting them ready…" else "Share", "To another app, as the last export was", first = !merge && !raws, onClick = go { vm.shareSelected() })
    LkRow(LkIcon.Albums, "Add to an album") { a.onSheet("album") }
    val one = vm.selected.singleOrNull()?.takeIf { PhotoSearch.now(context).usable }
    if (one != null) LkRow(LkIcon.Search, "More like this", "Photos that look like it", onClick = go { vm.moreLikeSelected() })
    if (plainAlbum) LkRow(LkIcon.Folder, "Move to another album") { a.onSheet("move") }
    if (plainAlbum && vm.selected.size == 1) LkRow(LkIcon.Photos, "Use as the album's cover", onClick = go { vm.setSelectedAsCover() })
    if (vm.linkedLibrary) LkRow(LkIcon.Send, "Deliver to a client", "Opens Shutterkeep, where client albums are", onClick = go { vm.openShutterkeep(context) })
    LkRow(LkIcon.Info, "Title, keywords and copyright") { a.onSheet("info") }
    LkRow(LkIcon.Undo, "Remove the edits", "Back to how they were shot", onClick = go { vm.resetSelected() })
    LkRow(LkIcon.Trash, "Delete", color = Lk.problem, chevron = false, onClick = go(a.onDelete))
}

@Composable
fun MoreForSelected(vm: AppViewModel, onDismiss: () -> Unit, a: SelectActions) = LkSheet(onDismiss) {
    MoreRows(vm, a, onDismiss)
    Spacer(Modifier.height(10.dp))
}

/** On a wide window everything for the chosen photos stays open beside them. */
@Composable
fun SelectPanel(vm: AppViewModel, a: SelectActions, modifier: Modifier) {
    val sample = rememberSample(vm)
    val any = vm.selected.isNotEmpty() && vm.batchBusy == null && vm.batchRun == null
    LazyColumn(modifier, contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            LkText(if (vm.selected.isEmpty()) "Choose some photos" else LibraryPlan.photoCount(vm.selected.size), Modifier.padding(start = 16.dp, top = 16.dp, bottom = 6.dp), size = 18, weight = FontWeight.SemiBold)
            if (!any) return@item
            RateChoices(vm)
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LkButton("Paste edit", Modifier.weight(1f), filled = false, height = 42.dp, enabled = vm.hasCopiedSettings) { vm.pasteToSelected() }
                LkButton("Save", Modifier.weight(1f), height = 42.dp) { vm.saveAsFiles() }
            }
            Spacer(Modifier.height(12.dp))
            LkLine()
            MoreRows(vm, a) {}
            LkLine()
            LkText("Presets", Modifier.padding(start = 16.dp, top = 14.dp), size = 16, weight = FontWeight.SemiBold)
        }
        if (any) presets(vm, sample, true) { vm.presetOnSelected(it) }
    }
}

/** How the phone's own photos are shown. */
@Composable
fun DeviceViewSheet(vm: AppViewModel, onDismiss: () -> Unit) = LkSheet(onDismiss) {
    Choices("Order") {
        LkChip("Newest first", !vm.deviceAscending) { if (vm.deviceAscending) vm.toggleDeviceOrder() }
        LkChip("Oldest first", vm.deviceAscending) { if (!vm.deviceAscending) vm.toggleDeviceOrder() }
    }
    Choices("Type") {
        LkChip("JPEG and PNG", "jpg" in vm.deviceKinds) { vm.toggleDeviceKind("jpg") }
        LkChip("RAW", "raw" in vm.deviceKinds) { vm.toggleDeviceKind("raw") }
    }
    Choices("Headings") { listOf("none" to "None", "day" to "Days", "month" to "Months", "year" to "Years").forEach { (u, l) -> LkChip(l, vm.deviceSegment == u) { vm.setDeviceSegments(u) } } }
    Spacer(Modifier.height(16.dp))
}
