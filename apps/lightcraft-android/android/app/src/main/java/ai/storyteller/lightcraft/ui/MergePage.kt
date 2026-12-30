package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.shutterkeep.LibrarySettings
import ai.storyteller.lightcraft.shutterkeep.HandMerge
import ai.storyteller.lightcraft.shutterkeep.MergeWant
import ai.storyteller.lightcraft.shutterkeep.MergeWorker
import ai.storyteller.lightcraft.shutterkeep.StackPending
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.githin.nikontransfer.cloud.AutoMerge
import com.githin.nikontransfer.cloud.MergeChoices
import com.githin.nikontransfer.cloud.MergeKind
import com.githin.nikontransfer.cloud.MergeSet
import kotlinx.coroutines.delay

/** "Merge 3 shots to an HDR", "Join 5 shots to a panorama". */
internal fun offerText(c: MergeChoices, n: Int): String = when {
    c.kind == MergeKind.HDR -> "Merge $n shots to an HDR"
    c.bracket >= 2 -> "Join $n shots to an HDR panorama"
    else -> "Join $n shots to a panorama"
}

/** Over the grid while photos are chosen that belong together: what they would make, one tap away. */
@Composable
fun MergeOffer(vm: AppViewModel, modifier: Modifier = Modifier) {
    LaunchedEffect(vm.selected, vm.selecting) { vm.merges.consider(if (vm.selecting) vm.selected else emptySet()) }
    val c = vm.merges.offer ?: return
    Row(
        modifier.padding(bottom = 16.dp).shadow(8.dp, CircleShape).height(48.dp).clip(CircleShape).background(Lk.main).clickable(role = Role.Button) { vm.merges.open() }.padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        LkIcon(LkIcon.Stack, null, tint = Lk.onMain, size = 20.dp)
        LkText(offerText(c, vm.selected.size), color = Lk.onMain, weight = FontWeight.SemiBold, lines = 1)
    }
}

/** The merge page, what is asked about merges, and a merge's progress: over whatever is open. */
@Composable
fun MergeHost(vm: AppViewModel) {
    val desk = vm.merges
    val sideways = LocalConfiguration.current.screenWidthDp >= 840
    CompositionLocalProvider(LocalLibraryLook provides true, LocalSideSheets provides false) {
        // (a preview is judged on dark, as in the editor)
        desk.page?.let { LibraryColours(dark = true) { MergePage(vm, desk, it) } }
        LibraryColours(dark = vm.editor != null || desk.page != null) {
        desk.status?.let { key -> desk.pending.firstOrNull { it.key == key }?.let { p -> StatusSheet(desk, p, sideways) } }
        desk.undoing?.let { m ->
            val edited by produceState(false, m.photo) { value = vm.photoInfo(m.photo.toULong())?.edited == true }
            Ask(
                "Undo this merge?",
                "The ${if (m.hdr) "HDR" else "panorama"} goes to the trash${if (edited) ", together with your edit of it" else ""}. Its ${m.count} photos take their places in the album again.",
                "Undo merge", { desk.undoing = null },
            ) { desk.undo() }
        }
        }
    }
    // a merge left to the server says nothing here by itself: looked for while LightCraft is open
    val away = desk.pending.any { it.server && it.state != StackPending.State.FAILED }
    LaunchedEffect(away) {
        while (away) {
            delay(60_000)
            vm.refreshShutterkeep(force = true)
        }
    }
}

/** A question from the foot of the screen, with room for its answer. */
@Composable
private fun Ask(title: String, text: String, yes: String, onNo: () -> Unit, onYes: () -> Unit) = LkSheet(onNo) {
    Column(Modifier.padding(horizontal = 18.dp).padding(bottom = 18.dp)) {
        LkText(title, Modifier.padding(top = 8.dp, bottom = 6.dp).semantics { heading() }, size = 18, weight = FontWeight.SemiBold)
        LkText(text)
        Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LkButton("Cancel", Modifier.weight(1f), filled = false, onClick = onNo)
            LkButton(yes, Modifier.weight(1f), onClick = onYes)
        }
    }
}

