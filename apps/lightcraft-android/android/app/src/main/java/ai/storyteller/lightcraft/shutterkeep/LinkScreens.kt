package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.MainActivity
import ai.storyteller.lightcraft.ui.BarSigns
import ai.storyteller.lightcraft.ui.LibraryColours
import ai.storyteller.lightcraft.ui.Lk
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.githin.nikontransfer.cloud.LinkAnswers
import com.githin.nikontransfer.cloud.LinkInvite
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

private const val SHUTTERKEEP = "com.githin.shutterkeep"

/**
 * Linking LightCraft to a library Shutterkeep manages, over the whole screen: the code Shutterkeep
 * shows (scanned, pasted, or handed over by it: [initial]), whether it is the user's library, and
 * the number to tap in Shutterkeep. A linking going on already is shown where it stands.
 */
@Composable
fun LinkDialog(initial: String = "", onClose: (linked: Boolean) -> Unit) {
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn),
    ) { LinkPages(initial, onClose) }
}

@Composable
internal fun LinkPages(initial: String = "", onClose: (linked: Boolean) -> Unit) {
    val context = LocalContext.current
    val stage by Linking.stage.collectAsState()
    var text by rememberSaveable { mutableStateOf("") }
    // (a code handed over is looked at once: not again when Android makes the screen anew)
    var handed by rememberSaveable { mutableStateOf(false) }
    var question by remember { mutableStateOf<Linking.Question?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    fun read(code: String) {
        Linking.question(context, code).onSuccess { question = it; error = null }.onFailure { text = code; error = it.message ?: it.javaClass.simpleName }
    }
    LaunchedEffect(Unit) {
        Linking.resume(context)
        if (!handed) {
            handed = true
            if (LinkInvite.looksLikeOne(initial)) read(initial)
        }
    }
    fun close(linked: Boolean = false) {
        Linking.close(context)
        question = null
        onClose(linked)
    }
    // (asked first, also while an earlier linking is still shown: its code is dead by now)
    question?.let { q ->
        AskPage(q, onCancel = { question = null; if (LinkInvite.looksLikeOne(initial)) close() }) { keep -> question = null; Linking.begin(context, q.invite, keep) }
        return
    }
    when (val s = stage) {
        is Linking.Stage.Linked -> LinkPage("Link to Shutterkeep", onClose = { close(true) }, buttons = { Wide("Done") { close(true) } }) {
            Outcome("✓", MaterialTheme.colorScheme.primary, "LightCraft is linked", "It uses your library on ${s.accounts.joinToString(" and ")} now. Your photos and edits appear in the grid. That can take a few minutes the first time.")
        }
        is Linking.Stage.Failed -> LinkPage("Link to Shutterkeep", onClose = { close() }, buttons = {
            Outlined("Close") { close() }
            Wide("Try again") { Linking.close(context); question = null; text = "" }
        }) { Outcome("!", MaterialTheme.colorScheme.error, "Nothing was linked", s.why) }
        is Linking.Stage.Number -> LinkPage("Link to Shutterkeep", onClose = { close() }, buttons = { OpenShutterkeep(context) }) {
            Column(Modifier.fillMaxWidth().padding(top = 40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Your number", style = MaterialTheme.typography.titleMedium)
                Text(LinkAnswers.spaced(s.number), fontSize = 46.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp, color = MaterialTheme.colorScheme.primary)
                Small("Go back to Shutterkeep and tap this number there. LightCraft waits here and says when it is linked.", TextAlign.Center)
                CircularProgressIndicator(Modifier.padding(top = 8.dp).size(24.dp), strokeWidth = 2.5.dp)
                s.trouble?.let { Small(it, TextAlign.Center) }
            }
        }
        is Linking.Stage.Answering -> LinkPage("Link to Shutterkeep", onClose = { close() }, buttons = {}) {
            Column(Modifier.fillMaxWidth().padding(top = 60.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(Modifier.size(30.dp), strokeWidth = 3.dp)
                Small("Waiting for Shutterkeep. Leave the code open there. Your number comes in a moment.", TextAlign.Center)
                s.trouble?.let { Small(it, TextAlign.Center) }
            }
        }
        null -> CodePage(text, error, onText = { text = it; error = null }, onCode = ::read, onClose = { close() })
    }
}

@Composable
private fun CodePage(text: String, error: String?, onText: (String) -> Unit, onCode: (String) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val scan = rememberLauncherForActivityResult(ScanContract()) { r -> r.contents?.let(onCode) }
    val already = remember { Shutterkeep.linked(context) }
    LinkPage("Link to Shutterkeep", onClose, buttons = { Wide("Go on", enabled = LinkInvite.looksLikeOne(text)) { onCode(text) } }) {
        Text("Get a code from Shutterkeep", style = MaterialTheme.typography.titleLarge)
        Small("Your photos and edits are kept in the library Shutterkeep manages. In Shutterkeep, open Settings › Library › Link an app and choose LightCraft. On this phone, tap “Open LightCraft on this phone” there: then you don't need this page.")
        if (already) Text("LightCraft is linked now. A new code replaces that link.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        OutlinedButton(
            onClick = {
                scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Scan the code Shutterkeep shows").setBeepEnabled(false).setOrientationLocked(false))
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("Scan the code") }
        OutlinedTextField(
            value = text, onValueChange = onText, label = { Text("Or paste it here") }, placeholder = { Text("shutterkeep-link:…") }, maxLines = 4, isError = error != null, modifier = Modifier.fillMaxWidth(),
        )
        error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun AskPage(q: Linking.Question, onCancel: () -> Unit, onGo: (keepWaiting: Boolean) -> Unit) {
    var keep by rememberSaveable { mutableStateOf<Boolean?>(null) }
    LinkPage("Link to Shutterkeep", onCancel, buttons = {
        Outlined("Cancel", onCancel)
        Wide("Go on", enabled = q.waiting == 0 || keep != null) { onGo(keep ?: true) }
    }) {
        Text("Is this your library?", style = MaterialTheme.typography.titleLarge)
        Small("Your photos and edits will be saved here. Only go on if these are your accounts.")
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (a in q.invite.accounts) Text(a, style = MaterialTheme.typography.bodyLarge)
            }
        }
        if (q.replaces) Small("This replaces the link LightCraft has now.")
        if (q.waiting > 0) {
            Text(if (q.waiting == 1) "1 photo is still waiting to be saved" else "${q.waiting} photos are still waiting to be saved", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp))
            Small(if (q.linkedBefore) "They were meant for the library LightCraft was linked to before." else "They were added before LightCraft was linked to a library.")
            Choice("Save them into this library", null, keep == true) { keep = true }
            Choice("Throw them away", "Your originals and edits stay in LightCraft", keep == false) { keep = false }
        }
    }
}

@Composable
private fun Choice(title: String, about: String?, chosen: Boolean, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).selectable(chosen, role = Role.RadioButton, onClick = onClick).heightIn(min = 52.dp).padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
) {
    RadioButton(chosen, onClick = null)
    Column {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        about?.let { Small(it) }
    }
}

@Composable
private fun LinkPage(title: String, onClose: () -> Unit, buttons: @Composable RowScope.() -> Unit, content: @Composable ColumnScope.() -> Unit) {
    BackHandler(onBack = onClose)
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = onClose) { Text("Close") }
            }
            Column(
                Modifier.weight(1f).widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp), content = content,
            )
            Row(Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), content = buttons)
        }
    }
}

