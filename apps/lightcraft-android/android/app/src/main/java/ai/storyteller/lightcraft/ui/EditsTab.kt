package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.shutterkeep.BatchSaveWorker
import ai.storyteller.lightcraft.shutterkeep.Shutterkeep
import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private val sidePad = PaddingValues(horizontal = 14.dp)

/** The Edits tab: the photo edited last to carry on with, the picks still to edit, edits without a file yet, and what was edited lately. */
@Composable
fun EditsTab(vm: AppViewModel, onSearch: () -> Unit, modifier: Modifier = Modifier) {
    val d = vm.desk
    val context = LocalContext.current
    val link by remember { Shutterkeep.state(context) }.collectAsState()
    val saving by remember { BatchSaveWorker.left() }.collectAsState(0)
    var looking by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf(false) }
    Column(modifier) {
        val n = d.counts.toEdit
        LkHeader("Edits", if (n == 0) "No picks wait for an edit" else if (n == 1) "1 pick waits for an edit" else "${"%,d".format(n)} picks wait for an edit") {
            BarButton(LkIcon.Search, "Search", size = 48.dp, tint = Lk.text, onClick = onSearch)
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val wide = maxWidth > 700.dp
            val across = ((maxWidth.value - 28) / 118f).toInt().coerceIn(3, 8)
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                item(key = "carry") { CarryOn(vm, wide) }
                if (d.toEdit.isNotEmpty()) item(key = "todo") {
                    Row(Modifier.padding(start = 14.dp, end = 10.dp, top = 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            LkText("To edit", size = 16, weight = FontWeight.SemiBold)
                            LkText("Picks without an edit, newest first", size = 13, color = Lk.dim)
                        }
                        LkButton("See all", filled = false, height = 38.dp) { vm.showQuick(QuickFilter.TO_EDIT) }
                    }
                    LazyRow(contentPadding = sidePad, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(d.toEdit, key = { it.id.toLong() }) { p ->
                            PhotoPicture(p, vm, Modifier.size(76.dp).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { vm.editFrom(p, d.toEdit) })
                        }
                    }
                }
                if (link.linked && (d.unfiled.isNotEmpty() || saving > 0 || link.waiting > 0)) item(key = "files") {
                    LkCard(Modifier.padding(start = 14.dp, end = 14.dp, top = 16.dp)) {
                        val waiting = saving + link.waiting
                        if (waiting > 0) LkRow(LkIcon.Check, if (waiting == 1) "1 file is on its way to Shutterkeep" else "$waiting files are on their way to Shutterkeep", first = true)
                        if (d.unfiled.isNotEmpty() && saving == 0) {
                            val k = d.unfiled.size
                            LkRow(LkIcon.Save, if (k == 1) "1 edit isn't a file yet" else "${"%,d".format(k)} edits aren't files yet", "A file is what clients, other apps and prints use. Your edits are safe either way.", first = waiting == 0)
                            Row(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                LkButton("Look at them", Modifier.weight(1f), filled = false, height = 42.dp) { looking = true }
                                LkButton(if (k == 1) "Save it" else if (k > SAVE_AT_ONCE) "Save $SAVE_AT_ONCE" else "Save all $k", Modifier.weight(1f), height = 42.dp) { vm.saveAsFiles(d.unfiled.take(SAVE_AT_ONCE).map { it.id }) }
                            }
                        }
                    }
                }
                item(key = "again") { RawAgainCard(vm) { replacing = true } }
                if (d.lately.isEmpty()) {
                    if (d.toEdit.isEmpty()) item(key = "none") { LkEmpty("Nothing to edit yet", "Pick the photos you like (Choose photos in a trip, or hold a photo › Rate). They wait here for their edit.", Modifier.fillMaxWidth()) }
                } else {
                    item(key = "lately") { LkText("Edited lately", Modifier.padding(start = 14.dp, top = 20.dp, bottom = 10.dp), size = 16, weight = FontWeight.SemiBold) }
                    items(d.lately.chunked(across), key = { "l:${it.first().id}" }) { row ->
                        Row(Modifier.fillMaxWidth().padding(bottom = GRID_GAP.dp), horizontalArrangement = Arrangement.spacedBy(GRID_GAP.dp)) {
                            row.forEach { p -> PhotoPicture(p, vm, Modifier.weight(1f).aspectRatio(1f).clickable(role = Role.Button) { vm.editFrom(p, d.lately) }) }
                            repeat(across - row.size) { Box(Modifier.weight(1f)) }
                        }
                    }
                    if (d.counts.edited > d.lately.size) item(key = "all") {
                        LkButton("See all ${"%,d".format(d.counts.edited)}", Modifier.padding(14.dp).fillMaxWidth(), filled = false) { vm.showQuick(QuickFilter.EDITED) }
                    }
                }
            }
        }
    }
    OverlayHost(replacing.takeIf { it }) { RawAgainSheet(vm) { replacing = false } }
    OverlayHost(looking.takeIf { it }) {
        LkSheet({ looking = false }, top = { LkText("Edits without a file", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), size = 17, weight = FontWeight.SemiBold) }) {
            d.unfiled.take(LOOK_AT).chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    row.forEach { p ->
                        PhotoPicture(p, vm, Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(6.dp)).clickable(role = Role.Button) {
                            looking = false
                            vm.editFrom(p, d.unfiled)
                        })
                    }
                    repeat(4 - row.size) { Box(Modifier.weight(1f)) }
                }
            }
            if (d.unfiled.size > LOOK_AT) LkText("and ${"%,d".format(d.unfiled.size - LOOK_AT)} more", Modifier.padding(16.dp), size = 13, color = Lk.dim)
            Box(Modifier.height(16.dp))
        }
    }
}

