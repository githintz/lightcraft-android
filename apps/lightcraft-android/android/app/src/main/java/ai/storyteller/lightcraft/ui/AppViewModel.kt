package ai.storyteller.lightcraft.ui

import androidx.compose.runtime.mutableStateListOf
import ai.storyteller.lightcraft.shutterkeep.MergeWorker
import ai.storyteller.lightcraft.shutterkeep.BatchSaveWorker
import ai.storyteller.lightcraft.shutterkeep.PhotoStacks
import ai.storyteller.lightcraft.LightcraftApplication
import ai.storyteller.lightcraft.core.AlbumInfo
import ai.storyteller.lightcraft.core.Choice
import ai.storyteller.lightcraft.core.CropFrame
import ai.storyteller.lightcraft.core.DevelopControl
import ai.storyteller.lightcraft.core.DevelopState
import ai.storyteller.lightcraft.core.EditHistory
import ai.storyteller.lightcraft.core.ImageHistogram
import ai.storyteller.lightcraft.core.ImageSize
import ai.storyteller.lightcraft.core.ImportReport
import ai.storyteller.lightcraft.core.LibraryOverview
import ai.storyteller.lightcraft.core.MaskInfo
import ai.storyteller.lightcraft.core.MaskOverlay
import ai.storyteller.lightcraft.core.MobileSession
import ai.storyteller.lightcraft.core.NoiseStage
import ai.storyteller.lightcraft.core.PhotoFlag
import ai.storyteller.lightcraft.core.PhotoInfo
import ai.storyteller.lightcraft.core.ViewAid
import ai.storyteller.lightcraft.core.PresetInfo
import ai.storyteller.lightcraft.core.ProfileEntry
import ai.storyteller.lightcraft.core.SpotInfo
import ai.storyteller.lightcraft.core.ToneCurveInfo
import ai.storyteller.lightcraft.core.ViewGeometry
import ai.storyteller.lightcraft.core.engineVersion
import ai.storyteller.lightcraft.core.glowClearMask
import ai.storyteller.lightcraft.core.whiteBalanceModes
import ai.storyteller.lightcraft.engine.AppLog
import ai.storyteller.lightcraft.engine.DeviceAccess
import ai.storyteller.lightcraft.engine.DeviceMedia
import ai.storyteller.lightcraft.engine.DevicePhoto
import ai.storyteller.lightcraft.engine.Engine
import ai.storyteller.lightcraft.engine.PhotoFiles
import ai.storyteller.lightcraft.engine.toImageBitmap
import ai.storyteller.lightcraft.shutterkeep.CloudLibrary
import ai.storyteller.lightcraft.shutterkeep.RawAgain
import ai.storyteller.lightcraft.shutterkeep.SkAlbums
import ai.storyteller.lightcraft.shutterkeep.SkSession
import ai.storyteller.lightcraft.shutterkeep.SkDay
import ai.storyteller.lightcraft.shutterkeep.SkTrip
import com.githin.nikontransfer.cloud.EditLook
import com.githin.nikontransfer.cloud.TripFolders
import ai.storyteller.lightcraft.variants.VariantStore
import ai.storyteller.lightcraft.variants.Variants
import ai.storyteller.lightcraft.shutterkeep.EditSync
import ai.storyteller.lightcraft.shutterkeep.LibraryWorker
import ai.storyteller.lightcraft.shutterkeep.Shutterkeep
import android.graphics.BitmapFactory
import android.app.Application
import android.net.Uri
import android.os.StatFs
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import ai.storyteller.lightcraft.ai.AiFeature
import ai.storyteller.lightcraft.ai.AiModels
import ai.storyteller.lightcraft.ai.PartWords
import ai.storyteller.lightcraft.ai.AiSelect
import ai.storyteller.lightcraft.ai.SegInput
import org.json.JSONObject
import ai.storyteller.lightcraft.shutterkeep.ImportWorker
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.conflate

/** A snackbar message, with an optional action. */
class UiMessage(val text: String, val actionLabel: String? = null, val action: (() -> Unit)? = null)

/**
 * The editor's main tools along the bottom, the reference app's row. Labelled, a tool is as wide as
 * the reference's (its label and 17.5 dp, at least 53.5 dp), so they land on its bounds.
 */
enum class MainTool(val label: String, val icon: Glyph, val labelledWidth: Float = 53.5f) {
    ACTIONS("Actions", MdIcon.AutoFixHigh),
    PRESETS("Presets", LcIcon.ToolPresets),
    CROP("Crop", MdIcon.CropRotate),
    EDIT("Edit", LcIcon.Sliders),
    MASKING("Masking", LcIcon.ToolMasking, 55.9f),
    REMOVE("Remove", LcIcon.ToolRemove, 55.4f),
}

/**
 * Actions' row, where Edit's sections go: one-tap edits. The reference's others (enhance, subject,
 * background) need AI models the phone doesn't have; rating is More › Info and rating, as there.
 */
enum class QuickAction(val label: String, val icon: Glyph, val width: Float = 53.5f) {
    AUTO("Auto", LcIcon.SectionAuto),
    FIX_ANGLE("Fix angle", LcIcon.AngleGrid, 57.4f),
}

/** Edit's sections, the row above the tools when Edit is open. */
enum class EditSection(val label: String, val icon: Glyph, val sections: List<String>) {
    AUTO("Auto", LcIcon.SectionAuto, emptyList()),
    LIGHT("Light", MdIcon.LightMode, listOf("light", "curve")),
    COLOR("Color", MdIcon.Thermostat, listOf("color", "mixer", "bwMix", "grading")),
    EFFECTS("Effects", LcIcon.SectionEffects, listOf("effects", "vignette", "grain")),
    DETAIL("Detail", LcIcon.SectionDetail, listOf("detail")),
    OPTICS("Optics", LcIcon.SectionOptics, listOf("optics")),
    PROFILES("Profiles", MdIcon.AutoAwesomeMotion, listOf("profile")),
}

/** A photo opened from the phone's gallery: which, and whether this visit added its copy to the library. */
class DeviceOrigin(val photo: DevicePhoto, val added: Boolean)

/** The editor, for the photo being edited ([device]: opened from the Device tab). */
@Stable
/** Apply from previous's Basics: the basic adjustments (white balance, tone and presence), as settings groups. */
private val BASIC_GROUPS = listOf("treatment", "profile", "whiteBalance", "light", "color", "effects")

/** So many selections are found before they are used: the engine keeps 48 (`ai_selections.rs`, KEEP). */
private const val SELECTIONS_AT_ONCE = 40

/** The long edge of a choice's preview in the Reset and Apply from previous menus (px). */
private const val CHOICE_EDGE = 180

/**
 * How the photo was before the first preset tried on it: the history's mark [from], its [info] and its edits [settings]
 * (a whole develop-settings JSON; null: not known), and the preset outlined then. [top]: the mark after the one tried now.
 */
class PresetTry(val from: ULong, val info: PhotoInfo, val settings: String?, val before: PresetInfo?, val beforeAmount: Float) {
    @Volatile var top: ULong = from
}

class EditorState(val photoId: ULong, info: PhotoInfo, val device: DeviceOrigin? = null) {
    var info by mutableStateOf(info)

    /** Its file or preview is ready to render (until then the editor shows the grid's picture). */
    internal var ready = false
    var controls by mutableStateOf<List<DevelopControl>>(emptyList())
    var state by mutableStateOf<DevelopState?>(null)

    /** The open main tool (none: just the photo and the tool row). */
    var tool by mutableStateOf<MainTool?>(null)

    /** Actions' open panel (Rate's), if any. */
    var action by mutableStateOf<QuickAction?>(null)

    /** Edit's open section (none: just its row of sections). */
    var section by mutableStateOf<EditSection?>(null)

    /** Profiles is a mode with Cancel and Apply: the profile it started from, to go back to. */
    var profileFrom by mutableStateOf<String?>(null)

    /** A panel's sub-panel: `curve` (Light), `mix` and `grading` (Color). */
    var sub by mutableStateOf<String?>(null)
    var detailTab by mutableStateOf("sharpening")

    /** Light › Curve: the channel shown (`parametric`, `master`, `red`, `green`, `blue`), the curves, the points while a finger moves one. */
    var curveChannel by mutableStateOf("master")
    var curve by mutableStateOf<ToneCurveInfo?>(null)
    var liveCurve by mutableStateOf<List<Pair<Double, Double>>?>(null)
    var effectsTab by mutableStateOf("effects")

    /** The white balance selector is armed: the next tap on the photo picks a neutral spot. */
    var pickingWb by mutableStateOf(false)

    /** Targeted adjustment is on: a vertical drag on the photo moves `curve` (Light › Curve) or the mixer's `hue`, `sat` or `lum` (Color › Mix) there. */
    var targeting by mutableStateOf<String?>(null)

    /** Crop mode: the crop as the engine has it and the panel's tab. */
    var crop by mutableStateOf<CropFrame?>(null)
    var cropTab by mutableStateOf("aspect")

    /**
     * A crop frame waiting for its picture: after a turn, flip or Upright the frame takes the view
     * render asked for at [pendingCropSeq] or later, so the two show together in one frame (an old
     * picture under the new frame showed at the wrong size for a moment).
     */
    var pendingCrop: CropFrame? = null
    var pendingCropSeq = 0L

    /** The social format last picked (`ig.story`…): its name is the pill's while the crop keeps its shape. */
    var cropFormat by mutableStateOf<String?>(null)

    /** Where the history was as a mode (Crop, Profiles) opened: its Cancel takes back every step after it. */
    internal var modeMark: ULong? = null

    /** The tool open before Crop (a mode): Crop's Apply and Cancel go back to it, as the reference's. */
    internal var toolBeforeCrop: MainTool? = null

    /** Guided Upright's guides as the crop view shows them (x0, y0, x1, y1 each, normalized). */
    var guides by mutableStateOf<List<Double>>(emptyList())

    /** Remove: the spots, the one picked, the view ↔ photo map and the brush. */
    var spots by mutableStateOf<List<SpotInfo>>(emptyList())
    var selectedSpot by mutableStateOf<Int?>(null)

    /** The picked spot's menu (a long press on a spot, or a tap on the picked one). */
    var spotMenu by mutableStateOf(false)
    var geometry by mutableStateOf<ViewGeometry?>(null)

    /** Remove › Objects: what is chosen, and the results. */
    val objects = ObjectState()
    var removeMode by mutableStateOf("remove")
    var brushSize by mutableFloatStateOf(0.025f)
    var brushFeather by mutableFloatStateOf(50f)
    var brushOpacity by mutableFloatStateOf(100f)

    /** Masking: the masks, the one being edited, what its panel shows (`new`, `mask`, or a section: `light`…), the brush. */
    var masks by mutableStateOf<List<MaskInfo>>(emptyList())
    var selectedMask by mutableStateOf<UInt?>(null)

    /** The part of the edited mask its handles and tools edit (an index of its parts; −1: the mask itself). */
    var maskPart by mutableIntStateOf(0)
    var maskSection by mutableStateOf<String?>(null)
    var maskErase by mutableStateOf(false)
    var maskBrushSize by mutableFloatStateOf(0.03f)
    // the reference's brush defaults: fully feathered, half flow
    var maskBrushFeather by mutableFloatStateOf(100f)
    var maskBrushFlow by mutableFloatStateOf(50f)

    /** Counts the changes of the brush's size and feather (its rings show with each). */
    var maskBrushTouched by mutableIntStateOf(0)

    /** A gradient waiting to be drawn on the photo (null: none). */
    var placing by mutableStateOf<MaskPlacing?>(null)

    /** The mask tinted over the photo (the top bar's toggle). */
    var showMaskOverlay by mutableStateOf(false)

    /** The masking options sheet (the top bar's More while Masking is open). */
    var maskOptions by mutableStateOf(false)

    /** Masking's sheet over the editor: `new` (create a mask) or `list` (the photo's masks), if open. */
    var maskPicker by mutableStateOf<String?>(null)

    /** The colour or luminance range picker, while it's open (its sheet takes the rows' place). */
    var rangePicker by mutableStateOf<RangePicker?>(null)

    /** Choosing parts of the people on the photo, while that page is open. */
    var partsPage by mutableStateOf<PartsPage?>(null)

    /** Select Object taking taps on the photo (null: not). */
    var objectTap by mutableStateOf<ObjectTap?>(null)

    /** The pill under the top bar while a value's slider beside the mask part's bar is open ("Refine: +50"). */
    var barPill by mutableStateOf<String?>(null)

    /** The masks' pictures in Masking's column: what each selects, white on black (by mask id). */
    var maskThumbs by mutableStateOf<Map<UInt, ImageBitmap>>(emptyMap())

    /** A luminance range's four lightnesses while the picker's slider moves them (before the engine has them back). */
    var liveStops by mutableStateOf<List<Double>?>(null)

    /** Where the history was as Masking opened: its Cancel takes back every step after it. */
    internal var maskingMark: ULong? = null

    /** Masking's Cancel is asking whether to discard its changes. */
    var discardMasking by mutableStateOf(false)

    /** There are steps since Masking opened (its Cancel would take them back). */
    var maskingEdited by mutableStateOf(false)

    /** Masking is a mode (its Cancel and Apply where the tools were): it has masks, or changes to discard. */
    val maskingMode: Boolean get() = tool == MainTool.MASKING && (masks.isNotEmpty() || maskingEdited || placing != null)

    /** Values while a finger moves them (before the engine has them back): local sliders, a shape's numbers, a dragged shape. */
    var liveLocal by mutableStateOf<Map<String, Double>>(emptyMap())
    var liveShape by mutableStateOf<Map<String, Double>>(emptyMap())
    var liveShapeJson by mutableStateOf<String?>(null)

    /** The profile browser's sheet over the editor: `options` (its More) or `manage` (Manage Profiles), if open. */
    var profileSheet by mutableStateOf<String?>(null)

    /** The view shows the photo uncropped (the crop tool's): its frame is drawn over it. */
    var showingCropView by mutableStateOf(false)
    var presetTab by mutableStateOf("lightcraft")
    var mixerBand by mutableIntStateOf(0)
    var gradingRange by mutableStateOf("shadows")
    var lastPreset by mutableStateOf<PresetInfo?>(null)
    var presetAmount by mutableFloatStateOf(100f)

    /** A preset being tried on: each one tapped takes the place of the last, until it is kept or taken back. */
    var trying by mutableStateOf<PresetTry?>(null)
    var image by mutableStateOf<ImageBitmap?>(null)

    /**
     * Zoomed in, the part of the photo on screen rendered sharp, drawn over [image] (the reference's
     * foreground layer over its whole-photo one): only while it belongs to the [image] shown.
     */
    var detail by mutableStateOf<ViewDetail?>(null)
    var histogram by mutableStateOf<ImageHistogram?>(null)
    var showingBefore by mutableStateOf(false)

    /** Shown before its edits by the eye button: the bars stay where they are. */
    var beforeByEye by mutableStateOf(false)

    /** The slider whose own view the photo shows (two fingers on it), and the section it is shown without (held). */
    internal var aidControl: String? = null
    var without by mutableStateOf<EditSection?>(null)

    /** The photo is held to see it with its noise. */
    var withNoise by mutableStateOf(false)

    /** The photo is held to see Glow and Halation over the subject too. */
    var withoutClear by mutableStateOf(false)

    /** What Glow and Halation leave clear (null: nobody looked yet), and its page while it is open. */
    var clear by mutableStateOf<ai.storyteller.lightcraft.core.GlowClear?>(null)
    var clearPage by mutableStateOf<ClearPage?>(null)

    /** Detail › Noise › Remove noise: how it stands (null: not looked yet, or not a RAW). */
    var noise by mutableStateOf<ai.storyteller.lightcraft.core.NoiseInfo?>(null)

    /** View options' sheet is open over the editor. */
    var viewOptions by mutableStateOf(false)

    /** The photo's whole develop settings (JSON) as the editor opened it: Reset › To Open. */
    var openSettings: String? = null

    /** Info and rating's page is open over the editor (its More menu). */
    var infoPage by mutableStateOf(false)

    /** The preset options sheet (the top bar's More while Presets is open), Manage Presets, and the preset held. */
    var presetOptions by mutableStateOf(false)
    var managePresets by mutableStateOf(false)
    var presetHeld by mutableStateOf<PresetInfo?>(null)

    /** Versions' page is open over the editor (the undo card's). */
    var versionsPage by mutableStateOf(false)

    /** The Variants sheet (the variant chip's), Compare, and Save to Shutterkeep with variants are open. */
    var variantsSheet by mutableStateOf(false)
    var comparePage by mutableStateOf(false)
    var saveVariants by mutableStateOf(false)

    /** Copy Settings' page of settings groups is open over the editor (its More menu). */
    var copyPicker by mutableStateOf(false)

    /** Organize's album list is open over the editor (its More menu). */
    var organize by mutableStateOf(false)

    /** The photo alone on the screen (a tap on it): no bars, panel or rows, the system's bars hidden. */
    var immersive by mutableStateOf(false)
    var history by mutableStateOf(EditHistory(null, null))
    var exporting by mutableStateOf(false)
    var rendering by mutableStateOf(false)

    /** A Shutterkeep photo edited from its preview while its original downloads (null: the original is here). */
    var cloud by mutableStateOf<CloudOriginal?>(null)
    internal var viewport = IntSize.Zero
    internal var zoom = 1f

    /** How far the zoomed photo is moved from the middle of the view (px). */
    internal var pan = Offset.Zero

    /** The view has the photo's own render (not a stand-in). */
    internal var rendered = false

    /** The control being dragged: an engine interaction is open for it (one undo step). */
    internal var adjusting: String? = null

    /** The crop a straighten gesture started from (rect, angle): every move works from it (issue 8). */
    internal var straightenFrom: Pair<DoubleArray, Double>? = null

    fun control(id: String): DevelopControl? = controls.firstOrNull { it.id == id }
}

/**
 * [image]: the `window` (in pixels of the zoomed frame) of the view as it would look rendered whole
 * at `frame` (the photo fitted to that size), sharp where the whole-photo render [base] is
 * magnified. [old]: stands in until the same part is drawn again.
 */
class ViewDetail(val image: ImageBitmap, val frame: IntSize, val window: IntRect, val base: ImageBitmap, val old: Boolean = false)

private fun IntRect.covers(r: IntRect) = r.left >= left && r.top >= top && r.right <= right && r.bottom <= bottom

/** Rendered images by key, at most [bytes] of them (grid thumbnails, preset and profile looks). */
class BitmapCache(bytes: Int) {
    private val cache = object : LruCache<String, ImageBitmap>(bytes) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    fun peek(key: String): ImageBitmap? = cache.get(key)

    fun put(key: String, picture: ImageBitmap) {
        cache.put(key, picture)
    }

    suspend fun load(key: String, render: suspend () -> ImageBitmap?): ImageBitmap? = peek(key) ?: render()?.also { cache.put(key, it) }

    fun remove(key: String) {
        cache.remove(key)
    }

    fun clear() = cache.evictAll()
}

/** A library photo's original on its way from Shutterkeep: [done] of [total] bytes (total 0: not known yet). */
data class CloudDownload(val photo: ULong, val name: String, val done: Long, val total: Long)

/**
 * The original of a Shutterkeep photo open in the editor, downloading while the photo is edited
 * from its preview: [done] of [total] bytes (total 0: not known yet), [ready] once it is all
 * here. The edits move to the original when the view zooms in or [full] quality is asked for.
 */
@Stable
class CloudOriginal {
    var done by mutableStateOf(0L)
    var total by mutableStateOf(0L)
    var ready by mutableStateOf(false)
    var failed by mutableStateOf<String?>(null)

    /** Full quality is asked for (the switch, a zoom, an export): the original is used as soon as it is here. */
    var full by mutableStateOf(false)
    internal var job: Job? = null
    internal val installing = kotlinx.coroutines.sync.Mutex()

