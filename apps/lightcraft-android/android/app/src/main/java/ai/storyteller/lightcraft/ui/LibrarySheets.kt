package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.AlbumInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt


/** What an album's menu led to: a name to give, a folder to move it to, or a folder deletion to confirm. */
data class AlbumDialog(val kind: String, val album: AlbumInfo? = null, val parent: ULong? = null, val folder: Boolean = false)

/**
 * An album's or folder's menu (a long press in the albums), as the reference's: a sheet headed by its
 * name, with Create Album and Create Folder (a folder), Add photos (an album), Move to, Rename, Delete
 * and Slideshow; then what they lead to. [onPicked] closes the albums when a choice leaves them.
 */
@Composable
fun AlbumMenus(vm: AppViewModel, onPicked: () -> Unit, onNewAlbum: () -> Unit) {
    OverlayHost(vm.albumMenu) { a -> AlbumMenuSheet(vm, a, onPicked) { vm.albumMenu = null } }
    TripMenus(vm)
    // the albums' order, as the reference's sheet: by when made, name or size; the one chosen blue with its
    // direction, which a second tap turns
    OverlayHost(vm.albumDialog?.takeIf { it.kind == "sort" }) {
        LcSheet({ vm.albumDialog = null }, background = albumSheetColor) {
            AlbumSheetTitle("Sort albums by")
            listOf(Triple("time", LcIcon.Calendar, "Date added"), Triple("title", LcIcon.Az, "Name"), Triple("count", LcIcon.PhotoStack, "Photo count")).forEach { (by, icon, label) ->
                val on = vm.albumSort == by
                AlbumSheetRow(icon, label, selected = on, trailing = {
                    if (on) LcIcon(LcIcon.ChevronDown, if (vm.albumSortUp) "Ascending" else "Descending", tint = Ls.choice, size = 22.dp, modifier = Modifier.rotate(if (vm.albumSortUp) 180f else 0f))
                }) { vm.sortAlbums(by) }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    // the albums' Add new: an album (with the photos chosen, if any) or a folder, at the top level
    OverlayHost(vm.albumDialog?.takeIf { it.kind == "new" }) {
        LcSheet({ vm.albumDialog = null }, background = albumSheetColor) {
            AlbumSheetTitle("Add new")
            AlbumSheetRow(LcIcon.PhotoStack, "Album") {
                vm.albumDialog = null
                onNewAlbum()
            }
            AlbumSheetRow(LcIcon.Folder, "Folder") { vm.albumDialog = AlbumDialog("create", folder = true) }
            Spacer(Modifier.height(8.dp))
        }
    }
    OverlayHost(vm.albumDialog?.takeIf { it.kind == "move" }?.album) { a -> MoveAlbumSheet(vm, a) { vm.albumDialog = null } }
    val d = vm.albumDialog ?: return
    val done = { vm.albumDialog = null }
    when (d.kind) {
        "create" -> NameDialog(if (d.folder) "Create Folder" else "Create Album", "Create", onDismiss = done) { name ->
            done()
            vm.createAlbumIn(name, d.parent, d.folder)
        }
        "rename" -> d.album?.let { a ->
            NameDialog(if (a.folder) "Rename Folder" else "Rename album", "Rename", initial = a.name, onDismiss = done) { name ->
                done()
                vm.renameAlbum(a, name)
            }
        }
        "delete" -> d.album?.let { f ->
            val inside = vm.overview?.albums.orEmpty().filter { it.id in vm.albumTree(f.id) - f.id }
            val folders = inside.count { it.folder }
            val albums = inside.size - folders
            fun n(k: Int, word: String) = if (k == 1) "1 $word" else "$k ${word}s"
            AlertDialog(
                onDismissRequest = done,
                containerColor = Ls.dialog,
                title = { Text("Delete Folder", fontFamily = Inter, color = Ls.text) },
                text = {
                    Text(
                        when {
                            inside.isEmpty() -> "Delete the folder “${f.name}”?"
                            folders == 0 -> "Delete “${f.name}” and the ${n(albums, "album")} in it? Their photos stay in your library."
                            else -> "Delete “${f.name}” and the ${n(folders, "folder")} and ${n(albums, "album")} in it? Their photos stay in your library."
                        },
                        fontFamily = Inter,
                        color = Ls.textDim,
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        done()
                        vm.deleteAlbum(f)
                    }) { Text("Delete", fontFamily = Inter, color = Ls.selected) }
                },
                dismissButton = { TextButton(onClick = done) { Text("Cancel", fontFamily = Inter, color = Ls.text) } },
            )
        }
    }
}

/** The album menu's sheet colour (the reference's). */
private val albumSheetColor: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.card else Color(0xFF232323)

/** The album menu's title (the reference's: 56 dp, 16 sp, a faint line under it). */
@Composable
private fun AlbumSheetTitle(text: String) {
    Text(
        text,
        color = if (Lk.isLight) Lk.text else Color(0xFFE8E8E8),
        fontFamily = Inter,
        fontSize = 16.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().height(56.dp).wrapContentHeight(Alignment.CenterVertically).padding(horizontal = 16.dp),
    )
    Box(Modifier.fillMaxWidth().height(1.dp).background(if (Lk.isLight) Lk.line else Color(0x26FFFFFF)))
}

/** An album menu row (the reference's: 48 dp, a 22 dp icon at 16 dp, the label 32 dp after it at 16 sp). */
@Composable
private fun AlbumSheetRow(icon: Glyph, label: String, selected: Boolean = false, trailing: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(48.dp).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = if (selected) Ls.choice else if (Lk.isLight) Lk.text else Color(0xFFC8C8C8)
        GlyphIcon(icon, null, tint = tint, size = 22.dp)
        Text(label, color = tint, fontFamily = Inter, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 32.dp).weight(1f))
        when {
            trailing != null -> trailing()
            selected -> MdIcon(MdIcon.Check, "Selected", tint = Ls.check)
        }
    }
}

