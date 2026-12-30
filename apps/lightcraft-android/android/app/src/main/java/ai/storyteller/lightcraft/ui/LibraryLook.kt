package ai.storyteller.lightcraft.ui

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** An accent's colours on one background: itself, what is written on it, a quiet fill and what is written on that. */
class LkInks(val main: Color, val onMain: Color, val fill: Color, val onFill: Color)

/** The library's accent, as Shutterkeep's choices, on a dark and on a light background. */
enum class LkAccent(val label: String, val dark: LkInks, val light: LkInks) {
    BLUE("Blue", LkInks(Color(0xFF8AB4F8), Color(0xFF0B2D5E), Color(0xFF223250), Color(0xFFD6E3FF)), LkInks(Color(0xFF1F5FD1), Color.White, Color(0xFFDCE6FA), Color(0xFF0B2D5E))),
    AMBER("Amber", LkInks(Color(0xFFF2B84B), Color(0xFF2A1D00), Color(0xFF3F3522), Color(0xFFFFE2A8)), LkInks(Color(0xFF8A5A00), Color.White, Color(0xFFFBE6BF), Color(0xFF2C1C00))),
    TEAL("Teal", LkInks(Color(0xFF5FD3C6), Color(0xFF00382F), Color(0xFF1B3B37), Color(0xFFC2F2EC)), LkInks(Color(0xFF00796B), Color.White, Color(0xFFCDEDE8), Color(0xFF00201C))),
    CORAL("Coral", LkInks(Color(0xFFFF9E80), Color(0xFF4A1500), Color(0xFF432A23), Color(0xFFFFD9CC)), LkInks(Color(0xFFB83E14), Color.White, Color(0xFFFBE1D6), Color(0xFF3A0E00))),
}

/** Dark, light, or as the phone is set, as in Shutterkeep. */
enum class LkMode(val label: String) { SYSTEM("As the phone"), LIGHT("Light"), DARK("Dark") }

/** The library's greys. */
class LkGreys(val light: Boolean, val back: Color, val bar: Color, val card: Color, val raised: Color, val text: Color, val dim: Color, val line: Color, val outline: Color, val problem: Color, val good: Color)

private val darkGreys = LkGreys(
    false, back = Color(0xFF111318), bar = Color(0xFF191C22), card = Color(0xFF1F232B), raised = Color(0xFF2C3038),
    text = Color(0xFFE6E8EC), dim = Color(0xFFA9B0BB), line = Color(0xFF343943), outline = Color(0xFF6B7280), problem = Color(0xFFFFB4A8), good = Color(0xFF7FD08A),
)
private val lightGreys = LkGreys(
    true, back = Color(0xFFF7F7F5), bar = Color(0xFFECECEA), card = Color(0xFFFFFFFF), raised = Color(0xFFE6E6E3),
    text = Color(0xFF15171C), dim = Color(0xFF50565F), line = Color(0xFFD6D8DB), outline = Color(0xFF7A808A), problem = Color(0xFFB3261E), good = Color(0xFF1E7D3A),
)

/** The greys around: dark unless [LibraryColours] says otherwise, so the editor's pages always are. */
val LocalGreys = staticCompositionLocalOf { darkGreys }

/** [content] in the look chosen for the library; [dark]: dark whatever that is (where a photo is judged). */
@Composable
fun LibraryColours(dark: Boolean = false, content: @Composable () -> Unit) {
    val light = !dark && Lk.lightNow()
    CompositionLocalProvider(LocalGreys provides if (light) lightGreys else darkGreys) { LightcraftTheme(light, content) }
}

/** The library's look: Shutterkeep's neutral greys, so the photos and one accent are the only colours. */
object Lk {
    var accent by mutableStateOf(LkAccent.BLUE)
        private set
    var mode by mutableStateOf(LkMode.SYSTEM)
        private set

    /** The look chosen before (read once, when LightCraft starts). */
    fun load(context: Context) {
        val p = context.getSharedPreferences("library", Context.MODE_PRIVATE)
        accent = LkAccent.entries.firstOrNull { it.name == p.getString("accent", null) } ?: LkAccent.BLUE
        mode = LkMode.entries.firstOrNull { it.name == p.getString("look", null) } ?: LkMode.SYSTEM
    }