@Composable
private fun Small(text: String, align: TextAlign? = null) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = align)

@Composable
private fun RowScope.Wide(text: String, enabled: Boolean = true, onClick: () -> Unit) = Button(onClick = onClick, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(text) }

@Composable
private fun RowScope.Outlined(text: String, onClick: () -> Unit) = OutlinedButton(onClick = onClick, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text(text) }

@Composable
private fun RowScope.OpenShutterkeep(context: Context) {
    // (it may be on another phone)
    val intent = remember { context.packageManager.getLaunchIntentForPackage(SHUTTERKEEP) } ?: return
    Wide("Open Shutterkeep") { runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
}

@Composable
private fun Outcome(sign: String, color: Color, title: String, about: String) = Column(
    Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp),
) {
    Box(Modifier.size(56.dp).background(color.copy(alpha = 0.18f), CircleShape), contentAlignment = Alignment.Center) { Text(sign, fontSize = 28.sp, fontWeight = FontWeight.Bold, color = color) }
    Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
    Small(about, TextAlign.Center)
}

/**
 * The linking pages on their own: opened by Shutterkeep with its code ("Open LightCraft on this phone";
 * ACTION_SEND, text/plain), or by the notification that LightCraft was unlinked. A code only asks.
 */
class LinkActivity : ComponentActivity() {
    private var sent by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        take(intent)
        setContent {
            LibraryColours {
                BarSigns(!Lk.lightNow())
                androidx.compose.runtime.key(sent) {
                    LinkPages(sent) { linked ->
                        if (linked && isTaskRoot) startActivity(Intent(this@LinkActivity, MainActivity::class.java))
                        finish()
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // a new code: what an earlier one was doing ends when this one is answered
        setIntent(intent)
        take(intent)
    }

    private fun take(intent: Intent?) {
        sent = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
    }
}
