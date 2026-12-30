package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.ai.AiFeature
import ai.storyteller.lightcraft.ai.AiModels
import ai.storyteller.lightcraft.core.DevelopControl
import ai.storyteller.lightcraft.core.SliderTrack
import ai.storyteller.lightcraft.engine.Engine
import ai.storyteller.lightcraft.shutterkeep.BatchSaveWorker
import ai.storyteller.lightcraft.shutterkeep.Shutterkeep
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

private fun photos(n: Int) = if (n == 1) "1 photo" else "%,d photos".format(n)

/** "From 16 RAW photos. 2 are other files and stay as they are." */
internal fun noiseFrom(raws: Int, others: Int): String = when {
    raws == 0 -> "Only for RAW photos: none of the chosen ones is."
    else -> "From ${if (raws == 1) "1 RAW photo" else "%,d RAW photos".format(raws)}." + when (others) {
        0 -> ""
        1 -> " The other one isn't a RAW and stays as it is."
        else -> " The other %,d aren't RAWs and stay as they are.".format(others)
    }
}

/** Remove the noise of all chosen photos: how much, and whether their files are made too. */
@Composable
fun NoiseSheet(vm: AppViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val linked = remember { Shutterkeep.linked(context) }
    var amount by remember { mutableDoubleStateOf(NOISE_START) }
    var save by remember { mutableStateOf(false) }
    var charger by remember { mutableStateOf(true) }
    val chosen = remember { vm.selected.toList() }
    var raws by remember { mutableIntStateOf(-1) }
    LaunchedEffect(Unit) { raws = vm.engine?.command { countRaws(chosen) }?.toInt() ?: 0 }
    LkSheet(onDismiss) {
        LkText("Remove noise", Modifier.padding(horizontal = 16.dp).semantics { heading() }, size = 18, weight = FontWeight.SemiBold)
        LkText(if (raws < 0) "" else noiseFrom(raws, chosen.size - raws), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), size = 14, color = Lk.dim)
        DevelopSlider(
            DevelopControl("enhance.denoise", "Amount", "", "", 0.0, 100.0, NOISE_START, 1.0, 0u, amount, SliderTrack.Plain),
            onChange = { amount = it },
            onFinished = {},
            onReset = { amount = NOISE_START },
        )
        LkSwitchRow(LkIcon.Save, if (linked) "Save finished files to Shutterkeep" else "Save finished files on this phone", "One after another, in the background", save, first = true) { save = it }
        if (save) LkSwitchRow(LkIcon.Bolt, "Wait for the charger", "It warms the phone", charger) { charger = it }
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LkButton("Cancel", Modifier.weight(1f), filled = false, onClick = onDismiss)
            LkButton("Remove noise", Modifier.weight(1.6f), enabled = raws > 0) {
                onDismiss()
                vm.noise.onSelected(amount, save, charger)
            }
        }
    }
}

/** What the card over the grid says about [run], with [left] of its files still to be made: its title and its line. */
internal fun noiseCard(run: NoiseRun, left: Int): Pair<String, String> = when {
    run.changed == 0 -> "Nothing was changed" to "None of the chosen photos is a RAW."
    !run.saving -> "${photos(run.changed)} changed" to if (run.changed == 1) "It is cleaned when you open or save it." else "Each one is cleaned when you open or save it."
    left == 0 -> (if (run.changed == 1) "1 file saved" else "%,d files saved".format(run.changed)) to
        if (run.linked) (if (run.changed == 1) "It is in the Edited folder of its album." else "They are in the Edited folder of their album.") else "In Pictures/LightCraft."
    run.charger -> "Starts on the charger" to "The setting is on ${if (run.changed == 1) "the photo" else "all ${photos(run.changed)}"} already. The files are made once the phone is charging."
    else -> "Saving %,d of %,d".format(run.changed - left + 1, run.changed) to "You can leave. A notification shows how far it is."
}