    fun choose(context: Context, a: LkAccent) {
        accent = a
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().putString("accent", a.name).apply()
    }

    fun choose(context: Context, m: LkMode) {
        mode = m
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().putString("look", m.name).apply()
    }

    /** The library is light, with the phone [dark] or not. */
    fun light(dark: Boolean): Boolean = mode == LkMode.LIGHT || mode == LkMode.SYSTEM && !dark

    @Composable
    @ReadOnlyComposable
    fun lightNow(): Boolean = light(isSystemInDarkTheme())

    private val greys: LkGreys @Composable @ReadOnlyComposable get() = LocalGreys.current
    val isLight: Boolean @Composable @ReadOnlyComposable get() = greys.light

    @Composable
    @ReadOnlyComposable
    fun inks(a: LkAccent = accent): LkInks = if (greys.light) a.light else a.dark

    val main: Color @Composable @ReadOnlyComposable get() = inks().main
    val onMain: Color @Composable @ReadOnlyComposable get() = inks().onMain
    val fill: Color @Composable @ReadOnlyComposable get() = inks().fill
    val onFill: Color @Composable @ReadOnlyComposable get() = inks().onFill

    val back: Color @Composable @ReadOnlyComposable get() = greys.back
    val bar: Color @Composable @ReadOnlyComposable get() = greys.bar
    val card: Color @Composable @ReadOnlyComposable get() = greys.card
    val raised: Color @Composable @ReadOnlyComposable get() = greys.raised
    val text: Color @Composable @ReadOnlyComposable get() = greys.text
    val dim: Color @Composable @ReadOnlyComposable get() = greys.dim
    val line: Color @Composable @ReadOnlyComposable get() = greys.line
    val outline: Color @Composable @ReadOnlyComposable get() = greys.outline
    val problem: Color @Composable @ReadOnlyComposable get() = greys.problem
    val good: Color @Composable @ReadOnlyComposable get() = greys.good

    /** Behind words and marks on a photo, and those words: the same in both looks. */
    val shade = Color(0xC70C0E12)
    val onShade = Color(0xFFE6E8EC)
    val problemOnShade = Color(0xFFFFB4A8)
    val edited = Color(0xFFF0A330)
    val onEdited = Color(0xFF2A1700)
    val stars = Color(0xFFFFD56A)
}

/** The colours of the sheets the library shares with the editor: the editor's own, and the library's where that is light. */
object Ls {
    val text: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.text else Lc.text
    val textLabel: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.text else Lc.textLabel
    val textDim: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.dim else Lc.textDim
    val textDisabled: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.outline else Lc.textDisabled
    val icon: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.dim else Lc.icon
    val choice: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.main else Lc.choice
    val check: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.main else Lc.check
    val highlight: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.main else Lc.highlight
    val selected: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.main else Lc.selected
    val primary: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.main else Lc.primary
    val divider: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.line else Lc.divider
    val bar: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.card else Lc.bar
    val bottomBar: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.bar else Lc.bottomBar
    val dialog: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.card else Lc.dialog
    val cell: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.raised else Lc.cell
    val button: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.raised else Lc.button
    val buttonBorder: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.outline else Lc.buttonBorder
    val panelText: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.text else Lc.panelText
    val panelTextSoft: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.text else Lc.panelTextSoft
    val panelTextDim: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.dim else Lc.panelTextDim
    val panelButton: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.raised else Lc.panelButton
    val panelButtonBorder: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.outline else Lc.panelButtonBorder
    val primaryBlue: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.main else Lc.primaryBlue
    val switchTrack: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.line else Lc.switchTrack
    val chevron: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.dim else Lc.chevron
    val toolActive: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.raised else Lc.toolActive
    val track: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.line else Lc.track
    val menu: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.card else Lc.menu
    val menuText: Color @Composable @ReadOnlyComposable get() = if (Lk.isLight) Lk.text else Lc.menuText
}

