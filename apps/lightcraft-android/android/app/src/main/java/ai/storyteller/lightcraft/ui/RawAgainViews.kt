package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.shutterkeep.RawAgain
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.time.LocalDate

/** Replaced by one tap at most: each takes its original from the library, about 30 MB. */
private const val AT_ONCE = 50

/** The Edits tab's card about saved files that were made from the camera's JPEG and can be made from the raw now; nothing without any. */
@Composable
fun RawAgainCard(vm: AppViewModel, onLook: () -> Unit) {
    val files by RawAgain.found.collectAsState()
    if (files.isEmpty()) return
    val n = files.size
    LkCard(Modifier.padding(start = 14.dp, end = 14.dp, top = 16.dp)) {
        LkRow(
            LkIcon.Refresh,
            if (n == 1) "1 saved file was made from the camera's JPEG" else "${"%,d".format(n)} saved files were made from the camera's JPEG",
            "LightCraft can read these RAWs now. Your edits stay as they are, and the old files go to the trash.",
            first = true,
        )
        Row(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LkButton(if (n == 1) "Look at it" else "Look at them", Modifier.weight(1f), filled = false, height = 42.dp, onClick = onLook)
            LkButton(if (n == 1) "Replace it" else if (n > AT_ONCE) "Replace $AT_ONCE" else "Replace all $n", Modifier.weight(1f), height = 42.dp) { vm.replaceFromRaw(files.take(AT_ONCE)) }
        }
    }
}

/** Which of those files to replace: all to begin with. A tap on a picture opens the photo, to see its edit on the raw first. */
@Composable
fun RawAgainSheet(vm: AppViewModel, onDismiss: () -> Unit) {
    val files by RawAgain.found.collectAsState()
    var without by remember { mutableStateOf(emptySet<String>()) }
    val shown = files.take(AT_ONCE)
    val chosen = shown.filter { it.entry !in without }
    LkSheet(
        onDismiss,
        top = {
            LkText("Saved from the camera's JPEG", Modifier.padding(horizontal = 16.dp).padding(top = 8.dp), size = 17, weight = FontWeight.SemiBold)
            LkText("Each file is made again from the RAW, with the photo's edit as it is now. Tap a picture to check it first.", Modifier.padding(horizontal = 16.dp).padding(top = 3.dp, bottom = 10.dp), size = 13, color = Lk.dim)
        },
        foot = {
            LkButton(if (chosen.size == 1) "Replace 1 file" else "Replace ${chosen.size} files", Modifier.fillMaxWidth().padding(16.dp), enabled = chosen.isNotEmpty()) {
                vm.replaceFromRaw(chosen)
                onDismiss()
            }
        },
    ) {
        shown.forEach { f ->
            val on = f.entry !in without
            val photo by produceState<PhotoInfo?>(null, f.photo) { value = vm.photoInfo(f.photo.toULong()) }
            Row(
                Modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox) { without = if (it) without - f.entry else without + f.entry }.heightIn(min = 72.dp).padding(horizontal = 16.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                val square = Modifier.size(62.dp).clip(RoundedCornerShape(10.dp))
                photo?.let { p ->
                    PhotoPicture(p, vm, square.clickable(role = Role.Button, onClickLabel = "Open the photo") {
                        onDismiss()
                        vm.openEditor(p)
                    })
                } ?: Box(square.background(Lk.raised))
                Column(Modifier.weight(1f)) {
                    LkText(f.name, lines = 1)
                    photo?.captured?.take(10)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.let { LkText(LibraryPlan.longDay(it, LocalDate.now()), size = 13, color = Lk.dim, lines = 1) }
                }
                Box(Modifier.size(26.dp).then(if (on) Modifier.background(Lk.main, CircleShape) else Modifier.border(1.5.dp, Lk.outline, CircleShape)), contentAlignment = Alignment.Center) {
                    if (on) LkIcon(LkIcon.Check, null, tint = Lk.onMain, size = 17.dp)
                }
            }
        }
        if (files.size > shown.size) LkText("and ${"%,d".format(files.size - shown.size)} more after these", Modifier.padding(16.dp), size = 13, color = Lk.dim)
    }
}

/** Over the open photo: its saved file was made from the camera's JPEG, with a button that replaces it. */
@Composable
fun SavedFromJpegBar(vm: AppViewModel, ed: EditorState, modifier: Modifier = Modifier) {
    val files by RawAgain.found.collectAsState()
    var closed by remember(ed.photoId) { mutableStateOf(false) }
    val mine = files.filter { it.photo == ed.photoId.toLong() }
    if (closed || mine.isEmpty()) return
    Row(
        modifier.widthIn(max = 420.dp).background(Color(0xF0202124), RoundedCornerShape(14.dp)).padding(start = 14.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LkText(if (mine.size == 1) "The saved file was made from the camera's JPEG" else "${mine.size} saved files were made from the camera's JPEG", Modifier.weight(1f, fill = false).padding(end = 10.dp), size = 13, color = Color(0xFFE8EAED))
        LkButton("Replace", height = 36.dp) { vm.replaceFromRaw(mine) }
        BarButton(LkIcon.Close, "Not now", size = 44.dp, tint = Color(0xFFBDC1C6)) { closed = true }
    }
}
