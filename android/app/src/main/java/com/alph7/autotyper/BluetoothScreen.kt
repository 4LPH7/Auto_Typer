package com.alph7.autotyper

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private const val DISCOVERABLE_SECONDS = 120

private fun requiredPermissions(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.BLUETOOTH_ADVERTISE)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
}.toTypedArray()

/** Types into another device (PC, TV, phone) by acting as a Bluetooth keyboard. */
@Composable
fun BluetoothScreen(model: BluetoothViewModel) {
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        model.onPermissionChanged()
    }
    val discoverable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.refreshHosts()
    }
    LaunchedEffect(Unit) { model.onPermissionChanged() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ConnectionCard(
            model = model,
            onAllow = { permissions.launch(requiredPermissions()) },
            onDiscoverable = {
                discoverable.launch(
                    Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_SECONDS),
                )
            },
        )

        OutlinedTextField(
            value = model.text,
            onValueChange = model::updateText,
            label = { Text("Text to type") },
            supportingText = { Text("{Enter}, {Tab}, {Win+R}, {Ctrl+A} and {Sleep 500} press keys or wait") },
            minLines = 6,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(onClick = model::saveSnippet, enabled = model.text.isNotBlank()) {
            Text("Save as snippet")
        }
        SnippetList(model)

        TypingSettingsForm(model.settings, model::updateSettings, showPcOptions = false) {
            NumberField("Countdown before typing", "s", model.countdownSeconds, Modifier.fillMaxWidth()) {
                model.updateCountdown(it)
            }
        }

        StatusCard(model)
        Controls(model)
    }
}

@Composable
private fun ConnectionCard(model: BluetoothViewModel, onAllow: () -> Unit, onDiscoverable: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Bluetooth keyboard", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (!model.permissionGranted) {
                Text("Allow Bluetooth so this phone can act as a keyboard for your PC, TV or another phone.")
                Button(onClick = onAllow, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                    Text("Allow Bluetooth")
                }
                return@Column
            }
            Text(
                model.keyboard.describe(),
                color = if (model.keyboard.error != null) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (model.keyboard.supported) {
                OutlinedButton(onClick = onDiscoverable, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                    Text("Make this phone visible to pair")
                }
            }
            model.hosts.forEach { host ->
                val connected = model.keyboard.host == host.name
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(host.name, modifier = Modifier.weight(1f))
                    if (connected) {
                        TextButton(onClick = model::disconnect) { Text("Disconnect") }
                    } else {
                        TextButton(onClick = { model.connect(host) }) { Text("Connect") }
                    }
                }
            }
        }
    }
}

@Composable
private fun SnippetList(model: BluetoothViewModel) {
    if (model.snippets.isEmpty()) return
    Text("Snippets", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    model.snippets.forEach { snippet ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(snippet.title, maxLines = 1, modifier = Modifier.weight(1f))
            TextButton(onClick = { model.useSnippet(snippet) }) { Text("Use") }
            TextButton(onClick = { model.deleteSnippet(snippet) }) { Text("Delete") }
        }
    }
}

@Composable
private fun StatusCard(model: BluetoothViewModel) {
    val progress = if (model.total > 0) model.done.toFloat() / model.total else 0f
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                when (model.phase) {
                    RunPhase.READY -> "Ready"
                    RunPhase.COUNTDOWN -> "Starting in ${model.countdown}…"
                    RunPhase.TYPING -> "Typing"
                    RunPhase.PAUSED -> "Paused"
                    RunPhase.DONE -> "Done"
                    RunPhase.STOPPED -> "Stopped"
                    RunPhase.FAILED -> "Stopped: connection problem"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            model.message?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LinearProgressIndicator(
                progress = { progress },
                color = MaterialTheme.colorScheme.tertiary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun Controls(model: BluetoothViewModel) {
    if (model.running) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            val paused = model.phase == RunPhase.PAUSED
            OutlinedButton(
                onClick = if (paused) model::resume else model::pause,
                modifier = Modifier.weight(1f).height(52.dp),
            ) { Text(if (paused) "Resume" else "Pause") }
            OutlinedButton(onClick = model::stop, modifier = Modifier.weight(1f).height(52.dp)) { Text("Stop") }
        }
    } else {
        Button(
            onClick = model::start,
            enabled = model.keyboard.host != null && model.text.isNotBlank(),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text("Start typing") }
        Text(
            "The connected device types into whichever field is active there, after the countdown.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
