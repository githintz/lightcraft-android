package ai.storyteller.lightcraft.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

/** Preset [preset] and what in it LightCraft has nothing for, in plain words. */
data class PresetGap(val preset: String, val missing: List<String>)

/** What `preset.import` says it couldn't carry over, as something to read. */
object PresetGaps {
    private val names = mapOf(
        "AI mask (people)" to "a mask of something on a person, such as glasses or jewellery",
        "AI mask (landscape)" to "a mask of parts of a landscape, such as water or mountains",
        "AI mask (object)" to "a mask of an object picked by hand",
        "colour range" to "a mask by colour",
        "group of masks" to "a mask made of grouped masks",
        "empty brush" to "an empty brush",
        "LensBlurActive" to "Lens Blur",
        "PointColors" to "Point Color",
        "Look" to "a colour profile",
        "CameraProfile" to "a camera profile",
        "RGBTable" to "a colour table",
    )

    fun of(result: JSONObject): List<PresetGap> {
        val list = result.optJSONArray("imported") ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val p = list.getJSONObject(i)
            val left = p.optJSONArray("unmapped") ?: return@mapNotNull null
            val said = (0 until left.length()).map { plain(left.getString(it)) }.distinct()
            if (said.isEmpty()) null else PresetGap(p.optString("name"), said)
        }
    }

    internal fun plain(what: String): String {
        names[what]?.let { return it }
        what.removePrefix("Mask: ").takeIf { it != what }?.let { m ->
            names[m]?.let { return it }
            if (m.startsWith("Local")) return "${words(m.removePrefix("Local"))} in a mask"
            return if (m.startsWith("AI mask")) "a mask LightCraft doesn't know" else "a mask ($m)"
        }
        if (what.startsWith("Spot: ")) return "a spot removal"
        if (what.startsWith("Temperature")) return "the photo's own white balance"
        if (what.startsWith("Profile ")) return "the colour profile " + what.removePrefix("Profile ").substringBefore(" (")
        return words(what)
    }

    /** `LocalToningHue2012` as "Local Toning Hue". */
    private fun words(name: String) = name.replace(Regex("20\\d\\d$"), "").replace(Regex("(?<=[a-z])(?=[A-Z0-9])"), " ").trim()
}

/** "Some settings were left out", after an import that couldn't take everything. */
@Composable
fun PresetGapsDialog(vm: AppViewModel) {
    val gaps = vm.importGaps
    if (gaps.isEmpty()) return
    AlertDialog(
        onDismissRequest = { vm.importGaps = emptyList() },
        containerColor = Lc.dialog,
        title = { Text("Some settings were left out", fontFamily = Inter, color = Lc.text, fontSize = 18.sp) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Text(
                    "The presets work, but LightCraft can't do everything that was in ${if (gaps.size == 1) "this one" else "these"}:",
                    fontFamily = Inter, color = Lc.text, fontSize = 14.sp,
                )
                gaps.forEach { g ->
                    Spacer(Modifier.height(12.dp))
                    Text(g.preset, fontFamily = Inter, color = Lc.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    val shown = g.missing.take(SHOWN)
                    Text(
                        shown.joinToString("\n") { "• $it" } + if (g.missing.size > SHOWN) "\n• and ${g.missing.size - SHOWN} more" else "",
                        fontFamily = Inter, color = Lc.textDim, fontSize = 13.sp,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.importGaps = emptyList() }) { Text("OK", fontFamily = Inter, color = Lc.selected) } },
    )
}

private const val SHOWN = 6
