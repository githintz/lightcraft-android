package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.shutterkeep.SkAlbums
import ai.storyteller.lightcraft.shutterkeep.SkDay
import ai.storyteller.lightcraft.shutterkeep.SkTrip
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.NumberFormat
import java.util.Locale

/** What of the Shutterkeep section is open in the albums menu. */
class SkMenuState {
    var open by mutableStateOf(true)
    var tripsOpen by mutableStateOf(true)
    var allTrips by mutableStateOf(false)
    var yearsOpen by mutableStateOf(false)
    var openYears by mutableStateOf(setOf<Int?>())
}

private const val TRIPS_SHOWN = 4
private val skTile = Color(0xFF303030)
private val skCount = Color(0xFF8A8A8A)
private val skBadge = Color(0xFF1E3A5F)

private fun count(n: Int) = NumberFormat.getIntegerInstance(Locale.getDefault()).format(n)

private fun days(n: Int) = if (n == 1) "1 day" else "$n days"

/** "12 to 16 Jun · 5 days · 1,240". */
fun tripLine(vm: AppViewModel, t: SkTrip): String =
    listOf(SkAlbums.span(t.first, t.last), if (t.days.isEmpty()) "no days yet" else days(t.days.size), count(vm.tiles(t.days))).filter { it.isNotEmpty() }.joinToString(" · ")

/**
 * The albums menu's Shutterkeep section: its trips and every day album by year. Tapping a trip or
 * day shows its photos; a long press opens a trip's options or a day's card.
 */
fun LazyListScope.shutterkeepSection(vm: AppViewModel, state: SkMenuState, start: Dp, onPicked: () -> Unit) {
    item(key = "sk") {
        val a = vm.skAlbums
        Row(Modifier.fillMaxWidth().padding(top = 18.dp).height(48.dp).padding(start = start), verticalAlignment = Alignment.CenterVertically) {
            GlyphIcon(MdIcon.CloudUpload, null, tint = Lc.selected, size = 22.dp)
            Spacer(Modifier.width(10.dp))
            Text("Shutterkeep", color = Lc.text, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, modifier = Modifier.weight(1f))
            Text(if (a == null) "Reading…" else updated(a.made), color = Lc.textDim, fontFamily = Inter, fontSize = 12.sp)
            BarButton(if (state.open) MdIcon.ExpandMore else MdIcon.ChevronLeft, if (state.open) "Collapse" else "Expand", size = 48.dp, iconSize = 26.dp, tint = Lc.text) {
                state.open = !state.open
            }
        }
    }
    val a = vm.skAlbums ?: return
    if (!state.open) return
    // trips
    item(key = "sk:trips") {
        SkRow(
            title = "Trips",
            subtitle = if (a.trips.size == 1) "1 trip" else "${a.trips.size} trips",
            picture = { SkTile { GlyphIcon(MdIcon.Folder, null, tint = Lc.icon, size = 24.dp) } },
            trailing = { GlyphIcon(if (state.tripsOpen) MdIcon.ExpandMore else MdIcon.ChevronRight, null, tint = Lc.text, size = 24.dp) },
        ) { state.tripsOpen = !state.tripsOpen }
    }
    if (state.tripsOpen) {
        val shown = if (state.allTrips) a.trips else a.trips.take(TRIPS_SHOWN)
        items(shown, key = { "sk:trip:${it.id}" }) { t ->
            Box(Modifier.padding(start = 16.dp)) {
                SkRow(
                    title = t.name,
                    subtitle = tripLine(vm, t),
                    selected = vm.view.trip == t.id,
                    picture = { SkCover(vm, t.cover) },
                    badge = if (t.growing) "Adding days" else null,
                    onLongClick = { vm.tripMenu = t },
                ) {
                    vm.showTrip(t)
                    onPicked()
                }
            }
        }
        item(key = "sk:trips:more") {
            Column(Modifier.padding(start = 16.dp)) {
                if (a.trips.size > TRIPS_SHOWN) {
                    SkLink(if (state.allTrips) "Show fewer" else "Show all ${a.trips.size} trips") { state.allTrips = !state.allTrips }
                }
                SkLink("New trip") { vm.tripDays = TripDaysEdit(null) }
            }
        }
    }
    // years
    item(key = "sk:years") {
        val span = a.years.mapNotNull { it.year }.let { ys -> if (ys.isEmpty()) "" else "${ys.min()} to ${ys.max()} · " }
        SkRow(
            title = "Years",
            subtitle = span + "every day album",
            picture = { SkTile { GlyphIcon(LcIcon.Calendar, null, tint = Lc.icon, size = 24.dp) } },
            trailing = { GlyphIcon(if (state.yearsOpen) MdIcon.ExpandMore else MdIcon.ChevronRight, null, tint = Lc.text, size = 24.dp) },
        ) { state.yearsOpen = !state.yearsOpen }
    }
    if (state.yearsOpen) {
        for (y in a.years) {
            item(key = "sk:year:${y.year}") {
                val open = y.year in state.openYears
                Box(Modifier.padding(start = 16.dp)) {
                    SkRow(
                        title = y.year?.toString() ?: "No date",
                        subtitle = "${if (y.days.size == 1) "1 album" else "${count(y.days.size)} albums"} · ${count(vm.tiles(y.days))}",
                        picture = { SkCover(vm, y.days.firstOrNull()?.photos?.firstOrNull()) },
                        trailing = { GlyphIcon(if (open) MdIcon.ExpandMore else MdIcon.ChevronRight, null, tint = Lc.text, size = 24.dp) },
                    ) { state.openYears = if (open) state.openYears - y.year else state.openYears + y.year }
                }
            }
            if (y.year in state.openYears) {
                items(y.days, key = { "sk:day:${it.album}" }) { d ->
                    Box(Modifier.padding(start = 32.dp)) {
                        SkRow(
                            title = d.label,
                            subtitle = count(vm.tiles(d)) + a.tripsOf(d.album).firstOrNull()?.let { " · ${it.name}" }.orEmpty(),
                            selected = vm.view.day == d.album && vm.view.trip == null,
                            picture = { SkCover(vm, d.photos.firstOrNull()) },
                            onLongClick = { vm.dayMenu = d to null },
                        ) {
                            vm.showDay(d)
                            onPicked()
                        }
                    }
                }
            }
        }
    }
}

