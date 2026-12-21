package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.variants.Variants
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Long edge of a variant's picture in the Variants sheet. */
private const val ROW_EDGE = 160

/** Long edge of the pictures compared. */
private const val COMPARE_EDGE = 1600

/**
 * The editor's variant chip, at the top: the variant being edited ("B · Black and white"), and
 * its menu (the Variants sheet). [compact] (the bar is full: a photo's original downloading) shows
 * only the variants icon and the variant's letter.
 */
@Composable
fun VariantChip(vm: AppViewModel, ed: EditorState, modifier: Modifier = Modifier, compact: Boolean = false) {
    val v = vm.variants
    val label = if (v.names.size <= 1) "Variants" else v.label(v.current)
    if (compact) {
        Row(
            modifier
                .height(32.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Lc.pill)
                .clickable(role = Role.Button) { ed.variantsSheet = true }
                .semantics { contentDescription = "Edit variants: $label" }
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphIcon(LcIcon.Versions, null, tint = Color.White, size = 18.dp)
            if (v.names.size > 1) {
                Spacer(Modifier.width(4.dp))
                Text(v.letter(v.current), color = Color.White, fontFamily = Inter, fontSize = 13.sp, maxLines = 1)
            }
        }
        return
    }
    Row(
        modifier
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Lc.pill)
            .clickable(role = Role.Button) { ed.variantsSheet = true }
            .semantics { contentDescription = "Edit variants: $label" }
            .padding(start = 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Color.White, fontFamily = Inter, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 150.dp))
        GlyphIcon(MdIcon.ExpandMore, null, tint = Color.White, size = 18.dp)
    }
}

/**
 * The photo's variants: each with its picture, how it was made, Main on the one shown in place of
 * the photo; a tap edits it, ⋮ renames, makes main or deletes it. New variant (from scratch or a
 * copy of this one), and Compare.
 */
