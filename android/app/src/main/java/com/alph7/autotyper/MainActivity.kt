package com.alph7.autotyper

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.alph7.autotyper.data.AppStore
import com.alph7.autotyper.data.Keys
import com.alph7.autotyper.data.appDataStore
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Text shared from another app; only on the first start, not after a rotation.
        val shared = if (savedInstanceState == null) {
            sharedTextFrom(intent?.action, intent?.type, intent?.getStringExtra(Intent.EXTRA_TEXT))
        } else {
            null
        }
        setContent { AutoTyperTheme { AppRoot(shared) } }
    }
}

private enum class Tab(val label: String, val icon: ImageVector) {
    REMOTE("Remote", Icons.AutoMirrored.Filled.Send),
    SNIPPETS("Snippets", Icons.AutoMirrored.Filled.List),
    CONNECTION("Connection", Icons.Filled.Settings),
}

/** One screen with three tabs: type now (to a PC or a Bluetooth device), snippets, and connections. */
@Composable
private fun AppRoot(shared: String?) {
    val context = LocalContext.current
    val store = remember { AppStore(context.appDataStore) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableStateOf(Tab.REMOTE) }
    var target by rememberSaveable { mutableStateOf(TARGET_BLUETOOTH) }
    val bluetooth: BluetoothViewModel = viewModel()
    val pc: RemoteViewModel = viewModel()
    val library: LibraryViewModel = viewModel()

    LaunchedEffect(Unit) { store.snapshot()[Keys.TARGET]?.let { target = it } }
    LaunchedEffect(shared) {
        shared?.let {
            bluetooth.updateText(it)
            pc.updateText(it)
        }
    }
    // Errors and notices as snackbars, once per new message.
    LaunchedEffect(pc.problem) { pc.problem?.let { snackbar.showSnackbar(it) } }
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
        Box(Modifier.padding(padding).consumeWindowInsets(padding)) {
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

/** The text another app shared with "Send to Auto Typer", or null for anything else. */
fun sharedTextFrom(action: String?, type: String?, text: String?): String? =
    text?.takeIf { action == Intent.ACTION_SEND && type == "text/plain" && it.isNotBlank() }
