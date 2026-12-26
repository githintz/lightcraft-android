package ai.storyteller.lightcraft.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val soft = Color(0xFFC8CCD2)

/**
 * Over the foot of a photo that stands for others, as in Shutterkeep's viewer: a merged HDR or
 * panorama and the photos it was made from, or a pair's RAW and JPEG, each one tap away.
 */
@Composable
internal fun StackChips(vm: AppViewModel, ed: EditorState, modifier: Modifier = Modifier) {
    if (ed.device != null) return
    val stack by produceState<AppViewModel.OpenStack?>(null, ed.photoId, vm.photos) { value = vm.openStack(ed.photoId) }
    val s = stack?.takeIf { it.merged != null || it.parts.size > 1 } ?: return
    Column(modifier.padding(bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            s.merged?.let { (id, kind) ->
                StackChip(kind, ed.photoId == id) { vm.openPart(id) }
                Text("Made from", color = soft, fontFamily = Inter, fontSize = 12.sp, style = shadowed)
            }
            // (a shot's own RAW+JPG pair: the shot, whichever of the two is open)
            for ((id, name) in s.parts) StackChip(name, vm.samePhoto(ed.photoId, id, s.merged != null)) { vm.openPart(id) }
        }
        s.line?.let {
            Text(it, color = soft, fontFamily = Inter, fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.Center, style = shadowed, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        }
        // on the merged photo itself
        s.merge?.takeIf { it.key.isNotEmpty() && ed.photoId == it.photo.toULong() && vm.linkedLibrary }?.let { m ->
            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 420.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MergeAction(LkIcon.Refresh, "Make it again", Modifier.weight(1f)) { vm.merges.makeAgain(m) }
                MergeAction(LkIcon.Undo, "Undo merge", Modifier.weight(1f)) { vm.merges.undoing = m }
            }
        }
    }
}

@Composable
private fun MergeAction(icon: LkIcon, label: String, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Row(
        modifier.height(44.dp).clip(shape).background(Color(0xCC141619)).border(BorderStroke(1.dp, Color(0xFF6A6F76)), shape).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LkIcon(icon, null, tint = Color.White, size = 18.dp)
        Text(label, color = Color.White, fontFamily = Inter, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

private val shadowed = TextStyle(shadow = Shadow(Color.Black.copy(alpha = 0.7f), Offset(0f, 1f), 3f))

@Composable
private fun StackChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Text(
        label,
        color = if (selected) Color.Black else Color.White,
        fontFamily = Inter,
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        modifier = Modifier
            .clip(shape)
            .background(if (selected) Color.White else Color(0xCC141619))
            .then(if (selected) Modifier else Modifier.border(BorderStroke(1.dp, Color(0xFF6A6F76)), shape))
            .clickable(onClickLabel = "Show $label", role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}