private fun updated(ms: Long): String {
    val min = (System.currentTimeMillis() - ms) / 60_000
    return when {
        min < 1 -> "Updated just now"
        min < 60 -> "Updated $min min ago"
        min < 24 * 60 -> "Updated ${min / 60} h ago"
        else -> "Updated ${min / (24 * 60)} d ago"
    }
}

@Composable
private fun SkTile(content: @Composable () -> Unit) {
    Box(Modifier.size(51.1.dp).clip(RoundedCornerShape(2.dp)).background(skTile), contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun SkCover(vm: AppViewModel, photo: Long?) {
    val image by produceState<ImageBitmap?>(null, photo) {
        if (photo != null) vm.photoInfo(photo.toULong())?.let { p -> vm.thumbnail(p)?.let { value = it } }
    }
    SkTile {
        val img = image
        if (img != null) Image(img, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) else LcIcon(LcIcon.Photos, null, tint = Lc.icon, size = 24.dp)
    }
}

@Composable
private fun SkLink(text: String, onClick: () -> Unit) {
    Text(
        text,
        color = Lc.selected,
        fontFamily = Inter,
        fontSize = 14.sp,
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(start = 84.dp, top = 10.dp, bottom = 10.dp),
    )
}

/** A row of the section, like the menu's album rows, with a line under the name and maybe a badge. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SkRow(
    title: String,
    subtitle: String,
    selected: Boolean = false,
    picture: @Composable () -> Unit,
    badge: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(67.6.dp)
            .padding(horizontal = 12.5.dp, vertical = 0.5.dp)
            .clip(RoundedCornerShape(3.9.dp))
            .background(if (selected) Lc.divider else Color.Transparent)
            .combinedClickable(role = Role.Button, onLongClickLabel = onLongClick?.let { "Options" }, onLongClick = onLongClick, onClick = onClick)
            .padding(start = 7.9.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        picture()
        Spacer(Modifier.width(20.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Lc.text, fontFamily = Inter, fontSize = 15.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = skCount, fontFamily = Inter, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        badge?.let {
            Text(it, color = Color.White, fontFamily = Inter, fontSize = 11.sp, modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(skBadge).padding(horizontal = 8.dp, vertical = 3.dp))
        }
        trailing?.invoke()
    }
}

// ------------------------------------------------------------------ the trip on screen: its days

/** Over a trip's photos: All days, then a chip per day; a long press on a day opens its card. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TripDayChips(vm: AppViewModel) {
    val trip = vm.shownTrip ?: return
    Column {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SkChip("All days", vm.view.day == null, onClick = { vm.showTrip(trip) })
            trip.days.forEach { d ->
                SkChip(d.label.substringBefore(" · "), vm.view.day == d.album, onLongClick = { vm.dayMenu = d to trip }, onClick = { vm.showTrip(trip, d.album) })
            }
            BarButton(MdIcon.MoreVert, "Trip options", size = 34.dp, tint = Lc.text) { vm.tripMenu = trip }
        }
        Text(
            listOfNotNull(tripLine(vm, trip), if (trip.growing) "adding new days" else null).joinToString(" · "),
            color = Lc.textDim,
            fontFamily = Inter,
            fontSize = 12.sp,
            modifier = Modifier.padding(start = 14.dp, bottom = 4.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SkChip(text: String, on: Boolean, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    Text(
        text,
        color = if (on) Color.Black else Lc.text,
        fontFamily = Inter,
        fontSize = 14.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(17.dp))
            .background(if (on) Color(0xFFE6E6E6) else Color.Transparent)
            .border(1.dp, if (on) Color.Transparent else Color(0xFF5A5A5A), RoundedCornerShape(17.dp))
            .combinedClickable(role = Role.Button, onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}

// ------------------------------------------------------------------ trip options, a day's card, picking days

@Composable
fun TripMenus(vm: AppViewModel) {
    val context = LocalContext.current
    OverlayHost(vm.tripMenu) { t ->
        val close = { vm.tripMenu = null }
        LcSheet(close) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                SkCover(vm, t.cover)
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(t.name, color = Lc.text, fontFamily = Inter, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Trip from Shutterkeep · ${days(t.days.size)}", color = Lc.textDim, fontFamily = Inter, fontSize = 12.sp)
                }
            }
            SheetDivider()
            SheetRow(null, "Rename") { close(); vm.tripRename = t }
            SheetRow(null, "Add or remove days", detail = days(t.days.size)) { close(); vm.tripDays = TripDaysEdit(t) }
            SheetRow(null, "Use for new photos from Shutterlink", enabled = !t.growing) { close(); vm.useTripForNew(t) }
            SheetRow(null, "Add new days automatically", trailing = { LcSwitch(t.growing) }) { close(); vm.setTripAddsDays(t, !t.growing) }
            SheetRow(null, "Delete trip", detail = "Photos stay") { close(); vm.deleteTrip(t) }
            Text(
                "Changes are saved to your library, so Shutterkeep and Shutterlink show them too.",
                color = Lc.textDim,
                fontFamily = Inter,
                fontSize = 12.sp,
                modifier = Modifier.padding(16.dp),
            )
        }
    }
    OverlayHost(vm.dayMenu) { (d, trip) ->
        val close = { vm.dayMenu = null }
        LcSheet(close) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                SkCover(vm, d.photos.firstOrNull())
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(d.label, color = Lc.text, fontFamily = Inter, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Day album · ${count(vm.tiles(d))} photos", color = Lc.textDim, fontFamily = Inter, fontSize = 12.sp)
                }
            }
            Text(
                "Day albums hold the real files, so renaming them or moving photos between days is done in Shutterkeep.",
                color = Lc.text,
                fontFamily = Inter,
                fontSize = 14.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            SheetRow(null, "Open in Shutterkeep") { close(); vm.openShutterkeep(context) }
            if (trip != null) SheetRow(null, "Remove from ${trip.name}") { close(); vm.removeDayFromTrip(trip, d) }
            Spacer(Modifier.height(8.dp))
        }
    }
    vm.tripRename?.let { t ->
        NameDialog("Rename trip", "Rename", initial = t.name, onDismiss = { vm.tripRename = null }) { name ->
            vm.tripRename = null
            vm.renameTrip(t, name)
        }
    }
    OverlayHost(vm.tripDays) { edit -> TripDaysSheet(vm, edit) { vm.tripDays = null } }
}

/** How many recent days the day list shows before "Show older days". */
private const val DAYS_SHOWN = 21

/** A new trip (name, days, Add new days automatically), or an existing trip's days. */
@Composable
private fun TripDaysSheet(vm: AppViewModel, edit: TripDaysEdit, onDismiss: () -> Unit) {
    val a = vm.skAlbums ?: return
    val trip = edit.trip
    var name by remember { mutableStateOf("") }
    var addNew by remember { mutableStateOf(true) }
    var picked by remember { mutableStateOf(trip?.days?.map { it.album }?.toSet() ?: emptySet()) }
    var shown by remember { mutableIntStateOf(DAYS_SHOWN) }
    // an existing trip: its days and the days around them; a new trip: the latest days
    val list: List<SkDay> = remember(a, trip) {
        val all = a.allDays
        if (trip == null || trip.first == null) all
        else {
            val from = trip.first!!.minusDays(14)
            val to = trip.last!!.plusDays(14)
            val near = all.filter { d -> d.day!! in from..to }
            (near + all.filter { it.album in picked && it !in near }).sortedByDescending { it.day }
        }
    }
    LcSheet(onDismiss) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            BarButton(MdIcon.Close, "Close", size = 48.dp, tint = Lc.text, onClick = onDismiss)
            Text(trip?.let { "Days of ${it.name}" } ?: "New trip", color = Lc.text, fontFamily = Inter, fontSize = 18.sp, modifier = Modifier.weight(1f))
        }
        if (trip == null) {
            OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("Name", fontFamily = Inter) }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        }
        val photos = list.filter { it.album in picked }.sumOf { vm.tiles(it) }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text("Days in this trip", color = Lc.text, fontFamily = Inter, fontSize = 15.sp, modifier = Modifier.weight(1f))
            Text("${picked.size} picked · ${count(photos)} photos", color = Lc.textDim, fontFamily = Inter, fontSize = 12.sp)
        }
        if (list.isEmpty()) Text("No day albums yet.", color = Lc.textDim, fontFamily = Inter, fontSize = 14.sp, modifier = Modifier.padding(16.dp))
        list.take(shown).forEach { d ->
            val on = d.album in picked
            Row(
                Modifier.fillMaxWidth().height(56.dp).clickable(role = Role.Checkbox) { picked = if (on) picked - d.album else picked + d.album }.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlyphIcon(if (on) MdIcon.CheckBox else MdIcon.CheckBoxOutline, null, tint = if (on) Lc.selected else Lc.text, size = 24.dp)
                Spacer(Modifier.width(14.dp))
                Box(Modifier.size(40.dp)) { SkCoverSmall(vm, d.photos.firstOrNull()) }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.day?.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.getDefault()))?.let { day -> d.label.substringAfter(" · ", "").let { if (it.isEmpty()) day else "$day · $it" } } ?: d.label, color = Lc.text, fontFamily = Inter, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${count(vm.tiles(d))} photos" + a.tripsOf(d.album).filter { it.id != trip?.id }.firstOrNull()?.let { " · in ${it.name}" }.orEmpty(), color = Lc.textDim, fontFamily = Inter, fontSize = 12.sp)
                }
            }
        }
        if (list.size > shown) SkLink("Show older days") { shown += DAYS_SHOWN * 2 }
        if (trip == null) {
            SheetRow(null, "Add new days automatically", detail = null, trailing = { LcSwitch(addNew) }) { addNew = !addNew }
            Text("Stops after 3 days with no photos.", color = Lc.textDim, fontFamily = Inter, fontSize = 12.sp, modifier = Modifier.padding(start = 62.dp, bottom = 8.dp))
        }
        val ok = if (trip == null) name.isNotBlank() && (picked.isNotEmpty() || addNew) else true
        Box(
            Modifier
                .padding(16.dp)
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(if (ok && !vm.tripBusy) Lc.selected else Color(0xFF3A3A3A))
                .clickable(enabled = ok && !vm.tripBusy, role = Role.Button) {
                    onDismiss()
                    // the trip's days in date order, as Shutterkeep keeps them
                    val order = a.allDays.filter { it.album in picked }.sortedBy { it.day }.map { it.album }
                    if (trip == null) vm.makeTrip(name.trim(), order, addNew) else vm.setTripDays(trip, picked)
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(if (trip == null) "Make trip" else "Save days", color = Color.Black, fontFamily = Inter, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        }
        Text("Saved to your library: Shutterkeep and Shutterlink see it too.", color = Lc.textDim, fontFamily = Inter, fontSize = 12.sp, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp))
    }
}

@Composable
private fun SkCoverSmall(vm: AppViewModel, photo: Long?) {
    val image by produceState<ImageBitmap?>(null, photo) {
        if (photo != null) vm.photoInfo(photo.toULong())?.let { p -> vm.thumbnail(p)?.let { value = it } }
    }
    Box(Modifier.fillMaxSize().clip(RoundedCornerShape(2.dp)).background(skTile)) {
        image?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
    }
}

/** Start following the trips when the albums menu shows. */
@Composable
fun WatchTrips(vm: AppViewModel) {
    LaunchedEffect(Unit) { vm.watchTrips() }
}