@Composable
private fun StatusSheet(desk: MergeDesk, p: StackPending, sideways: Boolean) {
    val close = { desk.status = null }
    val what = if (p.hdr) "merging ${p.shots.size} photos" else "joining ${p.shots.size} photos"
    LkSheet(close) {
        Column(Modifier.padding(horizontal = 18.dp).padding(bottom = 18.dp)) {
            rememberPicture(p.preview)?.let {
                val wide = it.width > it.height * 2
                Image(it, null, contentScale = if (wide) ContentScale.FillWidth else ContentScale.Crop, modifier = Modifier.padding(top = 8.dp).fillMaxWidth().then(if (wide) Modifier else Modifier.height(if (sideways) 220.dp else 170.dp)).clip(RoundedCornerShape(14.dp)))
            }
            val device = thisDevice()
            LkText(
                when (p.state) {
                    StackPending.State.MERGING -> what.replaceFirstChar { it.uppercase() }
                    StackPending.State.WAITING -> "Next: $what"
                    StackPending.State.FAILED -> if (p.hdr) "This HDR couldn't be merged" else "This panorama couldn't be joined"
                },
                Modifier.padding(top = 14.dp, bottom = 2.dp).semantics { heading() }, size = 18, weight = FontWeight.SemiBold,
            )
            LkText(
                when (p.state) {
                    StackPending.State.FAILED -> p.error ?: "It didn't work."
                    StackPending.State.MERGING -> if (p.server) "On your server. You can switch this $device off." else "On this $device. It goes on when you leave LightCraft."
                    StackPending.State.WAITING -> if (p.server) "Your server makes it. You can switch this $device off." else waitsFor(desk, p)
                },
                color = Lk.dim,
            )
            if (p.state == StackPending.State.MERGING) {
                val m = Modifier.padding(top = 14.dp).fillMaxWidth().height(6.dp).clip(CircleShape)
                val done = p.progress?.takeIf { it > 0f }
                if (done != null) LinearProgressIndicator({ done }, m, color = Lk.main, trackColor = Lk.line, gapSize = 0.dp, drawStopIndicator = {}) else LinearProgressIndicator(m, color = Lk.main, trackColor = Lk.line, gapSize = 0.dp)
            }
            Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LkButton(if (p.state == StackPending.State.MERGING) "Stop" else "Take it off the list", Modifier.weight(if (p.state == StackPending.State.MERGING) 1f else 1.4f), filled = false) { desk.stop(p.key) }
                if (p.state == StackPending.State.FAILED) LkButton("Try again", Modifier.weight(1f)) { desk.retry(p.key) }
                else LkButton("OK", Modifier.weight(1f), onClick = close)
            }
        }
    }
}

/** Why a merge that this phone makes hasn't begun. */
@Composable
private fun waitsFor(desk: MergeDesk, p: StackPending): String {
    val context = LocalContext.current
    return remember(p) {
        when {
            desk.pending.any { it.key != p.key && it.state == StackPending.State.MERGING && !it.server } -> "It starts when the one before it is done. One merge is made at a time."
            !LibrarySettings.bulkAllowed(context) -> "It waits for Wi-Fi: \"Use mobile data\" is off in LightCraft's Settings."
            !MergeWorker.mayMerge(MergeWorker.power(context), anyTime = true) -> "It waits for the charger: the battery is below ${MergeWorker.LEAST_BATTERY} %."
            else -> "It starts in a moment, or when the merge before it is done."
        }
    }
}

@Composable
private fun thisDevice(): String = if (LocalConfiguration.current.smallestScreenWidthDp >= 600) "tablet" else "phone"

@Composable
internal fun rememberPicture(jpeg: ByteArray?): ImageBitmap? {
    val made by produceState<ImageBitmap?>(null, jpeg) { value = jpeg?.let { b -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { decodeJpeg(b) } } ?: value.takeIf { jpeg != null } }
    return made
}