/** The library's icons: thin lines on a 24 dp square, drawn for LightCraft (the same as in its mockups). */
enum class LkIcon(private val path: String) : Glyph {
    Back("M15 5l-7 7 7 7"),
    Close("M6 6l12 12M18 6L6 18"),
    Next("M9 5l7 7-7 7"),
    Up("M6 15l6-6 6 6"),
    Down("M6 9l6 6 6-6"),
    Plus("M12 5v14M5 12h14"),
    Check("M5 12.5l4.5 4.5L19 7.5"),
    Search("M4.5 11a6.5 6.5 0 1 0 13 0a6.5 6.5 0 1 0 -13 0z M16 16l4.5 4.5"),
    Choose("M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0 -17 0z M8.5 12.3l2.5 2.5 4.6-5"),
    Sliders("M4 8h9M17 8h3M4 16h3M11 16h9 M13 8a2 2 0 1 0 4 0a2 2 0 1 0 -4 0z M7 16a2 2 0 1 0 4 0a2 2 0 1 0 -4 0z"),
    Photos("M6 5h12a2.5 2.5 0 0 1 2.5 2.5v9a2.5 2.5 0 0 1 -2.5 2.5h-12a2.5 2.5 0 0 1 -2.5 -2.5v-9a2.5 2.5 0 0 1 2.5 -2.5z M4 16.5l4.5-4.5 3.5 3.5 2.5-2.5 5.5 5 M14.3 9.3a1.2 1.2 0 1 0 2.4 0a1.2 1.2 0 1 0 -2.4 0z"),
    Albums("M6 8h12a2.5 2.5 0 0 1 2.5 2.5v7a2.5 2.5 0 0 1 -2.5 2.5h-12a2.5 2.5 0 0 1 -2.5 -2.5v-7a2.5 2.5 0 0 1 2.5 -2.5z M6 5h12"),
    Moon("M20 14.6A8.5 8.5 0 1 1 9.4 4a7 7 0 0 0 10.6 10.6z"),
    Edits("M4 20l1-4L16 5l3 3L8 19z M13.5 7.5l3 3"),
    Gear("M9 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0z M12 3.5v2.4M12 18.1v2.4M3.5 12h2.4M18.1 12h2.4M6 6l1.7 1.7M16.3 16.3L18 18M6 18l1.7-1.7M16.3 7.7L18 6"),
    Flag("M6 20.5V4h11.5l-2.6 4 2.6 4H6"),
    Star("M12 4l2.4 5 5.6.7-4.1 3.8 1.1 5.5L12 16.3 7 19l1.1-5.5L4 9.7 9.6 9z"),
    Cloud("M7 18.5a4 4 0 0 1-.4-8 5.5 5.5 0 0 1 10.6 1A3.6 3.6 0 0 1 17 18.5z"),
    Phone("M9.2 3h5.6a2.2 2.2 0 0 1 2.2 2.2v13.6a2.2 2.2 0 0 1 -2.2 2.2h-5.6a2.2 2.2 0 0 1 -2.2 -2.2v-13.6a2.2 2.2 0 0 1 2.2 -2.2z M11 18h2"),
    Folder("M3.5 18V6.5h6l2 2.5h9V18a1 1 0 0 1-1 1h-15a1 1 0 0 1-1-1z"),
    Trash("M5 7h14M9.5 7V4.5h5V7M7 7l1 12.5h8L17 7"),
    Undo("M8 5L4 9l4 4 M4 9h10a5.5 5.5 0 0 1 0 11h-3"),
    Share("M15.5 5a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0z M3.5 12a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0z M15.5 19a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0z M8.2 10.8l7.6-4.4M8.2 13.2l7.6 4.4"),
    Preset("M4 10a5.5 5.5 0 1 0 11 0a5.5 5.5 0 1 0 -11 0z M13.5 6.6a5.5 5.5 0 1 1-3.6 8.8"),
    Paste("M8 5h8a2 2 0 0 1 2 2v11.5a2 2 0 0 1 -2 2h-8a2 2 0 0 1 -2 -2v-11.5a2 2 0 0 1 2 -2z M9.5 5V3.5h5V5M9.5 11h5M9.5 15h5"),
    Save("M12 4v10M8 10.5l4 4 4-4M5 19.5h14"),
    Clock("M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0 -17 0z M12 7.5V12l3 2"),
    Calendar("M6 5.5h12a2 2 0 0 1 2 2v10.5a2 2 0 0 1 -2 2h-12a2 2 0 0 1 -2 -2v-10.5a2 2 0 0 1 2 -2z M4 10h16M8.5 3.5v4M15.5 3.5v4"),
    Bolt("M13 3L5.5 13.5h6L11 21l7.5-10.5h-6z"),
    Palette("M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0 -17 0z M8 9.5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0z M13.5 9a1 1 0 1 0 2 0a1 1 0 1 0 -2 0z M15 13.5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0z"),
    Info("M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0 -17 0z M12 11v5M12 8v.01"),
    Help("M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0 -17 0z M9.7 9.6a2.4 2.4 0 1 1 3.4 2.3c-.8.4-1.1.9-1.1 1.7M12 16.5v.01"),
    Play("M8 5.5v13l10-6.5z"),
    Link("M10 14a4 4 0 0 0 6 .4l3-3a4 4 0 0 0-5.7-5.7l-1 1 M14 10a4 4 0 0 0-6-.4l-3 3a4 4 0 0 0 5.7 5.7l1-1"),
    Send("M21 4L3 11l7 3 3 7z M10 14L21 4"),
    Refresh("M20 12a8 8 0 1 1-2.4-5.7 M20 3v4.5h-4.5"),
    Grid("M5 4h5a1 1 0 0 1 1 1v5a1 1 0 0 1 -1 1h-5a1 1 0 0 1 -1 -1v-5a1 1 0 0 1 1 -1z M14 4h5a1 1 0 0 1 1 1v5a1 1 0 0 1 -1 1h-5a1 1 0 0 1 -1 -1v-5a1 1 0 0 1 1 -1z M5 13h5a1 1 0 0 1 1 1v5a1 1 0 0 1 -1 1h-5a1 1 0 0 1 -1 -1v-5a1 1 0 0 1 1 -1z M14 13h5a1 1 0 0 1 1 1v5a1 1 0 0 1 -1 1h-5a1 1 0 0 1 -1 -1v-5a1 1 0 0 1 1 -1z"),
    Chip("M8 6h8a2 2 0 0 1 2 2v8a2 2 0 0 1 -2 2h-8a2 2 0 0 1 -2 -2v-8a2 2 0 0 1 2 -2z M9 3v3M15 3v3M9 18v3M15 18v3M3 9h3M3 15h3M18 9h3M18 15h3"),
    Camera("M6 7h12a2.5 2.5 0 0 1 2.5 2.5v7.5a2.5 2.5 0 0 1 -2.5 2.5h-12a2.5 2.5 0 0 1 -2.5 -2.5v-7.5a2.5 2.5 0 0 1 2.5 -2.5z M9 7l1.3-2.5h3.4L15 7 M8.7 13a3.3 3.3 0 1 0 6.6 0a3.3 3.3 0 1 0 -6.6 0z"),
    More("M11 5.2a1 1 0 1 0 2 0a1 1 0 1 0 -2 0z M11 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0z M11 18.8a1 1 0 1 0 2 0a1 1 0 1 0 -2 0z"),
    UpDown("M8 9l4-4 4 4M8 15l4 4 4-4"),
    Stack("M12 4l8.5 4.2L12 12.4 3.5 8.2z M3.5 12l8.5 4.2 8.5-4.2 M3.5 15.8L12 20l8.5-4.2");