@Composable
private fun AlbumMenuSheet(vm: AppViewModel, a: AlbumInfo, onPicked: () -> Unit, onDismiss: () -> Unit) {
    fun then(next: () -> Unit) {
        onDismiss()
        next()
    }
    LcSheet(onDismiss, background = albumSheetColor) {
        AlbumSheetTitle(a.name)
        if (a.folder) {
            AlbumSheetRow(LcIcon.PhotoStack, "Create Album") { then { vm.albumDialog = AlbumDialog("create", parent = a.id) } }
            AlbumSheetRow(LcIcon.Folder, "Create Folder") { then { vm.albumDialog = AlbumDialog("create", parent = a.id, folder = true) } }
        } else if (!a.smart) {
            AlbumSheetRow(LcIcon.AddPhoto, "Add photos") {
                then {
                    vm.startAddingTo(a)
                    onPicked()
                }
            }
        }
        AlbumSheetRow(LcIcon.Import, "Move to") { then { vm.albumDialog = AlbumDialog("move", a) } }
        AlbumSheetRow(LcIcon.Pencil, "Rename") { then { vm.albumDialog = AlbumDialog("rename", a) } }
        // a folder asks first, as the reference's: what's in it goes too
        AlbumSheetRow(LcIcon.Trash, "Delete") { then { if (a.folder) vm.albumDialog = AlbumDialog("delete", a) else vm.deleteAlbum(a) } }
        if (!a.folder && a.count > 0u) {
            AlbumSheetRow(LcIcon.Play, "Slideshow") {
                then {
                    vm.albumSlideshow(a)
                    onPicked()
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** Move to: the top level or a folder (not the album itself or one inside it), where it is now checked. */
@Composable
private fun MoveAlbumSheet(vm: AppViewModel, a: AlbumInfo, onDismiss: () -> Unit) {
    val all = vm.overview?.albums.orEmpty()
    val mine = remember(all, a.id) { vm.albumTree(a.id) }
    val folders = all.filter { it.folder && it.id !in mine }.sortedBy { it.name.lowercase() }
    LcSheet(onDismiss, background = albumSheetColor) {
        AlbumSheetTitle("Move “${a.name}” to")
        (listOf<AlbumInfo?>(null) + folders).forEach { f ->
            AlbumSheetRow(if (f == null) LcIcon.Library else LcIcon.Folder, f?.name ?: "Your albums", selected = f?.id == a.parent) {
                onDismiss()
                if (f?.id != a.parent) vm.moveAlbum(a, f?.id)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * The reference app's sheets: at the bottom, as wide as the screen up to 500 dp, square, on the
 * dim; in and out with its motion ([LcMotion]), and pulled down to close.
 */
@Composable
fun LcSheet(onDismiss: () -> Unit, inset: Dp = 0.dp, background: Color = Ls.bar, content: @Composable ColumnScope.() -> Unit) {
    if (LocalLibraryLook.current) {
        LkSheet(onDismiss, content = content)
        return
    }
    val drag = rememberSheetDrag(onDismiss)
    LcOverlay(onDismiss, Alignment.BottomCenter) {
        Column(
            Modifier
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = inset)
                .widthIn(max = 500.dp)
                .fillMaxWidth()
                .onSizeChanged { drag.height = it.height }
                .offset { IntOffset(0, drag.offset.roundToInt()) }
                .background(background)
                // taps between its rows stay on the sheet
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .windowInsetsPadding(WindowInsets.navigationBars)
                .nestedScroll(drag.connection)
                .verticalScroll(rememberScrollState()),
            content = content,
        )
    }
}

/** A group's heading in capitals (`FILTER BY`), 50 dp tall. */
@Composable
fun SheetHeading(text: String) {
    Text(
        text.uppercase(),
        color = Ls.text,
        fontFamily = Inter,
        fontSize = 15.sp,
        modifier = Modifier.fillMaxWidth().height(50.6.dp).padding(start = 16.1.dp, top = 17.dp),
    )
}

@Composable
fun SheetDivider() = Box(Modifier.fillMaxWidth().height(1.dp).background(Ls.divider))

/**
 * A 48 dp row: an icon, a label, and at its end a check (the current choice, in blue), a chevron
 * (a page of choices) or [trailing].
 */
@Composable
fun SheetRow(
    icon: Glyph?,
    label: String,
    selected: Boolean = false,
    chevron: Boolean = false,
    enabled: Boolean = true,
    detail: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val color = when {
        !enabled -> Ls.textDisabled
        selected -> Ls.choice
        else -> Ls.text
    }
    Row(
        Modifier.fillMaxWidth().height(48.2.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(start = 16.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) GlyphIcon(icon, null, tint = if (enabled) (if (selected) Ls.choice else Ls.text) else Ls.textDisabled, size = 24.dp)
        Spacer(Modifier.width(if (icon != null) 22.3.dp else 46.3.dp))
        Text(label, color = color, fontFamily = Inter, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        detail?.let { Text(it, color = Ls.textDim, fontFamily = Inter, fontSize = 14.sp, modifier = Modifier.padding(start = 8.dp)) }
        when {
            trailing != null -> trailing()
            selected -> MdIcon(MdIcon.Check, "Selected", tint = Ls.check)
            chevron -> MdIcon(MdIcon.ChevronRight, null, tint = Ls.text)
        }
    }
}

/**
 * A radio choice of a sheet's page, its button as the reference's: an 18 dp ring, or (chosen) a
 * light blue disc with a 4 dp dot.
 */
@Composable
fun RadioRow(label: String, selected: Boolean, detail: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(42.8.dp).selectable(selected, role = Role.RadioButton, onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Box(Modifier.size(18.dp).background(Ls.highlight, CircleShape), contentAlignment = Alignment.Center) {
                Box(Modifier.size(4.dp).background(Ls.bar, CircleShape))
            }
        } else {
            Box(Modifier.size(18.dp).border(1.5.dp, Ls.text, CircleShape))
        }
        Spacer(Modifier.width(28.3.dp))
        Text(label, color = Ls.text, fontFamily = Inter, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        detail?.let { Text(it, color = Ls.textDim, fontFamily = Inter, fontSize = 14.sp) }
    }
}

// ---------------------------------------------------------------------------------------- filter

// ------------------------------------------------------------------------------------------- sort

// ---------------------------------------------------------------------------------- more (⋮)

// --------------------------------------------------------------------------------- album picker

/** A heading of the menu (18 sp) with its button 18.6 dp from the right edge, [top] and [bottom] apart from its neighbours as the reference's. */
private data class PickerView(val view: LibraryView, val icon: LcIcon, val size: Dp, val count: UInt?)

@Composable
fun NameDialog(title: String, action: String, initial: String = "", allowBlank: Boolean = false, fieldLabel: String = "Name", onDismiss: () -> Unit, onDone: (String) -> Unit) {
    // a name to change starts with the cursor after it
    var field by remember { mutableStateOf(TextFieldValue(initial, TextRange(initial.length))) }
    val name = field.text
    // the reference's dialogs: 320 dp of its grey, 5 dp corners
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ls.dialog,
        shape = RoundedCornerShape(5.dp),
        modifier = Modifier.width(320.dp),
        title = { Text(title, fontFamily = Inter, color = Ls.text) },
        text = { OutlinedTextField(value = field, onValueChange = { field = it }, singleLine = true, label = { Text(fieldLabel, fontFamily = Inter) }) },
        confirmButton = { TextButton(onClick = { onDone(name) }, enabled = allowBlank || name.isNotBlank()) { Text(action, fontFamily = Inter, color = Ls.selected) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", fontFamily = Inter, color = Ls.text) } },
    )
}

// ----------------------------------------------------------------------------------------- drawer

/** Add the selected photos to an album (or a new one); [move]: move them there from the album on show. */
@Composable
fun AddToAlbumSheet(vm: AppViewModel, onDismiss: () -> Unit, onNewAlbum: () -> Unit, move: Boolean = false, title: String? = null, onPick: ((AlbumInfo) -> Unit)? = null) {
    LcSheet(onDismiss) {
        SheetHeading(title ?: if (move) "Move to" else "Add to album")
        SheetDivider()
        vm.overview?.albums.orEmpty().filter { !it.smart && !it.folder && !(move && it.id == vm.view.albumId) }.forEach { a ->
            SheetRow(LcIcon.Photos, a.name, detail = "${a.count}") {
                onDismiss()
                when {
                    onPick != null -> onPick(a)
                    move -> vm.moveSelectedToAlbum(a)
                    else -> vm.addSelectedToAlbum(a)
                }
            }
        }
        SheetRow(MdIcon.Add, "New album") {
            onDismiss()
            onNewAlbum()
        }
        Spacer(Modifier.height(8.dp))
    }
}

/**
 * Select mode's Delete in an album, as the reference's: the album's name, what will happen, then
 * Remove from album (the photos stay in the library) or Delete (to Deleted). Undo brings either back.
 */
@Composable
fun AlbumRemoveSheet(vm: AppViewModel, onDismiss: () -> Unit) {
    val n = vm.selected.size
    LcSheet(onDismiss) {
        SheetHeading(vm.view.name)
        Text(
            if (n == 1) "Remove the photo from this album, or delete it from the library?" else "Remove the $n photos from this album, or delete them from the library?",
            color = Ls.textDim,
            fontFamily = Inter,
            fontSize = 14.sp,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
        )
        SheetDivider()
        SheetRow(LcIcon.Photos, "Remove from album") {
            onDismiss()
            vm.removeSelectedFromAlbum()
        }
        SheetRow(LcIcon.Trash, "Delete") {
            onDismiss()
            vm.deleteSelected()
        }
        Spacer(Modifier.height(8.dp))
    }
}
