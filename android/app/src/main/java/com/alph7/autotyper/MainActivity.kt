package com.alph7.autotyper

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.alph7.autotyper.data.AppStore
import com.alph7.autotyper.data.Keys
import com.alph7.autotyper.data.appDataStore
import com.alph7.autotyper.net.ClipMode
import com.alph7.autotyper.update.StoreUpdater
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val pc: RemoteViewModel by viewModels()
    private val updater = StoreUpdater(this) // per build: GitHub APK or Play in-app update
    private var wentToBackground = true // opening the app counts as coming back to it

    override fun onStop() {
        super.onStop()
        wentToBackground = true
    }

    // Android 10+ lets an app read the clipboard only while it has focus: this is the moment.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        pc.onWindowFocused(returnedFromBackground = wentToBackground)
        wentToBackground = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Text shared from another app; only on the first start, not after a rotation.
        val shared = if (savedInstanceState == null) {
            sharedTextFrom(intent?.action, intent?.type, intent?.getStringExtra(Intent.EXTRA_TEXT))
        } else {
            null
        }
        setContent { AutoTyperTheme { AppRoot(shared, updater) } }
    }
}

private enum class Tab(val label: String, val icon: ImageVector) {
    REMOTE("Remote", Icons.AutoMirrored.Filled.Send),
    SNIPPETS("Snippets", Icons.AutoMirrored.Filled.List),
    CONNECTION("Connection", Icons.Filled.Settings),
}

/** One screen with three tabs: type now (to a PC or a Bluetooth device), snippets, and connections. */
@Composable
private fun AppRoot(shared: String?, updater: StoreUpdater) {
    val context = LocalContext.current
    val store = remember { AppStore(context.appDataStore) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableStateOf(Tab.REMOTE) }
    var target by rememberSaveable { mutableStateOf(TARGET_BLUETOOTH) }
    val bluetooth: BluetoothViewModel = viewModel()
    val pc: RemoteViewModel = viewModel()
    val library: LibraryViewModel = viewModel()

    var shareChoice by rememberSaveable { mutableStateOf(shared) } // asked once: send it to the PC?

    var update by remember { mutableStateOf<String?>(null) } // newer version's label
    var updating by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { store.snapshot()[Keys.TARGET]?.let { target = it } }
    LaunchedEffect(updater) { update = updater.check() }
    LaunchedEffect(shared) {
        shared?.let {
            bluetooth.updateText(it)
            pc.updateText(it)
        }
    }
    // Errors and notices as snackbars, once per new message.
    LaunchedEffect(pc.problem) { pc.problem?.let { snackbar.showSnackbar(it) } }
    LaunchedEffect(pc.notice) {
        pc.notice?.let {
            snackbar.showSnackbar(it)
            pc.clearNotice()
        }
    }
    shareChoice?.let { text ->
        if (pc.current != null) SendToPcSheet(onPick = { mode -> pc.sendText(text, mode) }) { shareChoice = null }
    }
    pc.sensitiveClip?.let {
        AlertDialog(
            onDismissRequest = { pc.confirmSensitiveClip(false) },
            title = { Text("Send a private clip?") },
            text = { Text("The app that copied this marked it private, like a password. Send it to your PC anyway?") },
            confirmButton = { TextButton(onClick = { pc.confirmSensitiveClip(true) }) { Text("Send") } },
            dismissButton = { TextButton(onClick = { pc.confirmSensitiveClip(false) }) { Text("Cancel") } },
        )
    }
    LaunchedEffect(bluetooth.message) { bluetooth.message?.let { snackbar.showSnackbar(it) } }
    BackHandler(enabled = tab != Tab.REMOTE) { tab = Tab.REMOTE }

    fun chooseTarget(value: String) {
        target = value
        scope.launch { store.put(Keys.TARGET, value) }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { item ->
                    NavigationBarItem(
                        selected = tab == item,
                        onClick = { tab = item },
                        icon = { Icon(item.icon, contentDescription = null) },
                        label = { Text(item.label) },
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).consumeWindowInsets(padding)) {
            update?.let { label ->
                UpdateBanner(
                    label,
                    busy = updating,
                    onUpdate = {
                        updating = true
                        scope.launch {
                            val problem = updater.install()
                            updating = false
                            problem?.let { snackbar.showSnackbar(it) }
                        }
                    },
                    onLater = { update = null },
                )
            }
            Box(Modifier.weight(1f)) {
                when (tab) {
                    Tab.REMOTE -> RemoteTab(target, ::chooseTarget, bluetooth, pc) { tab = Tab.CONNECTION }
                    Tab.SNIPPETS -> SnippetsTab(
                        library,
                        onUse = { text ->
                            if (target == TARGET_PC) pc.updateText(text) else bluetooth.updateText(text)
                            tab = Tab.REMOTE
                        },
                        onMessage = { message -> scope.launch { snackbar.showSnackbar(message) } },
                    )
                    Tab.CONNECTION -> ConnectionTab(pc, bluetooth)
                }
            }
        }
    }
}

/** A newer version exists: install it now (download + system prompt) or hide until next launch. */
@Composable
private fun UpdateBanner(label: String, busy: Boolean, onUpdate: () -> Unit, onLater: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (busy) "Downloading update $label…" else "Update available: $label",
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = onLater, enabled = !busy) { Text("Later") }
            TextButton(onClick = onUpdate, enabled = !busy) { Text("Update") }
        }
    }
}

/** Shared text and a PC paired: what should the PC do with it? (It is already in the editor.) */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SendToPcSheet(onPick: (String) -> Unit, onDone: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDone) {
        Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp)) {
            Text("Send to your PC", style = MaterialTheme.typography.titleMedium)
            listOf(
                ClipMode.TYPE to "Type it now",
                ClipMode.LOAD to "Load into Auto Typer",
                ClipMode.CLIPBOARD to "Put on the PC's clipboard",
            ).forEach { (mode, label) ->
                TextButton(onClick = { onPick(mode); onDone() }, modifier = Modifier.fillMaxWidth()) { Text(label) }
            }
            TextButton(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("Keep it on this phone") }
        }
    }
}

/** The text another app shared with "Send to Auto Typer", or null for anything else. */
fun sharedTextFrom(action: String?, type: String?, text: String?): String? =
    text?.takeIf { action == Intent.ACTION_SEND && type == "text/plain" && it.isNotBlank() }