/** How many edits are looked at on the sheet, and saved by one tap: each takes its original from the library, about 50 MB. */
private const val LOOK_AT = 80
private const val SAVE_AT_ONCE = 50

@Composable
private fun CarryOn(vm: AppViewModel, wide: Boolean) {
    LaunchedEffect(vm.editor == null) { vm.readLastOpen() }
    val (p, at) = vm.lastOpen ?: return
    val large by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, p.id, p.settingsHash) { value = vm.largePicture(p.id, androidx.compose.ui.unit.IntSize(1200, 900)) }
    val ago = DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString().replaceFirstChar { it.lowercase() }
    val go = { vm.openEditor(p) }
    LkCard(Modifier.padding(start = 14.dp, end = 14.dp, top = 4.dp)) {
        val picture: @Composable (Modifier) -> Unit = { m ->
            Box(m.clickable(role = Role.Button, onClickLabel = "Carry on", onClick = go)) {
                PhotoPicture(p, vm, Modifier.fillMaxSize())
                large?.let { androidx.compose.foundation.Image(it, null, contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            }
        }
        if (wide) Row(Modifier.height(170.dp), verticalAlignment = Alignment.CenterVertically) {
            picture(Modifier.weight(1f).height(170.dp))
            CarryWords(p, ago, go, Modifier.weight(1f).padding(18.dp))
        } else {
            picture(Modifier.fillMaxWidth().height(190.dp))
            Row(Modifier.padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    LkText(p.fileName, weight = FontWeight.SemiBold, lines = 1)
                    LkText("You were here $ago", size = 13, color = Lk.dim, lines = 1)
                }
                LkButton("Carry on", height = 42.dp, onClick = go)
            }
        }
    }
}

@Composable
private fun CarryWords(p: PhotoInfo, ago: String, go: () -> Unit, modifier: Modifier) {
    Column(modifier) {
        LkText(p.fileName, size = 16, weight = FontWeight.SemiBold, lines = 1)
        LkText("You were here $ago", Modifier.padding(top = 2.dp, bottom = 12.dp), size = 13, color = Lk.dim, lines = 1)
        LkButton("Carry on", height = 42.dp, onClick = go)
    }
}
