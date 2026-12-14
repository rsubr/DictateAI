package com.voiceclean.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

/** Settings card: enable the voice keyboard, grant the microphone, switch keyboards. */
@Composable
fun KeyboardSetupSection() {
    val ctx = LocalContext.current
    val imm = remember { ctx.getSystemService(InputMethodManager::class.java) }
    var enabled by remember { mutableStateOf(false) }
    var mic by remember { mutableStateOf(false) }
    var micDenied by remember { mutableStateOf(false) }
    val refresh = {
        enabled = imm.enabledInputMethodList.any { it.packageName == ctx.packageName }
        mic = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    LifecycleResumeEffect(Unit) { refresh(); onPauseOrDispose {} }
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused) { refresh() } // the keyboard picker is a dialog: no resume when it closes
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> micDenied = !ok; refresh() }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Voice keyboard", style = MaterialTheme.typography.titleLarge)
            Text("Dictate into any app. Nothing is inserted until you tap Insert, and nothing is ever sent for you.",
                style = MaterialTheme.typography.bodySmall)
            Text("1. Turn on \"DictateAI Voice\"" + if (enabled) " - done" else "")
            OutlinedButton({ ctx.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }) { Text("Keyboard settings") }
            Text("2. Allow the microphone" + if (mic) " - done" else "")
            if (!mic) OutlinedButton({
                // after a permanent denial the request returns at once: send the user to the app's settings page
                if (micDenied) ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                else launcher.launch(Manifest.permission.RECORD_AUDIO)
            }) { Text("Allow microphone") }
            Text("3. In any text field, switch to it with the keyboard button on the navigation bar, or here:")
            OutlinedButton({ imm.showInputMethodPicker() }, enabled = enabled) { Text("Choose keyboard") }
        }
    }
}