/** Over the grid after removing the noise of several photos: what became of it. */
@Composable
fun NoiseCard(vm: AppViewModel, run: NoiseRun, modifier: Modifier) {
    val context = LocalContext.current
    // (the photos still in the list are this run's: any others saved meanwhile don't count)
    val waiting by remember { BatchSaveWorker.left() }.collectAsState(run.changed)
    val left = remember(waiting, run) { if (run.saving) BatchSaveWorker.waiting(context, run.ids) else 0 }
    Column(modifier.widthIn(max = 520.dp).fillMaxWidth().padding(12.dp).clip(RoundedCornerShape(16.dp)).background(Lk.raised).padding(16.dp)) {
        val (title, line) = noiseCard(run, left)
        LkText(title, Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite }, size = 17, weight = FontWeight.SemiBold, lines = 1)
        LkText(line, Modifier.padding(top = 4.dp), size = 14, color = Lk.dim)
        if (run.saving && !run.charger && left > 0) {
            val share = (run.changed - left).toFloat() / run.changed.coerceAtLeast(1)
            Box(Modifier.padding(top = 12.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Lk.line).semantics { progressBarRangeInfo = ProgressBarRangeInfo(share, 0f..1f) }) {
                Box(Modifier.fillMaxWidth(share.coerceIn(0f, 1f)).height(6.dp).background(Lk.main))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (run.changed > 0) LkButton("Undo all", Modifier.weight(1f), filled = false, height = 44.dp) { vm.noise.undoRun() }
            LkButton("OK", Modifier.weight(1f), height = 44.dp) { vm.noise.closeRun() }
        }
    }
}

/** "1.2 of 2 GB used". */
internal fun noiseKept(bytes: Long, most: Int): String = when {
    bytes <= 0 -> "Nothing kept"
    bytes < 100_000_000 -> "%d MB of %d GB used".format(Locale.ROOT, (bytes / 1_000_000).coerceAtLeast(1), most)
    else -> "%.1f of %d GB used".format(Locale.ROOT, bytes / 1e9, most)
}

/** Settings › Noise removal: what it keeps on the phone. */
@Composable
fun NoiseSettingsPage(vm: AppViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    var most by remember { mutableIntStateOf(Engine.noiseLimit(context)) }
    var bytes by remember { mutableLongStateOf(-1L) }
    var model by remember { mutableStateOf(AiModels.ready(context, AiFeature.NOISE)) }
    var look by remember { mutableIntStateOf(0) }
    LaunchedEffect(look, vm.engine, vm.aiPrompt) {
        model = AiModels.ready(context, AiFeature.NOISE)
        bytes = vm.engine?.let { vm.noise.kept(it) } ?: 0L
    }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().background(Lk.back).clickable(enabled = false) {}) {
        LkHeader("Noise removal", onBack = onBack)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                NoiseCardPart("Cleaned photos", "Kept on this phone so that a photo opens clean at once. The oldest go first, and any of them can be made again.") {
                    val share = (bytes.coerceAtLeast(0) / (most * 1e9)).toFloat().coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Lk.line)) { Box(Modifier.fillMaxWidth(share).height(8.dp).background(Lk.main)) }
                    LkText(if (bytes < 0) "" else noiseKept(bytes, most), Modifier.padding(top = 8.dp, bottom = 14.dp).semantics { liveRegion = LiveRegionMode.Polite }, size = 14)
                    LkLabel("Keep at most", Modifier.padding(bottom = 8.dp))
                    LkSegments(listOf(1, 2, 5, 10).map { it to "$it GB" }, most, Modifier.fillMaxWidth()) {
                        most = it
                        vm.noise.keepAtMost(it) { look++ }
                    }
                    LkButton("Clear them now", Modifier.padding(top = 14.dp), filled = false, height = 44.dp, enabled = bytes > 0) { vm.noise.clearKept { look++ } }
                }
                NoiseCardPart("The model", if (model) "31 MB on this phone. Works without internet." else "Not on this phone. It is downloaded when you next remove noise.") {
                    if (model) LkButton("Delete it", filled = false, height = 44.dp) { vm.noise.deleteModel { look++ } }
                    else LkButton("Download 31 MB", filled = false, height = 44.dp) { vm.askForModel(AiFeature.NOISE) { look++ } }
                }
                NoiseCardPart("On your other devices", "Only the switch and the amount are synced. Each device cleans the photo by itself.") {}
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun NoiseCardPart(title: String, text: String, content: @Composable () -> Unit) = LkCard {
    Column(Modifier.padding(16.dp)) {
        LkText(title, Modifier.semantics { heading() }, size = 16, weight = FontWeight.SemiBold)
        LkText(text, Modifier.padding(top = 4.dp, bottom = 12.dp), size = 14, color = Lk.dim)
        content()
    }
}