private fun decodeJpeg(b: ByteArray): ImageBitmap? = runCatching { android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size) }.getOrNull()?.asImageBitmap()

/** A merge that isn't there yet, on its tile: how it will look, and that it is being made. */
@Composable
fun PendingTile(p: StackPending, small: Boolean, picture: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        // (one that takes the place of another shows that one until it is done)
        val made = if (p.over.isEmpty()) rememberPicture(p.preview) else null
        if (made != null) Image(made, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) else picture()
        Column(Modifier.fillMaxSize().background(Color(0x800A0C10)), Arrangement.spacedBy(6.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
            val size = if (small) 26.dp else 40.dp
            when (p.state) {
                StackPending.State.MERGING -> {
                    val done = p.progress?.takeIf { it > 0f }
                    if (done != null) CircularProgressIndicator({ done }, Modifier.size(size), color = Lk.main, trackColor = Lk.line, strokeWidth = 4.dp)
                    else CircularProgressIndicator(Modifier.size(size), color = Lk.main, trackColor = Lk.line, strokeWidth = 4.dp)
                }
                StackPending.State.WAITING -> LkIcon(LkIcon.Clock, null, size = if (small) 22.dp else 30.dp)
                StackPending.State.FAILED -> LkIcon(LkIcon.Info, null, tint = Lk.problem, size = if (small) 22.dp else 30.dp)
            }
            if (!small) LkText(pendingWord(p), size = 13, weight = FontWeight.SemiBold, lines = 1)
        }
    }
}

internal fun pendingWord(p: StackPending) = when (p.state) {
    StackPending.State.MERGING -> "Merging"
    StackPending.State.WAITING -> "Waiting"
    StackPending.State.FAILED -> "Didn't work"
}

// ---------------------------------------------------------------------------------- the page

@Composable
private fun MergePage(vm: AppViewModel, desk: MergeDesk, p: MergePageState) {
    BackHandler { desk.close() }
    Box(Modifier.fillMaxSize().background(Lk.back).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}.windowInsetsPadding(WindowInsets.safeDrawing)) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val height = maxHeight
            val beside = maxWidth > maxHeight && maxWidth >= 620.dp
            val roomy = maxWidth >= 600.dp
            val width = maxWidth
            when {
                p.refused != null -> Column(Modifier.fillMaxSize()) {
                    Top(desk, p)
                    LkEmpty("These photos can't be merged", p.refused.orEmpty(), Modifier.fillMaxWidth().weight(1f), "Close" to { desk.close() })
                }
                beside -> Row(Modifier.fillMaxSize()) {
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Top(desk, p)
                        Preview(vm, desk, p, Modifier.weight(1f).fillMaxWidth())
                        Caption(p)
                        // (a phone held sideways has the photos among the choices)
                        if (height > 480.dp) Shots(vm, desk, p, Modifier.padding(top = 12.dp, bottom = 16.dp))
                    }
                    Column(Modifier.width(if (roomy && height > 480.dp) 392.dp else 360.dp).fillMaxHeight().background(Lk.bar)) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = if (height > 480.dp) 20.dp else 16.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                            Missing(vm, desk, p)
                            if (height <= 480.dp) Shots(vm, desk, p, inset = 0.dp)
                            Kind(desk, p); Movement(desk, p); Panorama(desk, p); Where(desk, p)
                        }
                        Go(desk, p, Modifier.fillMaxWidth())
                    }
                }
                else -> Column(Modifier.fillMaxSize()) {
                    val side = if (roomy) 24.dp else 16.dp
                    Top(desk, p)
                    Preview(vm, desk, p, Modifier.fillMaxWidth().height(if (roomy) (height * 0.43f) else minOf(width / 1.5f, height * 0.34f)))
                    Caption(p, side)
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 12.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
                        if (p.missing.isNotEmpty()) Box(Modifier.padding(horizontal = side)) { Missing(vm, desk, p) }
                        Shots(vm, desk, p, inset = side)
                        if (roomy) Row(Modifier.padding(horizontal = side), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) { Kind(desk, p); Movement(desk, p) }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(24.dp)) { Where(desk, p); Panorama(desk, p) }
                        } else Column(Modifier.padding(horizontal = side), verticalArrangement = Arrangement.spacedBy(22.dp)) { Kind(desk, p); Movement(desk, p); Panorama(desk, p); Where(desk, p) }
                    }
                    Box(Modifier.fillMaxWidth().background(Lk.bar), contentAlignment = Alignment.Center) { Go(desk, p, if (roomy) Modifier.width(460.dp) else Modifier.fillMaxWidth()) }
                }
            }
        }
        p.asking?.let { q -> Ask(q.title, q.text, q.yes, { p.asking = null }) { desk.replace(p) } }
    }
}