    /** Its lines, built once. */
    val vector: ImageVector by lazy { build(null) }

    /** The same shape filled in (a pick's flag, a star that is set). */
    val solid: ImageVector by lazy { build(SolidColor(Color.Black)) }

    private fun build(fill: SolidColor?) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).addPath(
        addPathNodes(path),
        fill = fill ?: if (this == More) SolidColor(Color.Black) else null,
        stroke = SolidColor(Color.Black),
        strokeLineWidth = 1.9f,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
    ).build()
}

@Composable
fun LkIcon(icon: LkIcon, description: String?, modifier: Modifier = Modifier, tint: Color = Lk.text, size: Dp = 22.dp, solid: Boolean = false) {
    Icon(if (solid) icon.solid else icon.vector, description, modifier.size(size), tint = tint)
}

/** Set around the library: sheets and pages take its look ([LcSheet]). */
val LocalLibraryLook = compositionLocalOf { false }

/** On a wide window sheets stay open at the side, not over the photos from the bottom. */
val LocalSideSheets = compositionLocalOf { false }

@Composable
fun LkText(text: String, modifier: Modifier = Modifier, size: Int = 15, color: Color = Lk.text, weight: FontWeight = FontWeight.Normal, lines: Int = Int.MAX_VALUE, align: TextAlign? = null) =
    Text(text, modifier, color = color, fontFamily = Inter, fontSize = size.sp, lineHeight = (size * 1.33f).sp, fontWeight = weight, maxLines = lines, overflow = TextOverflow.Ellipsis, textAlign = align)

