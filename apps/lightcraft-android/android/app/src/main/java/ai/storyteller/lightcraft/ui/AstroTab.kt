package ai.storyteller.lightcraft.ui

import ai.storyteller.lightcraft.shutterkeep.AstroState
import ai.storyteller.lightcraft.shutterkeep.SkSession
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** The astrophotography sessions, by year, as in Shutterkeep: kept apart from the everyday photos. */
@Composable
fun AstroTab(vm: AppViewModel, list: LazyListState, onSearch: () -> Unit, modifier: Modifier = Modifier) {
    val sessions = vm.skAlbums?.sessions
    var folded by rememberSaveable { mutableStateOf("") }
    val shut = folded.split(',').toSet()
    Column(modifier.fillMaxSize()) {
        val line = sessions?.let { s -> (if (s.size == 1) "1 session" else "%,d sessions".format(s.size)) + " · " + LibraryPlan.photoCount(s.sumOf { vm.tiles(it).sum() }) }
        LkHeader("Astro", line ?: "Opening…") { BarButton(LkIcon.Search, "Search", size = 48.dp, tint = Lk.text, onClick = onSearch) }
        if (sessions == null) return@Column
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val across = (maxWidth.value / 340f).toInt().coerceAtLeast(1)
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = 24.dp)) {
                sessions.groupBy { it.day?.year }.forEach { (year, of) ->
                    val name = year?.toString() ?: "No date"
                    item(key = "y:$name") {
                        Row(
                            Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = if (name in shut) "Show $name" else "Hide $name") {
                                folded = (if (name in shut) shut - name else shut + name).filter { it.isNotEmpty() }.joinToString(",")
                            }.height(52.dp).padding(start = 14.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                LkText(name, Modifier.semantics { heading() }, weight = FontWeight.SemiBold)
                                LkText(if (of.size == 1) "1 session" else "${of.size} sessions", size = 13, color = Lk.dim)
                            }
                            Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { LkIcon(LkIcon.Up, null, Modifier.rotate(if (name in shut) 180f else 0f), tint = Lk.dim, size = 20.dp) }
                        }
                    }
                    if (name !in shut) items(of.chunked(across), key = { "s:${it.first().id}" }) { row ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp)) {
                            row.forEach { s -> SessionRow(vm, s, Modifier.weight(1f)) }
                            repeat(across - row.size) { Box(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}

/** A session: its picture, name, night, what its folders hold and how far it got. */
@Composable
private fun SessionRow(vm: AppViewModel, s: SkSession, modifier: Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button) { vm.showSession(s) }.padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AlbumPicture(vm, s.cover, Modifier.size(76.dp).clip(RoundedCornerShape(8.dp)))
        Column(Modifier.weight(1f)) {
            LkText(s.name, weight = FontWeight.SemiBold, lines = 2)
            LibraryPlan.sessionDay(s)?.let { LkText(it, size = 13, color = Lk.dim, lines = 1) }
            LkText(LibraryPlan.sessionLine(s, vm.tiles(s)), size = 13, color = Lk.dim, lines = 2)
            val done = s.state == AstroState.EDITED || s.state == AstroState.STACKED
            LkText(
                s.state.label,
                Modifier.padding(top = 4.dp).background(if (done) Lk.fill else Lk.raised, RoundedCornerShape(6.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
                size = 12, color = if (done) Lk.onFill else Lk.dim, lines = 1,
            )
        }
    }
}
