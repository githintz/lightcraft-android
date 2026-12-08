package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.MainActivity
import ai.storyteller.lightcraft.ui.LightcraftTheme
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.githin.nikontransfer.cloud.CloudException
import com.githin.nikontransfer.cloud.LinkCode
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.launch

/**
 * Linking LightCraft to a library Shutterkeep manages: the code Shutterkeep shows under
 * Settings › Linked apps › Link an app, scanned from its QR code, pasted, or sent to LightCraft
 * with its Send button ([initial]).
 */
@Composable
fun LinkDialog(initial: String = "", onDismiss: () -> Unit, onLinked: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by rememberSaveable { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val already = remember { Shutterkeep.linked(context) }
    fun link(code: String) {
        busy = true
        error = null
        scope.launch {
            Shutterkeep.link(context, code).onSuccess(onLinked).onFailure { error = it.message ?: it.javaClass.simpleName }
            busy = false
        }
    }
    val scan = rememberLauncherForActivityResult(ScanContract()) { r ->
        val got = r.contents ?: return@rememberLauncherForActivityResult
        text = got
        when (val e = runCatching { LinkCode.parse(got) }.exceptionOrNull()) {
            null -> link(got)
            is CloudException.NeedsUpdate -> error = e.message
            else -> error = "That QR code isn't a link code from Shutterkeep."
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Link to Shutterkeep") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Shutterkeep keeps an encrypted library on your own storage accounts. Linked, LightCraft can save edited photos into it. In Shutterkeep, open Settings › Linked apps › Link an app, then scan the code it shows, or paste it here (or use Send there and pick LightCraft).",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (already) {
                    Text(
                        "LightCraft is linked to a library now: a new code replaces that link.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        scan.launch(
                            ScanOptions()
                                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                .setPrompt("Scan the code Shutterkeep shows")
                                .setBeepEnabled(false)
                                .setOrientationLocked(false),
                        )
                    },
                    modifier = Modifier.padding(top = 10.dp),
                ) { Text("Scan the QR code") }
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        error = null
                    },
                    enabled = !busy,
                    label = { Text("Or paste the link code") },
                    placeholder = { Text("${LinkCode.PREFIX}…") },
                    maxLines = 4,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                Text(
                    "The code opens the library: keep it to yourself. LightCraft keeps it on this phone, encrypted.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (busy) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp).heightIn(min = 24.dp)) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("Opening the library…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 10.dp))
                    }
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            }
        },
        confirmButton = { TextButton(enabled = !busy && text.contains("shutterkeep-link:"), onClick = { link(text) }) { Text("Link") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Receives a link code sent from Shutterkeep (ACTION_SEND, text/plain) and links with it. */
class LinkActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sent = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        setContent {
            LightcraftTheme {
                var done by remember { mutableStateOf<String?>(null) }
                val message = done
                if (message == null) {
                    LinkDialog(initial = sent, onDismiss = ::finish, onLinked = { done = it })
                } else {
                    AlertDialog(
                        onDismissRequest = ::finish,
                        title = { Text("Linked") },
                        text = { Text(message) },
                        confirmButton = {
                            TextButton(onClick = {
                                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                                finish()
                            }) { Text("Open LightCraft") }
                        },
                        dismissButton = { TextButton(onClick = ::finish) { Text("Done") } },
                    )
                }
            }
        }
    }
}