/** A small quiet heading over a group. */
@Composable
fun LkLabel(text: String, modifier: Modifier = Modifier) =
    LkText(text, modifier.semantics { heading() }, size = 13, color = Lk.dim, weight = FontWeight.Medium)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LkChip(text: String, on: Boolean, modifier: Modifier = Modifier, icon: LkIcon? = null, end: LkIcon? = null, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(17.dp)
    // (48 dp to tap, 34 dp to see)
    Box(modifier.heightIn(min = 44.dp).clip(shape).semantics { selected = on }.combinedClickable(role = Role.Button, onLongClick = onLongClick, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(
            Modifier.height(34.dp).background(if (on) Lk.fill else Color.Transparent, shape).border(1.dp, if (on) Lk.fill else Lk.line, shape).padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            icon?.let { LkIcon(it, null, tint = if (on) Lk.onFill else Lk.text, size = 18.dp) }
            LkText(text, size = 14, color = if (on) Lk.onFill else Lk.text, weight = FontWeight.Medium, lines = 1)
            end?.let { LkIcon(it, null, tint = if (on) Lk.onFill else Lk.dim, size = 16.dp) }
        }
    }
}

/** One of a few, side by side in one outline. */
@Composable
fun <T> LkSegments(options: List<Pair<T, String>>, chosen: T, modifier: Modifier = Modifier, onPick: (T) -> Unit) {
    val shape = RoundedCornerShape(20.dp)
    Row(modifier.height(40.dp).clip(shape).border(1.dp, Lk.outline, shape)) {
        options.forEachIndexed { i, (value, label) ->
            if (i > 0) Box(Modifier.width(1.dp).fillMaxHeight().background(Lk.outline))
            val on = value == chosen
            Box(
                Modifier.weight(1f).fillMaxHeight().background(if (on) Lk.fill else Color.Transparent).selectable(on, role = Role.Tab) { onPick(value) },
                contentAlignment = Alignment.Center,
            ) { LkText(label, size = 14, color = if (on) Lk.onFill else Lk.text, weight = FontWeight.Medium, lines = 1) }
        }
    }
}

/** A button: filled for what is most likely wanted, an outline for the rest. */
@Composable
fun LkButton(text: String, modifier: Modifier = Modifier, filled: Boolean = true, icon: LkIcon? = null, height: Dp = 46.dp, enabled: Boolean = true, color: Color? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(height / 2)
    val ink = when {
        !enabled -> Lk.outline
        filled -> Lk.onMain
        else -> color ?: Lk.text
    }
    Row(
        modifier.height(height).clip(shape)
            .then(if (filled) Modifier.background(if (enabled) Lk.main else Lk.raised) else Modifier.border(1.dp, if (enabled) Lk.outline else Lk.line, shape))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        icon?.let { LkIcon(it, null, tint = ink, size = 18.dp) }
        LkText(text, size = if (height < 44.dp) 14 else 15, color = ink, weight = FontWeight.SemiBold, lines = 1)
    }
}

/** A card of rows. */
@Composable
fun LkCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Lk.card), content = content)

@Composable
fun LkLine(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().height(1.dp).background(Lk.line))

/** A row of a card: an icon, words with a line under them, and what is at the end (a chevron when it opens something). */
@Composable
fun LkRow(
    icon: Glyph?,
    title: String,
    sub: String? = null,
    value: String? = null,
    first: Boolean = false,
    color: Color = Lk.text,
    chevron: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    if (!first) LkLine()
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).heightIn(min = 54.dp).padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        icon?.let { GlyphIcon(it, null, tint = if (color == Lk.text) Lk.dim else color, size = 21.dp) }
        Column(Modifier.weight(1f)) {
            LkText(title, color = color)
            sub?.let { LkText(it, Modifier.padding(top = 1.dp), size = 13, color = Lk.dim) }
        }
        value?.let { LkText(it, size = 14, color = Lk.dim, lines = 1) }
        trailing?.invoke()
        if (trailing == null && onClick != null && chevron) LkIcon(LkIcon.Next, null, tint = Lk.dim, size = 18.dp)
    }
}