    val fraction: Float? get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
}

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val lightcraft = app as LightcraftApplication

    var engine by mutableStateOf<Engine?>(null)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set

    /** What the grid shows: the view's photos, stacked, filtered and under their headings. */
    var grid by mutableStateOf(LibraryGrid.EMPTY)
        private set
    val photos: List<PhotoInfo> get() = grid.photos

    /** The grid is of the view on show (false for the moment another view takes to be put together). */
    val gridReady: Boolean get() = photosLoaded && grid.of == view.key

    /** The Edits tab's photos and counts, of the whole library. */
    var desk by mutableStateOf(LibraryPlan.Desk())
        private set

    /** The photo list has been read from the library at least once (until then the grid says it is opening). */
    var photosLoaded by mutableStateOf(false)
        private set
    var importing by mutableStateOf(false)
        private set
    var editor by mutableStateOf<EditorState?>(null)
        private set
    var presets by mutableStateOf<List<PresetInfo>>(emptyList())
        private set
    var profiles by mutableStateOf<List<ProfileEntry>>(emptyList())
        private set
    val wbModes: List<Choice> = runCatching { whiteBalanceModes() }.getOrDefault(emptyList())

    private val prefs = app.getSharedPreferences("library", Application.MODE_PRIVATE)

    /**
     * The photos as the engine last listed them for the view, in the order chosen: before those that
     * belong together were put together, and before the filters LightCraft applies itself ([photos] is
     * what the grid shows). [listedFor]: which album and which of the engine's filters that list is of.
     */
    private var unstacked: List<PhotoInfo> = emptyList()
    private var listedFor = ""

    /** The whole library's photos: what trips, the search and the Edits tab are made from. */
    private var whole: List<PhotoInfo> = emptyList()
    private var arranged = 0

    /** What the engine's own list is of now (read and written among its commands only). */
    @Volatile private var engineList = ""

    /** RAW+JPG pairs and merged HDRs and panoramas shown as one photo each, as in Shutterkeep (the grid's options turn it off). */
    var stacking by mutableStateOf(prefs.getBoolean("stacks", true))
        private set
    private var stacks: PhotoStacks = PhotoStacks.NONE

    /** The sets waiting for an answer, by day album, and those answered here ([setsToCheck]; above init, which follows them). */
    private var askingSets by mutableStateOf<Map<String, List<CloudLibrary.AskingSet>>>(emptyMap())
    private var answered = emptySet<String>()

    /** What a stack's tile says ("HDR ⧉ 3", "RAW+JPG"). */
    val stackBadges: Map<ULong, String> get() = grid.badges

    /** How many tiles each Shutterkeep day album shows, by album. */
    private var dayTiles by mutableStateOf<Map<String, Int>>(emptyMap())
    fun tiles(d: SkDay): Int = dayTiles[d.album] ?: d.photos.size
    fun tiles(days: List<SkDay>): Int = days.sumOf(::tiles)

    /** How many photos the library shows in all. */
    val allTiles: UInt? get() = overview?.all?.let { (it.toLong() - (if (stacking) stackedAway else 0) - apart).coerceAtLeast(0).toUInt() }
    private var stackedAway by mutableStateOf(0)

    /** The tiles of the Astro sessions, which aren't among the photos; and how many each of their folders shows. */
    private var apart by mutableStateOf(0)
    private var sessionTiles by mutableStateOf<Map<String, List<Int>>>(emptyMap())
    fun tiles(s: SkSession): List<Int> = sessionTiles[s.id]?.takeIf { it.size == s.groups.size } ?: s.groups.map { it.photos.size }

    /** Whether there is anything to stack (the switch shows only then). */
    val hasStacks: Boolean get() = stackedAway > 0

    fun setStacked(on: Boolean) {
        stacking = on
        prefs.edit().putBoolean("stacks", on).apply()
        viewModelScope.launch { makeGrid() }
        countTiles()
        makeDesk()
    }

    /** The engine's part of what is listed: the album or Deleted, and the filters only it knows (words, people, places, keywords, cameras). */
    private fun listKey(v: LibraryView = view, f: LibraryFilter = filter): String = listSource(v).toString() + listFilter(f)

    private fun listSource(v: LibraryView) = JSONObject().put(
        "kind",
        when (v.kind) {
            "deleted" -> "recentlyDeleted"
            "album" -> "album"
            else -> "all" // a Shutterkeep trip or day: all photos, narrowed to its own here
        },
    ).also { s -> v.albumId?.let { s.put("id", it.toLong()) } }

    private fun listFilter(f: LibraryFilter): String {
        val json = JSONObject()
        f.camera?.let { json.put("camera", it) }
        f.person?.let { json.put("person", it) }
        f.place?.let { json.put("place", it) }
        f.keyword?.let { json.put("keyword", it) }
        if (f.text.isNotBlank()) json.put("text", f.text.trim())
        return if (json.length() == 0) "" else json.toString()
    }

    private val wholeKey = listKey(LibraryView.ALL, LibraryFilter())

    /** The grid made again from what is listed (when that is of the view on show): away from the screen's thread, a large library takes a moment. */
    internal suspend fun makeGrid() {
        val v = view
        val f = filter
        if (listedFor != listKey(v, f)) return
        val n = ++arranged
        val list = unstacked
        val s = if (stacking) stacks else PhotoStacks.NONE
        val order = GridOrder(sortKey, newestFirst, headings)
        val a = skAlbums
        if (v.kind == "found") {
            val (found, what) = search.find(list, whole, s, f, a, desk.cameras)
            if (n == arranged) {
                grid = found
                search.show(what)
            }
            return
        }
        val made = withContext(Dispatchers.Default) { LibraryPlan.make(v, list, s, f, order, a) }
        if (n == arranged) grid = made
    }

    private fun remakeGrid() {
        viewModelScope.launch { makeGrid() }
    }

    private var deskJob: Job? = null

    /** The Edits tab's lists made again, once the changes under way have come to rest. */
    private fun makeDesk() {
        deskJob?.cancel()
        deskJob = viewModelScope.launch {
            delay(DESK_AFTER_MS)
            val app = getApplication<Application>()
            val all = whole
            val s = if (stacking) stacks else PhotoStacks.NONE
            val astro = skAlbums?.astro.orEmpty()
            desk = withContext(Dispatchers.Default) {
                val linked = if (Shutterkeep.linked(app)) CloudLibrary.linkedPhotos(app) else emptySet()
                LibraryPlan.desk(all, s, linked, if (linked.isEmpty()) null else CloudLibrary.filedPhotos(app), astro)
            }
        }
    }

    /** The years photos were taken in, the latest first. */
    suspend fun years(): List<Int> {
        val all = whole
        return withContext(Dispatchers.Default) { all.mapNotNullTo(HashSet()) { it.captured?.take(4)?.toIntOrNull()?.takeIf { y -> y > 1900 } }.sortedDescending() }
    }

    private fun countTiles() {
        val folded = if (stacking) stacks else PhotoStacks.NONE
        val a = skAlbums
        viewModelScope.launch {
            val (away, days) = withContext(Dispatchers.Default) {
                val f = folded.folded
                stacks.folded.size to a?.let { x -> (x.years.flatMap { it.days } + x.trips.flatMap { it.days }).associateBy { it.album }.mapValues { (_, d) -> if (f.isEmpty()) d.photos.size else d.photos.count { it !in f } } }.orEmpty()
            }
            val sessions = withContext(Dispatchers.Default) {
                val f = folded.folded
                a?.sessions.orEmpty().associate { s -> s.id to s.groups.map { g -> g.photos.count { it !in f } } }
            }
            stackedAway = away
            dayTiles = days
            sessionTiles = sessions
            apart = sessions.values.sumOf { it.sum() }
        }
    }

    /** The tile that shows photo [id]: itself, or the one it is stacked under. */
    fun tileOf(id: ULong): ULong = grid.under.let { under -> under[id]?.let { under[it] ?: it } ?: id }

    /** Where photo [id] is in the grid's list, stacked or not (−1: not there). */
    fun placeOf(id: ULong): Int = tileOf(id).let { t -> photos.indexOfFirst { it.id == t } }

    /** [ids] with the other file of each RAW+JPG pair: they are marked, sorted into albums and deleted together. */
    private fun withPartners(ids: Collection<ULong>): Set<ULong> {
        if (!stacking || view.kind == "deleted") return ids.toSet()
        return ids.flatMapTo(LinkedHashSet()) { id -> listOfNotNull(id, stacks.partnerOf(id.toLong())?.toULong()) }
    }

    /** The stack the open photo belongs to: its files, one tap from each other. */
    class OpenStack(
        /** The merged photo's id and what it is ("HDR"); null: a RAW+JPG pair. */
        val merged: Pair<ULong, String>?,
        /** The shots, or a pair's RAW and JPEG, with their names. */
        val parts: List<Pair<ULong, String>>,
        /** "Merged on … from 3 photos · the originals are kept". */
        val line: String?,
        /** The merge itself. */
        val merge: ai.storyteller.lightcraft.shutterkeep.StackMerge? = null,
    )

    suspend fun openStack(photo: ULong): OpenStack? {
        val s = stacks.takeIf { stacking && !it.isEmpty } ?: return null
        s.mergeOf(photo.toLong())?.let { m ->
            val merged = photoInfo(m.photo.toULong()) ?: return@let
            val shots = m.shots.mapNotNull { photoInfo(it.toULong()) }.map { it.id to it.fileName.substringBeforeLast('.') }
            val on = m.device.removePrefix("LightCraft on ").let { if (it.isEmpty()) "" else " on $it" }
            val line = "Merged$on from ${m.count} photos" + (if (m.note.isNotEmpty()) " · ${m.note}" else "") + " · the originals are kept"
            return OpenStack(merged.id to m.kind, shots, line, m)
        }
        val p = s.pairOf(photo.toLong()) ?: return null
        // (one of them was deleted here)
        if (listOf(p.raw, p.jpeg).any { photoInfo(it.toULong()) == null }) return null
        return OpenStack(null, listOf(p.raw.toULong() to "RAW", p.jpeg.toULong() to p.label), null)
    }

    /** Photo [open] is [part], or (with [pairs]) the other file of its pair. */
    fun samePhoto(open: ULong, part: ULong, pairs: Boolean): Boolean = open == part || (pairs && stacks.partnerOf(part.toLong())?.toULong() == open)

    /** Another photo of the open one's stack. */
    fun openPart(id: ULong) {
        if (editor?.photoId == id) return
        viewModelScope.launch { photoInfo(id)?.let { openEditor(it, walking = true) } }
    }

    /** What the grid shows (the title's menu). */
    var view by mutableStateOf(LibraryView.ALL)
        private set

    /** The filter sheet's choices and the search words. */
    var filter by mutableStateOf(LibraryFilter())
        private set

    /** The search page; and the latest searches, kept between launches. */
    val search = SearchDesk(app, this, viewModelScope)
    var searches by mutableStateOf(prefs.getString("searches", null)?.lines()?.filter { it.isNotBlank() }.orEmpty())
        private set

    fun keepSearch(query: String) {
        searches = rememberSearch(searches, query.replace('\n', ' '))
        prefs.edit().putString("searches", searches.joinToString("\n")).apply()
    }

    /** The sort sheet's key (as the engine names it) and direction. */
    var sortKey by mutableStateOf("captureDate")
        private set
    var newestFirst by mutableStateOf(true)
        private set

    /** View options, kept between launches: photos at their own shape or square, where the headings are, and what is drawn on a photo. */
    var ownShape by mutableStateOf(prefs.getBoolean("ownShape", false))
        private set
    var headings by mutableStateOf(prefs.getString("headings", "day")?.takeIf { h -> headingChoices.any { it.first == h } } ?: "day")
        private set
    var showMarks by mutableStateOf(prefs.getBoolean("showMarks", true))
        private set
    var showTypes by mutableStateOf(prefs.getBoolean("showTypes", false))
        private set

    fun setGridShape(own: Boolean) {
        ownShape = own
        prefs.edit().putBoolean("ownShape", own).apply()
    }

    fun setGridHeadings(at: String) {
        headings = at
        prefs.edit().putString("headings", at).apply()
        folded = emptySet()
        remakeGrid()
    }

    fun setGridMarks(on: Boolean) {
        showMarks = on
        prefs.edit().putBoolean("showMarks", on).apply()
    }

    fun setGridTypes(on: Boolean) {
        showTypes = on
        prefs.edit().putBoolean("showTypes", on).apply()
    }

    /** The headings whose photos are folded away (by [GridSection.key]). */
    var folded by mutableStateOf<Set<String>>(emptySet())
        private set

    fun toggleFold(section: String) {
        folded = if (section in folded) folded - section else folded + section
    }

    /** Every heading of the grid folded, or all open again. */
    fun foldAll() {
        val all = grid.sections.mapTo(HashSet()) { it.key }
        folded = if (folded.containsAll(all)) folded - all else folded + all
    }

    /** The profiles starred as favourites (by id), kept between launches: the reference's Favorites group. */
    var favoriteProfiles by mutableStateOf(prefs.getStringSet("favoriteProfiles", null)?.toSet() ?: setOf("lc.color", "lc.mono"))
        private set

    fun toggleFavoriteProfile(id: String) {
        val next = if (id in favoriteProfiles) favoriteProfiles - id else favoriteProfiles + id
        favoriteProfiles = next
        prefs.edit().putStringSet("favoriteProfiles", next).apply()
    }

    /** What the editor shows over the photo (its View options): `none`, `info` (where the photo is, its name and date) or `histogram`, kept between launches. */
    var viewOverlay by mutableStateOf(prefs.getString("viewOverlay", "none") ?: "none")
        private set

    fun showOverlay(overlay: String) {
        viewOverlay = overlay
        prefs.edit().putString("viewOverlay", overlay).apply()
    }

    /** Two fingers tapped on the photo: no overlay, its file info (with no tool open), the histogram, and round again. */
    fun nextOverlay() {
        val overlays = if (editor?.tool == null) listOf("none", "info", "histogram") else listOf("none", "histogram")
        showOverlay(overlays[(overlays.indexOf(viewOverlay).coerceAtLeast(0) + 1) % overlays.size])
    }

    /** Which profiles the browser shows (its More sheet): `all`, `color` or `bw`, kept between launches. */
    var profileFilter by mutableStateOf(prefs.getString("profileFilter", "all") ?: "all")
        private set

    fun filterProfiles(filter: String) {
        profileFilter = filter
        prefs.edit().putString("profileFilter", filter).apply()
    }

    /** The profile groups Manage Profiles hides from the browser, kept between launches. */
    var hiddenProfileGroups by mutableStateOf(prefs.getStringSet("hiddenProfileGroups", null)?.toSet() ?: emptySet())
        private set

    /** Preset groups hidden by Manage Presets, kept between launches. */
    var hiddenPresetGroups by mutableStateOf(prefs.getStringSet("hiddenPresetGroups", null)?.toSet() ?: emptySet())
        private set

    fun hidePresetGroups(groups: Set<String>) {
        hiddenPresetGroups = groups
        prefs.edit().putStringSet("hiddenPresetGroups", groups).apply()
    }

    fun hideProfileGroups(groups: Set<String>) {
        hiddenProfileGroups = groups
        prefs.edit().putStringSet("hiddenProfileGroups", groups).apply()
    }

    /** How large the grids' photos are: one of [PhotoSteps] (pinched, a step at a time), kept between launches. */
    var photoStep by mutableIntStateOf(prefs.getInt("photoStep", PhotoSteps.DEFAULT).coerceIn(0, PhotoSteps.ACROSS.lastIndex))
        private set

    /** Photos [by] steps larger (the first step is one photo across); true when there was one to take. */
    fun stepPhotos(by: Int): Boolean = setPhotoStep(photoStep - by)

    fun setPhotoStep(step: Int): Boolean {
        val next = step.coerceIn(0, PhotoSteps.ACROSS.lastIndex)
        if (next == photoStep) return false
        photoStep = next
        prefs.edit().putInt("photoStep", next).apply()
        return true
    }

    /** What Save a copy and Share write (the export sheet's choices). */
    var exportChoice by mutableStateOf(loadExportChoice())
        private set

    private fun loadExportChoice(): ExportChoice =
        // (an Original remembered by an earlier version starts from the default file type instead, see export)
        ExportChoice.fromPrefs(prefs.getString("export", null)).let { if (it.format == "original") it.copy(format = ExportChoice().format) else it }

    /** [ed]'s photo exported small as [choice] asks (its watermark, say), for a preview (null: it failed). */
    suspend fun exportPreview(ed: EditorState, choice: ExportChoice): ImageBitmap? {
        val e = engine ?: return null
        val options = JSONObject(choice.copy(format = "jpeg", dimensions = "custom", customEdge = 1200, quality = 85).json()).toString()
        return runCatching {
            noise.finish(ed)
            val file = withContext(e.viewRenders) { e.session.export(ed.photoId, options) }
            withContext(Dispatchers.Default) { android.graphics.BitmapFactory.decodeByteArray(file.bytes, 0, file.bytes.size)?.asImageBitmap() }
        }.getOrNull()
    }

    /** The export presets: LightCraft's and yours (`export.presets`): name, built in, and their `app.export` params. */
    suspend fun exportPresets(): List<Triple<String, Boolean, JSONObject>> {
        val e = engine ?: return emptyList()
        return runCatching {
            val a = JSONArray(e.command { execute("export.presets", "{}") })
            (0 until a.length()).mapNotNull { i -> a.optJSONObject(i) }.map { Triple(it.optString("name"), it.optBoolean("builtin"), it.optJSONObject("params") ?: JSONObject()) }
        }.getOrDefault(emptyList())
    }

    /** Save the export page's settings as preset [name] (one of yours of that name is replaced). */
    fun saveExportPreset(name: String, choice: ExportChoice, done: () -> Unit) {
        val e = engine ?: return
        if (name.isBlank()) return
        viewModelScope.launch {
            runCatching { e.command { execute("export.savePreset", JSONObject().put("name", name.trim()).put("params", JSONObject(choice.json())).toString()) } }
                .onSuccess {
                    say("Preset “${name.trim()}” saved")
                    done()
                }
                .onFailure { say(it.message) }
        }
    }

    fun deleteExportPreset(name: String, done: () -> Unit) {
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute("export.deletePreset", JSONObject().put("name", name).toString()) } }
                .onSuccess { done() }
                .onFailure { say(it.message) }
        }
    }

    /** A watermark graphic from the phone, copied into the app's files; [done] gets its path. */
    fun stageWatermark(uri: Uri, done: (String) -> Unit) {
        viewModelScope.launch {
            val dir = File(getApplication<Application>().filesDir, "watermarks")
            val file = withContext(Dispatchers.IO) { PhotoFiles.stage(getApplication(), listOf(uri), dir).firstOrNull() }
            if (file == null) say("That picture couldn't be read") else done(file.absolutePath)
        }
    }

    /** Counts of the library's views, the albums and what the filter can pick from. */
    var overview by mutableStateOf<LibraryOverview?>(null)
        private set

    /** The library's tab: `photos` or `albums` (the two pages of Library), `astro`, `edits` or `settings`, kept between launches. */
    var homeTab by mutableStateOf(prefs.getString("homeTab", "photos")?.takeIf { it in homeTabs } ?: "photos")
        private set

    /** The page of Library shown last: `photos` or `albums`. */
    val libraryPage: String get() = if (homeTab == "photos" || homeTab == "albums") homeTab else lastPage
    private var lastPage = prefs.getString("libraryPage", "photos")?.takeIf { it == "albums" } ?: "photos"

    /** The Albums page's list: `trips`, `days`, `mine` or `phone`, kept between launches; and the year its days are of. */
    var albumsPage by mutableStateOf(prefs.getString("albumsPage", "trips")?.takeIf { it in albumPages } ?: "trips")
        private set
    /** The year chosen on the Days page (null: albums with no date; 0: none chosen yet, so the newest). */
    var daysYear by mutableStateOf<Int?>(0)

    fun showAlbumsPage(page: String) {
        albumsPage = page
        prefs.edit().putString("albumsPage", page).apply()
        if (page == "phone") refreshDevice()
    }

    /** One of the phone's folders is open ([deviceAlbum], null: all of them). */
    var phoneFolderOpen by mutableStateOf(false)
        private set

    fun openPhoneFolder(album: String?) {
        endSelecting()
        deviceAlbum = album
        phoneFolderOpen = true
        // (on a wide window the albums are beside the photos, whatever the tab)
        putTab("albums")
    }

    fun closePhoneFolder() {
        endSelecting()
        phoneFolderOpen = false
    }

    /** The phone's own photos are on screen (a choice there is of them, not of the library's). */
    val onDevice: Boolean get() = homeTab == "albums" && albumsPage == "phone" && phoneFolderOpen

    /** What the Device tab may see of the gallery, its photos, and the album (folder) it shows (null: all). */
    var deviceAccess by mutableStateOf(DeviceAccess.NONE)
        private set
    var devicePhotos by mutableStateOf<List<DevicePhoto>>(emptyList())
        private set
    var deviceAlbum by mutableStateOf<String?>(null)
        private set

    /** The Gallery tab's kinds of photo shown (`jpg`: JPEGs, PNGs and the like; `raw`): both at first, and again each launch. */
    var deviceKinds by mutableStateOf(deviceKindsAll)
        private set

    /** The Gallery tab's order by the date taken: oldest first, else newest first (kept between launches). */
    var deviceAscending by mutableStateOf(prefs.getBoolean("deviceAscending", false))
        private set

    /** The Gallery tab's headings: `none`, `year`, `month`, `day` (at first) or `hour` (kept between launches). */
    var deviceSegment by mutableStateOf(prefs.getString("deviceSegment", "day")?.takeIf { u -> segmentUnits.any { it.first == u } } ?: "day")
        private set

    /** A kind of photo is left out. */
    val deviceFiltered: Boolean get() = deviceKinds != deviceKindsAll

    private val shownDevice = derivedStateOf {
        val inAlbum = deviceAlbum?.let { a -> devicePhotos.filter { it.album == a } } ?: devicePhotos
        val kinds = deviceKinds
        val shown = if (kinds == deviceKindsAll) inAlbum else inAlbum.filter { deviceKind(it) in kinds }
        if (deviceAscending) shown.asReversed() else shown
    }

    /** The Gallery tab's photos: its folder's, of the kinds shown, by the date taken. */
    val shownDevicePhotos: List<DevicePhoto> get() = shownDevice.value

    /** Show or leave out a kind of photo ([deviceKindsAll]); the last one shown stays. */
    fun toggleDeviceKind(kind: String) {
        val next = if (kind in deviceKinds) deviceKinds - kind else deviceKinds + kind
        if (next.isNotEmpty()) deviceKinds = next
    }

    fun clearDeviceFilter() {
        deviceKinds = deviceKindsAll
    }

    fun toggleDeviceOrder() {
        deviceAscending = !deviceAscending
        prefs.edit().putBoolean("deviceAscending", deviceAscending).apply()
    }

    fun setDeviceSegments(unit: String) {
        deviceSegment = unit
        prefs.edit().putString("deviceSegment", unit).apply()
    }

    /** The gallery's thumbnails. */
    private val deviceThumbs = BitmapCache(32 shl 20)

    /** Select mode (batch edit): the photos picked, by id. */
    var selecting by mutableStateOf(false)
        private set
    var selected by mutableStateOf<Set<ULong>>(emptySet())
        private set

    /** Photos (and looks, and sizes) already prepared for the editor. */
    private val prefetched = HashSet<String>()

    /** Grid thumbnails by photo and look (an edit is a new key). */
    /** Grid pictures in memory: about a fifth of the app's memory (scrolling back shows them at once). */
    val thumbnails = BitmapCache((Runtime.getRuntime().maxMemory() / 5).coerceIn(48L shl 20, 192L shl 20).toInt())

    /** Preset and profile previews of the edited photo. */
    private val looks = BitmapCache(32 shl 20)
    val messages = Channel<UiMessage>(Channel.BUFFERED)

    private data class ViewRequest(val photo: ULong, val width: Int, val height: Int, val draft: Boolean, val before: Boolean, val crop: Boolean, val mask: MaskOverlay?, val aid: ViewAid?, val seq: Long, val keepSharp: Boolean = false)

    /** The part of the zoomed view to render sharp over [base] (see [ViewDetail]). */
    private class DetailRequest(val photo: ULong, val frame: IntSize, val window: IntRect, val before: Boolean, val mask: MaskOverlay?, val without: List<String>, val base: ImageBitmap)

    /** The latest view the editor wants: a busy render loop skips straight to the newest. */
    private val viewRequests = MutableStateFlow<ViewRequest?>(null)
    private var requestSeq = 0L

    /** The newest request that changed how the photo looks, and the newest one drawn. */
    private var lookSeq = 0L
    private var drawnSeq = 0L

    /** The latest sharp part a zoomed view wants (null: none). */
    private val detailRequests = MutableStateFlow<DetailRequest?>(null)

    /** The grid shows the kept list ([QuickStart]) until the library's own list is read. */
    private var listFromLibrary = false
    private val quickFile get() = File(getApplication<Application>().filesDir, "quick-start.bin")
    private var quickSave: Job? = null
    private var waitingToOpen: Job? = null

    init {
        // the grid as last shown, at once, while the library opens (seconds for a large one); not before the rest of
        // this is made, which a quick read would be otherwise
        viewModelScope.launch(Dispatchers.Main) {
            val kept = withContext(Dispatchers.IO) {
                CloudLibrary.loadStacks(getApplication())
                // (the photos of Astro sessions aren't among the others: which they are, at once too)
                if (hasAstro) CloudLibrary.loadKeptAlbums(getApplication())
                QuickStart.read(quickFile)
            }
            if (skAlbums == null) skAlbums = CloudLibrary.albums().value
            stacks = CloudLibrary.stacks().value ?: PhotoStacks.NONE
            if (kept != null && !listFromLibrary && kept.isNotEmpty()) {
                whole = kept
                unstacked = kept
                listedFor = wholeKey
                photosLoaded = true
                makeGrid()
                makeDesk()
            }
            // what belongs together, as each refresh finds it
            CloudLibrary.stacks().collect { s ->
                val now = s ?: PhotoStacks.NONE
                merges.follow(now)
                if (now != stacks) {
                    stacks = now
                    makeGrid()
                    makeDesk()
                }
                countTiles()
            }
        }
        viewModelScope.launch { CloudLibrary.asking().collect { askingSets = without(it) } }
        viewModelScope.launch { ai.storyteller.lightcraft.shutterkeep.HandMerge.news().collect { say(it) } }
        viewModelScope.launch {
            // edits saved as files, here or elsewhere
            CloudLibrary.filed().drop(1).collect { makeDesk() }
        }
        viewModelScope.launch {
            // pictures that came with a tile's own, for the tiles around it
            CloudLibrary.arrived().drop(1).conflate().collect {
                previewVersion++
                delay(PICTURES_GAP_MS)
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            // the library photos' records (which preview is whose) read before the first tiles ask
            if (Shutterkeep.linked(getApplication())) runCatching { CloudLibrary.records(getApplication()).all() }
            runCatching { TileStore.trim(getApplication()) }
        }
        viewModelScope.launch {
            lightcraft.engine.await()
                .onSuccess { e ->
                    engine = e
                    e.problem?.let { say("The library couldn't be opened, so this is the demo (nothing is saved): $it") }
                    // the order the library was left in (the engine keeps it with the library)
                    runCatching { JSONObject(e.command { execute("library.state", "") }).optJSONObject("sort") }.getOrNull()?.let {
                        newestFirst = !it.optBoolean("ascending", false)
                        sortKey = it.optString("key", "captureDate").takeIf { k -> sortKeys.any { (id, _) -> id == k } } ?: "captureDate"
                    }
                    refreshPhotos()
                    if (Shutterkeep.linked(getApplication())) {
                        LibraryWorker.schedule(getApplication())
                        // a moment after the grid shows, so opening and scrolling come first
                        launch {
                            delay(START_REFRESH_AFTER_MS)
                            refreshShutterkeep(force = true)
                        }
                    }
                    runCatching { e.command { presets() to profiles() } }.onSuccess { (pr, pf) ->
                        presets = pr
                        profiles = pf
                    }
                    launch { renderDetails(e) }
                    // raws this version can read and the last one couldn't
                    launch { if (runCatching { withContext(Dispatchers.IO) { RawAgain.readAgain(getApplication(), e) } }.getOrDefault(0) > 0) refreshPhotos() }
                    launch(Dispatchers.IO) {
                        // the pixels of removed objects no edit has needed for a month
                        delay(CLEAN_AFTER_MS)
                        runCatching { e.command { removalClean(30u) } }
                    }
                    renderViews(e)
                }
                .onFailure { loadError = it.message ?: it.toString() }
        }
    }

    /** HDRs and panoramas merged from photos chosen here. */
    val merges by lazy { MergeDesk(this, viewModelScope, ::say, MergeSource.Library(getApplication())) }

    internal fun say(text: String?, actionLabel: String? = null, action: (() -> Unit)? = null) {
        messages.trySend(UiMessage(text ?: "Something went wrong", actionLabel, action))
    }

    /**
     * [text] with an Undo for the step whose mark is [depth] (`historyDepth()` right after it): it
     * takes back that step, never a later one.
     */
    private fun sayUndoable(text: String, depth: ULong) {
        val e = engine ?: return
        say(text, "Undo") {
            viewModelScope.launch {
                val undone = runCatching { e.command { undoAt(depth) } }.getOrDefault(false)
                if (!undone) say("Can't undo that now: other changes came after it")
                refreshPhotos()
            }
        }
    }

    private suspend fun refreshPhotos() {
        val e = engine ?: return
        runCatching { e.command { Triple(engineList.ifEmpty { wholeKey }, photos(), libraryOverview()) } }.also { photosLoaded = true }.onSuccess { (of, p, o) ->
            asNow.clear()
            listFromLibrary = true
            overview = o
            if (of == wholeKey) {
                whole = p
                keepQuickStart(p)
            } else if (whole.isNotEmpty()) {
                // an album or a search is on show: what changed in it is new in the whole too
                val now = p.associateBy { it.id }
                whole = withContext(Dispatchers.Default) { whole.map { now[it.id] ?: it } }
            }
            // (the view may have changed since this list was asked for: its own is on its way)
            if (of == listKey()) {
                unstacked = p
                listedFor = of
                makeGrid()
                // photos that left the view leave the selection
                if (selected.isNotEmpty()) selected = selected.intersect(photos.map { it.id }.toSet())
            }
            makeDesk()
        }
    }

    /** The grid's list kept for the next start, a few seconds after the last change (not on every one). */
    private fun keepQuickStart(list: List<PhotoInfo>) {
        quickSave?.cancel()
        quickSave = viewModelScope.launch(Dispatchers.IO) {
            delay(QUICK_SAVE_AFTER_MS)
            runCatching { QuickStart.write(quickFile, list) }.onFailure { Log.w("LightCraft", "quick start", it) }
        }
    }

    /** The size [ed]'s photo exports at with [choice], its crop and size applied (null: unknown). */
    suspend fun exportSize(ed: EditorState, choice: ExportChoice): ImageSize? {
        val e = engine ?: return null
        return runCatching { e.command { exportSize(ed.photoId, choice.json()) } }.getOrNull()
    }

    /** A photo by id (an album's cover, say), when the library has it. */
    suspend fun photoInfo(id: ULong): PhotoInfo? {
        // before the library is open: from the grid's kept list (album covers show at once)
        val e = engine ?: return whole.firstOrNull { it.id == id }
        return runCatching { e.command { photo(id) } }.getOrNull()
    }

    fun thumbnailKey(p: PhotoInfo) = "${p.id}:${p.settingsHash}"

    suspend fun thumbnail(photo: PhotoInfo): ImageBitmap? {
        val app = getApplication<Application>()
        return thumbnails.load(thumbnailKey(photo)) {
            // kept on the phone: read at once, before the library has opened
            withContext(tileReads) { TileStore.read(app, photo) ?: if (!photo.edited) cloudPreview(photo) else null }
                ?: rendered(photo)
        }
    }

    private var prefetching: Job? = null

    /**
     * The pictures of [ahead] (the rows coming up) read from the phone into memory, the nearest
     * first, so they are there when they scroll in. Only what is kept on the phone: nothing is
     * rendered or downloaded for a photo not on screen yet. A newer call replaces this one.
     */
    fun prefetchTiles(ahead: List<PhotoInfo>) {
        prefetching?.cancel()
        if (ahead.isEmpty()) return
        val app = getApplication<Application>()
        val todo = ahead.filter { thumbnails.peek(thumbnailKey(it)) == null }
        prefetching = viewModelScope.launch {
            for (chunk in todo.chunked(6)) {
                chunk.map { p ->
                    async(tileReads) {
                        val pic = TileStore.read(app, p) ?: if (!p.edited) cloudPreview(p) else null
                        if (pic != null) thumbnails.put(thumbnailKey(p), pic)
                    }
                }.awaitAll()
            }
        }
    }

    /** Grid pictures read from the phone's storage: several at a time (renders have their own threads). */
    private val tileReads = Dispatchers.IO.limitedParallelism(6)

    /** [photo]'s grid picture made by the engine (kept on the phone for next time), or its library preview. */
    private suspend fun rendered(photo: PhotoInfo): ImageBitmap? {
        val app = getApplication<Application>()
        // an untouched Shutterkeep photo has only its library preview: fetched without the engine,
        // which takes seconds to open a large library (and is busy while photos are added)
        if (!photo.edited && withContext(tileReads) { CloudLibrary.cloudOnly(app, photo.id.toLong()) }) return fetchedPicture(photo)
        // the grid may show from the kept list before the library is open
        val asked = System.currentTimeMillis()
        val e = engine ?: lightcraft.engine.await().getOrNull() ?: return null
        val opened = System.currentTimeMillis() - asked
        return run {
            val render = {
                // (named by the edits it was drawn with, which may be newer than the list's)
                val before = runCatching { e.session.photo(photo.id) }.getOrNull()
                runCatching { e.session.renderThumbnail(photo.id, THUMB_EDGE.toUInt()).toImageBitmap() }
                    .onFailure { android.util.Log.w("LightCraft", "no tile drawn for ${photo.id}: $it") }.getOrNull()
                    ?.also { pic -> if (before != null && before.settingsHash == runCatching { e.session.photo(photo.id) }.getOrNull()?.settingsHash) TileStore.write(app, before, pic) }
            }
            withContext(e.thumbnails) {
                // a Shutterkeep photo edited from its preview shows its edit; untouched, the library's preview
                if (photo.edited) render() ?: cloudPreview(photo) else cloudPreview(photo) ?: render()
            }.also {
                val took = System.currentTimeMillis() - asked
                if (it == null || took > 2_000) {
                    val why = if (photo.edited) "edited" else if (CloudLibrary.records(app).forPhoto(photo.id.toLong()) == null) "it has no library record" else "its original is here"
                    AppLog.pictures.note("${photo.fileName}: drawn by LightCraft ($why): ${if (it == null) "no picture" else "done"} in $took ms ($opened ms waiting for the library)")
                }
            } ?: fetchedPicture(photo)
        }
    }

    /**
     * A Shutterkeep photo's picture fetched now its tile is on screen (after a moment, so a fast
     * scroll past doesn't fetch every tile); one that didn't come is tried again while it is shown.
     */
    private suspend fun fetchedPicture(photo: PhotoInfo): ImageBitmap? {
        val app = getApplication<Application>()
        val id = photo.id.toLong()
        withContext(tileReads) { cloudPreview(photo) }?.let { return it }
        var wait = ASK_PICTURE_AFTER_MS
        repeat(ASK_PICTURE_TIMES) {
            delay(wait)
            if (CloudLibrary.pictureNow(app, id)) return withContext(tileReads) { cloudPreview(photo) }
            if (CloudLibrary.hasNoPicture(app, id)) {
                AppLog.pictures.note("${photo.fileName}: not asked again (its file holds no picture, or it isn't a library photo)")
                return null
            }
            wait = maxOf(wait * 2, 2_000L)
        }
        AppLog.pictures.note("${photo.fileName}: given up after $ASK_PICTURE_TIMES tries")
        return null
    }

    /** Small pictures (≤ 160 px) of Shutterkeep photos, shown until their preview is here. */
    val smalls = BitmapCache(16 * 1024 * 1024)

    fun peekSmall(photo: PhotoInfo): ImageBitmap? = smalls.peek(photo.id.toString())

    /**
     * The small picture of a Shutterkeep photo whose preview isn't on the phone yet (null: it has
     * its preview, or no small picture): the grid shows it at once while the preview comes.
     */
    suspend fun smallPicture(photo: PhotoInfo): ImageBitmap? = withContext(Dispatchers.IO) {
        val app = getApplication<Application>()
        val r = CloudLibrary.records(app).forPhoto(photo.id.toLong())?.takeIf { !it.local } ?: return@withContext null
        if (CloudLibrary.previewFile(app, r.entry).isFile) return@withContext null
        val f = CloudLibrary.smallFile(app, r.entry)
        if (!f.isFile) return@withContext null
        smalls.load(photo.id.toString()) { runCatching { BitmapFactory.decodeFile(f.path, TileStore.opaque())?.asImageBitmap() }.getOrNull() }
    }

    /**
     * The small picture of a Shutterkeep photo with none on the phone, fetched because its tile is
     * on screen: it comes with those of the photos around it, so the whole grid fills at once.
     */
    suspend fun fetchedSmall(photo: PhotoInfo): ImageBitmap? {
        val app = getApplication<Application>()
        if (!withContext(tileReads) { CloudLibrary.cloudOnly(app, photo.id.toLong()) }) return null
        delay(ASK_PICTURE_AFTER_MS)
        if (!CloudLibrary.smallNow(app, photo.id.toLong())) return null
        return smallPicture(photo)
    }

    /** A Shutterkeep photo whose original isn't on the phone: its preview from the library, as the grid shows it. */
    private fun cloudPreview(photo: PhotoInfo): ImageBitmap? {
        val app = getApplication<Application>()
        val r = CloudLibrary.records(app).forPhoto(photo.id.toLong())?.takeIf { !it.local } ?: return null
        val f = CloudLibrary.previewFile(app, r.entry)
        if (!f.isFile) return null
        return runCatching { BitmapFactory.decodeFile(f.path, TileStore.opaque())?.asImageBitmap() }.getOrNull()
            .also { if (it == null) AppLog.pictures.note("${photo.fileName}: its picture is here (${f.length()} bytes) but can't be shown") }
    }

    // ------------------------------------------------------------------ Shutterkeep library

    /** The original being fetched from Shutterkeep before its photo opens (null: none). */
    var cloudDownload by mutableStateOf<CloudDownload?>(null)
        private set

    /** Bumped when Shutterkeep previews arrive: grid cells without a picture ask again. */
    var previewVersion by mutableIntStateOf(0)
        private set
    private var cloudJob: Job? = null

    /**
     * Bring the photos of the library Shutterkeep manages into LightCraft's (new ones listed with
     * their previews, gone ones taken out): at most every few minutes unless [force]d.
     */
    fun refreshShutterkeep(force: Boolean = false) {
        if (engine == null) return
        val app = getApplication<Application>()
        if (!Shutterkeep.linked(app)) return
        CloudLibrary.busy = { setOfNotNull(editor?.photoId?.toLong()) }
        // the refresh's changes shown as they come, while this screen lives
        if (libraryWatch?.isActive != true) {
            libraryWatch = viewModelScope.launch {
                // a large library changes often while it is read in: the photo list (84,000 photos)
                // is rebuilt at most every few seconds, not on every batch, so the app stays smooth
                CloudLibrary.changes().drop(1).conflate().collect {
                    withContext(Dispatchers.Main) {
                        previewVersion++
                        refreshPhotos()
                    }
                    delay(LIBRARY_REFRESH_GAP_MS)
                }
            }
        }
        // foreground work: it goes on when the screen locks or LightCraft is in the background
        ImportWorker.start(app, force)
    }

    private var libraryWatch: Job? = null

    /** Fetch [p]'s original from Shutterkeep, then [then] with its info as the engine now has it. */
    private fun downloadThen(e: Engine, p: PhotoInfo, then: (PhotoInfo) -> Unit) {
        if (cloudJob?.isActive == true) return
        val app = getApplication<Application>()
        cloudDownload = CloudDownload(p.id, p.fileName, 0, 0)
        cloudJob = viewModelScope.launch {
            var shown = 0L
            val result = runCatching {
                CloudLibrary.download(app, e, p.id.toLong()) { done, total ->
                    val now = System.currentTimeMillis()
                    if (now - shown >= 150 || done == total) {
                        shown = now
                        viewModelScope.launch(Dispatchers.Main) {
                            if (cloudDownload?.photo == p.id) cloudDownload = CloudDownload(p.id, p.fileName, done, total)
                        }
                    }
                }
            }
            cloudDownload = null
            result
                .onSuccess {
                    thumbnails.remove(thumbnailKey(p))
                    refreshPhotos()
                    then(photoInfo(p.id) ?: p)
                }
                .onFailure { if (it !is CancellationException) say("Can't open ${p.fileName}: ${it.message}") }
        }
    }

    /**
     * Queue the edits of library photos (among [only], null: all) that changed since they were
     * last shared, for LightCraft on the user's other devices.
     */
    fun shareEdits(only: Collection<ULong>? = null) {
        val e = engine ?: return
        val app = getApplication<Application>()
        if (!Shutterkeep.linked(app)) return
        viewModelScope.launch { runCatching { EditSync.collect(app, e, only?.map { it.toLong() }) } }
    }

    private var editWatch: Job? = null

    /** While [ed]'s photo, a library photo, is open: its edit is shared once it has settled for a few seconds. */
    private fun watchEdits(ed: EditorState) {
        editWatch?.cancel()
        val e = engine ?: return
        val app = getApplication<Application>()
        if (!Shutterkeep.linked(app) || CloudLibrary.records(app).forPhoto(ed.photoId.toLong()) == null) return
        editWatch = viewModelScope.launch {
            var last: ULong? = null
            while (editor === ed) {
                delay(4_000)
                if (editor !== ed) break
                val hash = photoInfo(ed.photoId)?.settingsHash
                // unchanged for a whole tick: settled
                if (hash != null && hash == last) runCatching { EditSync.collect(app, e, listOf(ed.photoId.toLong())) }
                last = hash
            }
        }
    }

    fun cancelCloudDownload() {
        cloudJob?.cancel()
        cloudJob = null
        cloudDownload = null
    }

    /**
     * [ed]'s photo is edited from its preview: fetch the largest preview its file embeds (a few
     * seconds), then its original (the progress ring), used once it is here and full quality is
     * asked for.
     */
    private fun startCloud(e: Engine, ed: EditorState) {
        val app = getApplication<Application>()
        val id = ed.photoId.toLong()
        val c = CloudOriginal()
        ed.cloud = c
        c.job = viewModelScope.launch {
            val larger = runCatching { CloudLibrary.largeProxy(app, e, id) }
                .onFailure { if (it !is CancellationException) Log.w(TAG, "no larger preview of ${ed.info.fileName}", it) }
                .getOrDefault(false)
            if (larger && editor === ed && ed.cloud === c) {
                photoInfo(ed.photoId)?.let { ed.info = it }
                requestView()
                requestDetail()
            }
            var shown = 0L
            runCatching {
                CloudLibrary.fetch(app, e, id) { done, total ->
                    val now = System.currentTimeMillis()
                    if (now - shown >= 150 || done == total) {
                        shown = now
                        viewModelScope.launch(Dispatchers.Main) {
                            c.done = done
                            c.total = total
                        }
                    }
                }
            }
                .onSuccess {
                    c.ready = true
                    c.done = c.total
                    if (c.full && editor === ed) viewModelScope.launch { runCatching { installOriginal(e, ed) } }
                }
                .onFailure { if (it !is CancellationException) c.failed = it.message ?: "download failed" }
        }
    }

    /**
     * The switch between [ed]'s preview and full quality (its original: downloaded, then read once,
     * a moment for a large raw). Off again before the original is here keeps the preview.
     */
    fun setFullQuality(on: Boolean) {
        val ed = editor ?: return
        val c = ed.cloud ?: return
        val e = engine ?: return
        c.full = on
        if (!on) return
        if (c.failed != null && c.job?.isActive != true) {
            // try the download again
            ed.cloud = null
            startCloud(e, ed)
            ed.cloud?.full = true
            return
        }
        if (c.ready) viewModelScope.launch { runCatching { installOriginal(e, ed) }.onFailure { say("Can't read ${ed.info.fileName}: ${it.message}") } }
    }

    /** [ed]'s downloaded original takes its preview's place: the view shows the original with the same edits. */
    private suspend fun installOriginal(e: Engine, ed: EditorState) {
        val c = ed.cloud ?: return
        c.installing.withLock {
            if (ed.cloud !== c) return
            CloudLibrary.install(getApplication(), e, ed.photoId.toLong())
            ed.cloud = null
            val snap = runCatching { e.command { snapshot(ed.photoId) } }.getOrNull()
            if (editor === ed) {
                snap?.let { ed.update(it) }
                noise.poke(ed, retry = true)
                ed.detail = null
                requestView()
                requestDetail()
            }
            // what was removed on the preview, before anyone exports it
            remover.sharpen(e, ed)
            refreshPhotos()
        }
    }

    /** Before an export of [ed]'s photo: its original, waited for (the ring shows how far it is). */
    private suspend fun awaitOriginal(e: Engine, ed: EditorState) {
        val c = ed.cloud ?: return
        c.full = true
        if (!c.ready && c.job?.isActive != true) {
            setFullQuality(true)
        }
        (ed.cloud ?: return).job?.join()
        val now = ed.cloud ?: return
        if (!now.ready) throw IllegalStateException(now.failed ?: "the original isn't downloaded")
        installOriginal(e, ed)
    }

    /**
     * The editor leaves [ed]'s photo: an original already downloaded is used from now on (in the
     * background); one still downloading is let go, to start again when the photo is opened again.
     */
    private fun leaveCloud(e: Engine, ed: EditorState) {
        if (ed.objects.job?.isActive == true) ed.objects.job?.cancel()
        val c = ed.cloud ?: return
        if (c.ready) {
            viewModelScope.launch {
                runCatching { installOriginal(e, ed) }
                thumbnails.remove(thumbnailKey(ed.info))
                refreshPhotos()
            }
        } else {
            c.job?.cancel()
            ed.cloud = null
        }
    }

    /** Photos among [ids] whose originals are still in Shutterkeep, not on the phone. */
    private fun cloudOnly(ids: Collection<ULong>): List<ULong> {
        val app = getApplication<Application>()
        return ids.filter { CloudLibrary.cloudOnly(app, it.toLong()) }
    }

    fun presetKey(p: PhotoInfo, preset: String) = "preset:${p.id}:${p.settingsHash}:$preset"

    fun profileKey(p: PhotoInfo, profile: String) = "profile:${p.id}:${p.settingsHash}:$profile"

    fun peekLook(key: String): ImageBitmap? = looks.peek(key)

    /** Photo [photo] with preset [preset] applied, as the preset browser shows it; [on]: on these edits of it, not today's. */
    suspend fun presetPreview(photo: PhotoInfo, preset: String, on: String? = null): ImageBitmap? {
        val e = engine ?: return null
        return looks.load(presetKey(photo, preset)) {
            withContext(e.looks) {
                runCatching {
                    (if (on == null) e.session.renderPresetThumbnail(photo.id, preset, LOOK_EDGE.toUInt()) else e.session.renderPresetThumbnailOn(photo.id, preset, on, LOOK_EDGE.toUInt())).toImageBitmap()
                }.getOrNull()
            }
        }
    }

    /** The edited photo with profile [profile] instead of its own. */
    suspend fun profilePreview(photo: PhotoInfo, profile: String): ImageBitmap? {
        val e = engine ?: return null
        return looks.load(profileKey(photo, profile)) {
            withContext(e.looks) {
                runCatching { e.session.renderProfileThumbnail(photo.id, profile, LOOK_EDGE.toUInt()).toImageBitmap() }.getOrNull()
            }
        }
    }

    // ------------------------------------------------------------------ library

    /** Import picked or shared documents: copied next to the library, then moved into it. */
    fun importUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        importFiles { e -> PhotoFiles.stage(getApplication(), uris, e.stagingDir) }
    }

    /**
     * Profiles picked from the phone's files (`.cube` looks, or zips of them): copied into the
     * library's profiles (the engine's `profile.import`), each in its group, then listed.
     */
    fun importProfiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val e = lightcraft.engine.await().getOrNull() ?: return@launch
            val dir = File(getApplication<Application>().cacheDir, "profile-import")
            val result = runCatching {
                val files = withContext(Dispatchers.IO) { PhotoFiles.stage(getApplication(), uris, dir) }
                if (files.isEmpty()) error("the selected files couldn't be read")
                try {
                    JSONObject(e.command { execute("profile.import", JSONObject().put("paths", JSONArray(files.map { it.absolutePath })).toString()) })
                } finally {
                    withContext(Dispatchers.IO) { files.forEach { it.delete() } }
                }
            }
            result.onSuccess { r ->
                runCatching { e.command { profiles() } }.onSuccess { profiles = it }
                val done = r.optJSONArray("imported")?.length() ?: 0
                val failed = r.optJSONArray("failed")?.length() ?: 0
                say(
                    when {
                        done == 0 -> "No profiles imported: the files aren't .cube looks"
                        failed > 0 -> "Imported ${plural(done, "profile")}; $failed couldn't be read"
                        else -> "Imported ${plural(done, "profile")}"
                    },
                )
            }.onFailure { say("Import failed: ${it.message}") }
        }
    }

    /** What the presets just imported had that LightCraft can't do (empty: nothing to tell). */
    var importGaps by mutableStateOf<List<PresetGap>>(emptyList())

    /** Import Presets: preset files (and zips and folders of them) staged and read in, in their own groups. */
    fun importPresets(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val e = lightcraft.engine.await().getOrNull() ?: return@launch
            val dir = File(getApplication<Application>().cacheDir, "preset-import")
            val result = runCatching {
                val files = withContext(Dispatchers.IO) { PhotoFiles.stage(getApplication(), uris, dir) }
                if (files.isEmpty()) error("the selected files couldn't be read")
                try {
                    JSONObject(e.command { execute("preset.import", JSONObject().put("paths", JSONArray(files.map { it.absolutePath })).toString()) })
                } finally {
                    withContext(Dispatchers.IO) { files.forEach { it.delete() } }
                }
            }
            result.onSuccess { r ->
                runCatching { e.command { presets() } }.onSuccess { presets = it }
                val done = r.optJSONArray("imported")?.length() ?: 0
                val failed = r.optJSONArray("failed")?.length() ?: 0
                importGaps = PresetGaps.of(r)
                say(
                    when {
                        done == 0 && failed == 0 && r.optInt("skipped") > 0 -> "You already have these presets"
                        done == 0 -> "No presets imported: the files aren't presets"
                        failed > 0 -> "Imported ${plural(done, "preset")}; $failed couldn't be read"
                        else -> "Imported ${plural(done, "preset")}"
                    },
                )
            }.onFailure { say("Import failed: ${it.message}") }
        }
    }

    /** A preset command (`preset.update`, `.rename`, `.move`, `.delete`), then the presets read again. */
    private fun presetCommand(command: String, params: JSONObject, done: String? = null) {
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute(command, params.toString()); presets() } }
                .onSuccess {
                    presets = it
                    done?.let { text -> say(text) }
                }
                .onFailure { say(it.message) }
        }
    }

    fun updatePreset(id: String) = presetCommand("preset.update", JSONObject().put("id", id), "Preset updated")

    fun renamePreset(id: String, name: String) {
        if (name.isNotBlank()) presetCommand("preset.rename", JSONObject().put("id", id).put("name", name.trim()))
    }

    fun movePreset(id: String, group: String) {
        if (group.isNotBlank()) presetCommand("preset.move", JSONObject().put("id", id).put("group", group.trim()))
    }

    fun deletePreset(id: String) = presetCommand("preset.delete", JSONObject().put("id", id), "Preset deleted")

    private fun plural(n: Int, word: String) = if (n == 1) "1 $word" else "$n ${word}s"

    /** A photo the camera app has just written to [file] (one of ours): moved into the library. */
    fun importShot(file: File) = importFiles { listOf(file) }

    /** The Gallery tab's photos chosen in select mode (the tab's own choice, by the gallery's ids). */
    var deviceSelected by mutableStateOf<Set<Long>>(emptySet())
        private set

    /** A long press on a gallery photo: select mode, with it chosen. */
    fun startDeviceSelecting(p: DevicePhoto) {
        selecting = true
        deviceSelected = setOf(p.id)
    }

    /** Exactly [ids] of the gallery's photos chosen (a finger dragged across the grid). */
    fun chooseDevice(ids: Set<Long>) {
        selecting = true
        deviceSelected = ids
    }

    fun toggleDevice(p: DevicePhoto) {
        deviceSelected = if (p.id in deviceSelected) deviceSelected - p.id else deviceSelected + p.id
    }

    /** Select every gallery photo shown (the select bar's overflow). */
    fun selectAllDevice() {
        selecting = true
        deviceSelected = shownDevicePhotos.map { it.id }.toSet()
    }

    fun selectNoDevice() {
        deviceSelected = emptySet()
    }

    /** A heading tapped while choosing: its photos chosen, or (all of them chosen) not. */
    fun toggleDeviceGroup(photos: List<DevicePhoto>) {
        val ids = photos.map { it.id }.toSet()
        deviceSelected = if (deviceSelected.containsAll(ids)) deviceSelected - ids else deviceSelected + ids
    }

    /** Grid Settings' Select: select mode with nothing chosen yet. */
    fun startDeviceSelectingNone() {
        selecting = true
        deviceSelected = emptySet()
    }

    private fun chosenDevicePhotos() = shownDevicePhotos.filter { it.id in deviceSelected }

    /** Whether Import asks where to (the library, or an album too): only once the library has an album. */
    val importAsksAlbum: Boolean get() = overview?.albums.orEmpty().any { !it.smart && !it.folder }

    /** Select mode's Import on the Gallery tab: the chosen photos into the library (and into [album]). */
    fun importDeviceSelected(album: AlbumInfo? = null) = importDevice(chosenDevicePhotos()) { album?.id }

    /** Import into a new album named [name]: the photos first (and the duplicate question), then the album. */
    fun importDeviceSelectedToNewAlbum(name: String) {
        if (name.isBlank()) return
        importDevice(chosenDevicePhotos()) { e ->
            val made = runCatching { JSONObject(e.command { execute("album.create", JSONObject().put("name", name.trim()).toString()) }).optLong("id", -1L) }.getOrDefault(-1L)
            if (made < 0) {
                say("The album couldn't be made")
                null
            } else {
                made.toULong()
            }
        }
    }

    /** The question Import asks when some chosen photos are in the library already: those photos, and whether all are. */
    class DuplicateQuestion(val photos: List<DevicePhoto>, val all: Boolean, val answer: (Boolean?) -> Unit)

    var duplicateQuestion by mutableStateOf<DuplicateQuestion?>(null)
        private set

    /**
     * Import [photos] from the gallery: each is copied in; any the library has already (the same
     * file) are asked about once for all: import them as photos of their own, skip them (and import
     * the rest), or (when every one is) cancel. Then into the album [album] gives, if any.
     */
    private fun importDevice(photos: List<DevicePhoto>, album: suspend (Engine) -> ULong?) {
        if (photos.isEmpty() || importing) return
        endSelecting()
        viewModelScope.launch {
            val e = lightcraft.engine.await().getOrNull() ?: return@launch
            importing = true
            val staged = withContext(Dispatchers.IO) {
                photos.mapNotNull { p -> PhotoFiles.stage(getApplication(), listOf(p.uri), e.stagingDir).firstOrNull()?.let { p to it } }
            }
            // the copies the library has already (by content), by file name (each copy's is its own)
            val same = runCatching {
                val r = JSONObject(e.command { execute("library.importPreview", JSONObject().put("paths", JSONArray(staged.map { it.second.absolutePath })).toString()) })
                val c = r.optJSONArray("candidates") ?: JSONArray()
                (0 until c.length()).mapNotNull { i -> c.optJSONObject(i)?.takeIf { it.has("duplicate") }?.optString("path")?.let { File(it).name } }.toSet()
            }.getOrDefault(emptySet())
            importing = false
            val dups = staged.filter { it.second.name in same }
            val take: Boolean? = if (dups.isEmpty()) {
                false
            } else {
                kotlinx.coroutines.suspendCancellableCoroutine { k -> duplicateQuestion = DuplicateQuestion(dups.map { it.first }, dups.size == staged.size) { a -> if (k.isActive) k.resumeWith(Result.success(a)) } }
            }
            duplicateQuestion = null
            val files = when (take) {
                null -> emptyList()
                true -> staged.map { it.second }
                false -> staged.filter { it.second.name !in same }.map { it.second }
            }
            withContext(Dispatchers.IO) { (staged.map { it.second } - files.toSet()).forEach { it.delete() } }
            if (staged.isEmpty()) say("Import failed: the selected files couldn't be read")
            if (files.isEmpty()) return@launch
            importFiles(album(e), duplicates = take == true) { files }
        }
    }

    /** Select mode's Share on the Gallery tab: the chosen photos as they are, to one share sheet. */
    fun shareDeviceSelected() {
        val uris = chosenDevicePhotos().map { it.uri }
        if (uris.isEmpty()) return
        runCatching { PhotoFiles.shareMany(getApplication(), uris, "image/*") }.onFailure { say(it.message) }
    }

    /** Delete from the gallery without asking first (the question's "Don't ask again"), kept between launches. */
    var deviceDeleteUnasked by mutableStateOf(prefs.getBoolean("deviceDeleteUnasked", false))
        private set

    fun stopAskingBeforeDelete(on: Boolean) {
        deviceDeleteUnasked = on
        prefs.edit().putBoolean("deviceDeleteUnasked", on).apply()
    }

    /**
     * Deleting gallery photos: the photos, cut into the batches the system is asked about (up to
     * [DELETE_BATCH] each; Android 10 asks about each photo it won't let go of), how far it got, and
     * (once over) the outcome.
     */
    class DeviceDeletion(val uris: List<Uri>, val batches: List<List<Uri>>) {
        var batch by mutableIntStateOf(0)
        /** Answers so far (each asks for the next request). */
        var answers by mutableIntStateOf(0)
        /** Android 10: the photo of the batch the system is asking about. */
        var pending: Uri? = null
        var stopped by mutableStateOf(false)
        var finishing = false
        var done by mutableStateOf(false)
        var deleted by mutableIntStateOf(0)
    }

    var deviceDeletion by mutableStateOf<DeviceDeletion?>(null)
        private set

    /** Select mode's Delete on the Gallery tab (after its question, unless that's turned off): the chosen photos, batch by batch. */
    fun startDeviceDelete() {
        val uris = chosenDevicePhotos().map { it.uri }
        if (uris.isEmpty()) return
        deviceDeletion = DeviceDeletion(uris, uris.chunked(DELETE_BATCH))
    }

    /** The system's request for the deletion's next batch (null: nothing to ask; the deletion moves on by itself). */
    fun nextDeleteRequest(): android.content.IntentSender? {
        val d = deviceDeletion ?: return null
        val resolver = getApplication<Application>().contentResolver
        while (!d.finishing) {
            val batch = d.batches.getOrNull(d.batch) ?: return finishDelete(d)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                return runCatching { android.provider.MediaStore.createDeleteRequest(resolver, batch).intentSender }.getOrElse {
                    d.batch++
                    null
                } ?: continue
            }
            // Android 10: one by one, asking the person about each the system won't let go of
            var asked: android.content.IntentSender? = null
            for (uri in batch.dropWhile { d.pending != null && it != d.pending }) {
                try {
                    resolver.delete(uri, null, null)
                } catch (x: android.app.RecoverableSecurityException) {
                    d.pending = uri
                    asked = x.userAction.actionIntent.intentSender
                    break
                } catch (_: Exception) {
                }
            }
            if (asked != null) return asked
            d.pending = null
            d.batch++
        }
        return null
    }

    /** The system's answer about the current batch: on to the next, or (refused) stop there. */
    fun deleteBatchAnswered(ok: Boolean) {
        val d = deviceDeletion ?: return
        d.answers++
        if (!ok) {
            d.stopped = true
            finishDelete(d)
            return
        }
        // Android 10: the photo asked about may go now; the batch goes on from it
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        d.batch++
    }

    private fun finishDelete(d: DeviceDeletion): android.content.IntentSender? {
        if (d.finishing) return null
        d.finishing = true
        val resolver = getApplication<Application>().contentResolver
        viewModelScope.launch {
            // what's gone is what the gallery no longer has
            d.deleted = withContext(Dispatchers.IO) {
                d.uris.count { uri -> runCatching { resolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns._ID), null, null, null)?.use { it.count == 0 } ?: true }.getOrDefault(false) }
            }
            d.done = true
            if (d.deleted > 0) endSelecting()
            refreshDevice()
        }
        return null
    }

    fun closeDeviceDeletion() {
        deviceDeletion = null
    }

    /** Open a photo picked with another app (or the system's picker) from the Gallery tab's folders, as a gallery photo. */
    fun openPickedPhoto(uri: Uri) {
        val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "photo"
        openDevicePhoto(DevicePhoto(-1L, uri, name, System.currentTimeMillis(), 1.0, ""))
    }

    /** Something to tell the person, from outside the view model (the camera couldn't open, say). */
    fun tell(text: String) = say(text)

    private fun importFiles(album: ULong? = null, duplicates: Boolean = false, stage: (Engine) -> List<File>) {
        viewModelScope.launch {
            val e = lightcraft.engine.await().getOrNull() ?: return@launch
            importing = true
            val result = runCatching {
                val files = withContext(Dispatchers.IO) { stage(e) }
                if (files.isEmpty()) error("the selected files couldn't be read")
                try {
                    e.command { `import`(files.map { it.absolutePath }, true, duplicates) }
                } finally {
                    // duplicates and failures stay where they were copied: tidy up
                    withContext(Dispatchers.IO) { files.forEach { it.delete() } }
                }
            }
            // into the album too: the new photos and the ones the library already had
            val added = result.getOrNull()?.let { r -> (r.imported + r.existing).distinct() }.orEmpty()
            if (album != null && added.isNotEmpty()) {
                val ids = JSONArray(added.map { it.toLong() })
                runCatching {
                    e.command {
                        execute("library.select", JSONObject().put("ids", ids).toString())
                        execute("album.addPhotos", JSONObject().put("id", album.toLong()).put("ids", ids).toString())
                    }
                }.onFailure { say(it.message) }
            }
            importing = false
            refreshPhotos()
            result.onSuccess { r ->
                val name = album?.let { id -> overview?.albums?.firstOrNull { it.id == id }?.name }
                say(importSummary(r) + (name?.let { " into $it" } ?: ""))
            }.onFailure { say("Import failed: ${it.message}") }
        }
    }

    // ------------------------------------------------------------------ slideshow

    /** The slideshow's photo (an index into [photos]), or null when it isn't running; what it shows. */
    var slideshow by mutableStateOf<Int?>(null)
        private set
    var slideshowImage by mutableStateOf<ImageBitmap?>(null)
        private set
    private var slideSize = IntSize.Zero

    /** The grid's photos full screen, from the first (more › slideshow), or from [photo] (the editor's Start Slideshow). */
    fun startSlideshow(photo: ULong? = null) {
        if (photos.isEmpty()) return
        endSelecting()
        val first = photo?.let(::placeOf)?.takeIf { it >= 0 } ?: 0
        slideshowImage = null
        slideshow = first
        showSlide(first)
    }

    fun stopSlideshow() {
        slideshow = null
        slideshowImage = null
    }

    /** The next (+1) or previous (−1) photo, wrapping. */
    fun stepSlideshow(step: Int) {
        val i = slideshow ?: return
        val n = photos.size
        if (n == 0) return stopSlideshow()
        val next = ((i + step) % n + n) % n
        slideshow = next
        showSlide(next)
    }

    fun onSlideshowSize(size: IntSize) {
        if (size == slideSize) return
        slideSize = size
        slideshow?.let { showSlide(it) }
    }

    /** Photo [i]: its grid thumbnail at once, then its render at the screen's size; the next one rendered ahead. */
    private fun showSlide(i: Int) {
        val e = engine ?: return
        val p = photos.getOrNull(i) ?: return
        thumbnails.peek(thumbnailKey(p))?.let { slideshowImage = it }
        val size = slideSize.takeIf { it.width > 0 && it.height > 0 } ?: return
        viewModelScope.launch {
            val img = withContext(e.viewRenders) {
                runCatching { e.session.renderView(p.id, size.width.toUInt(), size.height.toUInt(), false, false, null).toImageBitmap() }.getOrNull()
            }
            if (slideshow == i && img != null) slideshowImage = img
            photos.getOrNull((i + 1) % photos.size)?.let { n ->
                launch(e.prefetch) { runCatching { e.session.prefetchView(n.id, size.width.toUInt(), size.height.toUInt()) } }
            }
        }
    }

    // ------------------------------------------------------------------ the phone's gallery

    /** A tap on a tab or on one of Library's two pages: its first page (Photos: all photos, as they were filtered). */
    fun showHomeTab(tab: String) {
        endSelecting()
        choosing = null
        // (again: to the top of its list)
        if (tab != "settings" && tab != "edits" && homeTab == tab && view.isLibrary && !phoneFolderOpen) toTop++
        phoneFolderOpen = false
        if (!view.isLibrary) showView(LibraryView.ALL)
        putTab(tab)
        if (tab == "albums" && albumsPage == "phone") refreshDevice()
    }

    /** Counts the taps on the Photos tab while it was on show: the photos go to their top. */
    var toTop by mutableIntStateOf(0)
        private set

    private fun putTab(tab: String) {
        if (tab == homeTab) return
        homeTab = tab
        if (tab == "photos" || tab == "albums") lastPage = tab
        prefs.edit().putString("homeTab", tab).putString("libraryPage", lastPage).apply()
    }

    /** Back from a trip or an album: to the albums (beside the photos on a wide window: to all photos). */
    fun closeAlbum() {
        endSelecting()
        val tab = homeTab
        showView(LibraryView.ALL)
        putTab(tab)
    }

    /** All photos under one of the chips (the Edits tab's See all). */
    fun showQuick(q: QuickFilter?) {
        showView(LibraryView.ALL)
        updateFilter(filter.copy(text = "").with(q))
    }

    fun showDeviceAlbum(album: String?) {
        deviceAlbum = album
    }

    /** Read the gallery again: when the tab shows, after the permission changes, back in the app. */
    fun refreshDevice() {
        val app = getApplication<Application>()
        val access = DeviceMedia.access(app)
        deviceAccess = access
        if (access == DeviceAccess.NONE) {
            devicePhotos = emptyList()
            return
        }
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) { runCatching { DeviceMedia.load(app) }.getOrDefault(emptyList()) }
            devicePhotos = list
            if (deviceAlbum != null && list.none { it.album == deviceAlbum }) deviceAlbum = null
        }
    }

    fun peekDeviceThumbnail(p: DevicePhoto): ImageBitmap? = deviceThumbs.peek("${p.id}")

    suspend fun deviceThumbnail(p: DevicePhoto): ImageBitmap? =
        deviceThumbs.load("${p.id}") { withContext(Dispatchers.IO) { DeviceMedia.thumbnail(getApplication(), p, THUMB_EDGE)?.asImageBitmap() } }

    /**
     * Open a photo of the phone's gallery in the editor. LightCraft edits what's in its library, so
     * a copy goes in first (opened again, the same copy is found); left untouched, that copy is
     * taken out again, as the reference app keeps a gallery photo only once it's edited.
     */
    fun openDevicePhoto(p: DevicePhoto) {
        val e = engine ?: return
        if (importing) return
        viewModelScope.launch {
            importing = true
            val result = runCatching {
                val files = withContext(Dispatchers.IO) { PhotoFiles.stage(getApplication(), listOf(p.uri), e.stagingDir) }
                if (files.isEmpty()) error("it couldn't be read")
                try {
                    e.command { `import`(files.map { it.absolutePath }, true, false) }
                } finally {
                    withContext(Dispatchers.IO) { files.forEach { it.delete() } }
                }
            }
            importing = false
            val report = result.getOrElse {
                say("Can't open ${p.name}: ${it.message}")
                return@launch
            }
            val added = report.imported.firstOrNull()
            val id = added ?: report.existing.firstOrNull()
            if (id == null) {
                say("Can't open ${p.name}: ${report.failed.firstOrNull() ?: "LightCraft can't read it"}")
                return@launch
            }
            refreshPhotos()
            val info = runCatching { e.command { photo(id) } }.getOrNull() ?: return@launch
            openEditor(info, DeviceOrigin(p, added != null))
        }
    }

    /**
     * A photo another app opened or edited with LightCraft: into the editor as a gallery photo is (a
     * copy goes into the library, taken out again if it's left untouched), once the engine is up.
     */
    fun openSharedPhoto(uri: Uri) {
        viewModelScope.launch {
            lightcraft.engine.await().getOrNull() ?: return@launch
            // the view model takes the engine a moment after it's up
            repeat(100) { if (engine == null) kotlinx.coroutines.delay(50) }
            val name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "photo"
            openDevicePhoto(DevicePhoto(-1L, uri, name, System.currentTimeMillis(), 1.0, ""))
        }
    }

    private var openingEntry: Job? = null

    /**
     * Shutterkeep's "Edit in LightCraft": library photo [entry] into the editor, once the engine is
     * up. [entry] comes from another app, so it is only looked up among the photos LightCraft has
     * from the library; one that isn't here yet (just added or merged) is brought in first.
     */
    fun openLibraryPhoto(entry: String) {
        openingEntry?.cancel()
        openingEntry = viewModelScope.launch {
            lightcraft.engine.await().getOrNull() ?: return@launch
            repeat(100) { if (engine == null) delay(50) }
            val e = engine ?: return@launch
            val app = getApplication<Application>()
            if (!Shutterkeep.linked(app)) {
                say("Link LightCraft to Shutterkeep first: Settings › Shutterkeep")
                return@launch
            }
            suspend fun here(): PhotoInfo? {
                val r = withContext(Dispatchers.IO) { CloudLibrary.records(app).all()[entry] }?.takeIf { !it.removed } ?: return null
                return runCatching { e.command { photo(r.photo.toULong()) } }.getOrNull()
            }
            var info = here()
            if (info == null) {
                say("Getting this photo from Shutterkeep: it opens in a moment")
                refreshShutterkeep(force = true)
                val until = System.currentTimeMillis() + OPEN_ENTRY_MS
                while (info == null && System.currentTimeMillis() < until) {
                    delay(1_000)
                    // (another photo was opened meanwhile)
                    if (editor != null) return@launch
                    info = here()
                }
                if (info != null) refreshPhotos()
            }
            if (info == null) {
                say("LightCraft doesn't have this photo yet. Try again once it has read the library: tap the line under Photos to see how far it is")
                return@launch
            }
            if (editor?.photoId == info.id) return@launch
            openEditor(info)
        }
    }

    /** Leaving [ed]: a gallery photo's copy that this visit added and that wasn't touched goes again. */
    private suspend fun discardUntouched(ed: EditorState) {
        val origin = ed.device ?: return
        if (!origin.added) return
        val e = engine ?: return
        val info = runCatching { e.command { photo(ed.photoId) } }.getOrNull() ?: return
        if (info.edited || info.rating > 0u || info.flag != PhotoFlag.UNFLAGGED) return
        runCatching { e.command { discardPhoto(ed.photoId) } }
        refreshPhotos()
    }

    /** The Photos tab's filter while an album or trip, which opens unfiltered, is on show. */
    private var photosFilter = LibraryFilter()

    /** Show [v]: all photos (filtered as they were), an album, a trip, a day or Deleted (all of it). */
    fun showView(v: LibraryView, afterLoad: (() -> Unit)? = null) {
        val was = view
        if (was.isLibrary) photosFilter = filter
        view = v
        phoneFolderOpen = false
        // (a trip whose days changed keeps its tab)
        filter = if (v.isLibrary) photosFilter else if (v.key == was.key) filter else LibraryFilter()
        endSelecting()
        if (!v.isLibrary) choosing = null
        if (v.kind != "found") putTab(if (v.isLibrary) "photos" else if (v.session != null) "astro" else "albums")
        viewModelScope.launch {
            applyFilter()
            afterLoad?.invoke()
        }
    }

    /** Out of the search: back to [v] as it was filtered, on the tab it was opened from. */
    fun leaveSearch(v: LibraryView, f: LibraryFilter?, tab: String) {
        showView(v)
        putTab(tab)
        if (f != null && f != filter) updateFilter(f)
    }

    fun updateFilter(f: LibraryFilter) {
        // (what matches is read from its top)
        if (f != filter) toTop++
        filter = f
        viewModelScope.launch { applyFilter() }
    }

    /**
     * The view's list, filtered: from what is listed already when that will do (all photos and the
     * trips and days, which are parts of them), else asked of the engine.
     */
    private suspend fun applyFilter() {
        val want = listKey()
        if (want != listedFor && want == wholeKey && whole.isNotEmpty()) {
            unstacked = whole
            listedFor = want
        }
        if (want == listedFor) makeGrid()
        val e = engine ?: return
        val source = listSource(view).toString()
        val narrow = listFilter(filter)
        val changed = runCatching {
            e.command {
                if (engineList.ifEmpty { wholeKey } == want) false
                else {
                    execute("library.source", source)
                    execute("library.clearFilter", "{}")
                    if (narrow.isNotEmpty()) execute("library.filter", narrow)
                    engineList = want
                    true
                }
            }
        }.onFailure { say(it.message) }.getOrDefault(true)
        if (changed) refreshPhotos()
    }

    /** Sort by [key] (as the engine names it), the newest, latest or most first, or the other way round. */
    fun sortBy(key: String, newest: Boolean) {
        sortKey = key
        newestFirst = newest
        toTop++
        applySort()
    }

    private fun applySort() {
        val e = engine ?: return
        val params = JSONObject().put("key", sortKey).put("ascending", !newestFirst).put("group", "none").toString()
        viewModelScope.launch {
            runCatching { e.command { execute("library.sort", params) } }.onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** A new album named [name], with the selected photos in it when selecting. */
    fun createAlbum(name: String) {
        val e = engine ?: return
        if (name.isBlank()) return
        val ids = selected.toList()
        viewModelScope.launch {
            runCatching {
                e.command {
                    val made = JSONObject(execute("album.create", JSONObject().put("name", name.trim()).toString()))
                    val id = made.optLong("id", -1L)
                    if (ids.isNotEmpty() && id >= 0) {
                        val list = JSONArray(ids.map { it.toLong() })
                        execute("library.select", JSONObject().put("ids", list).toString())
                        execute("album.addPhotos", JSONObject().put("id", id).put("ids", list).toString())
                    }
                }
            }.onSuccess {
                // made from the selection: done with it, as when adding to an album
                if (ids.isNotEmpty()) endSelecting()
                say("Album “${name.trim()}” created")
            }.onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Rename album [a]; the title follows when it's the album on show. */
    fun renameAlbum(a: AlbumInfo, name: String) {
        val e = engine ?: return
        val n = name.trim()
        if (n.isEmpty() || n == a.name) return
        viewModelScope.launch {
            runCatching { e.command { execute("album.rename", JSONObject().put("id", a.id.toLong()).put("name", n).toString()) } }
                .onSuccess { if (view.albumId == a.id) view = LibraryView.album(a.id, n) }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /**
     * Delete album [a] (a folder: with everything in it): the photos stay in the library, and Undo
     * brings it all back. When the album on show goes, the view goes to all photos.
     */
    fun deleteAlbum(a: AlbumInfo) {
        val e = engine ?: return
        val gone = albumTree(a.id)
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("album.delete", JSONObject().put("id", a.id.toLong()).put("contents", a.folder).toString())
                    historyDepth()
                }
            }
                .onSuccess { depth ->
                    if (view.albumId in gone) showView(LibraryView.ALL)
                    sayUndoable("Deleted “${a.name}”", depth)
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** The open photo's metadata for Info and rating (null until read). */
    var photoMeta by mutableStateOf<PhotoMeta?>(null)
        private set

    /** The library's import defaults (`library.preferences ▸ import`): a raw preset, a copyright; null until read. */
    var importDefaults by mutableStateOf<JSONObject?>(null)
        private set

    fun loadImportDefaults() = importPreferences(JSONObject())

    /** Change the import defaults: [import] holds what changes (`rawPreset`: an id or `default`, `copyright`). */
    fun changeImportDefaults(import: JSONObject) = importPreferences(JSONObject().put("import", import))

    private fun importPreferences(params: JSONObject) {
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { JSONObject(e.command { execute("library.preferences", params.toString()) }) }
                .onSuccess { importDefaults = it.optJSONObject("import") ?: JSONObject() }
                .onFailure { say(it.message) }
        }
    }

    /** The photo [photoMeta] is of. */
    var photoMetaOf by mutableStateOf<ULong?>(null)
        private set

    /** Which of File Info's five sets of lines shows (a tap on it goes to the next), kept between launches. */
    var fileInfoVariant by mutableStateOf(prefs.getInt("fileInfoVariant", 0).coerceIn(0, 4))
        private set

    fun nextFileInfo() {
        fileInfoVariant = (fileInfoVariant + 1) % 5
        prefs.edit().putInt("fileInfoVariant", fileInfoVariant).apply()
    }

    fun loadPhotoMeta() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute("photo.inspect", JSONObject().put("id", ed.photoId.toLong()).toString()) } }
                .onSuccess { json ->
                    if (editor === ed) {
                        photoMeta = parsePhotoMeta(json)
                        photoMetaOf = ed.photoId
                    }
                }
                .onFailure { say(it.message) }
        }
    }

    /** Info and rating's metadata: the open photo's [field] (`title`, `caption` or `copyright`) set to [value]. */
    fun setPhotoMeta(field: String, value: String) = writePhotoMeta(JSONObject().put(field, value.trim()))

    /** The open photo's keywords replaced by [keywords]. */
    fun setPhotoKeywords(keywords: List<String>) = writePhotoMeta(JSONObject().put("keywords", JSONArray(keywords)))

    private fun writePhotoMeta(params: JSONObject) {
        val ed = editor ?: return
        val e = engine ?: return
        params.put("ids", JSONArray(listOf(ed.photoId.toLong())))
        viewModelScope.launch {
            runCatching { e.command { execute("photo.setMeta", params.toString()) } }
                .onSuccess { loadPhotoMeta() }
                .onFailure { say(it.message) }
        }
    }

    /** Organize: the open photo added to [album] (one undo step). */
    fun addOpenPhotoToAlbum(album: AlbumInfo) {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("album.addPhotos", JSONObject().put("id", album.id.toLong()).put("ids", JSONArray(listOf(ed.photoId.toLong()))).toString())
                    history()
                }
            }
                .onSuccess {
                    ed.history = it
                    say("Added to ${album.name}")
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Organize's Move to album: the open photo out of the album on show and into [album] (one step). */
    fun moveOpenPhotoToAlbum(album: AlbumInfo) {
        val ed = editor ?: return
        val e = engine ?: return
        val from = view.albumId ?: return addOpenPhotoToAlbum(album)
        viewModelScope.launch {
            runCatching {
                e.command {
                    val ids = JSONArray(listOf(ed.photoId.toLong()))
                    beginAdjustment("Move to Album")
                    try {
                        execute("album.addPhotos", JSONObject().put("id", album.id.toLong()).put("ids", ids).toString())
                        execute("album.removePhotos", JSONObject().put("id", from.toLong()).put("ids", ids).toString())
                    } finally {
                        endAdjustment()
                    }
                    history()
                }
            }
                .onSuccess {
                    ed.history = it
                    say("Moved to ${album.name}")
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Album or folder [id] and everything inside it. */
    fun albumTree(id: ULong): Set<ULong> {
        val all = overview?.albums.orEmpty()
        val tree = linkedSetOf(id)
        var i = 0
        while (i < tree.size) {
            val parent = tree.elementAt(i++)
            all.filter { it.parent == parent }.forEach { tree += it.id }
        }
        return tree
    }

    /** The photo in the editor becomes the cover of the album on show. */
    fun useAsAlbumCover() {
        val ed = editor ?: return
        val e = engine ?: return
        val album = view.albumId ?: return
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("album.setCover", JSONObject().put("id", album.toLong()).put("photo", ed.photoId.toLong()).toString())
                    history()
                }
            }
                .onSuccess {
                    ed.history = it
                    say("Album cover set")
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    // select mode

    fun startSelecting(first: ULong? = null) {
        selecting = true
        selected = setOfNotNull(first)
    }

    fun endSelecting() {
        selecting = false
        selected = emptySet()
        deviceSelected = emptySet()
        addTarget = null
    }

    // ------------------------------------------------------------- Shutterkeep trips and day albums

    /** The library's trips and day albums (null: not read yet, or not linked). */
    var skAlbums by mutableStateOf<SkAlbums?>(null)
        private set
    private var skWatch: Job? = null

    /** The trip whose options are open, the day album whose card is open (with the trip it was opened from). */
    var tripMenu by mutableStateOf<SkTrip?>(null)
    var dayMenu by mutableStateOf<Pair<SkDay, SkTrip?>?>(null)
    /** The trip whose days are being picked, or "new" for a new trip; the trip being renamed. */
    var tripDays by mutableStateOf<TripDaysEdit?>(null)
    var tripRename by mutableStateOf<SkTrip?>(null)
    var tripBusy by mutableStateOf(false)
        private set

    /** Follow the library's trips (the albums menu opened); made from the phone's copy at first. */
    fun watchTrips() {
        val app = getApplication<Application>()
        if (!Shutterkeep.linked(app)) return
        if (skWatch?.isActive != true) {
            skWatch = viewModelScope.launch {
                CloudLibrary.albums().collect { a ->
                    skAlbums = a
                    followAstro(a)
                    countTiles()
                    makeDesk()
                    if (a != null) followTripView(a)
                    // (the headings name the trips)
                    makeGrid()
                }
            }
        }
        viewModelScope.launch { CloudLibrary.loadAlbums(app) }
    }

    /** The trip or day on screen, its photos as the trips now have them (gone: back to All photos). */
    private fun followTripView(a: SkAlbums) {
        val v = view
        if (v.kind != "shutterkeep") return
        val trip = v.trip?.let { a.trip(it) }
        val next = when {
            v.session != null -> a.session(v.session)?.let(LibraryView::session)
            v.trip != null && trip == null -> null
            trip != null -> tripView(trip, v.day)
            v.day != null -> a.day(v.day)?.let(::dayView)
            else -> return
        }
        // unchanged (most refreshes): the grid and a selection stay as they are
        if (next == null) closeAlbum() else if (next != v) showView(next)
    }

    private fun tripView(trip: SkTrip, day: String?): LibraryView {
        val d = day?.let { id -> trip.days.firstOrNull { it.album == id } }
        return LibraryView.shutterkeep(trip.name, d?.photos ?: trip.photos, trip = trip.id, day = d?.album)
    }

    private fun dayView(day: SkDay) = LibraryView.shutterkeep(day.label, day.photos, day = day.album)

    /** Show trip [trip] (one of its days when [day] is set). */
    fun showTrip(trip: SkTrip, day: String? = null) = showView(tripView(trip, day))

    fun showDay(day: SkDay) = showView(dayView(day))

    fun showSession(s: SkSession) = showView(LibraryView.session(s))

    /** The Astro session on screen. */
    val shownSession: SkSession? get() = view.session?.let { skAlbums?.session(it) }

    /** There are Astro sessions, so they have a tab (as last known, until the albums are read). */
    var hasAstro by mutableStateOf(prefs.getBoolean("astro", false))
        private set

    private fun followAstro(a: SkAlbums?) {
        val any = a?.sessions?.isNotEmpty() ?: Shutterkeep.linked(getApplication()).let { if (it) return else false }
        if (any == hasAstro) return
        hasAstro = any
        prefs.edit().putBoolean("astro", any).apply()
        if (!any && homeTab == "astro") putTab("photos")
    }

    /** The trip on screen, as the trips now have it. */
    val shownTrip: SkTrip? get() = view.trip?.let { skAlbums?.trip(it) }

    /** Change the trips and save them for every device; [done] says what happened. */
    private fun changeTrips(done: String, change: (com.githin.nikontransfer.cloud.AlbumFolders, com.githin.nikontransfer.cloud.MediaLibrary, java.time.LocalDate, Long) -> Unit) {
        if (tripBusy) return
        tripBusy = true
        viewModelScope.launch {
            runCatching { CloudLibrary.changeTrips(getApplication(), change) }
                .onSuccess { say(done) }
                .onFailure { say("Couldn't save the trips: ${it.message ?: it.javaClass.simpleName}") }
            tripBusy = false
        }
    }

    fun renameTrip(trip: SkTrip, name: String) = changeTrips("Renamed") { f, _, _, now -> f.rename(trip.id, name, now) }

    fun deleteTrip(trip: SkTrip) = changeTrips("Trip deleted. Its photos stay in their day albums.") { f, _, _, now -> f.delete(trip.id, now) }

    /** New photos from Shutterlink (new day albums) join [trip] from today. */
    fun useTripForNew(trip: SkTrip) = changeTrips("New photos go into ${trip.name}") { f, m, today, now ->
        TripFolders.apply(f, TripFolders.Change.Pick(trip.id), today, now, m)
    }

    fun setTripAddsDays(trip: SkTrip, on: Boolean) =
        if (on) useTripForNew(trip) else changeTrips("New days no longer join ${trip.name}") { f, _, _, now -> f.setAddsNewDays(trip.id, false, now) }

    /** [trip] holds the day albums [albums] (added and removed as needed). */
    fun setTripDays(trip: SkTrip, albums: Set<String>) = changeTrips("Days saved") { f, _, _, now ->
        val had = f.get(trip.id)?.albums.orEmpty().toSet()
        val gone = trip.days.map { it.album }.filter { it !in albums }
        if (gone.isNotEmpty()) f.remove(trip.id, gone, now)
        val add = albums.filter { it !in had }
        if (add.isNotEmpty()) f.add(trip.id, add, now)
    }

    fun removeDayFromTrip(trip: SkTrip, day: SkDay) = changeTrips("Removed from ${trip.name}") { f, _, _, now -> f.remove(trip.id, listOf(day.album), now) }

    /** A new trip [name] of the day albums [albums]; with [addNewDays], the trip new photos join from today. */
    fun makeTrip(name: String, albums: List<String>, addNewDays: Boolean) = changeTrips("Trip made") { f, _, today, now ->
        f.create(name, albums, now, addsNewDays = addNewDays, joinFrom = if (addNewDays) today.toString() else null)
    }

    /** Open Shutterkeep (day albums are renamed and their photos moved there). */
    fun openShutterkeep(context: android.content.Context) {
        val intent = context.packageManager.getLaunchIntentForPackage(SHUTTERKEEP_PACKAGE)
        if (intent == null) say("Shutterkeep isn't installed on this phone") else context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** The album or folder whose menu is open (a long press in the albums), and the dialog it led to. */
    var albumMenu by mutableStateOf<AlbumInfo?>(null)
    var albumDialog by mutableStateOf<AlbumDialog?>(null)

    /** An album's Add photos: picking from All photos, then ADD puts them in this album. */
    var addTarget by mutableStateOf<AlbumInfo?>(null)
        private set

    fun startAddingTo(album: AlbumInfo) {
        showView(LibraryView.ALL)
        selecting = true
        selected = emptySet()
        addTarget = album
    }

    /** ADD: the chosen photos into the album being added to, which then shows. */
    fun addChosenToTarget() {
        val album = addTarget ?: return
        val n = selected.size
        onSelected("album.addPhotos", JSONObject().put("id", album.id.toLong())) {
            say(if (n == 1) "Added 1 photo to ${album.name}" else "Added $n photos to ${album.name}")
            showView(LibraryView.album(album.id, album.name))
        }
    }

    /** How the albums are listed (`time`: as made, `title`, `count`) and whether upward, kept between launches. */
    var albumSort by mutableStateOf(prefs.getString("albumSort", "title") ?: "title")
        private set
    var albumSortUp by mutableStateOf(prefs.getBoolean("albumSortUp", true))
        private set

    /** SORT BY: [by] the albums' order; chosen again, its direction turns. */
    fun sortAlbums(by: String) {
        albumSortUp = if (by == albumSort) !albumSortUp else by == "title"
        albumSort = by
        prefs.edit().putString("albumSort", by).putBoolean("albumSortUp", albumSortUp).apply()
    }

    /** A new album or ([folder]) folder named [name], in folder [parent] (none: the top level). */
    fun createAlbumIn(name: String, parent: ULong?, folder: Boolean) {
        val e = engine ?: return
        if (name.isBlank()) return
        val params = JSONObject().put("name", name.trim()).put("folder", folder)
        parent?.let { params.put("parent", it.toLong()) }
        viewModelScope.launch {
            runCatching { e.command { execute("album.create", params.toString()) } }
                .onSuccess { say(if (folder) "Folder “${name.trim()}” created" else "Album “${name.trim()}” created") }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Move to: album or folder [a] into folder [parent] (none: the top level). */
    fun moveAlbum(a: AlbumInfo, parent: ULong?) {
        val e = engine ?: return
        val params = JSONObject().put("id", a.id.toLong())
        parent?.let { params.put("parent", it.toLong()) }
        viewModelScope.launch {
            runCatching { e.command { execute("album.move", params.toString()) } }.onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** An album's Slideshow: the album shows, then its photos play. */
    fun albumSlideshow(a: AlbumInfo) = showView(LibraryView.album(a.id, a.name)) { startSlideshow() }

    /** Exactly [ids] chosen (a finger dragged across the grid). */
    fun chooseSelected(ids: Set<ULong>) {
        selecting = true
        selected = ids
    }

    /** All photos of a heading, or (all chosen already) none of them. */
    fun toggleSection(s: GridSection) {
        val ids = s.photos.map { it.id }
        selected = if (selected.containsAll(ids)) selected - ids.toSet() else selected + ids
    }

    fun toggleSelected(id: ULong) {
        selected = if (id in selected) selected - id else selected + id
    }

    /** What All chooses: every photo of the grid (of a search only those not folded away: what fits less well is chosen knowingly). */
    val choosable: List<PhotoInfo> get() = if (view.kind == "found") grid.sections.filter { it.key !in folded }.flatMap { it.photos } else photos

    fun selectAll() {
        val all = choosable.mapTo(HashSet()) { it.id }
        selected = if (selected.containsAll(all)) emptySet() else all
    }

    /** Photos that look like the one chosen. */
    fun moreLikeSelected() {
        val id = selected.singleOrNull() ?: return
        photos.firstOrNull { it.id == id }?.let(search::alike)
    }

    /** Select mode's Select None: nothing chosen, still selecting. */
    fun selectNone() {
        selected = emptySet()
    }

    /**
     * Run [command] with the selected photos' ids added to [params], then leave select mode if [done];
     * [after] gets the step's mark (for an Undo, see [sayUndoable]).
     */
    private fun onSelected(command: String, params: JSONObject = JSONObject(), done: Boolean = true, after: ((ULong) -> Unit)? = null) {
        val e = engine ?: return
        if (selected.isEmpty()) return
        val ids = JSONArray((if (command == "develop.paste") selected else withPartners(selected)).map { it.toLong() })
        params.put("ids", ids)
        viewModelScope.launch {
            runCatching {
                e.command {
                    // the engine's selection too: its photo commands need one
                    execute("library.select", JSONObject().put("ids", ids).toString())
                    execute(command, params.toString())
                    historyDepth()
                }
            }
                .onSuccess { depth ->
                    if (done) endSelecting()
                    after?.invoke(depth)
                    // (what changed goes to the library's other devices at once)
                    shareEdits((0 until ids.length()).map { ids.getLong(it).toULong() })
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    fun rateSelected(stars: Int) = onSelected("photo.rate", JSONObject().put("rating", stars), done = false)

    /** Select mode's Share is exporting (its button waits). */
    var sharingSelected by mutableStateOf(false)
        private set

    /** Select mode's Share: the selected photos exported as the last export was, to one share sheet. */
    fun shareSelected() {
        val e = engine ?: return
        val ids = selected.toList()
        if (ids.isEmpty() || sharingSelected) return
        // a photo from Shutterkeep exports from its original: fetched first, one by one
        cloudOnly(ids).firstOrNull()?.let { id ->
            val p = photos.firstOrNull { it.id == id } ?: return
            downloadThen(e, p) { shareSelected() }
            return
        }
        sharingSelected = true
        val options = exportChoice.json()
        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = runCatching {
                withContext(Dispatchers.IO) { ids.map { id -> e.session.export(id, options).let { f -> PhotoFiles.shareable(app, f) to f.mimeType } } }
            }
            sharingSelected = false
            result
                .onSuccess { files -> PhotoFiles.shareMany(app, files.map { it.first }, files.map { it.second }.distinct().singleOrNull() ?: "image/*") }
                .onFailure { say("Export failed: ${it.message}") }
        }
    }

    /** Select mode's Move to: the selected photos out of the album on show and into [album]. */
    fun moveSelectedToAlbum(album: AlbumInfo) {
        val from = view.albumId ?: return addSelectedToAlbum(album)
        val n = selected.size
        onSelected("album.addPhotos", JSONObject().put("id", album.id.toLong()), done = false) {
            onSelected("album.removePhotos", JSONObject().put("id", from.toLong())) { say(if (n == 1) "Moved 1 photo to ${album.name}" else "Moved $n photos to ${album.name}") }
        }
    }

    /** Select mode's Set As Cover: the one selected photo becomes the album's cover. */
    fun setSelectedAsCover() {
        val album = view.albumId ?: return
        val photo = selected.singleOrNull() ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute("album.setCover", JSONObject().put("id", album.toLong()).put("photo", photo.toLong()).toString()) } }
                .onSuccess {
                    endSelecting()
                    say("Album cover set")
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /**
     * Select mode's Edit Info: on every selected photo, the title, caption and copyright given (empty
     * clears them), the [rating] and the [flag] (`pick`, `reject`, `none`); null leaves one as it is.
     */
    fun editSelectedInfo(meta: Map<String, String>, rating: Int?, flag: String?) {
        val e = engine ?: return
        val ids = JSONArray(withPartners(selected).map { it.toLong() })
        if (selected.isEmpty()) return
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute("library.select", JSONObject().put("ids", ids).toString())
                    if (meta.isNotEmpty()) execute("photo.setMeta", JSONObject(meta).put("ids", ids).toString())
                    rating?.let { execute("photo.rate", JSONObject().put("ids", ids).put("rating", it).toString()) }
                    flag?.let { execute("photo.flag", JSONObject().put("ids", ids).put("flag", it).toString()) }
                }
            }
                .onSuccess {
                    endSelecting()
                    say("Info updated")
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    fun flagSelected(flag: String) = onSelected("photo.flag", JSONObject().put("flag", flag), done = false)

    private fun chosen(n: Int) = if (n == 1) "1 photo" else "$n photos"

    /** The copied edit on every chosen photo; its masks of the subject, the sky or a person are found on each of them. */
    fun pasteToSelected() {
        val e = engine ?: return
        val ids = selected.toList()
        if (ids.isEmpty() || batchBusy != null || batchRun?.end == null && batchRun != null) return
        viewModelScope.launch {
            val (kinds, from) = runCatching { e.command { copiedSelects() to copiedFrom() } }.onFailure { say(it.message) }.getOrNull() ?: return@launch
            if (kinds.isEmpty() || ids.all { it == from }) {
                onSelected("develop.paste") { depth -> sayUndoable("Edit pasted on ${chosen(ids.size)}", depth) }
            } else if (!askForModels(kinds, null) { pasteToSelected() }) {
                onEach(BatchRun("Pasting the edit", kinds, ids.size), ids.map(::listOf), partly = true, look = { it != from }) { photos ->
                    val out = JSONObject(execute("develop.paste", JSONObject().put("ids", photos).put("anew", true).toString()))
                    val without = out.optJSONArray("without")
                    out.optInt("changed") to (0 until (without?.length() ?: 0)).map { without!!.getLong(it).toULong() }
                }
            }
        }
    }

    /** The chosen photos as they were shot (their edits wait on Undo, and in each photo's history). */
    fun resetSelected() {
        val n = selected.size
        onSelected("develop.reset") { depth -> sayUndoable("Edits removed from ${chosen(n)}", depth) }
    }

    /** What is being done to the chosen photos ("Finding the subject: 2 of 5"; null: nothing). */
    var batchBusy by mutableStateOf<String?>(null)
        private set

    /** A preset with masks going onto the chosen photos, or what came of the last one until it is closed. */
    var batchRun by mutableStateOf<BatchRun?>(null)
        private set

    fun closeBatch() {
        if (batchRun?.end != null) batchRun = null
    }

    /** [preset] on every chosen photo; when its masks are for the subject, sky or parts of a person, each photo's own are found first. */
    fun presetOnSelected(preset: PresetInfo) {
        val ids = selected.toList()
        if (ids.isEmpty() || batchBusy != null || batchRun?.end == null && batchRun != null) return
        if (askForModels(preset.selects, preset) { presetOnSelected(preset) }) return
        if (preset.selects.isEmpty()) return onSelected("preset.apply", JSONObject().put("id", preset.id)) { depth -> sayUndoable("${preset.name} on ${chosen(ids.size)}", depth) }
        // (the RAW and the JPEG of a photo go together)
        onEach(BatchRun("“${preset.name}”", preset.selects, ids.size), ids.map { withPartners(listOf(it)) }, needed = preset.masksOnly, found = { !partsNothing(it, preset.id) }) { photos ->
            execute("preset.apply", JSONObject().put("id", preset.id).put("ids", photos).toString())
            null to emptyList()
        }
    }

    /**
     * What [run] says on the chosen photos ([together]: those that go as one), each one's own subject, sky or
     * people found first ([look]: not on this one). [found]: whether anything it selects is on a photo; one
     * without stays as it is, and with [needed] one that couldn't be looked at too. [put] puts it on the photos
     * found so far, a few at a time, since the engine keeps only so many selections; it says how many changed
     * (null: all of them) and which got it without a mask ([partly]).
     */
    private fun onEach(
        run: BatchRun, together: List<Collection<ULong>>, needed: Boolean = false, partly: Boolean = false, look: (ULong) -> Boolean = { true },
        found: MobileSession.(ULong) -> Boolean = { true }, put: MobileSession.(JSONArray) -> Pair<Int?, List<ULong>>,
    ) {
        val e = engine ?: return
        batchRun = run
        batchBusy = "${PartWords.finding(run.selects)}…"
        endSelecting()
        viewModelScope.launch {
            val app = getApplication<Application>()
            val reached = ArrayList<ULong>()
            val steps = ArrayList<ULong>()
            var (changed, without, failed) = Triple(0, 0, 0)
            val unseen = HashSet<ULong>()
            val ready = ArrayList<Collection<ULong>>()
            suspend fun flush() {
                val ids = ready.flatten()
                if (ids.isEmpty()) return
                val list = JSONArray(ids.map { it.toLong() })
                val groups = ready.size
                ready.clear()
                runCatching {
                    e.command {
                        execute("library.select", JSONObject().put("ids", list).toString())
                        val before = historyDepth()
                        val n = put(list)
                        Triple(before, historyDepth(), n)
                    }
                }.onFailure { say(it.message) }.onSuccess { (before, after, out) ->
                    val (n, leftOut) = out
                    without += leftOut.count { it !in unseen }
                    if (after != before) {
                        steps += after
                        changed += n ?: groups
                        reached += ids
                        shareEdits(ids)
                    }
                }
            }
            for (photos in together) {
                if (run.stopped) break
                val there = runCatching {
                    photos.filter { id ->
                        if (look(id)) {
                            // (a photo whose original isn't here is looked at on its preview)
                            photoInfo(id)?.let { withContext(Dispatchers.IO) { prepareOpening(app, e, it) } }
                            withContext(aiRuns) { aiSelect.fill(e.session, id, run.selects) }
                        }
                        e.command { found(id) }
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    Log.w(TAG, "a mask to be found on each photo", it)
                }.getOrNull()
                when {
                    there == null -> { failed++; unseen += photos; if (!needed) ready += photos }
                    there.isEmpty() -> without++
                    else -> ready += there
                }
                run.done++
                if ((ready.sumOf { it.size } + photos.size) * run.selects.size > SELECTIONS_AT_ONCE) flush()
            }
            flush()
            batchBusy = null
            run.end = BatchEnd(changed, without, failed, together.size - run.done, steps.isNotEmpty().takeIf { it }?.let { { undoSteps(steps, reached) } }, partly)
            refreshPhotos()
        }
    }

    /** Take back the [steps] of one run over [ids], if nothing came after or between them. */
    private fun undoSteps(steps: List<ULong>, ids: List<ULong>) {
        val e = engine ?: return
        viewModelScope.launch {
            val undone = runCatching {
                e.command { historyDepth() == steps.last() && steps.last() - steps.first() == (steps.size - 1).toULong() && steps.asReversed().all { undoAt(it) } }
            }.getOrDefault(false)
            if (undone) shareEdits(ids) else say("Can't undo that now: other changes came after it")
            refreshPhotos()
        }
    }

    /** Whether something still has to be downloaded to find [kinds] ([preset]'s, or a pasted edit's): it is asked for then, and [then] goes on. */
    private fun askForModels(kinds: List<String>, preset: PresetInfo?, then: (() -> Unit)?): Boolean {
        val f = kinds.mapNotNull(AiFeature::of).firstOrNull { !AiModels.ready(getApplication(), it) } ?: return false
        aiPrompt = AiPrompt(f, null, preset, then)
        return true
    }

    /**
     * The chosen photos ([ids]) saved as files, in the background, as the last export was: those of
     * the Shutterkeep library into their album's `Edited` folder, the others into Pictures/LightCraft.
     */
    fun saveAsFiles(ids: Collection<ULong> = selected) {
        if (ids.isEmpty()) return
        val app = getApplication<Application>()
        BatchSaveWorker.start(app, ids.map { it.toLong() }, exportChoice.json())
        val linked = Shutterkeep.linked(app)
        say(if (linked) "Saving ${chosen(ids.size)}. They go to Shutterkeep one by one." else "Saving ${chosen(ids.size)} to Pictures/LightCraft")
        if (selecting) endSelecting()
    }

    /** Saved [files] made again from their raws and put in place of the old ones, in the background ([RawAgain]). */
    fun replaceFromRaw(files: List<RawAgain.Saved>) {
        if (files.isEmpty()) return
        RawAgain.start(getApplication(), files, exportChoice.json())
        say(if (files.size == 1) "Making ${files[0].name} again from the RAW" else "Making ${files.size} files again from their RAWs, one by one")
    }

    // ------------------------------------------------------------- choosing photos one by one

    /** Going through photos one by one, to pick and reject: which, and the one on screen. */
    class Choosing(val title: String, val ids: List<ULong>, first: Int) {
        var at by mutableIntStateOf(first)
        /** What was marked, for Undo: the photo, its flag before. */
        val undo = mutableStateListOf<Pair<ULong, PhotoFlag>>()
    }

    var choosing by mutableStateOf<Choosing?>(null)
        private set

    /** The grid's photos one by one, from [from], or from the first without a mark. */
    fun startChoosing(from: ULong? = null) {
        val shown = photos
        if (shown.isEmpty()) return
        endSelecting()
        val first = from?.let { f -> shown.indexOfFirst { it.id == f } }?.takeIf { it >= 0 }
            ?: shown.indexOfFirst { grid.marksOf(it).let { m -> !m.pick && !m.reject } }.takeIf { it >= 0 } ?: 0
        choosing = Choosing(view.name, shown.map { it.id }, first)
    }

    fun endChoosing() {
        val c = choosing ?: return
        choosing = null
        if (c.undo.isNotEmpty()) shareEdits(c.undo.map { it.first }.toSet())
    }

    /** The photo [id] as the library has it now (its marks change while it is looked at). */
    fun shownPhoto(id: ULong): PhotoInfo? = photos.firstOrNull { it.id == id } ?: whole.firstOrNull { it.id == id }

    /** The small picture of photo [id], also of one folded under another. */
    suspend fun pictureOf(id: Long): ImageBitmap? = (shownPhoto(id.toULong()) ?: photoInfo(id.toULong()))?.let { thumbnail(it) }

    /** Mark photo [id] (with its pair's other file): a flag, or stars. */
    private fun mark(id: ULong, command: String, params: JSONObject) {
        val e = engine ?: return
        params.put("ids", JSONArray(withPartners(listOf(id)).map { it.toLong() }))
        viewModelScope.launch {
            runCatching { e.command { execute(command, params.toString()) } }.onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    /** Pick, reject or clear (`pick`, `reject`, `none`) the photo on screen, and on to the next. */
    fun chooseFlag(flag: String) {
        val c = choosing ?: return
        val id = c.ids.getOrNull(c.at) ?: return
        c.undo += id to (shownPhoto(id)?.flag ?: PhotoFlag.UNFLAGGED)
        mark(id, "photo.flag", JSONObject().put("flag", flag))
        if (c.at < c.ids.lastIndex) c.at++
    }

    fun chooseStars(stars: Int) {
        val c = choosing ?: return
        val id = c.ids.getOrNull(c.at) ?: return
        mark(id, "photo.rate", JSONObject().put("rating", if (shownPhoto(id)?.rating?.toInt() == stars) 0 else stars))
    }

    /** The last mark taken back, its photo on screen again. */
    fun undoChoice() {
        val c = choosing ?: return
        val (id, flag) = c.undo.removeLastOrNull() ?: return
        mark(id, "photo.flag", JSONObject().put("flag", when (flag) { PhotoFlag.PICK -> "pick"; PhotoFlag.REJECT -> "reject"; else -> "none" }))
        c.ids.indexOf(id).takeIf { it >= 0 }?.let { c.at = it }
    }

    /** Photo [id] at the screen's size, with its edits; from its preview while its original isn't here. */
    suspend fun largePicture(id: ULong, size: IntSize): ImageBitmap? {
        val e = engine ?: return null
        val p = shownPhoto(id) ?: return null
        val app = getApplication<Application>()
        // (nothing is downloaded whole just to look at a photo)
        if (withContext(Dispatchers.IO) { prepareOpening(app, e, p) } == Opening.DOWNLOAD) return null
        return withContext(e.viewRenders) {
            runCatching { e.session.renderView(id, size.width.toUInt(), size.height.toUInt(), false, false, null).toImageBitmap() }.getOrNull()
        }
    }

    /** The photo opened last and when, for the Edits tab's Carry on (null: none, or gone). */
    var lastOpen by mutableStateOf<Pair<PhotoInfo, Long>?>(null)
        private set

    fun readLastOpen() {
        val id = prefs.getLong("lastOpen", -1L).takeIf { it >= 0 } ?: return
        viewModelScope.launch { lastOpen = photoInfo(id.toULong())?.let { it to prefs.getLong("lastOpenAt", 0L) } }
    }

    /** Open [p] from a list of its own ([among]): swipes go through that. */
    fun editFrom(p: PhotoInfo, among: List<PhotoInfo>) {
        walk = among.map { it.id }
        openEditor(p, walking = true)
    }

    /** The first pick of the album on show without an edit, the others a swipe away. */
    fun editPicks() {
        val todo = photos.filter { p -> grid.marksOf(p).let { it.pick && !it.edited } }
        todo.firstOrNull()?.let { editFrom(it, todo) }
    }

    /** Whether LightCraft is linked to a Shutterkeep library. */
    val linkedLibrary: Boolean get() = Shutterkeep.linked(getApplication())

    suspend fun decode(jpeg: ByteArray): ImageBitmap? = withContext(Dispatchers.IO) { runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.asImageBitmap() }.getOrNull() }

    // ------------------------------------------------------------- HDR sets waiting for an answer

    /** The sets found in the trip or day on show that nobody has answered yet. */
    val setsToCheck: List<CloudLibrary.AskingSet>
        get() {
            val days = shownTrip?.days?.filter { view.day == null || it.album == view.day }?.map { it.album } ?: listOfNotNull(view.day)
            return if (days.isEmpty()) emptyList() else days.flatMap { askingSets[it].orEmpty() }
        }

    fun answerSet(set: CloudLibrary.AskingSet, merge: Boolean) {
        answered = answered + set.key
        askingSets = askingSets.mapValues { (_, l) -> l.filter { it.key != set.key } }
        viewModelScope.launch {
            runCatching { MergeWorker.answer(getApplication(), set.key, merge) }
                .onSuccess { if (merge) say("Merging in the background. The merged photo takes the place of its shots.") }
                .onFailure {
                    answered = answered - set.key
                    askingSets = without(CloudLibrary.asking().value)
                    say("Not saved: ${it.message ?: it.javaClass.simpleName}")
                }
        }
    }

    private fun without(sets: Map<String, List<CloudLibrary.AskingSet>>) = sets.mapValues { (_, l) -> l.filter { it.key !in answered } }

    fun addSelectedToAlbum(album: AlbumInfo) =
        onSelected("album.addPhotos", JSONObject().put("id", album.id.toLong())) { say("Added to ${album.name}") }

    /** Move the selected photos to Recently Deleted (Undo brings them back). */
    fun deleteSelected() {
        val n = selected.size
        onSelected("photo.delete") { depth -> sayUndoable(if (n == 1) "Removed 1 photo" else "Removed $n photos", depth) }
    }

    /** An album of your own is on show (not a smart one, whose photos follow its rules): Delete asks there. */
    fun inPlainAlbum(): Boolean = view.albumId?.let { id -> overview?.albums?.find { it.id == id } }?.let { !it.smart } == true

    /** In an album: take the selected photos out of it (they stay in the library; Undo puts them back). */
    fun removeSelectedFromAlbum() {
        val album = view.albumId ?: return
        val name = view.name
        onSelected("album.removePhotos", JSONObject().put("id", album.toLong())) { depth -> sayUndoable("Removed from $name", depth) }
    }

    fun restoreSelected() = onSelected("photo.restore") { say("Restored") }

    /** Deleted's Restore All. */
    fun restoreAll() {
        selected = photos.map { it.id }.toSet()
        restoreSelected()
    }

    /** Deleted's Permanently Delete All (asked first). */
    fun deleteAllPermanently() {
        selected = photos.map { it.id }.toSet()
        deleteSelectedPermanently()
    }

    /** How the slideshow moves from photo to photo (`none`, `fade`, `wipe`, `flip`) and how long each stays (s), kept between launches. */
    var slideTransition by mutableStateOf(prefs.getString("slideTransition", "fade") ?: "fade")
        private set
    var slideSeconds by mutableStateOf(prefs.getInt("slideSeconds", 4))
        private set

    fun setSlideshow(transition: String = slideTransition, seconds: Int = slideSeconds) {
        slideTransition = transition
        slideSeconds = seconds.coerceIn(1, 10)
        prefs.edit().putString("slideTransition", slideTransition).putInt("slideSeconds", slideSeconds).apply()
    }

    /** Deleted's Delete: the photos go for good, the library's copies of them too (nothing on the phone takes it back). */
    fun deleteSelectedPermanently() {
        val e = engine ?: return
        val ids = selected.toList()
        if (ids.isEmpty()) return
        viewModelScope.launch {
            runCatching { e.command { deletePermanently(ids) } }
                .onSuccess {
                    endSelecting()
                    say("Deleted permanently")
                }
                .onFailure { say(it.message) }
            refreshPhotos()
        }
    }

    private fun importSummary(r: ImportReport): String = buildString {
        val n = r.imported.size
        append(if (n == 1) "Imported 1 photo" else "Imported $n photos")
        if (r.duplicates > 0u) append(", ${r.duplicates} already in the library")
        if (r.failed.isNotEmpty()) append(". Couldn't import ${r.failed.joinToString("; ")}")
    }

    /** Whether the engine may render on the GPU (null while it loads). */
    suspend fun gpuEnabled(): Boolean? {
        val e = engine ?: return null
        return runCatching { JSONObject(e.command { execute("app.gpu", "") }).optBoolean("enabled", true) }.getOrNull()
    }

    fun setGpu(on: Boolean) {
        val e = engine ?: return
        viewModelScope.launch { runCatching { e.command { execute("app.gpu", JSONObject().put("enabled", on).toString()) } }.onFailure { say(it.message) } }
    }

    /** The phone's space and what the library takes, for Local storage. */
    suspend fun storageInfo(): StorageInfo = withContext(Dispatchers.IO) {
        val library = engine?.libraryDir
        val stat = runCatching { StatFs(getApplication<Application>().filesDir.path) }.getOrNull()
        StorageInfo(
            deviceTotal = stat?.totalBytes ?: 0L,
            deviceFree = stat?.availableBytes ?: 0L,
            libraryBytes = library?.walkTopDown()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L,
            photos = whole.size,
            libraryPath = library?.absolutePath ?: "The demo library (in memory)",
        )
    }

    /** Engine version, GPU, memory and licences, for About. */
    suspend fun about(): String {
        val e = engine ?: return loadError ?: "The engine is still loading."
        val gpu = runCatching { JSONObject(e.command { execute("app.gpu", "") }) }.getOrNull()
        val memory = runCatching { JSONObject(e.command { execute("library.memory", "") }) }.getOrNull()
        return buildString {
            appendLine("LightCraft ${engineVersion()}, the pure-Rust engine of the desktop app, running on this phone.")
            appendLine()
            if (gpu != null) {
                val adapter = gpu.optString("adapter").takeIf { it.isNotBlank() && it != "null" }
                val reason = gpu.optString("reason").takeIf { it.isNotBlank() && it != "null" }
                appendLine(if (gpu.optBoolean("available")) "GPU rendering: ${adapter ?: "on"}" else "GPU rendering: off (${reason ?: "no GPU"})")
            }
            memory?.let {
                val used = it.optLong("engineBytes", it.optLong("engine_bytes"))
                appendLine("Memory: ${used shr 20} MB cached of a ${it.optLong("budget") shr 20} MB budget")
            }
            appendLine("${whole.size} photos in the library")
            e.problem?.let { appendLine("Library problem: $it") }
            appendLine()
            append("Inter font: SIL Open Font License 1.1. UniFFI: MPL-2.0. JNA: Apache-2.0. ")
            append("Downloaded when first used: LaMa (removing objects), RTMDet-Ins (finding people), RTMPose and MediaPipe's face and selfie models (parts of a person), MobileSAM, U²-Netp and PP-MobileSeg (selections): Apache-2.0. LightCraft Denoise (removing noise): MIT or Apache-2.0.")
        }.trim()
    }

    // ------------------------------------------------------------------ editor

    /** Open [p]; [walking]: a swipe from the photo before it, among the same photos. */
    fun openEditor(p: PhotoInfo, device: DeviceOrigin? = null, walking: Boolean = false) {
        if (!walking) walk = photos.map { it.id }.let { shown -> if (tileOf(p.id) in shown) shown else listOf(p.id) }
        val e = engine ?: run {
            // tapped on the kept grid while the library still opens: opens once it has
            if (waitingToOpen?.isActive == true) return
            say("Opening your library: the photo opens in a moment")
            waitingToOpen = viewModelScope.launch {
                lightcraft.engine.await().getOrNull() ?: return@launch
                while (!listFromLibrary) delay(100)
                whole.firstOrNull { it.id == p.id }?.let { openEditor(it, device) }
            }
            return
        }
        if (device != null) {
            openEditorNow(e, p, device, prepare = null)
            return
        }
        // the editor opens at once on the grid's picture; a photo from Shutterkeep (also one whose
        // original has gone from the phone since, or that LightCraft stopped following) gets its
        // preview ready meanwhile, and its original downloads while it is edited
        val app = getApplication<Application>()
        openEditorNow(e, p, null) {
            withContext(Dispatchers.IO) { prepareOpening(app, e, p) }
        }
    }

    private suspend fun prepareOpening(app: Application, e: Engine, p: PhotoInfo): Opening {
        val cloud = CloudLibrary.cloudOnly(app, p.id.toLong()) ||
            runCatching { CloudLibrary.originalLost(app, e, p.id.toLong()) }
                .onFailure { Log.w(TAG, "checking ${p.fileName}'s original", it) }.getOrDefault(false)
        return when {
            !cloud -> Opening.LOCAL
            runCatching {
                // no grid picture yet (kept only on OpenDrive): fetched now, a few small reads
                CloudLibrary.pictureNow(app, p.id.toLong())
                CloudLibrary.quickProxy(app, e, p.id.toLong())
            }
                .onFailure { Log.w(TAG, "no preview to edit ${p.fileName} from", it) }
                .getOrDefault(false) -> Opening.CLOUD
            // no preview at all: only the original will do
            else -> Opening.DOWNLOAD
        }
    }

    /** How a photo opens: from its original on the phone, from its Shutterkeep preview, or only once its original is here. */
    private enum class Opening { LOCAL, CLOUD, DOWNLOAD }

    private fun openEditorNow(e: Engine, p: PhotoInfo, device: DeviceOrigin?, prepare: (suspend () -> Opening)?) {
        val ed = EditorState(p.id, p, device)
        // stepping from photo to photo: same view, same tool and section
        editor?.let {
            leaveCloud(e, it)
            asNow[it.photoId] = it.info
            if (it.photoId != p.id) viewModelScope.launch { discardUntouched(it) }
            ed.viewport = it.viewport
            ed.tool = it.tool.takeIf { t -> t != MainTool.CROP }
            ed.section = it.section.takeIf { s -> s != EditSection.PROFILES }
            ed.effectsTab = it.effectsTab
            ed.detailTab = it.detailTab
            ed.presetTab = it.presetTab
            ed.cropTab = it.cropTab
        }
        ed.image = thumbnails.peek(thumbnailKey(p)) // a stand-in until the view is rendered
        editor = ed
        if (device == null) prefs.edit().putLong("lastOpen", p.id.toLong()).putLong("lastOpenAt", System.currentTimeMillis()).apply()
        watchEdits(ed)
        if (prepare == null) ed.ready = true
        viewModelScope.launch {
            when (prepare?.invoke() ?: Opening.LOCAL) {
                // (removed on another device's preview, or while this one had only that)
                Opening.LOCAL -> viewModelScope.launch {
                    delay(1_500)
                    if (editor === ed) remover.sharpen(e, ed)
                }
                Opening.CLOUD -> if (editor === ed) startCloud(e, ed)
                Opening.DOWNLOAD -> {
                    if (editor === ed) editor = null
                    downloadThen(e, p) { openEditor(it, walking = true) }
                    return@launch
                }
            }
            if (editor !== ed) return@launch
            ed.ready = true
            showPhoto(e, ed, p)
        }
    }

    /** [ed]'s photo, its file or preview ready: a quick view first, then opened for editing. */
    private fun showPhoto(e: Engine, ed: EditorState, p: PhotoInfo) {
        // what the desktop loupe shows meanwhile: the last view render, a raw's embedded JPEG or a thumbnail
        viewModelScope.launch {
            val metrics = getApplication<Application>().resources.displayMetrics
            val edge = max(metrics.widthPixels, metrics.heightPixels).coerceAtMost(2560).toUInt()
            val quick = withContext(e.looks) { runCatching { e.session.renderQuickView(p.id, edge) }.getOrNull()?.let { it to it.toImageBitmap() } }
            if (quick != null && editor === ed && !ed.rendered) {
                ed.image = quick.second
                ed.histogram = quick.first.histogram
            }
        }
        viewModelScope.launch {
            runCatching {
                e.command {
                    openPhoto(p.id)
                    // its settings as opened, for Reset › To Open
                    ed.openSettings = runCatching { JSONObject(execute("photo.inspect", JSONObject().put("id", p.id.toLong()).toString())).optJSONObject("develop")?.toString() }.getOrNull()
                    Snapshot(developControls(), developState(), history(), photo(p.id))
                }
            }
                .onSuccess { ed.update(it) }
                .onFailure { say("Can't open ${p.fileName}: ${it.message}") }
            requestView()
        }
    }

    /** What an edit can change, read back from the engine in one go. */
    private class Snapshot(val controls: List<DevelopControl>, val state: DevelopState?, val history: EditHistory, val info: PhotoInfo?)

    private fun MobileSession.snapshot(id: ULong) = Snapshot(developControls(), developState(), history(), photo(id))

    private fun EditorState.update(s: Snapshot) {
        controls = s.controls
        state = s.state
        history = s.history
        s.info?.let { info = it }
        if (editor === this) {
            this@AppViewModel.noise.poke(this)
            this@AppViewModel.clear.poke(this)
        }
    }

    /** Back: out of Profiles, a range picker or Masking (as Cancel), out of a sub-panel, off the white balance selector, then out of the editor. */
    fun back() {
        val ed = editor ?: return
        when {
            ed.immersive -> ed.immersive = false
            ed.tool == MainTool.CROP -> cancelCrop()
            ed.rangePicker != null -> cancelRangePicker()
            ed.partsPage != null -> parts.close()
            ed.clearPage?.painting == true -> ed.clearPage?.painting = false
            ed.clearPage != null -> clear.close()
            ed.maskingMode -> cancelMasking()
            ed.section == EditSection.PROFILES && ed.tool == MainTool.EDIT -> cancelProfiles()
            ed.targeting != null -> ed.targeting = null
            ed.sub != null -> ed.sub = null
            ed.pickingWb -> ed.pickingWb = false
            else -> closeEditor()
        }
    }

    fun closeEditor() {
        val ed = editor ?: return
        editor = null
        parts.forget()
        noise.stop()
        val e = engine ?: return
        leaveCloud(e, ed)
        viewModelScope.launch {
            runCatching {
                e.command {
                    // the history's floor and the view first: nothing after may leave them set
                    this.closeEditor()
                    releaseView()
                    if (ed.adjusting != null) endAdjustment()
                }
            }
            discardUntouched(ed)
            refreshPhotos()
            shareEdits(listOf(ed.photoId))
        }
    }

    fun onViewport(size: IntSize) {
        val ed = editor ?: return
        if (size == ed.viewport) return
        ed.viewport = size
        requestView(keepSharp = true)
    }

    /**
     * The photo settled at [zoom], moved by [pan] (a pinch, a drag or a double-tap ended): zoomed in,
     * the part on screen is rendered sharp over the whole photo (the reference's two layers), so a
     * zoomed view costs what the screen shows, whatever the zoom.
     */
    fun onViewMoved(zoom: Float, pan: Offset) {
        val ed = editor ?: return
        ed.zoom = zoom.coerceAtLeast(1f)
        ed.pan = pan
        // zoomed in on a photo edited from its preview: the original, as soon as it is here
        ed.cloud?.takeIf { ed.zoom > 1.01f && !it.full }?.let { setFullQuality(true) }
        requestDetail()
    }

    fun showBefore(before: Boolean, eye: Boolean = false) {
        val ed = editor ?: return
        if (ed.showingBefore == before) return
        ed.beforeByEye = before && eye
        ed.showingBefore = before
        requestView()
    }

    /** Two fingers on slider [control]: the photo shows what it loses (null: the photo again). */
    fun showSliderAid(control: String?) {
        val ed = editor ?: return
        if (ed.aidControl == control) return
        ed.aidControl = control
        // (moving, the slider's own changes ask for drafts; let go, the finished edit asks for the whole)
        requestView(draft = ed.adjusting != null)
    }

    /** [section] held: the photo without its edits (null: with them again). */
    fun showWithout(section: EditSection?) {
        val ed = editor ?: return
        if (ed.without == section) return
        ed.without = section
        requestView()
    }

    /** [keepSharp]: the photo looks the same as before (apart from its noise), so the sharp part of a zoomed view stays until it is drawn again. */
    private fun requestView(draft: Boolean = false, keepSharp: Boolean = false) {
        val ed = editor?.takeIf { it.ready } ?: return
        val vp = ed.viewport
        if (vp.width <= 0 || vp.height <= 0) return
        // the whole photo at the view's size (zoomed in, [requestDetail] adds the part on screen);
        // drafts (slider drags) at 0.6 of it, like the desktop loupe
        val scale = if (draft) 0.6f else 1f
        val w = (vp.width * scale).roundToInt().coerceAtLeast(1)
        val h = (vp.height * scale).roundToInt().coerceAtLeast(1)
        val mask = viewMask(ed)
        // Crop's Aspect shows the whole photo under its frame; its Geometry, the photo as it comes out
        // Guided Upright draws its guides on the photo as the crop tool shows it
        val cropView = ed.tool == MainTool.CROP && (ed.cropTab != "geometry" || ed.state?.upright == "guided")
        viewRequests.value = ViewRequest(ed.photoId, w, h, draft, ed.showingBefore && ed.tool != MainTool.CROP, cropView, mask, viewAid(ed), ++requestSeq, keepSharp && drawnSeq >= lookSeq)
        if (!keepSharp) lookSeq = requestSeq
    }

    private fun viewAid(ed: EditorState): ViewAid? =
        if (ed.showingBefore || (ed.aidControl == null && leftOut(ed).isEmpty())) null else ViewAid(ed.aidControl, leftOut(ed))

    /** What the photo is shown without while something is held. */
    private fun leftOut(ed: EditorState): List<String> = ed.without?.sections.orEmpty() + (if (ed.withNoise) listOf("noise") else emptyList()) + if (ed.withoutClear) listOf("glowClear") else emptyList()

    /** The mask the view shows over the photo, as the masking options ask (none outside Masking). */
    private fun viewMask(ed: EditorState): MaskOverlay? = if (ed.clearPage != null && !ed.showingBefore) MaskOverlay(glowClearMask(), "tint", 0xFF2D2Du, 38u) else ed.selectedMask.takeIf { ed.tool == MainTool.MASKING && ed.showMaskOverlay && !ed.showingBefore }
        // Color Overlay draws as the reference's does (the engine's `tint`)
        ?.let { MaskOverlay(it, if (maskOverlayMode == "color") "tint" else maskOverlayMode, maskOverlayColor.toUInt(), maskOverlayOpacity.toUByte()) }

    /**
     * Zoomed in, ask for the part of the photo on screen at the zoom (never past the photo's own
     * pixels: beyond 100 % it is magnified), to draw sharp over the whole-photo render.
     */
    private fun requestDetail(again: Boolean = false) {
        val ed = editor?.takeIf { it.ready } ?: return
        val base = ed.image
        val vp = ed.viewport
        // (a slider's own view is for the whole photo as it is shown: magnified, zoomed in)
        val wanted = base?.takeIf { !ed.showingCropView && ed.tool != MainTool.CROP && ed.aidControl == null }
            ?.let { detailWindow(vp, IntSize(it.width, it.height), ed.info.width.toInt(), engine?.zoomEdge ?: 2560, ed.zoom, ed.pan) }
        if (base == null || wanted == null) {
            detailRequests.value = null
            ed.detail = null
            return
        }
        val (frame, rect) = wanted
        val current = ed.detail
        // what is on screen is already there
        if (!again && current != null && !current.old && current.base === base && current.frame == frame && current.window.covers(rect)) return
        detailRequests.value = DetailRequest(ed.photoId, frame, rect, ed.showingBefore, viewMask(ed), leftOut(ed), base)
    }

    private suspend fun renderDetails(e: Engine) {
        detailRequests.filterNotNull().collect { req ->
            val ed = editor?.takeIf { it.photoId == req.photo && it.image === req.base } ?: return@collect
            val w = req.window
            val image = withContext(e.viewRenders) {
                runCatching {
                    if (req.without.isNotEmpty()) return@runCatching e.session.renderViewWindowWithout(
                        req.photo, req.frame.width.toUInt(), req.frame.height.toUInt(),
                        w.left.toUInt(), w.top.toUInt(), w.width.toUInt(), w.height.toUInt(), req.without,
                    )?.toImageBitmap()
                    e.session.renderViewWindow(
                        req.photo, req.frame.width.toUInt(), req.frame.height.toUInt(),
                        w.left.toUInt(), w.top.toUInt(), w.width.toUInt(), w.height.toUInt(), req.before, req.mask,
                    )?.toImageBitmap()
                }.getOrNull()
            }
            // (a failed or refused window leaves the whole photo, magnified: never a blank view)
            if (editor === ed && ed.image === req.base && detailRequests.value === req) {
                ed.detail = image?.let { ViewDetail(it, req.frame, IntRect(w.left, w.top, w.left + it.width, w.top + it.height), req.base) }
            }
        }
    }

    private suspend fun renderViews(e: Engine) {
        viewRequests.filterNotNull().collect { req ->
            val ed = editor?.takeIf { it.photoId == req.photo } ?: return@collect
            ed.rendering = true
            val result = withContext(e.viewRenders) {
                runCatching {
                    val img = if (req.crop) {
                        e.session.renderCropView(req.photo, req.width.toUInt(), req.height.toUInt(), req.draft)
                    } else if (req.aid != null) {
                        e.session.renderViewAided(req.photo, req.width.toUInt(), req.height.toUInt(), req.draft, req.aid)
                    } else {
                        e.session.renderView(req.photo, req.width.toUInt(), req.height.toUInt(), req.draft, req.before, req.mask)
                    }
                    img.histogram to img.toImageBitmap()
                }
            }
            if (editor === ed) {
                result
                    .onSuccess { (histogram, bitmap) ->
                        drawnSeq = req.seq
                        val sharp = ed.detail?.takeIf { req.keepSharp && it.base === ed.image }
                        ed.image = bitmap
                        // (only its noise is different: the sharp part stays until the new one is there, instead of a blur)
                        if (sharp != null) ed.detail = ViewDetail(sharp.image, sharp.frame, sharp.window, bitmap, old = true)
                        // zoomed in, the part on screen again, of this render (a draft's comes with the next)
                        if (!req.draft) requestDetail()
                        if (req.aid == null) ed.histogram = histogram
                        ed.rendered = true
                        ed.showingCropView = req.crop
                        takePendingCrop(ed, req.seq)
                        if (!req.draft && !req.before && !req.crop && req.aid == null && ed.adjusting == null) prefetchNeighbours(e, ed, req.width, req.height)
                    }
                    .onFailure {
                        takePendingCrop(ed, req.seq)
                        if (!req.draft) say("Can't show ${ed.info.fileName}: ${it.message}")
                    }
                ed.rendering = false
            }
        }
    }

    /**
     * Once a photo is on screen, get its neighbours in grid order ready in the background (source
     * decoded, view rendered and cached), as the desktop does, so swiping to them is instant.
     */
    private fun prefetchNeighbours(e: Engine, ed: EditorState, width: Int, height: Int) {
        for (n in listOfNotNull(neighbourInfo(1), neighbourInfo(-1))) {
            if (!prefetched.add("${n.id}:${n.settingsHash}:${width}x$height")) continue
            viewModelScope.launch(e.prefetch) { runCatching { e.session.prefetchView(n.id, width.toUInt(), height.toUInt()) } }
        }
    }

    /**
     * The tiles a swipe in the editor walks through: the grid's, as they were when the editor opened.
     * (Working through "To edit", a photo leaves that list with its first edit; its neighbours are
     * still the ones the grid showed.)
     */
    private var walk: List<ULong> = emptyList()

    /** The library photo a swipe in the editor would open (+1 next, −1 previous), for its preview; none for a gallery photo. */
    fun neighbourInfo(step: Int): PhotoInfo? {
        val ed = editor ?: return null
        if (ed.device != null) return null
        val i = walk.indexOf(tileOf(ed.photoId)).takeIf { it >= 0 } ?: walk.indexOf(ed.photoId)
        val id = if (i < 0) return null else walk.getOrNull(i + step) ?: return null
        return asNow[id] ?: photos.firstOrNull { it.id == id } ?: whole.firstOrNull { it.id == id }
    }

    /**
     * Photos as the engine has them, asked since [photos] was last read: an edit is in that list only once the editor
     * closes, and a swipe back to the photo showed it as it looked before (main thread only).
     */
    private val asNow = HashMap<ULong, PhotoInfo>()

    /** The grid picture of [p] with the edits it has now, for the swipe that brings it in. */
    suspend fun swipeLook(p: PhotoInfo): ImageBitmap? {
        // (after the changes still waiting for the engine)
        val now = engine?.let { e -> runCatching { e.command { photo(p.id) } }.getOrNull() }
        if (now != null && now.settingsHash != p.settingsHash) asNow[p.id] = now
        return thumbnail(now ?: p)
    }

    /** "3 of 9": where the open photo is among them (0 when it isn't one of them), and how many there are. */
    fun walkPlace(): Pair<Int, Int> = (editor?.let { ed -> walk.indexOf(tileOf(ed.photoId)).takeIf { it >= 0 } ?: walk.indexOf(ed.photoId) } ?: -1) + 1 to walk.size

    /** There's a photo a swipe that way would open (+1 next, −1 previous). */
    fun hasNeighbour(step: Int): Boolean {
        val ed = editor ?: return false
        val origin = ed.device
        if (origin != null) {
            val shown = shownDevicePhotos
            val i = shown.indexOfFirst { it.id == origin.photo.id }
            return i >= 0 && shown.getOrNull(i + step) != null
        }
        return neighbourInfo(step) != null
    }

    /** Swipe in the editor: the next (+1) or previous (−1) photo of the grid (of the gallery's, for a gallery photo). */
    fun showNeighbour(step: Int) {
        val ed = editor ?: return
        val origin = ed.device
        if (origin != null) {
            val shown = shownDevicePhotos
            val i = shown.indexOfFirst { it.id == origin.photo.id }
            val next = shown.getOrNull(i + step) ?: return
            if (i < 0 || importing) return
            if (ed.adjusting != null) {
                ed.adjusting = null
                engine?.let { e -> viewModelScope.launch { runCatching { e.command { endAdjustment() } } } }
            }
            openDevicePhoto(next)
            return
        }
        val next = neighbourInfo(step) ?: return
        val e = engine ?: return
        if (ed.adjusting != null) {
            ed.adjusting = null
            viewModelScope.launch { runCatching { e.command { endAdjustment() } } }
        }
        openEditor(next, walking = true)
    }

    /** A main tool: opens it, or closes it when it is open (back to just the photo and the row). Crop is a mode. */
    fun selectTool(tool: MainTool) {
        val ed = editor ?: return
        if (ed.section == EditSection.PROFILES || ed.tool == MainTool.CROP) return
        ed.placing = null
        ed.sub = null
        ed.pickingWb = false
        ed.targeting = null
        if (tool == MainTool.CROP) {
            ed.toolBeforeCrop = ed.tool
            ed.tool = tool
            markMode(ed)
            ed.zoom = 1f
            refreshCrop()
            requestView()
            return
        }
        if (tool == MainTool.MASKING) {
            ed.tool = if (ed.tool == tool) null else tool
            ed.maskPicker = null
            ed.rangePicker = null
            ed.partsPage = null
            if (ed.tool == tool) {
                ed.maskSection = null
                ed.maskingMark = null
                ed.maskingEdited = false
                engine?.let { e -> viewModelScope.launch { runCatching { e.command { historyDepth() } }.onSuccess { ed.maskingMark = it } } }
                refreshMasks()
            }
            requestView()
            return
        }
        if (tool == MainTool.REMOVE) {
            ed.tool = if (ed.tool == tool) null else tool
            ed.selectedSpot = null
            if (ed.objects.working == null) remover.clear()
            if (ed.tool == tool) {
                // (the photo stays as far in as it was, and sharp)
                refreshSpots()
            }
            requestView()
            return
        }
        ed.tool = if (ed.tool == tool) null else tool
    }

    /** The panel last closed: its tool and Edit's section, for a swipe up on the rows. */
    private var lastPanel = MainTool.EDIT
    private var lastSection = EditSection.LIGHT
    private var lastMaskSection = MaskSection.LIGHT.name.lowercase()

    /** A swipe down closes the open panel (Crop, Profiles and Remove are left by their own buttons). */
    fun panelCloses(ed: EditorState): Boolean = when (ed.tool) {
        MainTool.EDIT -> ed.section != null && ed.section != EditSection.PROFILES
        MainTool.PRESETS -> true
        MainTool.MASKING -> ed.maskSection != null && ed.selectedMask != null && ed.rangePicker == null
        else -> false
    }

    /** Close the open panel (Curve, Mix and Grading go back to their section's). */
    fun closePanel() {
        val ed = editor?.takeIf(::panelCloses) ?: return
        ed.targeting = null
        ed.pickingWb = false
        when {
            ed.tool == MainTool.PRESETS -> {
                lastPanel = MainTool.PRESETS
                ed.tool = null
            }
            ed.tool == MainTool.MASKING -> {
                lastMaskSection = ed.maskSection ?: lastMaskSection
                ed.maskSection = null
            }
            ed.sub != null -> ed.sub = null
            else -> {
                lastPanel = MainTool.EDIT
                lastSection = ed.section ?: lastSection
                ed.section = null
            }
        }
    }

    /** Open the panel closed last again: the open tool's, or with no tool open that tool with it. */
    fun openLastPanel() {
        val ed = editor ?: return
        when (ed.tool) {
            null -> {
                selectTool(lastPanel)
                if (lastPanel == MainTool.EDIT && ed.section == null) ed.section = lastSection
            }
            MainTool.EDIT -> if (ed.section == null) ed.section = lastSection
            MainTool.MASKING -> if (ed.selectedMask != null && ed.maskSection == null) ed.maskSection = lastMaskSection
            else -> {}
        }
    }

    /** Crop's tab: Aspect (the frame over the whole photo) or Geometry (the photo alone, as the reference's). */
    fun setCropTab(tab: String) {
        val ed = editor ?: return
        if (ed.cropTab == tab) return
        ed.cropTab = tab
        requestView()
    }

    private fun refreshCrop() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch { runCatching { e.command { cropFrame(ed.photoId) } }.onSuccess { ed.crop = it } }
    }

    private fun refreshSpots() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { Triple(spots(ed.photoId), selectedSpot(), viewGeometry(ed.photoId)) } }.onSuccess { (sp, sel, g) ->
                ed.spots = sp
                ed.selectedSpot = sel?.toInt()?.takeIf { it < sp.size && sp[it].patch == null }
                if (ed.objects.ring?.let { sp.getOrNull(it)?.patch } == null) ed.objects.ring = null
                ed.geometry = g
            }
        }
    }

    /** Read the photo's masks again ([lastPart]: edit the edited mask's newest part). */
    private fun refreshMasks(lastPart: Boolean = false) {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { Triple(masks(ed.photoId), selectedMask(), viewGeometry(ed.photoId)) to historyDepth() } }.onSuccess { (t, depth) ->
                val (ms, sel, g) = t
                ed.maskingEdited = ed.maskingMark.let { it != null && it != depth }
                ed.masks = ms
                ed.selectedMask = sel?.takeIf { s -> ms.any { it.id == s } } ?: ms.firstOrNull()?.id
                ed.geometry = g
                if (ms.isEmpty() && ed.maskSection != null) ed.maskSection = null
                val parts = ms.firstOrNull { it.id == ed.selectedMask }?.components?.size ?: 0
                ed.maskPart = when {
                    lastPart -> (parts - 1).coerceAtLeast(0)
                    // the mask itself stays edited
                    ed.maskPart < 0 -> -1
                    else -> ed.maskPart.coerceIn(0, (parts - 1).coerceAtLeast(0))
                }
                refreshMaskThumbs(ed)
            }
        }
    }

    private var maskThumbRound = 0
    private val MASK_THUMB_EDGE = 104

    /** Render the masks' pictures again (the latest call's only), as the reference's column shows them. */
    private fun refreshMaskThumbs(ed: EditorState) {
        val e = engine ?: return
        val round = ++maskThumbRound
        val ids = ed.masks.map { it.id }
        viewModelScope.launch {
            val thumbs = withContext(e.looks) {
                ids.mapNotNull { id ->
                    if (round != maskThumbRound) return@withContext null
                    runCatching { e.session.renderMaskThumbnail(ed.photoId, id, MASK_THUMB_EDGE.toUInt()).toImageBitmap() }.getOrNull()?.let { id to it }
                }
            } ?: return@launch
            if (round == maskThumbRound && editor === ed) ed.maskThumbs = thumbs.toMap()
        }
    }

    /** Masking's round button: no masks yet, create one; else the photo's masks. */
    fun openMaskPicker() {
        val ed = editor ?: return
        ed.maskPicker = if (ed.masks.isEmpty()) "new" else "list"
    }

    /** A section of Masking's row: the edited mask's sliders of it (again: closed); no mask yet, create one. */
    fun selectMaskSection(section: String) {
        val ed = editor ?: return
        if (ed.selectedMask == null) {
            ed.maskPicker = "new"
            return
        }
        ed.maskSection = if (ed.maskSection == section) null else section
    }

    /** Edit mask [id] itself (its picture in the column; its parts are picked under it). */
    fun selectMask(id: UInt) {
        val ed = editor ?: return
        ed.placing = null
        val e = engine ?: return
        ed.selectedMask = id
        ed.maskPart = -1
        viewModelScope.launch {
            runCatching { e.command { execute("mask.select", JSONObject().put("id", id.toLong()).toString()) } }
            if (ed.showMaskOverlay) requestView()
        }
    }

    /** A new mask of [kind]: a brush to paint with, a gradient to draw on the photo ([placeShape]), a colour or luminance range, picked next. */
    fun addMask(kind: String) = newShape(kind, null)

    private fun newShape(kind: String, op: String?) {
        val ed = editor ?: return
        if (op != null && ed.selectedMask == null) return
        if (kind == "colorRange" || kind == "luminanceRange") return startRangeMask(kind, op)
        ed.maskPicker = null
        ed.placing = null
        if (kind == "linear" || kind == "radial") {
            ed.placing = MaskPlacing(kind, op)
            // where the photo is, if this is its first mask
            if (ed.geometry == null) engine?.let { e -> viewModelScope.launch { runCatching { e.command { viewGeometry(ed.photoId) } }.onSuccess { ed.geometry = it } } }
            return
        }
        makeShape(ed, JSONObject().put("kind", kind), op)
    }

    /** The gradient drawn on the photo: its mask, or its part of the chosen one, made in one step. */
    fun placeShape(units: PhotoUnits, shape: GradientShape) {
        val ed = editor ?: return
        val placing = ed.placing ?: return
        ed.placing = null
        fun at(p: Pt) = units.back(p).let { (x, y) -> org.json.JSONArray().put(x).put(y) }
        val params = JSONObject().put("kind", placing.kind)
        when (shape) {
            is RadialShape -> params.put("center", at(shape.center)).put("rx", shape.rx).put("ry", shape.ry).put("angle", shape.angle)
            is LinearShape -> params.put("start", at(shape.start)).put("end", at(shape.end))
        }
        makeShape(ed, params, placing.op)
    }

    private fun makeShape(ed: EditorState, params: JSONObject, op: String?) {
        if (op == null) {
            ed.maskPart = 0
            edit(after = {
                refreshMasks()
                showNewMask(ed)
            }) { it.execute("mask.add", params.toString()) }
            return
        }
        val mask = ed.selectedMask ?: return
        params.put("id", mask.toLong()).put("op", op)
        edit(after = {
            refreshMasks(lastPart = true)
            showNewMask(ed)
        }) { it.execute("mask.addComponent", params.toString()) }
    }

    // ------------------------------------------------------------------ AI selections

    /** Asking to download an AI selection's model (null: not asking). */
    var aiPrompt by mutableStateOf<AiPrompt?>(null)

    /** What an AI selection is doing ("Finding the sky…"; null: nothing). */
    var aiBusy by mutableStateOf<String?>(null)

    private val aiSelect by lazy { AiSelect(getApplication()) }
    private val aiRuns = Dispatchers.Default.limitedParallelism(1)
    private var aiDownloading: kotlinx.coroutines.Job? = null

    /**
     * Select Subject, Sky or Object: a new mask ([op] null) or a part added to the edited one
     * (`add`, `subtract`). Worked out on the phone; the model is downloaded the first time.
     */
    fun aiMask(feature: AiFeature, op: String?) {
        val ed = editor ?: return
        ed.placing = null
        ed.maskPicker = null
        if (op != null && ed.selectedMask == null) return
        if (!AiModels.ready(getApplication(), feature)) {
            aiPrompt = AiPrompt(feature, op)
            return
        }
        runAi(feature, op)
    }

    fun aiDownload() {
        val p = aiPrompt ?: return
        p.error = null
        p.done = 0
        aiDownloading = viewModelScope.launch {
            runCatching {
                AiModels.download(getApplication(), p.feature) { d, _ -> p.done = d }
                if (p.feature == AiFeature.NOISE) engine?.command { noiseModelChanged() }
            }
                .onSuccess {
                    if (aiPrompt === p) aiPrompt = null
                    if (p.then != null) p.then.invoke() else if (p.preset != null) applyPreset(p.preset) else runAi(p.feature, p.op)
                }
                .onFailure {
                    if (it is CancellationException) return@onFailure
                    p.error = AiModels.whyStopped(it)
                    p.done = -1
                }
        }
    }

    fun aiCancel() {
        aiDownloading?.cancel()
        val p = aiPrompt
        aiPrompt = null
        p?.refused?.invoke()
    }

    private fun aiProblem(t: Throwable): String = when (t) {
        is OutOfMemoryError -> "Not enough memory for this on the phone right now. Close other apps and try again."
        else -> "Couldn't select: ${t.message ?: t.javaClass.simpleName}"
    }

    private fun segInput(img: ai.storyteller.lightcraft.core.RenderedImage) = SegInput(img.width.toInt(), img.height.toInt(), img.rgba)

    private fun runAi(feature: AiFeature, op: String?) {
        val ed = editor ?: return
        val e = engine ?: return
        if (feature == AiFeature.OBJECT) {
            aiSelect.forgetObject()
            ed.objectTap = ObjectTap(op)
            return
        }
        if (feature == AiFeature.PARTS) return parts.open(op)
        aiBusy = if (feature == AiFeature.SUBJECT) "Finding the subject…" else "Finding the sky…"
        viewModelScope.launch {
            val r = runCatching {
                val img = withContext(e.viewRenders) { e.session.renderSegmentInput(ed.photoId, 512u) }
                withContext(aiRuns) { if (feature == AiFeature.SUBJECT) aiSelect.subject(segInput(img)) else aiSelect.sky(segInput(img)) }
            }
            aiBusy = null
            if (editor !== ed) return@launch
            r.onFailure { say(aiProblem(it)) }.onSuccess { seg ->
                if (seg == AiSelect.NOTHING) return@onSuccess say("No subject found in this photo")
                val name = if (feature == AiFeature.SUBJECT) "Subject" else "Sky"
                val params = JSONObject().put("kind", "prompt").put("text", name.lowercase()).put("seg", JSONObject(seg)).put("name", name)
                if (op != null) params.put("id", (ed.selectedMask ?: return@onSuccess).toLong()).put("op", op)
                if (op == null) ed.maskPart = 0
                edit(after = {
                    refreshMasks(lastPart = op != null)
                    showNewMask(ed)
                }) { it.execute(if (op == null) "mask.add" else "mask.addComponent", params.toString()) }
            }
        }
    }

    /** Masks made on the phone (`mask.addMade` with [params]), as one step, and edited next. */
    internal fun maskMade(ed: EditorState, params: JSONObject, lastPart: Boolean) = edit(after = {
        refreshMasks(lastPart)
        showNewMask(ed)
    }) { it.execute("mask.addMade", params.toString()) }

    /** A tap for Select Object at [u], [v] of the view (0–1). */
    fun objectTap(u: Float, v: Float) {
        val ed = editor ?: return
        val e = engine ?: return
        val t = ed.objectTap ?: return
        if (t.working) return
        val (x, y) = ed.geometry?.let { g -> Affine.of(g.toPhoto)?.apply(u.toDouble(), v.toDouble()) } ?: (u.toDouble() to v.toDouble())
        if (x !in 0.0..1.0 || y !in 0.0..1.0) return
        val leaving = t.leaveOut && t.include.isNotEmpty()
        if (leaving) t.exclude += x to y else t.include += x to y
        t.working = true
        viewModelScope.launch {
            val r = runCatching {
                val img = t.image ?: withContext(e.viewRenders) { e.session.renderSegmentInput(ed.photoId, 1024u) }.also { t.image = it }
                withContext(aiRuns) { aiSelect.objectAt(t, segInput(img), t.include.toList(), t.exclude.toList()) }
            }
            if (ed.objectTap !== t) return@launch
            r.onFailure {
                if (leaving) t.exclude.removeAt(t.exclude.lastIndex) else t.include.removeAt(t.include.lastIndex)
                t.working = false
                say(aiProblem(it))
            }.onSuccess { seg -> applyObject(ed, e, t, seg) }
        }
    }

    private fun applyObject(ed: EditorState, e: Engine, t: ObjectTap, seg: String) {
        fun pts(l: List<Pair<Double, Double>>) = JSONArray().apply { l.forEach { (x, y) -> put(JSONArray().put(x).put(y)) } }
        fun xy(l: List<Pair<Double, Double>>) = JSONArray().apply { l.forEach { (x, y) -> put(JSONObject().put("x", x).put("y", y)) } }
        val first = t.mask == null
        val (cmd, params) = if (first) {
            val p = JSONObject().put("kind", "object").put("points", pts(t.include)).put("exclude", pts(t.exclude)).put("seg", JSONObject(seg))
            if (t.op != null) p.put("id", (ed.selectedMask ?: return).toLong()).put("op", t.op) else p.put("name", "Object")
            (if (t.op == null) "mask.add" else "mask.addComponent") to p
        } else {
            val shape = JSONObject().put("kind", "object").put("hint", xy(t.include)).put("seg", JSONObject(seg))
            if (t.exclude.isNotEmpty()) shape.put("exclude", xy(t.exclude))
            "mask.update" to JSONObject().put("id", t.mask!!.toLong()).put("component", t.part).put("shape", shape)
        }
        viewModelScope.launch {
            runCatching {
                e.command {
                    execute(cmd, params.toString())
                    val sel = selectedMask()
                    Triple(sel, masks(ed.photoId), snapshot(ed.photoId))
                }
            }.onSuccess { (sel, ms, snap) ->
                if (first) {
                    t.mask = sel
                    t.part = (ms.firstOrNull { it.id == sel }?.components?.size ?: 1) - 1
                    if (t.op == null) ed.maskPart = 0
                }
                ed.update(snap)
                t.working = false
                refreshMasks(lastPart = true)
                showNewMask(ed)
                requestView()
            }.onFailure {
                t.working = false
                say(it.message)
            }
        }
    }

    /** Select Object finished. */
    fun objectDone() {
        val ed = editor ?: return
        ed.objectTap = null
        aiSelect.forgetObject()
    }

    /** A part of [kind] added to the edited mask ([op] `add`) or taken from it (`subtract`); then it's the part edited. */
    fun addMaskPart(op: String, kind: String) = newShape(kind, op)

    /**
     * A new colour or luminance range mask ([op] null) or part (`add`, `subtract`), then its picker,
     * as the reference's: the part and what's picked for it are one step, the picker's Cancel takes
     * them back.
     */
    private fun startRangeMask(kind: String, op: String?) {
        val ed = editor ?: return
        ed.placing = null
        val e = engine ?: return
        val params = JSONObject().put("kind", kind)
        // a luminance range starts as the whole scale (0 / 0 to 100 / 100), ranked: by rank in the
        // photo's own luminance (both as the reference's)
        if (kind == "luminanceRange") params.put("lo", 0.0).put("hi", 1.0).put("loFeather", 0.0).put("hiFeather", 0.0).put("ranked", true)
        // a colour range selects by hue first (lightness counting little), as the reference's
        if (kind == "colorRange") params.put("hueFirst", true)
        if (op != null) params.put("id", (ed.selectedMask ?: return).toLong()).put("op", op)
        ed.maskPicker = null
        viewModelScope.launch {
            runCatching {
                e.command {
                    val mark = historyDepth()
                    beginAdjustment(kindLabel(kind))
                    execute(if (op == null) "mask.add" else "mask.addComponent", params.toString())
                    Triple(mark, masks(ed.photoId), selectedMask() to viewGeometry(ed.photoId))
                }
            }.onSuccess { (mark, ms, sg) ->
                ed.masks = ms
                ed.geometry = sg.second
                val m = ms.firstOrNull { it.id == sg.first } ?: return@onSuccess
                val part = m.components.size - 1
                ed.selectedMask = m.id
                ed.maskPart = part
                // in the mode last used, as the reference's
                ed.rangePicker = RangePicker(kind, m.id, part, creating = true, mode = pickerMode, ring = null, area = null).also { it.mark = mark }
                requestView()
            }.onFailure { say(it.message) }
        }
    }

    /** The edited part's Pick: its picker again, at the point or over the area it last picked; Cancel puts it back as it was. */
    fun repickPart() {
        val ed = editor ?: return
        val e = engine ?: return
        val mask = ed.masks.firstOrNull { it.id == ed.selectedMask } ?: return
        val i = ed.maskPart
        val part = mask.components.getOrNull(i)?.takeIf { it.kind == "colorRange" || it.kind == "luminanceRange" } ?: return
        val picked = runCatching { JSONObject(part.shape).optJSONArray("picked") }.getOrNull()
        val pts = (0 until (picked?.length() ?: 0)).mapNotNull { k -> picked?.optJSONObject(k)?.let { it.optDouble("x") to it.optDouble("y") } }
        val area = pts.takeIf { it.size == 2 }?.let { listOf(it[0].first, it[0].second, it[1].first, it[1].second) }
        // an area's ring (should the mode change) is in its middle
        val ring = area?.let { ((it[0] + it[2]) / 2) to ((it[1] + it[3]) / 2) } ?: pts.firstOrNull()
        val picker = RangePicker(part.kind, mask.id, i, creating = false, mode = if (area != null) "area" else "point", ring = ring, area = area)
        ed.rangePicker = picker
        ed.maskSection = null
        viewModelScope.launch {
            runCatching {
                e.command {
                    val mark = historyDepth()
                    beginAdjustment(kindLabel(part.kind))
                    mark
                }
            }.onSuccess { picker.mark = it }
        }
        showNewMask(ed)
    }

    /** The range picker's Mode last chosen (`point` or `area`): a new picker opens in it, as the reference's. */
    private var pickerMode = prefs.getString("pickerMode", "point") ?: "point"

    /** The picker's Mode: the ring (`point`) or an area (`area`); kept for the next picker. */
    fun setPickerMode(mode: String) {
        val p = editor?.rangePicker ?: return
        p.mode = mode
        pickerMode = mode
        prefs.edit().putString("pickerMode", mode).apply()
    }

    private var pickBusy = false
    private var pickPending: JSONObject? = null

    /** The ring moved to [x], [y] of the photo: it samples there (the latest place only while one is under way). */
    fun pickAt(x: Double, y: Double) {
        val p = editor?.rangePicker ?: return
        p.ring = x to y
        samplePicked(JSONObject().put("x", x).put("y", y))
    }

    /** An area dragged on the photo, corners [x0], [y0] and [x1], [y1]: it samples its colours (or lightnesses). */
    fun pickArea(x0: Double, y0: Double, x1: Double, y1: Double) {
        val p = editor?.rangePicker ?: return
        p.area = listOf(x0, y0, x1, y1)
        p.ring = ((x0 + x1) / 2) to ((y0 + y1) / 2)
        samplePicked(JSONObject().put("x0", x0).put("y0", y0).put("x1", x1).put("y1", y1))
    }

    private fun samplePicked(at: JSONObject) {
        val ed = editor ?: return
        val e = engine ?: return
        val p = ed.rangePicker ?: return
        if (pickBusy) {
            pickPending = at
            return
        }
        pickBusy = true
        val params = JSONObject(at.toString()).put("id", p.mask.toLong()).put("component", p.part)
        val command = if (p.color) "mask.sampleColor" else "mask.sampleLuminance"
        viewModelScope.launch {
            val r = runCatching { e.command { execute(command, params.toString()); masks(ed.photoId) } }
            pickBusy = false
            r.onSuccess { ms ->
                if (ed.rangePicker !== p) return@onSuccess
                ed.masks = ms
                ed.liveStops = null
                p.sampled = true
                // the mask shows as it's picked, as the reference's
                if (!ed.showMaskOverlay) ed.showMaskOverlay = true
                requestView(draft = true)
            }
            pickPending?.let {
                pickPending = null
                samplePicked(it)
            }
        }
    }

    /** The ring let go: the photo at its full size. */
    fun pickDone() = requestView()

    /** The picker's Refine (`refine`) moving. */
    fun pickerShapeValue(key: String, value: Double) {
        val ed = editor ?: return
        val p = ed.rangePicker ?: return
        val mask = ed.masks.firstOrNull { it.id == p.mask } ?: return
        ed.liveShape = ed.liveShape + (key to value)
        val shape = partShape(mask, p.part).put(key, value)
        sendPickerShape(p, shape)
    }

    /** The picker's luminance range moving: its four lightnesses. */
    fun pickerStops(stops: List<Double>) {
        val ed = editor ?: return
        val p = ed.rangePicker ?: return
        val mask = ed.masks.firstOrNull { it.id == p.mask } ?: return
        ed.liveStops = stops
        sendPickerShape(p, luminanceShape(partShape(mask, p.part), stops))
    }

    private fun sendPickerShape(p: RangePicker, shape: JSONObject) {
        val ed = editor ?: return
        val e = engine ?: return
        val params = JSONObject().put("id", p.mask.toLong()).put("component", p.part).put("shape", shape).toString()
        viewModelScope.launch {
            runCatching { e.command { execute("mask.update", params); masks(ed.photoId) } }.onSuccess { ms ->
                if (ed.rangePicker === p) ed.masks = ms
                requestView(draft = true)
            }
        }
    }

    /** A picker's slider let go: the photo at its full size, the values the engine's. */
    fun pickerSliderDone() {
        val ed = editor ?: return
        ed.liveShape = emptyMap()
        ed.liveStops = null
        requestView()
    }

    /** The picker's Apply: what was picked is one step; the part stays edited (the masks' pictures follow). */
    fun applyRangePicker() {
        val ed = editor ?: return
        val e = engine ?: return
        val p = ed.rangePicker?.takeIf { it.sampled } ?: return
        ed.rangePicker = null
        ed.liveShape = emptyMap()
        ed.liveStops = null
        ed.maskPart = p.part
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) } }.onSuccess { ed.update(it) }
            refreshMasks()
            requestView()
        }
    }

    /** The picker's Cancel: a part it made goes (its mask too, if it was the first), one picked again is put back. */
    fun cancelRangePicker() {
        val ed = editor ?: return
        val p = ed.rangePicker ?: return
        ed.rangePicker = null
        ed.liveShape = emptyMap()
        ed.liveStops = null
        val mark = p.mark
        if (p.creating) ed.maskPart = (p.part - 1).coerceAtLeast(0)
        edit(after = { refreshMasks() }) { if (mark != null) it.discardTo(mark) else it.endAdjustment() }
    }

    /** Edit part [i] of the edited mask (its handles on the photo, its tools on the bar). */
    fun selectMaskPart(i: Int) {
        val ed = editor ?: return
        ed.placing = null
        ed.maskPart = i
    }

    /** A part's `invert`, `hide` (again: show) or `delete` (the last one takes its mask with it): one step. */
    fun partCommand(i: Int, action: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (action == "delete") ed.maskPart = (i - 1).coerceAtLeast(0)
        val params = JSONObject().put("id", mask.toLong()).put("component", i).put("action", action)
        edit(after = { refreshMasks() }) { it.execute("mask.component", params.toString()) }
    }

    /** Part [i]'s copy, named [name], just above it (the newer) and edited next. */
    fun duplicatePart(i: Int, name: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        val params = JSONObject().put("id", mask.toLong()).put("component", i).put("action", "duplicate").put("name", name)
        ed.maskPart = i + 1
        edit(after = { refreshMasks() }) { it.execute("mask.component", params.toString()) }
    }

    /** Part [i] adding to its mask or subtracting from it ([op] `add`, `subtract`). */
    fun partOp(i: Int, op: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        val params = JSONObject().put("id", mask.toLong()).put("component", i).put("action", "op").put("op", op)
        edit(after = { refreshMasks() }) { it.execute("mask.component", params.toString()) }
    }

    /** Part [i]'s new name (a blank one is ignored). */
    fun renamePart(i: Int, name: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (name.isBlank()) return
        val params = JSONObject().put("id", mask.toLong()).put("component", i).put("action", "rename").put("name", name.trim())
        edit(after = { refreshMasks() }) { it.execute("mask.component", params.toString()) }
    }

    /** Masking's Cancel (its mode's X): with changes since it opened, asks first, as the reference's; else it just closes. */
    fun cancelMasking() {
        val ed = editor ?: return
        // only the gradient not drawn yet
        if (ed.placing != null) {
            ed.placing = null
            return
        }
        val e = engine ?: return
        val mark = ed.maskingMark ?: return closeMasking(ed)
        viewModelScope.launch {
            runCatching { e.command { historyDepth() } }.onSuccess { depth ->
                ed.discardMasking = depth != mark
                if (depth == mark) closeMasking(ed)
            }
        }
    }

    /** The discard question's Discard changes: every step since Masking opened, taken back for good, and Masking closed. */
    fun discardMaskingChanges() {
        val ed = editor ?: return
        ed.discardMasking = false
        val mark = ed.maskingMark
        closeMasking(ed)
        if (mark != null) edit(after = ::refreshToolState) { s -> s.discardTo(mark) }
    }

    /** Masking's Apply (its mode's ✓): its changes kept, Masking closed. */
    fun applyMasking() {
        val ed = editor ?: return
        if (ed.placing != null) {
            ed.placing = null
            return
        }
        closeMasking(ed)
    }

    private fun closeMasking(ed: EditorState) {
        ed.placing = null
        if (ed.tool != MainTool.MASKING) return
        ed.maskingEdited = false
        ed.rangePicker = null
        ed.partsPage = null
        ed.maskPicker = null
        ed.maskSection = null
        ed.maskingMark = null
        ed.tool = null
        requestView()
    }

    /** A command on the edited mask (`mask.invert`, `mask.duplicate`, `mask.delete`). */
    fun maskCommand(id: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (id == "mask.delete") {
            ed.selectedMask = null
            ed.maskSection = null
        }
        edit(after = { refreshMasks() }) { it.execute(id, JSONObject().put("id", mask.toLong()).toString()) }
    }

    /** The edited mask's new name (its menu's Rename); a blank one is ignored. */
    fun renameMask(name: String) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (name.isBlank()) return
        edit(after = { refreshMasks() }) { it.execute("mask.rename", JSONObject().put("id", mask.toLong()).put("name", name.trim()).toString()) }
    }

    /** The edited mask's effect hidden, or shown again (its menu's Hide and Show). */
    fun toggleMaskVisible() = maskCommand("mask.visible")

    /** A copy of the edited mask that selects the rest of the photo, edited next (its menu's Duplicate and invert). */
    fun duplicateInvertedMask() {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        edit(after = { refreshMasks() }) { it.execute("mask.duplicate", JSONObject().put("id", mask.toLong()).put("invert", true).toString()) }
    }

    private fun beginMaskChange() {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.adjusting == "mask") return
        ed.adjusting = "mask"
        viewModelScope.launch { runCatching { e.command { beginAdjustment("Mask") } } }
    }

    private fun endMaskChange(after: () -> Unit) {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.adjusting != "mask") return after()
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) } }.onSuccess { ed.update(it) }
            refreshMasks()
            after()
            requestView()
        }
    }

    /** A local slider moving: [key] of the edited mask (`exposure`…) to [value]. */
    fun setLocal(key: String, value: Double) {
        val ed = editor ?: return
        val e = engine ?: return
        val mask = ed.selectedMask ?: return
        ed.liveLocal = ed.liveLocal + (key to value)
        // the overlay goes as an adjustment begins, unless it's shown always (the reference's)
        if (ed.showMaskOverlay && !maskOverlayAlways) ed.showMaskOverlay = false
        beginMaskChange()
        val params = JSONObject().put("id", mask.toLong()).put("values", JSONObject().put(key, value)).toString()
        viewModelScope.launch {
            runCatching { e.command { execute("mask.adjust", params) } }.onSuccess { requestView(draft = true) }
        }
    }

    fun localDone() = endMaskChange { editor?.liveLocal = emptyMap() }

    /** The edited mask's shape with [key] (`feather`, `refine`, `lo`, `hi`) at [value]. */
    fun setShapeValue(key: String, value: Double) {
        val ed = editor ?: return
        val mask = ed.masks.firstOrNull { it.id == ed.selectedMask } ?: return
        ed.liveShape = ed.liveShape + (key to value)
        val shape = partShape(mask, ed.maskPart)
        ed.liveShape.forEach { (k, v) -> shape.put(k, v) }
        beginMaskChange()
        sendShape(shape)
    }

    fun shapeDone() = endMaskChange { editor?.liveShape = emptyMap() }

    fun beginShapeDrag() = beginMaskChange()

    /** A radial's or linear's handle moving: the whole new shape. */
    fun dragShape(shape: JSONObject) {
        val ed = editor ?: return
        ed.liveShapeJson = shape.toString()
        sendShape(shape)
    }

    fun endShapeDrag() = endMaskChange { editor?.liveShapeJson = null }

    private fun sendShape(shape: JSONObject) {
        val ed = editor ?: return
        val e = engine ?: return
        val mask = ed.selectedMask ?: return
        val params = JSONObject().put("id", mask.toLong()).put("component", ed.maskPart).put("shape", shape).toString()
        viewModelScope.launch {
            runCatching { e.command { execute("mask.update", params) } }.onSuccess { requestView(draft = true) }
        }
    }

    /** The brush's size (its slider's, thousandths) and feather: its rings show it. */
    fun setMaskBrushSize(size: Double) {
        val ed = editor ?: return
        ed.maskBrushSize = (size / 1000).toFloat()
        ed.maskBrushTouched++
    }

    fun setMaskBrushFeather(feather: Double) {
        val ed = editor ?: return
        ed.maskBrushFeather = feather.toFloat()
        ed.maskBrushTouched++
    }

    /**
     * A brush stroke over [points] (the photo's 0–1): painting into the mask, or erasing. The brush has
     * its size on the screen, so on a photo [zoom] times in it is that much finer.
     */
    fun brushStroke(points: List<Pair<Double, Double>>, zoom: Float) {
        val ed = editor ?: return
        val mask = ed.selectedMask ?: return
        if (points.isEmpty()) return
        val params = JSONObject()
            .put("id", mask.toLong())
            .put("points", org.json.JSONArray(points.map { (x, y) -> org.json.JSONArray().put(x).put(y) }))
            .put("size", ed.maskBrushSize / zoom.coerceAtLeast(1f).toDouble())
            .put("feather", ed.maskBrushFeather.toDouble())
            .put("flow", ed.maskBrushFlow.toDouble())
            .put("erase", ed.maskErase)
            // painted as the reference's brush: the feather spreads past the radius, flow builds up
            .put("spread", true)
        edit(after = { refreshMasks() }) { it.execute("mask.brushStroke", params.toString()) }
    }

    /**
     * The masking options, as the reference's, kept between launches: the mask overlay shown always
     * (else it shows for a new mask and goes as an adjustment begins), its mode (`color`, `colorOnBw`,
     * `imageOnBw`, `imageOnBlack`, `imageOnWhite`, `whiteOnBlack`), colour (`0xRRGGBB`) and opacity
     * (0..100); and the tool overlay (a shape's lines and handles) shown always, else while a finger is
     * on the photo.
     */
    var maskOverlayAlways by mutableStateOf(prefs.getBoolean("maskOverlayAlways", false))
        private set
    var maskOverlayMode by mutableStateOf(prefs.getString("maskOverlayMode", "color") ?: "color")
        private set
    var maskOverlayColor by mutableStateOf(prefs.getInt("maskOverlayColor", 0xFF0000))
        private set
    var maskOverlayOpacity by mutableStateOf(prefs.getInt("maskOverlayOpacity", 50))
        private set
    var toolOverlayAlways by mutableStateOf(prefs.getBoolean("toolOverlayAlways", true))
        private set

    fun setMaskOptions(
        always: Boolean = maskOverlayAlways,
        mode: String = maskOverlayMode,
        color: Int = maskOverlayColor,
        opacity: Int = maskOverlayOpacity,
        tools: Boolean = toolOverlayAlways,
    ) {
        maskOverlayAlways = always
        maskOverlayMode = mode
        maskOverlayColor = color
        maskOverlayOpacity = opacity.coerceIn(0, 100)
        toolOverlayAlways = tools
        prefs.edit().putBoolean("maskOverlayAlways", always).putString("maskOverlayMode", mode).putInt("maskOverlayColor", color)
            .putInt("maskOverlayOpacity", maskOverlayOpacity).putBoolean("toolOverlayAlways", tools).apply()
        val ed = editor ?: return
        // shown always: on now; a change of look shows itself
        if (always) ed.showMaskOverlay = true
        if (ed.showMaskOverlay) requestView()
    }

    /** The mask overlay for a new mask or part (the reference's), unless it's hidden for good by the toggle. */
    private fun showNewMask(ed: EditorState) {
        if (!ed.showMaskOverlay) {
            ed.showMaskOverlay = true
            requestView()
        }
    }

    /** The mask tinted over the photo, or not. */
    fun toggleMaskOverlay() {
        val ed = editor ?: return
        ed.showMaskOverlay = !ed.showMaskOverlay
        requestView()
    }

    // ------------------------------------------------------------------ targeted adjustment

    /** Targeted adjustment on or off ([target]: `curve`, `hue`, `sat`, `lum`; null: off). */
    fun setTargeting(target: String?) {
        val ed = editor ?: return
        ed.targeting = target
        // the view ↔ photo map, for where the finger is
        if (target != null) engine?.let { e -> viewModelScope.launch { runCatching { e.command { viewGeometry(ed.photoId) } }.onSuccess { ed.geometry = it } } }
    }

    /** A finger on the photo for targeted adjustment: what it does until it lifts is one step. */
    fun beginTargeted() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = "targeted"
        viewModelScope.launch { runCatching { e.command { beginAdjustment("Targeted Adjustment") } } }
    }

    /** [delta] slider units (point curves: output levels) at [x], [y] of the view (0–1). */
    fun targeted(x: Float, y: Float, delta: Double) {
        val ed = editor ?: return
        val e = engine ?: return
        val target = ed.targeting ?: return
        val (px, py) = ed.geometry?.let { g -> Affine.of(g.toPhoto)?.apply(x.toDouble(), y.toDouble()) } ?: (x.toDouble() to y.toDouble())
        val params = JSONObject().put("target", target).put("x", px).put("y", py).put("delta", delta)
        if (target == "curve" && ed.curveChannel != "parametric") params.put("channel", ed.curveChannel)
        viewModelScope.launch {
            runCatching { e.command { execute("develop.targeted", params.toString()) } }.onSuccess { r ->
                // the sliders follow
                runCatching { JSONObject(r) }.getOrNull()?.let { changed ->
                    ed.controls = ed.controls.map { c -> if (changed.has(c.id)) c.copy(value = changed.optDouble(c.id, c.value)) else c }
                    // Mix shows the colour the finger moves most
                    val band = changed.keys().asSequence().filter { it.startsWith("mixer.") }.maxByOrNull { abs(changed.optDouble(it, 0.0)) }?.split('.')?.getOrNull(1)
                    bandIds.indexOf(band).takeIf { it >= 0 }?.let { ed.mixerBand = it }
                }
                if (target == "curve") refreshCurve()
                requestView(draft = true)
            }
        }
    }

    fun endTargeted() {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.adjusting != "targeted") return
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) } }.onSuccess { ed.update(it) }
            if (ed.targeting == "curve") refreshCurve()
            requestView()
        }
    }

    // ------------------------------------------------------------------ grading wheels

    /** A finger on a grading wheel: what it does until it lifts is one step. */
    fun beginWheel(range: String) {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = "grading"
        val label = range.replaceFirstChar { it.uppercase() } + " Grading"
        viewModelScope.launch { runCatching { e.command { beginAdjustment(label) } } }
    }

    /** A grading wheel's point: [range]'s hue (degrees) and saturation (0–100) together. */
    fun dragWheel(range: String, hue: Double, sat: Double) {
        val ed = editor ?: return
        val e = engine ?: return
        val values = mapOf("grading.$range.hue" to hue, "grading.$range.sat" to sat)
        ed.controls = ed.controls.map { c -> values[c.id]?.let { c.copy(value = it) } ?: c }
        val params = JSONObject().put("values", JSONObject(values)).toString()
        viewModelScope.launch { runCatching { e.command { execute("develop.set", params) } }.onSuccess { requestView(draft = true) } }
    }

    fun endWheel() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) } }.onSuccess { ed.update(it) }
            requestView()
        }
    }

    // ------------------------------------------------------------------ curve

    /** Light › Curve: the curves over the photo, their channels and presets in the panel. */
    fun openCurve() {
        val ed = editor ?: return
        ed.sub = "curve"
        refreshCurve()
    }

    private fun refreshCurve() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch { runCatching { e.command { toneCurve(ed.photoId) } }.onSuccess { ed.curve = it } }
    }

    fun setCurveChannel(channel: String) {
        editor?.curveChannel = channel
    }

    /** A finger takes the curve: what it does until it lifts is one step. */
    fun beginCurveDrag() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = "curve"
        viewModelScope.launch { runCatching { e.command { beginAdjustment("Tone Curve") } } }
    }

    /** The open channel's points while a finger moves one. */
    fun dragCurve(points: List<Pair<Double, Double>>) {
        val ed = editor ?: return
        val e = engine ?: return
        ed.liveCurve = points
        val params = curveParams(ed.curveChannel, points)
        viewModelScope.launch { runCatching { e.command { execute("develop.curve", params) } }.onSuccess { requestView(draft = true) } }
    }

    fun endCurveDrag() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) to toneCurve(ed.photoId) } }.onSuccess { (snap, curve) ->
                ed.update(snap)
                ed.curve = curve
            }
            ed.liveCurve = null
            requestView()
        }
    }

    /** The open channel's points set at once (a point added or taken away): one step. */
    fun setCurvePoints(points: List<Pair<Double, Double>>) {
        val ed = editor ?: return
        val params = curveParams(ed.curveChannel, points)
        edit(after = ::refreshCurve) { it.execute("develop.curve", params) }
    }

    /** A point-curve preset on all four point curves (the parametric curve stays). */
    fun applyCurvePreset(name: String) = edit(after = ::refreshCurve) { it.execute("curve.applyPreset", JSONObject().put("name", name).toString()) }

    /** The open channel back to a straight line (the parametric one: its regions and splits back to theirs). */
    fun resetCurveChannel() {
        val ed = editor ?: return
        val channel = ed.curveChannel
        edit(after = ::refreshCurve) { it.execute("curve.reset", JSONObject().put("channel", channel).toString()) }
    }

    private fun curveParams(channel: String, points: List<Pair<Double, Double>>) =
        JSONObject().put("channel", channel).put("points", JSONArray(points.map { (x, y) -> JSONArray().put(x).put(y) })).toString()

    // ------------------------------------------------------------------ actions

    /** An action of Actions' row: Auto and Fix angle apply at once (one step each), Rate opens its panel (again: closes it). */
    fun runAction(a: QuickAction) {
        val ed = editor ?: return
        when (a) {
            QuickAction.AUTO -> edit(after = { say("Auto settings applied") }) { it.execute("develop.auto", "{}") }
            // Upright's automatic correction, cropped to leave no blank corners: one step
            QuickAction.FIX_ANGLE -> edit(after = { say("Angle fixed") }) { s ->
                s.beginAdjustment("Fix Angle")
                try {
                    s.execute("geometry.upright", JSONObject().put("mode", "auto").toString())
                    s.execute("develop.merge", JSONObject().put("settings", JSONObject().put("geometry", JSONObject().put("constrain_crop", true))).toString())
                } finally {
                    s.endAdjustment()
                }
            }
        }
    }

    /** Crop › Geometry's switch: crop the corners an Upright or transform leaves blank (one step Cancel takes back). */
    fun setConstrainCrop(on: Boolean) =
        cropCommand("develop.merge", JSONObject().put("settings", JSONObject().put("geometry", JSONObject().put("constrain_crop", on))).put("label", "Constrain Crop"))

    /** Remove's Objects. */
    val remover by lazy { ObjectRemover(this) }
    val noise by lazy { NoiseRemover(this) }

    /** [f]'s download asked for; once it is here, [then]. */
    internal fun askForModel(f: AiFeature, then: () -> Unit) {
        aiPrompt = AiPrompt(f, null, null, then)
    }

    /** The photo on the screen drawn again: its noise changed ([part]: only in the part a zoomed view shows). */
    internal fun redraw(part: Boolean) = if (part && editor?.detail != null) requestDetail(again = true) else requestView(keepSharp = true)

    /** The open photo's noise removed, by [amount] (null: as before), or not. */
    internal fun setNoise(on: Boolean, amount: Double?) {
        val id = editor?.photoId ?: return
        edit(render = false, after = { redraw(part = false) }) { it.setNoise(listOf(id), on, amount) }
    }

    /** The settings of [ids] changed together: the grid, the other devices, and nothing chosen any more. */
    internal fun selectionChanged(ids: List<ULong>) {
        if (selecting) endSelecting()
        shareEdits(ids)
        viewModelScope.launch { refreshPhotos() }
    }

    /** The photo held with Detail › Noise open: only its noise comes back, else it is as it was before every edit. */
    fun hold(on: Boolean) {
        val ed = editor ?: return
        if (ed.withoutClear || (on && !ed.showingBefore && clear.compares(ed))) {
            ed.withoutClear = on
            return requestView()
        }
        val noisy = ed.tool == MainTool.EDIT && ed.section == EditSection.DETAIL && ed.detailTab == "noise" && ed.noise?.let { it.stage == NoiseStage.READY || it.shown } == true
        if (on && !noisy || ed.showingBefore) return showBefore(on)
        if (ed.withNoise == on) return
        ed.withNoise = on
        requestView(keepSharp = true)
    }

    /** Effects › Keep subject clear. */
    val clear by lazy { KeepClear(this) }

    /** What stays clear of Glow and Halation changed by hand, as one step. */
    internal fun clearChanged(command: String, params: JSONObject) = edit { it.execute(command, params.toString()) }

    /** The photo drawn again, with or without the red of what stays clear. */
    internal fun viewAgain() {
        requestView()
        requestDetail(again = true)
    }

    /** The open photo's settings changed without a slider: its panels and its picture follow. */
    internal fun readAgain() = edit {}

    /** The thing tapped last needn't be ready for another tap. */
    internal fun forgetTapped() {
        viewModelScope.launch { finding { it.forgetObject() } }
    }

    /** Masks for parts of a person. */
    val parts by lazy { PartsDesk(this) }

    /** Run the model that finds a tapped thing (one selection at a time). */
    internal suspend fun <T> finding(block: (AiSelect) -> T): T = withContext(aiRuns) { block(aiSelect) }

    /** [ed]'s spots changed ([ObjectRemover]): its panels and its picture follow. */
    internal suspend fun spotsChanged(ed: EditorState) {
        val e = engine ?: return
        val (snap, sp) = e.command { snapshot(ed.photoId) to spots(ed.photoId) }
        if (editor !== ed) return
        ed.update(snap)
        ed.spots = sp
        ed.detail = null
        requestView()
        requestDetail()
    }

    /** A spot over [points] (the photo's 0–1): one point a round spot, more a brushed path. */
    fun addSpot(points: List<Pair<Double, Double>>) {
        val ed = editor ?: return
        if (points.isEmpty()) return
        val params = JSONObject()
            .put("mode", ed.removeMode)
            .put("points", JSONArray(points.map { (x, y) -> JSONArray().put(x).put(y) }))
            .put("size", ed.brushSize.toDouble())
            .put("feather", ed.brushFeather.toDouble())
            .put("opacity", ed.brushOpacity.toDouble())
        edit(after = { refreshSpots() }) { it.execute("spot.add", params.toString()) }
    }

    /** Pick spot [index]: the panel's sliders become its settings. */
    fun selectSpot(index: Int) {
        val ed = editor ?: return
        val e = engine ?: return
        ed.selectedSpot = index
        ed.spots.getOrNull(index)?.let {
            ed.brushSize = it.size.toFloat()
            ed.brushFeather = it.feather.toFloat()
            ed.brushOpacity = it.opacity.toFloat()
        }
        viewModelScope.launch { runCatching { e.command { execute("spot.select", JSONObject().put("index", index).toString()) } } }
    }

    /** The picked spot moved by [dx], [dy] (the photo's 0–1); its source goes along (one step). */
    fun moveSpot(dx: Double, dy: Double) = updateSpot(JSONObject().put("move", JSONArray().put(dx).put(dy)))

    /** The picked spot's source moved by [dx], [dy] (one step). */
    fun moveSpotSource(dx: Double, dy: Double) = updateSpot(JSONObject().put("moveSource", JSONArray().put(dx).put(dy)))

    private fun updateSpot(params: JSONObject) {
        val ed = editor ?: return
        val i = ed.selectedSpot ?: return
        edit(after = { refreshSpots() }) { it.execute("spot.update", params.put("index", i).toString()) }
    }

    /** The spot menu's new source: the engine's next-best source for the picked spot (one step). */
    fun newSpotSource() {
        val ed = editor ?: return
        val i = ed.selectedSpot ?: return
        edit(after = { refreshSpots() }) { it.execute("spot.refreshSource", JSONObject().put("index", i).toString()) }
    }

    fun deleteSpot() {
        val ed = editor ?: return
        val i = ed.selectedSpot ?: return
        ed.selectedSpot = null
        edit(after = { refreshSpots() }) { it.execute("spot.delete", JSONObject().put("index", i).toString()) }
    }

    /** Remove, heal or clone: for the picked spot, else for the next ones. */
    fun setRemoveMode(mode: String) {
        val ed = editor ?: return
        val i = ed.selectedSpot
        if (i == null) {
            ed.removeMode = mode
            return
        }
        edit(after = { refreshSpots() }) { it.execute("spot.update", JSONObject().put("index", i).put("mode", mode).toString()) }
    }

    /** Read Guided Upright's guides again (after a change, on opening Geometry). */
    fun refreshGuides() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch { runCatching { e.command { uprightGuides(ed.photoId) } }.onSuccess { if (editor === ed) ed.guides = it } }
    }

    /** Guided Upright: the mode, which shows the photo without its crop to draw on (or back off). */
    fun setGuided(on: Boolean) {
        val mode = JSONObject().put("mode", if (on) "guided" else "off").toString()
        edit(after = {
            refreshCrop()
            refreshGuides()
        }) { it.execute("geometry.upright", mode) }
    }

    /** A guide drawn on the crop view from [a] to [b] (normalized): the fifth drops the oldest (one step). */
    fun addGuide(a: Pair<Double, Double>, b: Pair<Double, Double>) {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            val ends = runCatching { e.command { guidePoint(ed.photoId, a.first, a.second) to guidePoint(ed.photoId, b.first, b.second) } }.getOrNull() ?: return@launch
            val (p, q) = ends
            if (p.size != 2 || q.size != 2) return@launch
            val guide = JSONArray().put(JSONArray().put(p[0]).put(p[1]).put(q[0]).put(q[1]))
            val params = JSONObject().put("guides", guide).put("add", true).toString()
            edit(after = {
                refreshCrop()
                refreshGuides()
            }) { it.execute("geometry.guides", params) }
        }
    }

    /** Guided Upright's Clear: no guides (one step). */
    fun clearGuides() {
        val params = JSONObject().put("guides", JSONArray()).toString()
        edit(after = {
            refreshCrop()
            refreshGuides()
        }) { it.execute("geometry.guides", params) }
    }

    /** The brush's size (of the long edge), feather or opacity while a slider moves. */
    fun setBrush(size: Float? = null, feather: Float? = null, opacity: Float? = null) {
        val ed = editor ?: return
        size?.let { ed.brushSize = it.coerceIn(0.002f, 0.1f) }
        feather?.let { ed.brushFeather = it }
        opacity?.let { ed.brushOpacity = it }
    }

    /** A brush slider let go: the picked spot takes its settings (one step). */
    fun brushDone() {
        val ed = editor ?: return
        val i = ed.selectedSpot ?: return
        val params = JSONObject().put("index", i).put("size", ed.brushSize.toDouble()).put("feather", ed.brushFeather.toDouble()).put("opacity", ed.brushOpacity.toDouble())
        edit(after = { refreshSpots() }) { it.execute("spot.update", params.toString()) }
    }

    /** Leave Crop keeping what it did, back to the tool open before it. */
    fun applyCrop() {
        val ed = editor ?: return
        leaveCrop(ed)
        ed.modeMark = null
        requestView()
    }

    /** Leave Crop taking back everything done in it, back to the tool open before it. */
    fun cancelCrop() {
        val ed = editor ?: return
        leaveCrop(ed)
        // taken back for good: Redo doesn't bring a cancelled crop back
        discardMode(ed)
    }

    private fun leaveCrop(ed: EditorState) {
        ed.tool = ed.toolBeforeCrop
        ed.toolBeforeCrop = null
        ed.crop = null
        ed.pendingCrop = null
        when (ed.tool) {
            MainTool.MASKING -> refreshMasks()
            MainTool.REMOVE -> refreshSpots()
            else -> {}
        }
    }

    /** A crop command (`crop.reset`, `photo.rotateLeft`…) on the photo: one step Cancel can take back. */
    fun cropCommand(id: String, params: JSONObject = JSONObject(), photo: Boolean = false) {
        val ed = editor ?: return
        if (photo) params.put("ids", JSONArray().put(ed.photoId.toLong()))
        // a turn, flip or Upright changes the picture under the frame: the new frame waits for it
        if (!photo && id != "geometry.upright") {
            edit(after = { refreshCrop() }) { it.execute(id, params.toString()) }
            return
        }
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute(id, params.toString()); snapshot(ed.photoId) to cropFrame(ed.photoId) } }
                .onSuccess { (snap, frame) ->
                    ed.update(snap)
                    requestView()
                    if (ed.tool == MainTool.CROP) {
                        ed.pendingCrop = frame
                        ed.pendingCropSeq = requestSeq
                    }
                }
                .onFailure { say(it.message) }
        }
    }

    /** The waiting crop frame, once the render it waits for (request [seq] or later) is in. */
    private fun takePendingCrop(ed: EditorState, seq: Long) {
        val frame = ed.pendingCrop ?: return
        if (seq < ed.pendingCropSeq) return
        ed.pendingCrop = null
        if (ed.tool == MainTool.CROP) ed.crop = frame
    }

    /** [level]: straighten back to 0° too (the Original tile, as the reference's). */
    fun setCropAspect(aspect: String, level: Boolean = false) {
        editor?.cropFormat = null
        cropCommand("crop.aspect", JSONObject().put("aspect", aspect).put("level", level))
    }

    /** A social format's shape, the way round it has (a story is upright on any photo). */
    fun setCropFormat(format: CropFormat) {
        editor?.cropFormat = format.id
        cropCommand("crop.aspect", JSONObject().put("aspect", JSONArray().put(format.w).put(format.h)).put("asGiven", true))
    }

    /** A finger takes a crop handle: what it does until it lifts is one step. */
    fun beginCropDrag() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = "crop"
        viewModelScope.launch { runCatching { e.command { beginAdjustment("Crop") } } }
    }

    /** The crop while a handle moves ([rect]: `x0, y0, x1, y1` in the straightened frame). */
    fun dragCrop(rect: DoubleArray) {
        val e = engine ?: return
        val params = JSONObject().put("rect", JSONArray(rect.toList())).toString()
        viewModelScope.launch { runCatching { e.command { execute("crop.set", params) } } }
    }

    fun endCropDrag() {
        val ed = editor ?: return
        val e = engine ?: return
        ed.adjusting = null
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) to cropFrame(ed.photoId) } }.onSuccess { (snap, frame) ->
                ed.update(snap)
                ed.crop = frame
            }
        }
    }

    /** An Edit section: Auto applies at once, Profiles opens its mode, the others their panel (again: closes it). */
    fun selectSection(section: EditSection) {
        val ed = editor ?: return
        ed.sub = null
        ed.pickingWb = false
        ed.targeting = null
        when (section) {
            EditSection.AUTO -> edit(after = { say("Auto settings applied") }) { it.execute("develop.auto", "{}") }
            EditSection.PROFILES -> {
                ed.profileFrom = ed.state?.profile ?: "lc.color"
                ed.section = section
                markMode(ed)
            }
            else -> ed.section = if (ed.section == section) null else section
        }
    }

    /** Leave Profiles keeping the profile chosen. */
    fun applyProfiles() {
        val ed = editor ?: return
        ed.profileFrom = null
        ed.section = null
        ed.modeMark = null
    }

    /** Leave Profiles going back to the profile it started with (the profiles tried are taken back for good). */
    fun cancelProfiles() {
        val ed = editor ?: return
        ed.profileFrom = null
        ed.section = null
        discardMode(ed)
    }

    /** Note where the history is as a mode (Crop, Profiles) opens, for its Cancel. */
    private fun markMode(ed: EditorState) {
        val e = engine ?: return
        ed.modeMark = null
        // queued before any of the mode's own commands, so it is read first
        viewModelScope.launch { runCatching { e.command { historyDepth() } }.onSuccess { ed.modeMark = it } }
    }

    /** A mode's Cancel: every step since it opened, taken back for good (not left on Redo). */
    private fun discardMode(ed: EditorState) {
        val mark = ed.modeMark
        ed.modeMark = null
        if (mark == null) {
            requestView()
            return
        }
        edit(after = ::refreshToolState) { s -> s.discardTo(mark) }
    }

    fun toggleBlackAndWhite() = edit { it.execute("develop.treatment", "{}") }

    /** Settings were copied (the editor's Paste Settings can be used). */
    var hasCopiedSettings by mutableStateOf(false)
        private set

    /** Copy Settings: the edited photo's settings [groups] (the chosen ones are kept for next time). */
    fun copySettings(groups: Set<String> = copyGroups) {
        copyGroups = groups
        edit(render = false, after = {
            hasCopiedSettings = true
            say("Settings copied")
        }) { it.execute("develop.copy", JSONObject().put("groups", JSONArray(groups.toList())).toString()) }
    }

    /** The copied settings on the edited photo; their masks of the subject, the sky or a person are this photo's own. */
    fun pasteSettings(): Unit = pasteOnto("develop.paste", JSONObject(), { if (copiedFrom() == it) emptyList() else copiedSelects() }, ::pasteSettings)

    /** The edited photo's versions, newest first (Versions). */
    var versions by mutableStateOf<List<VersionInfo>>(emptyList())
        private set

    fun loadVersions() {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching { e.command { execute("photo.inspect", JSONObject().put("id", ed.photoId.toLong()).toString()) } }
                .onSuccess { if (editor === ed) versions = parseVersions(it) }
                .onFailure { say(it.message) }
        }
    }

    private fun versionCommand(command: String, params: JSONObject, render: Boolean = false, after: (() -> Unit)? = null) =
        edit(render = render, after = {
            loadVersions()
            after?.invoke()
        }) { it.execute(command, params.toString()) }

    fun createVersion(name: String) = versionCommand("version.create", JSONObject().put("name", name.trim().ifEmpty { "Version" })) { say("Version created") }

    /** The edited photo's settings become version [index]'s (one undo step). */
    fun restoreVersion(index: Int) = versionCommand("version.restore", JSONObject().put("index", index), render = true)

    fun renameVersion(index: Int, name: String) {
        if (name.isBlank()) return
        versionCommand("version.rename", JSONObject().put("index", index).put("name", name.trim()))
    }

    fun updateVersion(index: Int) = versionCommand("version.update", JSONObject().put("index", index)) { say("Version updated") }

    fun deleteVersion(index: Int) = versionCommand("version.delete", JSONObject().put("index", index))

    /** Versions' Delete: all autosaves ([auto]) or all named versions, as one undo step each. */
    fun deleteVersions(auto: Boolean) {
        // from the last, so the earlier indexes stay right
        val doomed = versions.filter { it.auto == auto }.map { it.index }.sortedDescending()
        if (doomed.isEmpty()) return
        edit(render = false, after = { loadVersions() }) { s -> doomed.forEach { i -> s.execute("version.delete", JSONObject().put("index", i).toString()) } }
    }

    // ---- edit variants (ROADMAP › "Edits like Lightroom")

    /** The edited photo's edit variants ([Variants.single] until one is made). */
    var variants by mutableStateOf(Variants.single)
        private set

    fun loadVariants() {
        val ed = editor ?: return
        variants = VariantStore.get(getApplication(), ed.photoId.toLong())
    }

    /** The named version holding variant [name]'s settings, as `version.restore` takes it. */
    private fun MobileSession.variantIndex(id: ULong, name: String): Int? =
        parseVersions(execute("photo.inspect", JSONObject().put("id", id.toLong()).toString()))
            .firstOrNull { !it.auto && it.name == Variants.versionName(name) }?.index

    /** Keep the settings being edited as variant [name]'s version. */
    private fun MobileSession.keepVariant(id: ULong, name: String) {
        val i = variantIndex(id, name)
        if (i != null) execute("version.update", JSONObject().put("index", i).toString())
        else execute("version.create", JSONObject().put("name", Variants.versionName(name)).toString())
    }

    /** Change the edited photo's variants by [change] (on the engine; null: no change), then keep and share them. */
    private fun variantOp(change: (MobileSession, ULong, Variants) -> Variants?) {
        val ed = editor ?: return
        val app = getApplication<Application>()
        val before = VariantStore.get(app, ed.photoId.toLong())
        var after: Variants? = null
        edit(after = {
            after?.let {
                VariantStore.put(app, ed.photoId.toLong(), it)
                if (editor === ed) variants = it
            }
            refreshToolState()
            loadVersions()
            shareEdits(listOf(ed.photoId))
        }) { s -> after = change(s, ed.photoId, before) }
    }

    /** A new variant, edited from now on: [fromScratch] from the unedited photo, else a copy of the one being edited. */
    fun newVariant(fromScratch: Boolean) = variantOp { s, id, v ->
        val name = v.nextName()
        s.keepVariant(id, v.current)
        if (fromScratch) s.execute("develop.reset", "{}")
        v.copy(names = v.names + name, current = name)
    }

    /** Edit variant [name] (the one being edited is kept first). */
    fun switchVariant(name: String) = variantOp { s, id, v ->
        if (name == v.current || name !in v.names) return@variantOp null
        s.keepVariant(id, v.current)
        s.variantIndex(id, name)?.let { s.execute("version.restore", JSONObject().put("index", it).toString()) }
        v.copy(current = name)
    }

    fun renameVariant(old: String, new: String) = variantOp { s, id, v ->
        val name = Variants.cleanName(new)
        if (name.isEmpty() || name.toIntOrNull() != null || name in v.names || old !in v.names) return@variantOp null
        s.variantIndex(id, old)?.let { s.execute("version.rename", JSONObject().put("index", it).put("name", Variants.versionName(name)).toString()) }
        fun r(n: String) = if (n == old) name else n
        v.copy(names = v.names.map(::r), current = r(v.current), main = v.main?.let(::r))
    }

    /** Delete variant [name]; when it's the one being edited, the main one (or the first) is edited instead. */
    fun deleteVariant(name: String) = variantOp { s, id, v ->
        if (v.names.size <= 1 || name !in v.names) return@variantOp null
        var current = v.current
        if (name == v.current) {
            current = v.mainName.takeIf { it != name } ?: v.names.first { it != name }
            s.variantIndex(id, current)?.let { s.execute("version.restore", JSONObject().put("index", it).toString()) }
        }
        s.variantIndex(id, name)?.let { s.execute("version.delete", JSONObject().put("index", it).toString()) }
        v.copy(names = v.names - name, current = current, main = v.main?.takeIf { it != name })
    }

    /** Variant [name] is shown in place of the photo (Shutterkeep) and saved first. */
    fun makeMain(name: String) {
        val ed = editor ?: return
        val app = getApplication<Application>()
        val v = VariantStore.get(app, ed.photoId.toLong())
        if (name !in v.names) return
        val now = v.copy(main = name, mainAt = maxOf(System.currentTimeMillis(), v.mainAt + 1))
        VariantStore.put(app, ed.photoId.toLong(), now)
        variants = now
        say("${now.label(name)} is the main edit")
        shareEdits(listOf(ed.photoId))
    }

    /** Each variant's whole develop settings (the one being edited: as it is now). */
    suspend fun variantSettings(): Map<String, String> {
        val ed = editor ?: return emptyMap()
        val e = engine ?: return emptyMap()
        val v = variants
        return runCatching {
            e.command {
                val o = JSONObject(execute("photo.inspect", JSONObject().put("id", ed.photoId.toLong()).toString()))
                val saved = parseVersions(o.toString()).mapNotNull { ver -> Variants.variantOf(ver.name, ver.auto)?.let { it to ver.settings } }.toMap()
                v.names.mapNotNull { n -> if (n == v.current) o.optJSONObject("develop")?.toString()?.let { n to it } else saved[n]?.let { n to it } }.toMap()
            }
        }.getOrDefault(emptyMap())
    }

    /** The edited photo unedited (as imported), long edge [edge]. */
    suspend fun originalPreview(edge: Int): ImageBitmap? {
        val ed = editor ?: return null
        val e = engine ?: return null
        return withContext(e.looks) {
            runCatching { e.session.renderResetThumbnail(ed.photoId, "import", null, edge.toUInt()).toImageBitmap() }.getOrNull()
        }
    }

    /** The edited photo with whole develop [settings] (a version's), long edge [edge]. */
    suspend fun settingsPreview(settings: String, edge: Int): ImageBitmap? {
        val ed = editor ?: return null
        val e = engine ?: return null
        return withContext(e.looks) {
            runCatching { e.session.renderResetThumbnail(ed.photoId, "import", settings, edge.toUInt()).toImageBitmap() }.getOrNull()
        }
    }

    /** The settings groups the edited photo has changed (Copy Settings' "Modified"). */
    suspend fun modifiedGroups(): Set<String> {
        val ed = editor ?: return emptySet()
        val e = engine ?: return emptySet()
        return withContext(e.looks) { runCatching { e.session.modifiedGroups(ed.photoId).toSet() }.getOrDefault(emptySet()) }
    }

    /** The groups Copy Settings chose last (the engine's default ones at first). */
    var copyGroups by mutableStateOf(defaultSettingsGroups)
        private set

    /** Apply from previous: [basics] the previous photo's basic adjustments only (white balance, tone, presence), else all it copies. */
    fun applyFromPrevious(basics: Boolean = false) {
        val groups = if (basics) BASIC_GROUPS else emptyList()
        val params = JSONObject().apply { if (basics) put("groups", JSONArray(groups)) }
        pasteOnto("develop.pastePrevious", params, { previousSelects(groups) }) { applyFromPrevious(basics) }
    }

    /** The edited photo with Apply from previous's [basics] or all applied (null: no previous photo). */
    suspend fun previousPreview(basics: Boolean): ImageBitmap? {
        val ed = editor ?: return null
        val e = engine ?: return null
        return withContext(e.looks) {
            runCatching { e.session.renderPreviousThumbnail(ed.photoId, if (basics) BASIC_GROUPS else emptyList(), CHOICE_EDGE.toUInt()).toImageBitmap() }.getOrNull()
        }
    }

    /**
     * Reset, as the reference offers it: [to] `adjustments` (the edits, keeping the crop), `all`, `import`
     * (as the photo came in) or `open` (as the editor opened it). One undo step.
     */
    fun resetTo(to: String) {
        val ed = editor ?: return
        if (to == "open") {
            val settings = ed.openSettings ?: return
            edit(after = ::refreshToolState) { it.execute("develop.merge", JSONObject().put("settings", JSONObject(settings)).put("label", "Reset to Open").toString()) }
        } else {
            // the open tool's masks, spots or crop follow (Reset takes them too)
            edit(after = ::refreshToolState) { it.execute("develop.reset", JSONObject().put("to", if (to == "all") "default" else to).toString()) }
        }
    }

    /** The edited photo as Reset's choice [to] would leave it. */
    suspend fun resetPreview(to: String): ImageBitmap? {
        val ed = editor ?: return null
        val e = engine ?: return null
        val settings = if (to == "open") ed.openSettings ?: return null else null
        return withContext(e.looks) {
            runCatching { e.session.renderResetThumbnail(ed.photoId, if (to == "all") "default" else to, settings, CHOICE_EDGE.toUInt()).toImageBitmap() }.getOrNull()
        }
    }

    /** Save the photo's settings [groups] as the user's preset [name] in preset group [group]. */
    fun createPreset(name: String, group: String = "User Presets", groups: Set<String> = defaultSettingsGroups) {
        val e = engine ?: return
        if (name.isBlank()) return
        edit(render = false, after = {
            viewModelScope.launch { runCatching { e.command { presets() } }.onSuccess { presets = it } }
            say("Preset “${name.trim()}” created")
        }) { it.execute("preset.create", JSONObject().put("name", name.trim()).put("group", group).put("groups", JSONArray(groups.toList())).toString()) }
    }

    fun onControlChange(control: DevelopControl, value: Double) {
        val ed = editor ?: return
        val e = engine ?: return
        ed.controls = ed.controls.map { if (it.id == control.id) it.copy(value = value) else it }
        val begin = ed.adjusting != control.id
        ed.adjusting = control.id
        val straighten = control.id == "crop.angle" && ed.tool == MainTool.CROP
        // a turn is one gesture: each move goes from the crop it started with, so the crop keeps its place
        // on the photo and grows back as the angle returns, instead of shrinking with every move
        if (straighten && begin) ed.straightenFrom = ed.crop?.let { it.rect.toDoubleArray() to it.angle }
        val from = if (straighten) ed.straightenFrom else null
        viewModelScope.launch {
            runCatching {
                e.command {
                    if (begin) beginAdjustment(control.label)
                    if (straighten) {
                        val params = JSONObject().put("angle", value)
                        from?.let { (rect, angle) -> params.put("from", JSONArray(rect.toList())).put("fromAngle", angle) }
                        execute("crop.straighten", params.toString())
                        cropFrame(ed.photoId)
                    } else {
                        setControl(control.id, value)
                        null
                    }
                }
            }
                .onSuccess { frame ->
                    if (frame != null) ed.crop = frame
                    // the crop view doesn't change with the crop's angle
                    if (!straighten) requestView(draft = true)
                    if (ed.sub == "curve" && control.id.startsWith("curve.")) refreshCurve()
                }
                .onFailure { say(it.message) }
        }
    }

    fun onControlChangeFinished() {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.adjusting == null) return
        ed.adjusting = null
        val cropping = ed.tool == MainTool.CROP
        viewModelScope.launch {
            runCatching { e.command { endAdjustment(); snapshot(ed.photoId) to (if (cropping) cropFrame(ed.photoId) else null) } }.onSuccess { (snap, frame) ->
                ed.update(snap)
                if (frame != null) ed.crop = frame
            }
            requestView()
        }
    }

    /** Run [block] on the engine, then read back what an edit changes (and render, if [render]). */
    private fun edit(render: Boolean = true, after: (() -> Unit)? = null, block: (MobileSession) -> Unit) {
        val ed = editor ?: return
        val e = engine ?: return
        viewModelScope.launch {
            runCatching {
                e.command {
                    block(this)
                    // (changed otherwise meanwhile, by Undo say: what was tried on is an edit like any other)
                    if (ed.trying?.let { historyDepth() != it.top } == true) ed.trying = null
                    snapshot(ed.photoId)
                }
            }
                .onSuccess {
                    ed.update(it)
                    if (render) requestView()
                    after?.invoke()
                }
                .onFailure { say(it.message) }
        }
    }

    fun resetControl(control: DevelopControl) {
        edit(after = { refreshToolState() }) { it.resetControl(control.id) }
    }

    fun undo() = edit(after = ::refreshToolState) { it.undo() }

    fun redo() = edit(after = ::refreshToolState) { it.redo() }

    /** What the open tool shows of the photo (its masks, spots or crop), read again after an undo or redo. */
    private fun refreshToolState() {
        if (editor?.sub == "curve") refreshCurve()
        when (editor?.tool) {
            MainTool.MASKING -> refreshMasks()
            MainTool.REMOVE -> refreshSpots()
            MainTool.CROP -> refreshCrop()
            else -> {}
        }
    }

    fun resetAll() = edit { it.execute("develop.reset", "{}") }

    /** The undo card's Reset Geometry: develop section [section] back to its defaults (one step). */
    fun resetSectionNamed(section: String) = edit { it.execute("develop.resetSection", JSONObject().put("section", section).toString()) }

    /** The undo card's Reset Masking: every mask gone (one step). */
    fun deleteAllMasks() = edit(after = { refreshMasks() }) { it.execute("mask.deleteAll", "{}") }

    /** The undo card's Reset Remove: every spot removed, healed or cloned gone (one step). */
    fun deleteAllSpots() = edit(after = { refreshSpots() }) {
        it.execute("develop.merge", JSONObject().put("settings", JSONObject().put("spots", JSONArray())).put("label", "Reset Remove").toString())
    }

    fun setWhiteBalance(mode: String) = edit { it.execute("develop.wb", JSONObject().put("mode", mode).toString()) }

    /** White balance from a neutral spot of the photo, at [x], [y] across and down it (0–1). */
    fun pickWhiteBalance(x: Float, y: Float) {
        val ed = editor ?: return
        ed.pickingWb = false
        edit { s ->
            val (px, py) = s.viewGeometry(ed.photoId)?.let { g -> Affine.of(g.toPhoto)?.apply(x.toDouble(), y.toDouble()) } ?: (x.toDouble() to y.toDouble())
            s.execute("develop.wbPick", JSONObject().put("x", px).put("y", py).toString())
        }
    }

    fun setVignetteStyle(style: String) = edit {
        it.execute("develop.merge", JSONObject().put("settings", JSONObject().put("vignette", JSONObject().put("style", style))).put("label", "Vignette Style").toString())
    }

    /** An Optics switch: `remove_ca` or `lens_profile`. */
    fun setOptics(key: String, on: Boolean, label: String) = edit {
        it.execute("develop.merge", JSONObject().put("settings", JSONObject().put("optics", JSONObject().put(key, on))).put("label", label).toString())
    }

    fun setProfile(profile: String) = edit { it.execute("develop.profile", JSONObject().put("id", profile).toString()) }

    fun applyPreset(preset: PresetInfo) {
        val ed = editor ?: return
        if (preset.selects.isEmpty()) return putPreset(ed, preset)
        // its masks are for this photo's own subject or sky: found first, by the phone's models
        if (aiBusy != null || askForModels(preset.selects, preset, null)) return
        findFirst(ed, preset.selects, { partsMissing(ed.photoId, preset.id) to partsNothing(ed.photoId, preset.id) }) { (missing, nothing) ->
            if (nothing) say("${PartWords.none(missing)} Nothing was changed.") else putPreset(ed, preset, missing)
        }
    }

    /** [kinds] (the subject, the sky, parts of a person) found on the edited photo, then [read] on the engine, then [done]. */
    private fun <T> findFirst(ed: EditorState, kinds: List<String>, read: MobileSession.() -> T, done: (T) -> Unit) {
        val e = engine ?: return
        aiBusy = "${PartWords.finding(kinds)}…"
        viewModelScope.launch {
            val r = runCatching {
                withContext(aiRuns) {
                    // (the page of parts may have looked at this photo already)
                    parts.hand(e, ed.photoId, kinds)
                    aiSelect.fill(e.session, ed.photoId, kinds)
                }
                e.command { read() }
            }
            aiBusy = null
            if (editor !== ed) return@launch
            r.onFailure { say(aiProblem(it)) }.onSuccess(done)
        }
    }

    /**
     * Another photo's settings onto the edited one by [command]. [selects]: what their masks select, which is
     * found on this photo first (empty: nothing to find).
     */
    private fun pasteOnto(command: String, params: JSONObject, selects: MobileSession.(ULong) -> List<String>, again: () -> Unit) {
        val ed = editor ?: return
        val e = engine ?: return
        if (aiBusy != null) return
        viewModelScope.launch {
            val kinds = runCatching { e.command { selects(ed.photoId) } }.onFailure { say(it.message) }.getOrNull() ?: return@launch
            if (editor !== ed) return@launch
            if (kinds.isEmpty()) return@launch edit(after = ::refreshToolState) { it.execute(command, params.toString()) }
            if (aiBusy != null || askForModels(kinds, null, again)) return@launch
            findFirst(ed, kinds, { partsNotThere(ed.photoId, kinds) }) { missing ->
                var without = false
                edit(after = {
                    refreshToolState()
                    if (without) say(PartWords.leftOut(missing))
                }) { without = JSONObject(it.execute(command, params.put("anew", true).toString())).has("without") }
            }
        }
    }

    private fun putPreset(ed: EditorState, preset: PresetInfo, missing: List<String> = emptyList()) {
        if (!preset.masksOnly) return tryPreset(ed, preset, missing)
        ed.lastPreset = preset
        ed.presetAmount = 100f
        edit(after = {
            if (ed.tool == MainTool.MASKING) refreshMasks()
            val gone = if (missing.isEmpty()) "" else " " + PartWords.none(missing)
            say("“${preset.name}” is on. Change it as any mask.$gone")
        }) { s ->
            s.applyPreset(preset.id, 100.0)
            // (a saved mask is the one edited next)
            s.masks(ed.photoId).lastOrNull()?.let { s.execute("mask.select", JSONObject().put("id", it.id.toLong()).toString()) }
            ed.maskPart = -1
        }
    }

    /**
     * [preset] on the photo in place of the one tried before it: one step in the history, however many are tried, until
     * [keepPreset] or [dropPreset]. No message: the photo and the outlined tile say it (what wasn't found is said).
     */
    private fun tryPreset(ed: EditorState, preset: PresetInfo, missing: List<String>, amount: Float = 100f) {
        val (was, wasAmount) = ed.lastPreset to ed.presetAmount
        ed.lastPreset = preset
        ed.presetAmount = amount
        edit(after = {
            if (ed.tool == MainTool.MASKING) refreshMasks()
            if (missing.isNotEmpty()) say(PartWords.none(missing))
        }) { s ->
            val t = ed.trying?.takeIf { s.historyDepth() == it.top } ?: PresetTry(
                s.historyDepth(), s.photo(ed.photoId) ?: ed.info,
                runCatching { JSONObject(s.execute("photo.inspect", JSONObject().put("id", ed.photoId.toLong()).toString())).optJSONObject("develop")?.toString() }.getOrNull(),
                was, wasAmount,
            )
            if (t.top != t.from) s.discardTo(t.from)
            t.top = s.historyDepth()
            s.applyPreset(preset.id, amount.toDouble())
            t.top = s.historyDepth()
            ed.trying = t
        }
    }

    /** The preset tried on stays: an edit as any other, one step to undo. */
    fun keepPreset() {
        editor?.trying = null
    }

    /** The photo as it was before the first preset tried on it. */
    fun dropPreset() {
        val ed = editor ?: return
        val t = ed.trying ?: return
        ed.lastPreset = t.before
        ed.presetAmount = t.beforeAmount
        edit(after = ::refreshToolState) { s ->
            if (s.historyDepth() == t.top) s.discardTo(t.from)
            ed.trying = null
        }
    }

    /** Mask [m] and its edits kept as [name] in My masks; [main]: only the main person's parts, or everyone's (null: no parts of people). */
    fun saveMask(m: MaskInfo, name: String, main: Boolean?) {
        val e = engine ?: return
        val old = presets.filter { it.masksOnly && !it.builtin && it.name == name }
        val params = JSONObject().put("name", name).put("group", MY_MASKS).put("masks", JSONArray(listOf(m.id.toLong())))
        if (main != null) params.put("people", if (main) "main" else "everyone")
        edit(render = false, after = {
            viewModelScope.launch { runCatching { e.command { presets() } }.onSuccess { presets = it } }
            say("Saved. Next time, tap + and then “$name”.")
        }) { s ->
            s.execute("preset.create", params.toString())
            old.forEach { s.execute("preset.delete", JSONObject().put("id", it.id).toString()) }
        }
    }

    /** The last applied preset at [amount] percent: taken back and applied again, as the desktop does. */
    fun setPresetAmount(amount: Float) {
        val ed = editor ?: return
        val preset = ed.lastPreset ?: return
        if (ed.trying != null) return tryPreset(ed, preset, emptyList(), amount)
        ed.presetAmount = amount
        edit { s ->
            if (s.history().undo == "Preset: ${preset.name}") s.undo()
            s.applyPreset(preset.id, amount.toDouble())
        }
    }

    /** Speed review's swipe on Info and rating: the next (+1) or previous (−1) photo, its page still open. */
    fun infoStep(step: Int) {
        val ed = editor ?: return
        if (ed.device != null || neighbourInfo(step) == null) return
        showNeighbour(step)
        editor?.infoPage = true
    }

    private fun ids(): JSONArray = JSONArray(withPartners(listOfNotNull(editor?.photoId)).map { it.toLong() })

    fun setRating(stars: Int) = edit(render = false) {
        it.execute("photo.rate", JSONObject().put("ids", ids()).put("rating", stars).toString())
    }

    fun setFlag(flag: PhotoFlag) = edit(render = false) {
        val name = when (flag) {
            PhotoFlag.PICK -> "pick"
            PhotoFlag.REJECT -> "reject"
            PhotoFlag.UNFLAGGED -> "none"
        }
        it.execute("photo.flag", JSONObject().put("flag", name).put("ids", ids()).toString())
    }

    /** Move the photo to Recently Deleted (its file stays where it is); Undo brings it back. */
    fun removePhoto() {
        val ed = editor ?: return
        val e = engine ?: return
        val params = JSONObject().put("ids", ids()).toString()
        editor = null
        viewModelScope.launch {
            val result = runCatching {
                e.command {
                    releaseView()
                    this.closeEditor()
                    execute("photo.delete", params)
                    historyDepth()
                }
            }
            refreshPhotos()
            result
                .onSuccess { depth ->
                    sayUndoable("Removed ${ed.info.fileName}", depth)
                }
                .onFailure { say(it.message) }
        }
    }

    /**
     * Render the photo with its edits as [choice] says (the choice is kept for next time) into
     * Pictures/LightCraft; with [share], to the system's share sheet instead, leaving no copy in
     * the phone's photos.
     */
    fun export(choice: ExportChoice, share: Boolean = false) {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.exporting) return
        ed.exporting = true
        // an Original export is a one-off: the next export and the quick shares start from the last
        // rendered file type again (a remembered Original quietly exported unedited photos, #14)
        val remembered = if (choice.format == "original") choice.copy(format = exportChoice.format.takeIf { it != "original" } ?: ExportChoice().format) else choice
        exportChoice = remembered
        prefs.edit().putString("export", remembered.prefs()).apply()
        val options = choice.json()
        viewModelScope.launch {
            val result = runCatching {
                awaitOriginal(e, ed)
                noise.finish(ed)
                withContext(Dispatchers.IO) {
                    val file = e.session.export(ed.photoId, options)
                    val app = getApplication<Application>()
                    (if (share) PhotoFiles.shareable(app, file) else PhotoFiles.saveToPictures(app, file)) to file
                }
            }
            ed.exporting = false
            result
                .onSuccess { (uri, file) ->
                    if (share) {
                        PhotoFiles.share(getApplication(), uri, file.mimeType)
                    } else {
                        say("Saved ${file.fileName} (${file.width}×${file.height}) to Pictures/LightCraft", "Share") {
                            PhotoFiles.share(getApplication(), uri, file.mimeType)
                        }
                    }
                }
                .onFailure { say("Export failed: ${it.message}") }
        }
    }

    /**
     * Render the photo at the last export's settings (as Share to… does) and save it to the library
     * Shutterkeep manages: kept on the phone until it's sent, in the background, into the
     * `Edited` folder of the photo's album when it is a library photo, else LightCraft/<year>/<day>.
     */
    fun saveToShutterkeep() = saveToShutterkeep(null)

    /**
     * As [saveToShutterkeep], for each of the edited photo's variants [names] (null: the one being
     * edited, under the export's own name). A variant's file is named after it, "DSC_1234
     * (Warm).jpg", and saving it again replaces the earlier one (that goes to the trash).
     */
    fun saveToShutterkeep(names: List<String>?) {
        val ed = editor ?: return
        val e = engine ?: return
        if (ed.exporting) return
        ed.exporting = true
        val options = exportChoice.json()
        val v = variants
        viewModelScope.launch {
            val settings = if (names != null) variantSettings() else emptyMap()
            val result = runCatching {
                awaitOriginal(e, ed)
                noise.finish(ed)
                withContext(Dispatchers.IO) {
                    // a library photo's export goes into its album's Edited folder
                    val entry = CloudLibrary.records(getApplication()).forPhoto(ed.photoId.toLong())?.entry
                    val saved = ArrayList<String>()
                    for (n in names ?: listOf(null)) {
                        val file = if (n == null || n == v.current) e.session.export(ed.photoId, options)
                        else e.session.exportSettings(ed.photoId, options, settings[n] ?: continue)
                        val name = if (n == null) file.fileName else EditLook.exportName(file.fileName, n, file.fileName.substringAfterLast('.', "jpg"))
                        Shutterkeep.save(getApplication(), name, file.bytes, forEntry = entry, replace = n != null)
                        saved += name
                    }
                    saved to (entry != null)
                }
            }
            ed.exporting = false
            result
                .onSuccess { (saved, edited) ->
                    val what = saved.singleOrNull() ?: "${saved.size} edits"
                    say(if (edited) "Saving $what to the album's Edited folder in Shutterkeep" else "Saving $what to Shutterkeep")
                }
                .onFailure { say("Couldn't save to Shutterkeep: ${it.message}") }
        }
    }

    companion object {
        /** Long edge the grid asks for (the engine caches thumbnails at 128, 256, 384 and 512 px). */
        const val THUMB_EDGE = 384
        /** Shutterkeep's package, for "Open in Shutterkeep". */
        const val SHUTTERKEEP_PACKAGE = "com.githin.shutterkeep"
        /** A grid tile without a picture asks for it once it has been on screen this long (ms). */
        const val ASK_PICTURE_AFTER_MS = 250L
        /** How often a picture that doesn't come is asked for while its tile stays on screen. */
        const val ASK_PICTURE_TIMES = 5
        /** Grid cells look for pictures that arrived beside another's at most this often. */
        const val PICTURES_GAP_MS = 400L
        /** The Shutterkeep refresh when LightCraft starts waits this long after the grid shows (ms). */
        const val START_REFRESH_AFTER_MS = 4_000L
        private const val CLEAN_AFTER_MS = 60_000L
        /** The grid's list is kept for the next start this long after its last change (ms). */
        const val QUICK_SAVE_AFTER_MS = 5_000L

        /** Least time between rebuilds of the photo list while the Shutterkeep library is read in. */
        const val LIBRARY_REFRESH_GAP_MS = 3_000L
        /** How long a photo Shutterkeep asks for is waited for, while the library is read. */
        const val OPEN_ENTRY_MS = 180_000L

        /** The Edits tab's lists are made again this long after the last change (ms). */
        const val DESK_AFTER_MS = 250L
        val homeTabs = listOf("photos", "albums", "astro", "edits", "settings")
        val albumPages = listOf("trips", "days", "mine", "phone")

        /** The most photos the system is asked to delete at once. */
        const val DELETE_BATCH = 500

        /** Long edge of preset and profile previews. */
        const val LOOK_EDGE = 256

        private const val TAG = "LightCraft"
    }
}