@Composable
private fun Top(desk: MergeDesk, p: MergePageState) = Row(Modifier.fillMaxWidth().height(56.dp).padding(start = 2.dp), verticalAlignment = Alignment.CenterVertically) {
    BarButton(LkIcon.Close, "Close without merging", size = 48.dp, tint = Lk.text) { desk.close() }
    LkText(if (p.again != null) "Make it again" else "Merge photos", Modifier.semantics { heading() }, size = 18, weight = FontWeight.SemiBold, lines = 1)
}

@Composable
private fun Preview(vm: AppViewModel, desk: MergeDesk, p: MergePageState, modifier: Modifier) = Box(modifier.background(Color(0xFF08090C)).clip(RoundedCornerShape(0.dp)), contentAlignment = Alignment.Center) {
    val made = rememberPicture(p.look?.jpeg)
    val middle = p.used.getOrNull(p.used.size / 2)
    val problem = p.problem
    if (problem != null) {
        Column(Modifier.widthIn(max = 420.dp).padding(horizontal = 34.dp).semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
            LkIcon(LkIcon.Info, null, tint = Lk.dim, size = 28.dp)
            LkText(problem, align = TextAlign.Center)
            if (p.hitch) LkButton("Try again", filled = false, height = 40.dp) { desk.tryAgain(p) }
        }
        return@Box
    }
    val along = p.wide && p.large && made != null
    val shot by produceState<ImageBitmap?>(null, middle?.photo, p.comparing) { if (p.comparing && middle != null) value = vm.pictureOf(middle.photo) }
    val shown = if (p.comparing) shot ?: made else made
    val old = p.making && shown != null
    if (shown != null) {
        val what = if (p.comparing) "The middle shot" else "How the merge would look"
        if (along) Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) { Image(shown, what, contentScale = ContentScale.FillHeight, modifier = Modifier.fillMaxHeight()) }
        else Image(shown, what, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().alpha(if (old) 0.45f else 1f))
    }
    if (p.making) Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
        CircularProgressIndicator(Modifier.size(32.dp), color = Lk.main, trackColor = Lk.line, strokeWidth = 3.dp)
        LkText(if (p.chosen == null) "Looking at your photos…" else "Making a preview…", size = 13)
    } else if (shown != null) {
        Pill(if (p.wide) (if (p.large) "Show all of it" else "Larger") else if (p.comparing) "Show the HDR" else "Compare", Modifier.align(Alignment.BottomEnd).padding(10.dp)) {
            if (p.wide) p.large = !p.large else p.comparing = !p.comparing
        }
    }
}

@Composable
private fun Pill(text: String, modifier: Modifier, onClick: () -> Unit) = Box(
    modifier.height(44.dp).clip(CircleShape).background(Color(0xDB101319)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 15.dp),
    contentAlignment = Alignment.Center,
) { LkText(text, size = 14, weight = FontWeight.Medium, lines = 1) }

