package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.ai.PartWords
import ai.storyteller.lightcraft.core.MaskInfo
import ai.storyteller.lightcraft.core.PresetInfo
import ai.storyteller.lightcraft.core.partsHas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import org.json.JSONObject

/** The presets' group of masks saved under a name. */
const val MY_MASKS = "My masks"

/** What a saved mask finds, in words: its parts, or that it stays where it was made. */
fun finds(p: PresetInfo): String = PartWords.finds(p.selects).ifEmpty { "Same place on every photo" }

/** What a mask is made of, for saving it under a name. */
internal class MaskMade(m: MaskInfo) {
    private val shapes = m.components.map { runCatching { JSONObject(it.shape) }.getOrDefault(JSONObject()) }
    private val texts = shapes.filter { it.optString("kind") == "prompt" }.map { it.optString("text") }

    /** Something of it is a part of a person. */
    val people = texts.any { t -> runCatching { partsHas(t) }.getOrDefault(false) }

    /** Something of it can't be found again on another photo. */
    val stays = shapes.any { it.optString("kind") !in setOf("colorRange", "luminanceRange", "prompt", "subject", "sky") } ||
        texts.any { it !in setOf("subject", "sky", "background") && !runCatching { partsHas(it) }.getOrDefault(false) }
    val names = m.components.indices.map { partName(m, it) }
}

/** "Save to My masks": a mask and its edits under a name, to be put on other photos. */
@Composable
fun SaveMaskDialog(vm: AppViewModel, m: MaskInfo, onDismiss: () -> Unit) {
    val made = remember(m) { MaskMade(m) }
    val light = remember(m) { runCatching { JSONObject(m.adjust).optDouble("exposure", 0.0) }.getOrDefault(0.0) }
    var name by remember { mutableStateOf(PartWords.suggested(made.names, light, m.name)) }
    var main by remember { mutableStateOf(false) }
    val edits = remember(m) { adjustWords(m) }
    val same = vm.presets.any { it.masksOnly && !it.builtin && it.name == name.trim() }
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.width(320.dp).clip(RoundedCornerShape(14.dp)).background(Ls.dialog).verticalScroll(rememberScrollState()).padding(20.dp)) {
            Text("Save to My masks", color = Color.White, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, modifier = Modifier.semantics { heading() })
            Label("Name", 16)
            Row(Modifier.fillMaxWidth().height(48.dp).background(field, RoundedCornerShape(8.dp)).border(1.dp, line, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(
                    name, { name = it.take(60) }, singleLine = true,
                    textStyle = TextStyle(color = Color.White, fontFamily = Inter, fontSize = 16.sp),
                    cursorBrush = SolidColor(Ls.primaryBlue),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Name" },
                )
            }
            Fact(if (made.stays) "Selects" else "Finds", made.names.joinToString(", "))
            Fact("Edits", edits.ifEmpty { "None yet. It only makes the mask." })
            if (made.people) {
                Label("On photos with several people", 14)
                Row(Modifier.fillMaxWidth().height(44.dp).background(field, RoundedCornerShape(9.dp)).padding(3.dp)) {
                    for ((of, label) in listOf(false to "Everyone", true to "Main person")) Box(
                        Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(7.dp)).background(if (main == of) Color(0xFF3D3D3D) else Color.Transparent).selectable(main == of, role = Role.RadioButton) { main = of },
                        contentAlignment = Alignment.Center,
                    ) { Text(label, color = if (main == of) Color.White else quiet, fontFamily = Inter, fontSize = 14.5.sp) }
                }
            }
            Text(
                when {
                    same -> "This replaces the one you have with this name."
                    made.stays -> "Brush strokes, gradients and tapped objects go to the same place on the next photo."
                    else -> "On the next photo it finds the same part again, wherever it is."
                },
                color = quiet, fontFamily = Inter, fontSize = 13.5.sp, lineHeight = 19.sp, modifier = Modifier.padding(top = 14.dp),
            )
            Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button("Not now", false, Modifier.weight(1f), onClick = onDismiss)
                Button("Save", true, Modifier.weight(1f), enabled = name.isNotBlank()) {
                    onDismiss()
                    vm.saveMask(m, name.trim(), if (made.people) main else null)
                }
            }
        }
    }
}

private val field = Color(0xFF1B1B1B)
private val line = Color(0xFF5A5A5A)
private val quiet = Color(0xFFB4B4B4)

@Composable
private fun Label(text: String, top: Int) = Text(text, color = quiet, fontFamily = Inter, fontSize = 13.5.sp, modifier = Modifier.padding(top = top.dp, bottom = 7.dp))