@Composable
fun VariantsSheet(vm: AppViewModel, ed: EditorState, onDismiss: () -> Unit) {
    val v = vm.variants
    var settings by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(v, ed.info.settingsHash) { settings = vm.variantSettings() }
    var menuFor by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var newOpen by remember { mutableStateOf(false) }
    renaming?.let { n ->
        NameDialog("Rename variant", "Rename", initial = n, onDismiss = { renaming = null }) { name ->
            renaming = null
            vm.renameVariant(n, name)
        }
    }
    LcSheet(onDismiss) {
        SheetHeading("Variants")
        Text(
            "Try different edits of this photo. The main one shows in Shutterkeep in place of the original.",
            color = Lc.textDim,
            fontFamily = Inter,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp),
        )
        SheetDivider()
        Column(Modifier.verticalScroll(rememberScrollState()).weight(1f, fill = false)) {
            for (n in v.names) {
                var thumb by remember(n, settings[n]) { mutableStateOf<ImageBitmap?>(null) }
                LaunchedEffect(n, settings[n]) { thumb = settings[n]?.let { vm.settingsPreview(it, ROW_EDGE) } }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(if (n == v.current) Lc.cell else Color.Transparent)
                        .clickable(role = Role.Button) {
                            vm.switchVariant(n)
                            onDismiss()
                        }
                        .padding(start = 20.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(56.dp).background(Color.Black)) {
                        thumb?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                    }
                    Column(Modifier.weight(1f).padding(start = 14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(v.label(n), color = Lc.text, fontFamily = Inter, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            if (n == v.mainName && v.names.size > 1) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "MAIN",
                                    color = Color.White,
                                    fontFamily = Inter,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 10.sp,
                                    modifier = Modifier.background(Lc.primary, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
                        Text(if (n == v.current) "Editing now" else "Tap to edit", color = Lc.textDim, fontFamily = Inter, fontSize = 12.sp)
                    }
                    Box {
                        BarButton(MdIcon.MoreVert, "Options for ${v.label(n)}", size = 44.dp, tint = Lc.icon) { menuFor = n }
                        LcMenu(expanded = menuFor == n, onDismiss = { menuFor = null }) {
                            LcMenuItem(LcIcon.Pencil, "Rename") {
                                menuFor = null
                                renaming = n
                            }
                            LcMenuItem(MdIcon.Star, "Make main", enabled = n != v.mainName || v.main == null) {
                                menuFor = null
                                vm.makeMain(n)
                            }
                            LcMenuItem(LcIcon.Trash, "Delete", enabled = v.names.size > 1) {
                                menuFor = null
                                vm.deleteVariant(n)
                            }
                        }
                    }
                }
            }
        }
        SheetDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box {
                LcButton("New variant", MdIcon.Add) { newOpen = true }
                LcMenu(expanded = newOpen, onDismiss = { newOpen = false }) {
                    LcMenuItem(MdIcon.Add, "From scratch") {
                        newOpen = false
                        vm.newVariant(fromScratch = true)
                        onDismiss()
                    }
                    LcMenuItem(LcIcon.Pencil, "Copy this one") {
                        newOpen = false
                        vm.newVariant(fromScratch = false)
                        onDismiss()
                    }
                }
            }
            if (v.names.size > 1) {
                LcButton("Compare", LcIcon.BeforeAfter) {
                    onDismiss()
                    ed.comparePage = true
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** What can be compared: the original, or one of the variants. */
private const val ORIGINAL = "\u0000original"

/**
 * Two of the photo's looks side by side, split by a line to drag, or flipped with a tap: the
 * variants and the original, chosen left and right. "Keep editing" edits the left one; "Make main"
 * makes it the one shown in Shutterkeep.
 */
@Composable
fun ComparePage(vm: AppViewModel, ed: EditorState, onDismiss: () -> Unit) {
    val v = vm.variants
    var mode by remember { mutableStateOf("side") }
    var left by remember { mutableStateOf(v.current) }
    var right by remember { mutableStateOf(v.names.firstOrNull { it != v.current } ?: ORIGINAL) }
    var settings by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(v) { settings = vm.variantSettings() }
    val pictures = remember { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    for (n in listOf(left, right)) {
        LaunchedEffect(n, settings[n]) {
            if (pictures.value.containsKey(n) && n == ORIGINAL) return@LaunchedEffect
            val bmp = if (n == ORIGINAL) vm.originalPreview(COMPARE_EDGE) else settings[n]?.let { vm.settingsPreview(it, COMPARE_EDGE) }
            if (bmp != null) pictures.value = pictures.value + (n to bmp)
        }
    }
    fun name(n: String) = if (n == ORIGINAL) "Original" else v.label(n)
    var flipped by remember { mutableStateOf(false) }
    var split by remember { mutableFloatStateOf(0.5f) }
    LcOverlay(onDismiss, Alignment.TopCenter) {
        Column(Modifier.fillMaxSize().background(Lc.canvas).windowInsetsPadding(WindowInsets.systemBars)) {
            Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                BarButton(MdIcon.Close, "Close", size = 56.dp, tint = Color.White, onClick = onDismiss)
                Text("Compare", color = Color.White, fontFamily = Inter, fontSize = 20.sp, modifier = Modifier.padding(start = 8.dp).weight(1f))
            }
            Box(Modifier.width(320.dp).align(Alignment.CenterHorizontally)) {
                Tabs(listOf("side" to "Side by side", "split" to "Split", "flip" to "Flip"), mode, textSize = 14f) { mode = it }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val l = pictures.value[left]
                val r = pictures.value[right]
                when (mode) {
                    "side" -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Look(l, name(left), Modifier.weight(1f).fillMaxHeight())
                        Look(r, name(right), Modifier.weight(1f).fillMaxHeight())
                    }
                    "split" -> {
                        var width by remember { mutableFloatStateOf(1f) }
                        Box(
                            Modifier
                                .fillMaxSize()
                                .onSizeChanged { width = it.width.toFloat().coerceAtLeast(1f) }
                                .pointerInput(Unit) { detectDragGestures { change, _ -> split = (change.position.x / width).coerceIn(0.02f, 0.98f) } },
                        ) {
                            Look(r, null, Modifier.fillMaxSize())
                            Look(
                                l,
                                null,
                                Modifier.fillMaxSize().drawWithContent {
                                    clipRect(right = size.width * split) { this@drawWithContent.drawContent() }
                                },
                            )
                            SplitLine(split)
                            Caption(name(left), Modifier.align(Alignment.TopStart))
                            Caption(name(right), Modifier.align(Alignment.TopEnd))
                        }
                    }
                    else -> Box(Modifier.fillMaxSize().clickable(role = Role.Button) { flipped = !flipped }) {
                        val shown = if (flipped) right else left
                        Look(pictures.value[shown], null, Modifier.fillMaxSize())
                        Caption("${name(shown)} · tap to flip", Modifier.align(Alignment.TopStart))
                    }
                }
            }
            val choices = v.names + ORIGINAL
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Picker("Left", choices.filter { it != ORIGINAL }, left, ::name, Modifier.weight(1f)) { left = it }
                Picker("Right", choices, right, ::name, Modifier.weight(1f)) { right = it }
            }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LcButton("Keep editing ${v.letter(left)}", LcIcon.Pencil) {
                    vm.switchVariant(left)
                    onDismiss()
                }
                LcButton("Make ${v.letter(left)} main", MdIcon.Star) { vm.makeMain(left) }
            }
        }
    }
}

@Composable
private fun Look(picture: ImageBitmap?, caption: String?, modifier: Modifier) {
    Box(modifier) {
        picture?.let { Image(it, caption, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
        caption?.let { Caption(it, Modifier.align(Alignment.TopStart)) }
    }
}

@Composable
private fun Caption(text: String, modifier: Modifier) {
    Text(
        text,
        color = Color.White,
        fontFamily = Inter,
        fontSize = 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.padding(8.dp).background(Color(0x99000000), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun SplitLine(split: Float) {
    Box(
        Modifier.fillMaxSize().drawWithContent {
            val x = size.width * split
            drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
        },
    )
}

@Composable
private fun Picker(title: String, choices: List<String>, chosen: String, name: (String) -> String, modifier: Modifier, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(40.dp)
                .clip(RoundedCornerShape(6.dp))
                .border(1.dp, Lc.divider, RoundedCornerShape(6.dp))
                .clickable(role = Role.Button) { open = true }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("$title: ", color = Lc.textDim, fontFamily = Inter, fontSize = 13.sp)
            Text(name(chosen), color = Lc.text, fontFamily = Inter, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            GlyphIcon(MdIcon.ExpandMore, null, tint = Lc.icon, size = 18.dp)
        }
        LcMenu(expanded = open, onDismiss = { open = false }) {
            for (c in choices) {
                LcMenuItem(if (c == chosen) MdIcon.Check else MdIcon.Add, name(c)) {
                    open = false
                    onPick(c)
                }
            }
        }
    }
}

/**
 * Save to Shutterkeep with variants: each one ticked is saved into the album's Edited folder,
 * named after it ("DSC_1234 (Warm).jpg"); saving one again replaces its file (the old one goes to
 * the trash). Size and quality are the last export's.
 */
@Composable
fun SaveVariantsSheet(vm: AppViewModel, ed: EditorState, onDismiss: () -> Unit) {
    val v = vm.variants
    var ticked by remember { mutableStateOf(setOf(v.mainName)) }
    val ext = if (vm.exportChoice.format == "jpeg") "jpg" else vm.exportChoice.format
    LcSheet(onDismiss) {
        SheetHeading("Save to Shutterkeep")
        Text(
            "Into Photos › album › Edited, beside the original. Saving a variant again replaces its earlier file (that one goes to the trash).",
            color = Lc.textDim,
            fontFamily = Inter,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 20.dp).padding(bottom = 8.dp),
        )
        SheetDivider()
        for (n in v.names) {
            val on = n in ticked
            SheetRow(
                if (on) MdIcon.CheckBox else MdIcon.CheckBoxOutline,
                v.label(n),
                detail = com.githin.nikontransfer.cloud.EditLook.exportName(ed.info.fileName, n, ext),
            ) { ticked = if (on) ticked - n else ticked + n }
        }
        SheetDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Size and quality as your last export", color = Lc.textDim, fontFamily = Inter, fontSize = 12.sp, modifier = Modifier.weight(1f).align(Alignment.CenterVertically))
            LcButton(if (ticked.isEmpty()) "Save" else "Save ${ticked.size}", MdIcon.CloudUpload, textColor = if (ticked.isEmpty()) Lc.textDisabled else Lc.panelTextSoft) {
                if (ticked.isEmpty()) return@LcButton
                vm.saveToShutterkeep(v.names.filter { it in ticked })
                onDismiss()
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}
