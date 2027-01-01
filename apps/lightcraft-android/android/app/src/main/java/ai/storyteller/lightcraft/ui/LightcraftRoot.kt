package ai.storyteller.lightcraft.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/** The library grid, or the editor when a photo is open; snackbars for both. */
@Composable
fun LightcraftRoot(vm: AppViewModel, onPickPhotos: () -> Unit, onPickFiles: () -> Unit, onCamera: () -> Unit) {
    val snackbar = remember { SnackbarHostState() }
    // kept here so the grid's scroll position survives a visit to the editor
    val lists = remember { HomeLists() }
    // (those who need longer, or Android's "Time to take action", get it)
    val patience = androidx.compose.ui.platform.LocalAccessibilityManager.current
    LaunchedEffect(vm) {
        showMessages(vm.messages, { m -> patience?.calculateRecommendedTimeoutMillis(Messages.time(m), containsText = true, containsControls = m.action != null) ?: Messages.time(m) }) { m ->
            val result = snackbar.showSnackbar(m.text, actionLabel = m.actionLabel, withDismissAction = m.actionLabel == null, duration = SnackbarDuration.Indefinite)
            if (result == SnackbarResult.ActionPerformed) m.action?.invoke()
        }
    }
    val editor = vm.editor
    // the library's message (and its Undo) stays with the library
    LaunchedEffect(editor != null) { if (editor != null) snackbar.currentSnackbarData?.dismiss() }
    // the editor fading out still needs the photo it showed
    val last = remember { arrayOfNulls<EditorState>(1) }
    if (editor != null) last[0] = editor
    BackHandler(enabled = editor != null) { vm.back() }
    // the clock and the phone's own bar: dark signs on the light library, light ones on everything dark
    val dark = editor != null || vm.slideshow != null || vm.choosing != null || vm.merges.page != null || !Lk.lightNow()
    BarSigns(dark)
    Box {
        Crossfade(targetState = editor != null, label = "screen") { editing ->
            val ed = if (editing) vm.editor ?: last[0] else null
            if (ed == null) LibraryColours { LibraryHome(vm, snackbar, lists, onPickPhotos, onPickFiles, onCamera) } else EditorScreen(vm, ed, snackbar)
        }
        MergeHost(vm)
        if (vm.slideshow != null) Slideshow(vm)
        LibraryColours(dark = editor != null) {
            CloudDownloadDialog(vm)
            AiModelDialog(vm)
            RemoveDownloadDialog(vm)
        }
    }
}

/** The signs of the phone's own bars, light on a [dark] page. */
@Composable
fun BarSigns(dark: Boolean) {
    val view = LocalView.current
    SideEffect {
        (view.context as? Activity)?.window?.let { w ->
            WindowCompat.getInsetsController(w, view).run {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
}