@Composable
private fun Fact(what: String, value: String) = Row(Modifier.fillMaxWidth().padding(top = 12.dp)) {
    Text(what, color = quiet, fontFamily = Inter, fontSize = 14.sp, modifier = Modifier.width(60.dp))
    Text(value, color = Color.White, fontFamily = Inter, fontSize = 14.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Button(text: String, filled: Boolean, modifier: Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val shape = RoundedCornerShape(9.dp)
    Box(
        modifier.height(46.dp).clip(shape).background(if (!filled) Color.Transparent else if (enabled) Ls.primaryBlue else Color(0xFF2F2F2F))
            .then(if (filled) Modifier else Modifier.border(1.dp, line, shape))
            .combinedClickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = Color.White, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }
}

/** The saved masks at the top of "Create new Mask": a tap puts one on this photo, a hold renames or deletes it. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MyMaskRows(vm: AppViewModel, ed: EditorState) {
    val mine = remember(vm.presets) { vm.presets.filter { it.masksOnly && !it.builtin } }
    if (mine.isEmpty()) return
    Text(MY_MASKS, color = quiet, fontFamily = Inter, fontSize = 13.5.sp, modifier = Modifier.padding(start = 16.dp, bottom = 8.dp).semantics { heading() })
    Column(Modifier.heightIn(max = 236.dp).verticalScroll(rememberScrollState())) {
        mine.forEach { p ->
            Row(
                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 7.8.dp).fillMaxWidth().height(50.dp).clip(RoundedCornerShape(7.dp)).background(Ls.panelButton)
                    .combinedClickable(
                        role = Role.Button, onLongClickLabel = "Rename or delete",
                        onLongClick = {
                            ed.maskPicker = null
                            ed.presetHeld = p
                        },
                    ) {
                        ed.maskPicker = null
                        vm.applyPreset(p)
                    }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(p.name, color = Ls.panelText, fontFamily = Inter, fontSize = 15.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(finds(p), color = quiet, fontFamily = Inter, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
    Spacer(Modifier.height(1.dp))
    Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp).height(2.dp).background(Ls.panelButtonBorder))
    Spacer(Modifier.height(14.dp))
}

/** A preset or a copied edit with masks going onto several photos ([title]): each photo's own subject, sky or people ([selects]) are found first. */
class BatchRun(val title: String, val selects: List<String>, val of: Int) {
    var done by mutableIntStateOf(0)

    /** Stop was tapped: what is done so far is kept. */
    @Volatile
    var stopped = false

    /** Set at the end: what came of it. */
    var end by mutableStateOf<BatchEnd?>(null)
}

/**
 * [changed] photos have it; [without]: nothing of it was on them; [failed]: they couldn't be looked at; [rest]: not reached.
 * [partly]: those two have all of it but the masks that weren't found.
 */
class BatchEnd(val changed: Int, val without: Int, val failed: Int, val rest: Int, val undo: (() -> Unit)?, val partly: Boolean = false)

internal fun BatchEnd.title(): String = when (changed) {
    0 -> "Nothing was changed"
    1 -> "1 photo changed"
    else -> "%,d photos changed".format(changed)
}

internal fun BatchEnd.words(kinds: List<String>): String = listOfNotNull(
    if (without > 0 && partly) PartWords.leftOutOn(without, kinds) else null,
    if (failed > 0 && partly) "%,d couldn't be looked at: the mask was left out.".format(failed) else null,
    if (without > 0 && !partly) "%,d without %s %s left as %s.".format(without, PartWords.without(kinds), if (without == 1) "was" else "were", if (without == 1) "it was" else "they were") else null,
    if (failed > 0 && !partly) "%,d couldn't be looked at.".format(failed) else null,
    if (rest > 0) "Stopped before the other %,d.".format(rest) else null,
).joinToString(" ")

/** The run over the grid: how far it is, then what came of it. */
@Composable
fun BatchCard(vm: AppViewModel, run: BatchRun, modifier: Modifier) {
    Column(modifier.widthIn(max = 520.dp).fillMaxWidth().padding(12.dp).clip(RoundedCornerShape(16.dp)).background(Lk.raised).padding(16.dp)) {
        val end = run.end
        LkText(end?.title() ?: run.title, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite }, size = 17, weight = FontWeight.SemiBold, lines = 1)
        if (end == null) {
            val share = run.done.toFloat() / run.of.coerceAtLeast(1)
            Box(Modifier.padding(top = 12.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Lk.line).semantics { progressBarRangeInfo = ProgressBarRangeInfo(share, 0f..1f) }) {
                Box(Modifier.fillMaxWidth(share.coerceIn(0f, 1f)).height(6.dp).background(Lk.main))
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                LkText("${PartWords.finding(run.selects)}: %,d of %,d".format(minOf(run.done + 1, run.of), run.of), Modifier.weight(1f), size = 14, color = Lk.dim)
                LkButton("Stop", filled = false, height = 40.dp) { run.stopped = true }
            }
        } else {
            end.words(run.selects).takeIf { it.isNotEmpty() }?.let { LkText(it, Modifier.padding(top = 4.dp), size = 14, color = Lk.dim) }
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                end.undo?.let { LkButton("Undo all", Modifier.weight(1f), filled = false, height = 44.dp) { vm.closeBatch(); it() } }
                LkButton("Done", Modifier.weight(1f), height = 44.dp) { vm.closeBatch() }
            }
        }
    }
}