@Composable
private fun Caption(p: MergePageState, side: Dp = 16.dp) = LkText(
    when {
        p.problem != null || p.look == null || p.making -> ""
        p.comparing -> "The middle shot"
        else -> listOfNotNull("Preview", p.look?.note).joinToString(" · ")
    },
    Modifier.padding(start = side, end = side, top = 8.dp).heightIn(min = 18.dp), size = 13, color = Lk.dim, lines = 1,
)

/** The photos, each to be left out with a tap. */
@Composable
private fun Shots(vm: AppViewModel, desk: MergeDesk, p: MergePageState, modifier: Modifier = Modifier, inset: Dp = 16.dp) = Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    val n = p.used.size
    val per = p.brackets
    Row(Modifier.padding(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        LkText(if (p.chosen == null) "Your photos" else if (p.want == MergeWant.HDR_PANORAMA && per >= 2) "${n / per} brackets of $per shots" else LibraryPlan.photoCount(n), Modifier.semantics { heading() }, weight = FontWeight.SemiBold)
        if (p.chosen != null) LkText("Tap one to leave it out", size = 13, color = Lk.dim, lines = 1)
    }
    val stops = remember(p.shots) { p.stops }
    val flat = remember(stops) { stops.values.all { it == "0" } }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(PaddingValues(horizontal = inset)), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (p.chosen == null) repeat(3) { Box(Modifier.size(74.dp, 58.dp).background(Lk.card, RoundedCornerShape(9.dp))) }
        p.shots.forEach { s ->
            val on = s.entry !in p.out
            val word = if (!on) "left out" else stops[s.entry]?.takeIf { !flat }.orEmpty()
            Column(
                Modifier.width(74.dp).toggleable(on, role = Role.Checkbox) { desk.toggle(p, s) }.semantics { contentDescription = "${s.name}${if (on && word.isNotEmpty()) ", $word EV" else ""}" },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.fillMaxWidth().height(58.dp).clip(RoundedCornerShape(9.dp)).background(Lk.card)) {
                    val picture by produceState<ImageBitmap?>(null, s.photo) { value = vm.pictureOf(s.photo) }
                    picture?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().alpha(if (on) 1f else 0.35f)) }
                    ChoiceMark(on, Modifier.padding(4.dp).size(20.dp))
                }
                LkText(word, Modifier.padding(top = 4.dp).heightIn(min = 18.dp), size = 13, color = Lk.dim, lines = 1)
            }
        }
    }
}

/** More shots belong to the bracket than were chosen. */
@Composable
private fun Missing(vm: AppViewModel, desk: MergeDesk, p: MergePageState) {
    val left = p.missing.ifEmpty { return }
    val have = p.shots.size
    val all = have + left.size
    Column(Modifier.fillMaxWidth().background(Lk.fill, RoundedCornerShape(16.dp)).padding(14.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LkIcon(LkIcon.Stack, null, tint = Lk.main)
            Column(Modifier.weight(1f)) {
                LkText(if (left.size == 1) "1 more shot belongs to this bracket" else "${left.size} more shots belong to this bracket", Modifier.semantics { heading() }, weight = FontWeight.SemiBold)
                if (p.chosen?.asked == true) LkText("Shutterkeep found all $all and is waiting for your answer. If you go on with $have, that question goes away.", Modifier.padding(top = 4.dp), size = 13, color = Lk.onFill)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                left.take(2).forEach { s ->
                    val picture by produceState<ImageBitmap?>(null, s.photo) { value = vm.pictureOf(s.photo) }
                    Box(Modifier.size(34.dp).clip(RoundedCornerShape(7.dp)).background(Lk.card)) { picture?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) } }
                }
            }
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LkButton("Keep $have", Modifier.weight(1f), filled = false) { desk.missing(p, false) }
            LkButton("Use all $all", Modifier.weight(1f)) { desk.missing(p, true) }
        }
    }
}

@Composable
private fun <T> Choice(title: String, of: List<Pair<T, String>>, on: T, line: String, onPick: (T) -> Unit, more: @Composable ColumnScope.() -> Unit = {}) = Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    LkText(title, Modifier.semantics { heading() }, weight = FontWeight.SemiBold)
    LkSegments(of, on, Modifier.fillMaxWidth(), onPick)
    LkText(line, size = 13, color = Lk.dim)
    more()
}

