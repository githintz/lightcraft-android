package ai.storyteller.lightcraft.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** A library photo's original on its way from Shutterkeep, before it opens: how far, and Cancel. */
@Composable
fun CloudDownloadDialog(vm: AppViewModel) {
    val d = vm.cloudDownload ?: return
    AlertDialog(
        onDismissRequest = {},
        containerColor = Lc.dialog,
        title = { Text("Downloading from Shutterkeep", fontFamily = Inter, color = Lc.text, fontSize = 18.sp) },
        text = {
            Column {
                Text(d.name, fontFamily = Inter, color = Lc.text, fontSize = 14.sp)
                Spacer(Modifier.height(12.dp))
                if (d.total > 0) {
                    LinearProgressIndicator(progress = { (d.done.toFloat() / d.total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth(), color = Lc.selected, trackColor = Lc.bar)
                    Spacer(Modifier.height(8.dp))
                    Text("${mb(d.done)} of ${mb(d.total)}", fontFamily = Inter, color = Lc.text, fontSize = 12.sp)
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Lc.selected, trackColor = Lc.bar)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = vm::cancelCloudDownload) { Text("Cancel", fontFamily = Inter, color = Lc.text) } },
    )
}

private fun mb(bytes: Long) = String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
