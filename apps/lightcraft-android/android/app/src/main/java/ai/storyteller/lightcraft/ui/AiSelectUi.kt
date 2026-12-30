package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.core.PresetInfo
import ai.storyteller.lightcraft.ai.AiFeature
import ai.storyteller.lightcraft.ai.AiModels
import ai.storyteller.lightcraft.core.RenderedImage
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** Asking to download a model the first time an AI selection is used: -1 asking, else bytes done. */
class AiPrompt(val feature: AiFeature, val op: String?, val preset: PresetInfo? = null, val then: (() -> Unit)? = null, /** Its own words, and what happens on Not now. */ val title: String? = null, val text: String? = null, val refused: (() -> Unit)? = null) {
    var done by mutableLongStateOf(-1L)
    var error by mutableStateOf<String?>(null)
}

/** Select Object: taps on the photo pick the object (Leave out: the next taps take parts away). */
class ObjectTap(val op: String?) {
    /** The mask and part the selection went into (after the first tap). */
    var mask: UInt? = null
    var part: Int = -1
    val include = mutableListOf<Pair<Double, Double>>()
    val exclude = mutableListOf<Pair<Double, Double>>()
    var leaveOut by mutableStateOf(false)
    var working by mutableStateOf(false)
    /** The photo as the model reads it, rendered for the first tap. */
    var image: RenderedImage? = null
}

private fun mb(bytes: Long): String = String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)

/** "Select Subject needs a small model…": Download / Not now, then its progress. */
@Composable
fun AiModelDialog(vm: AppViewModel) {
    val p = vm.aiPrompt ?: return
    val what = if (p.feature == AiFeature.NOISE) "The grain of a RAW photo is taken out and its detail stays." else if (p.preset != null || p.then != null) {
        val find = when (p.feature) {
            AiFeature.SKY -> "the sky"
            AiFeature.PARTS -> "the person in it"
            else -> "the subject"
        }
        "${p.preset?.let { "“${it.name}”" } ?: "This edit"} changes only a part of each photo, and first has to find $find."
    } else when (p.feature) {
        AiFeature.SUBJECT -> "Select Subject finds the main subject of a photo."
        AiFeature.SKY -> "Select Sky finds the sky in a photo."
        AiFeature.OBJECT -> "Select Object finds the thing you tap."
        AiFeature.REMOVE -> "Remove takes a thing out of a photo."
        AiFeature.PEOPLE -> "Remove can find the people in a photo."
        AiFeature.NOISE -> ""
        AiFeature.PARTS -> "LightCraft can find the parts of a person: face, eyes, hair, clothes and more."
    }
    // (some of it may be here already, from something else that uses it)
    val context = LocalContext.current
    val need = remember(p) { AiModels.missing(context, p.feature) }
    val done = (p.done - (p.feature.bytes - need)).coerceIn(0, need.coerceAtLeast(1))
    AlertDialog(
        onDismissRequest = { if (p.done < 0) vm.aiCancel() },
        containerColor = Lc.dialog,
        title = { Text(p.title ?: p.feature.title, fontFamily = Inter, color = Lc.text, fontSize = 18.sp) },
        text = {
            Column {
                Text(
                    p.text ?: "$what It needs a small model (${mb(need)}), downloaded once and kept on this phone. " +
                        "Your photos stay on the phone.",
                    fontFamily = Inter, color = Lc.text, fontSize = 14.sp,
                )
                if (p.done >= 0) {
                    Spacer(Modifier.height(14.dp))
                    LinearProgressIndicator(
                        progress = { done.toFloat() / need.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth(), color = Lc.selected, trackColor = Lc.bar,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("${mb(done)} of ${mb(need)}", fontFamily = Inter, color = Lc.text, fontSize = 12.sp)
                }
                p.error?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(it, fontFamily = Inter, color = Lc.caution, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            if (p.done < 0) TextButton(onClick = vm::aiDownload) { Text(if (p.error != null) "Try again" else "Download", fontFamily = Inter, color = Lc.selected) }
        },
        dismissButton = { TextButton(onClick = vm::aiCancel) { Text(if (p.done < 0) "Not now" else "Cancel", fontFamily = Inter, color = Lc.text) } },
    )
}

/** "Finding the subject…" over the photo while a model runs. */
@Composable
fun AiBusyPill(text: String, modifier: Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(18.dp)).background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(16.dp), color = Lc.selected, strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(text, color = Color.White, fontFamily = Inter, fontSize = 13.sp)
    }
}

/** Taps on the photo for Select Object (its touches come back in the photo's place, as the other overlays'). */
@Composable
fun ObjectTapOverlay(vm: AppViewModel, imageSize: IntSize, modifier: Modifier) {
    val current by rememberUpdatedState(imageSize)
    Box(
        modifier.pointerInput(Unit) {
            detectTapGestures { pos ->
                val image = current
                photoPoint(pos, size, image.width, image.height, 1f, androidx.compose.ui.geometry.Offset.Zero)?.let { vm.objectTap(it.x, it.y) }
            }
        },
    )
}

/** Select Object's bar: what to do, Leave out, Done. */
@Composable
fun ObjectTapBar(vm: AppViewModel, t: ObjectTap, modifier: Modifier) {
    Column(
        modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.75f)).padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (t.working) {
                CircularProgressIndicator(Modifier.size(16.dp), color = Lc.selected, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
            }
            Text(
                when {
                    t.working && t.include.size <= 1 -> "Reading the photo…"
                    t.working -> "Selecting…"
                    t.include.isEmpty() -> "Tap what you want to select"
                    t.leaveOut -> "Tap a part to leave out"
                    else -> "Tap more of it to add, or Leave out"
                },
                color = Color.White, fontFamily = Inter, fontSize = 14.sp, modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            val chip = Modifier.clip(RoundedCornerShape(16.dp))
            Text(
                "Leave out",
                color = if (t.leaveOut) Color.Black else Color.White,
                fontFamily = Inter, fontSize = 14.sp,
                modifier = chip
                    .background(if (t.leaveOut) Lc.selected else Color.White.copy(alpha = 0.15f))
                    .clickable(enabled = t.include.isNotEmpty(), role = Role.Switch) { t.leaveOut = !t.leaveOut }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            )
            Spacer(Modifier.weight(1f))
            Text(
                "Done",
                color = Color.Black, fontFamily = Inter, fontSize = 14.sp,
                modifier = chip.background(Lc.selected).clickable(role = Role.Button) { vm.objectDone() }.padding(horizontal = 18.dp, vertical = 7.dp),
            )
        }
    }
}