@Composable
private fun Kind(desk: MergeDesk, p: MergePageState) {
    val c = p.chosen
    val fits = c?.fits?.let { ai.storyteller.lightcraft.shutterkeep.MergeFit.want(it) }
    val names = listOf(MergeWant.HDR to "HDR", MergeWant.PANORAMA to "Panorama", MergeWant.HDR_PANORAMA to "HDR panorama")
    Choice(
        "Make", names, p.want,
        when {
            c == null -> ""
            fits == null -> "Nothing here seems to fit together."
            fits != p.want -> "Suggested for these: ${names.first { it.first == fits }.second}."
            fits == MergeWant.HDR -> "Suggested: darker and lighter shots of one view."
            fits == MergeWant.PANORAMA -> "Suggested: equally bright shots, one after the other."
            else -> "Suggested: the same bracket again and again."
        },
        { desk.want(p, it) },
    )
}

@Composable
private fun Movement(desk: MergeDesk, p: MergePageState) {
    if (p.want == MergeWant.PANORAMA) return
    Choice(
        "Remove what moved", listOf(AutoMerge.NONE to "Keep", AutoMerge.LOW to "Low", AutoMerge.HIGH to "High"), p.movement,
        when (p.movement) {
            AutoMerge.NONE -> "Nothing is removed. Things that moved can show more than once."
            AutoMerge.HIGH -> "For people, water or leaves that still show twice."
            else -> "Right for most photos."
        },
        { desk.movement(p, it) },
    ) {
        if (p.want == MergeWant.HDR && p.movement != AutoMerge.NONE) Row(
            Modifier.fillMaxWidth().toggleable(p.showRemoved, role = Role.Switch) { desk.showRemoved(p, it) }.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LkText("Show what was removed", Modifier.weight(1f))
            LkSwitch(p.showRemoved)
        }
    }
}

@Composable
private fun Panorama(desk: MergeDesk, p: MergePageState) {
    if (!p.wide) return
    Choice(
        "Shape", listOf("auto" to "Automatic", "cylindrical" to "Wide", "perspective" to "Flat"), p.shape,
        when (p.shape) {
            "cylindrical" -> "For wide views. Straight lines may bend."
            "perspective" -> "Straight lines stay straight. The sides are stretched."
            else -> "Chosen from how wide the view is."
        },
        { desk.shape(p, it) },
    )
    Choice(
        "Edges", listOf(MergeSet.CROP to "Crop", MergeSet.FILL to "Fill in", MergeSet.LEAVE to "Leave"), p.edges,
        when (p.edges) {
            MergeSet.FILL -> "The missing corners are filled in from what is beside them."
            MergeSet.LEAVE -> "You can crop it yourself later."
            else -> "Cut to a clean rectangle."
        },
        { desk.edges(p, it) },
    )
}

@Composable
private fun Where(desk: MergeDesk, p: MergePageState) {
    val server = p.chosen?.server ?: return
    if (server == HandMerge.Server.NONE) return
    val device = thisDevice()
    Choice(
        "Merge on", listOf(false to "This $device", true to "My server"), p.onServer,
        when {
            !p.onServer -> "Starts at once, no charger needed."
            server == HandMerge.Server.OLD -> "Your server needs its update for this first. Until then this $device makes it."
            else -> "Your server makes it, so you can switch this $device off."
        },
        { desk.onServer(p, it) },
    )
}

@Composable
private fun Go(desk: MergeDesk, p: MergePageState, modifier: Modifier) = Box(modifier.background(Lk.bar).padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp)) {
    LkButton(if (p.again != null && p.problem == null) "Make it again" else if (p.problem != null || p.chosen == null) "Merge" else "Merge ${p.used.size} photos", Modifier.fillMaxWidth(), height = 50.dp, enabled = p.ready) { desk.merge(p) }
}