/** A row that is a switch. */
@Composable
fun LkSwitchRow(icon: Glyph?, title: String, sub: String?, on: Boolean, first: Boolean = false, onChange: (Boolean) -> Unit) {
    if (!first) LkLine()
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = onChange).heightIn(min = 54.dp).padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        icon?.let { GlyphIcon(it, null, tint = Lk.dim, size = 21.dp) }
        Column(Modifier.weight(1f)) {
            LkText(title)
            sub?.let { LkText(it, Modifier.padding(top = 1.dp), size = 13, color = Lk.dim) }
        }
        LkSwitch(on)
    }
}

/** A switch; only drawn, its row takes the taps. */
@Composable
fun LkSwitch(on: Boolean) {
    Box(Modifier.size(44.dp, 26.dp).background(if (on) Lk.main else Lk.line, CircleShape)) {
        Box(Modifier.offset(x = if (on) 21.dp else 3.dp, y = 3.dp).size(20.dp).background(if (on) Lk.onMain else Lk.dim, CircleShape))
    }
}

/** A page's top: its title with a line under it, and its buttons ([onBack]: a page over another). */
@Composable
fun LkHeader(title: String, line: String? = null, modifier: Modifier = Modifier, onBack: (() -> Unit)? = null, onLine: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(modifier.fillMaxWidth().height(56.dp).padding(start = if (onBack != null) 2.dp else 0.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        onBack?.let { BarButton(LkIcon.Back, "Back", size = 48.dp, tint = Lk.text, onClick = it) }
        Column(
            Modifier.weight(1f).fillMaxHeight().then(if (onLine != null) Modifier.clickable(role = Role.Button, onClickLabel = "What Shutterkeep is doing", onClick = onLine) else Modifier)
                .padding(start = if (onBack != null) 0.dp else 14.dp, end = 4.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            LkText(title, Modifier.semantics { heading() }, size = if (onBack != null) 18 else 20, weight = FontWeight.SemiBold, lines = 1)
            line?.let { LkText(it, size = 13, color = Lk.dim, lines = 1) }
        }
        actions()
    }
}

/** The bar a sheet is pulled down by. */
@Composable
fun LkGrab(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp), contentAlignment = Alignment.Center) {
    Box(Modifier.size(36.dp, 4.dp).background(Lk.outline, CircleShape))
}

/** Nothing to show here: why, and what to do about it. */
@Composable
fun LkEmpty(title: String, hint: String, modifier: Modifier = Modifier, action: Pair<String, () -> Unit>? = null) {
    Column(modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        LkIcon(LkIcon.Photos, null, tint = Lk.outline, size = 56.dp)
        Spacer(Modifier.height(14.dp))
        LkText(title, size = 17, weight = FontWeight.SemiBold, align = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        LkText(hint, size = 14, color = Lk.dim, align = TextAlign.Center)
        action?.let { (label, go) ->
            Spacer(Modifier.height(18.dp))
            LkButton(label, onClick = go)
        }
    }
}

/** A question before something that can't be taken back. */
@Composable
fun LkQuestion(title: String, text: String, action: String, onDismiss: () -> Unit, onYes: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = Lk.raised,
    title = { LkText(title, size = 18, weight = FontWeight.SemiBold) },
    text = { LkText(text, size = 14, color = Lk.dim) },
    confirmButton = { TextButton(onClick = onYes) { LkText(action, color = Lk.problem, weight = FontWeight.SemiBold) } },
    dismissButton = { TextButton(onClick = onDismiss) { LkText("Cancel") } },
)

/** One of a row of tabs. */
@Composable
fun Modifier.clickableTab(on: Boolean, onClick: () -> Unit): Modifier = selectable(on, role = Role.Tab, onClick = onClick)
