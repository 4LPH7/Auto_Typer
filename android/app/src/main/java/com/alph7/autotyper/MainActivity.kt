package com.alph7.autotyper

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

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

private const val MODE_BLUETOOTH = "bluetooth"
private const val MODE_PC = "pc"

/** Two ways to type: as a Bluetooth keyboard, or through the desktop app over Wi-Fi. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppRoot(shared: String?) {
    val preferences = LocalContext.current.getSharedPreferences("app", Context.MODE_PRIVATE)
    var mode by remember { mutableStateOf(preferences.getString("mode", MODE_BLUETOOTH) ?: MODE_BLUETOOTH) }
    val bluetooth: BluetoothViewModel = viewModel()
    val pc: RemoteViewModel = viewModel()
    LaunchedEffect(shared) {
        shared?.let {
            bluetooth.updateText(it)
            pc.updateText(it)
        }
    }

    Scaffold(
        topBar = {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 20.dp, vertical = 8.dp),
            ) {
                listOf(MODE_BLUETOOTH to "Bluetooth keyboard", MODE_PC to "PC remote").forEachIndexed { index, (value, label) ->
                    SegmentedButton(
                        selected = mode == value,
                        onClick = {
                            mode = value
                            preferences.edit().putString("mode", value).apply()
                        },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                    ) { Text(label) }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).consumeWindowInsets(padding)) {
            if (mode == MODE_BLUETOOTH) BluetoothScreen(bluetooth) else PcRemote(pc)
        }
    }
}

@Composable
private fun PcRemote(model: RemoteViewModel) {
    val choosingPc = model.pairing == null || model.changingPc
    // Back from "Change PC" returns to the remote instead of closing the app.
    BackHandler(enabled = model.changingPc && model.pairing != null) { model.cancelChangingPc() }
    if (choosingPc) {
        ConnectScreen(
            onPaired = model::pair,
            onBack = if (model.pairing != null) model::cancelChangingPc else null,
        )
    } else {
        RemoteScreen(model)
    }
}

/** The text another app shared with "Send to Auto Typer", or null for anything else. */
fun sharedTextFrom(action: String?, type: String?, text: String?): String? =
    text?.takeIf { action == Intent.ACTION_SEND && type == "text/plain" && it.isNotBlank() }
