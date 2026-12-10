package com.alph7.autotyper

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

private const val DISCOVERABLE_SECONDS = 120

private fun bluetoothPermissions(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.BLUETOOTH_ADVERTISE)
    }
}.toTypedArray()

/** Pair a PC, set up the Bluetooth keyboard, and allow notifications. */
@Composable
fun ConnectionTab(pc: RemoteViewModel, bluetooth: BluetoothViewModel) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        PcCard(pc)
        if (pc.current != null) ClipboardCard(pc)
        BluetoothCard(bluetooth)
        NotificationsCard()
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun PcCard(model: RemoteViewModel) {
    Section("PC remote (Wi-Fi, encrypted)") {
        model.paired.forEach { pc ->
            val inUse = pc.pcId == model.current?.pcId
            val seen = model.found[pc.pcId]
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        seen?.let { "${it.name} · ${pc.address}" } ?: pc.address,
                        fontWeight = if (inUse) FontWeight.SemiBold else FontWeight.Normal,
                    )
                    Text(
                        when {
                            !pc.usable -> "Pair again: this phone can't read its key"
                            inUse -> "In use"
                            else -> "Paired"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!inUse) TextButton(onClick = { model.usePc(pc.pcId) }) { Text("Use") }
                TextButton(onClick = { model.unpair(pc.pcId) }) { Text("Unpair") }
            }
        }
        if (model.paired.isEmpty() || model.pairingFormOpen || model.waitingForApproval) {
            LaunchedEffect(Unit) { model.keepDiscovering() } // PCs on this Wi-Fi, to fill the address
            val pairedIds = model.paired.map { it.pcId }.toSet()
            PairPcForm(
                onPair = model::pair,
                waiting = model.waitingForApproval,
                found = model.found.values.filter { it.pcId !in pairedIds },
                onCancel = if (model.paired.isNotEmpty()) model::closePairingForm else null,
            )
        } else {
            FilledTonalButton(onClick = model::openPairingForm) { Text("Pair another PC") }
        }
    }
}

@Composable
private fun ClipboardCard(model: RemoteViewModel) {
    Section("Clipboard sync") {
        SwitchRow(
            label = "Send my clipboard when I open Auto Typer",
            checked = model.autoSyncClipboard,
            supporting = "Each new copy goes to your PC's clipboard once. Clips that apps mark private are never " +
                "sent this way. Android shows a notice when an app reads the clipboard.",
            onChange = model::changeAutoSyncClipboard,
        )
        Text(
            "Also: Sync clipboard on the Remote tab, Share → Auto Typer from any app, or the " +
                "Send clipboard to PC tile in Quick Settings.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun BluetoothCard(model: BluetoothViewModel) {
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        model.onPermissionChanged()
    }
    val discoverable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.refreshHosts()
    }
    LaunchedEffect(Unit) { model.onPermissionChanged() }

    Section("Bluetooth keyboard") {
        if (!model.permissionGranted) {
            Text("Allow Bluetooth so this phone can act as a keyboard for your PC, TV or another phone.")
            FilledTonalButton(onClick = { permissions.launch(bluetoothPermissions()) }) { Text("Allow Bluetooth") }
            return@Section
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
            OutlinedButton(onClick = {
                discoverable.launch(
                    Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_SECONDS),
                )
            }) { Text("Make this phone visible to pair") }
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

/** Android 13+: the typing notification (with Pause, Stop and Kill) needs this, Bluetooth or not. */
@Composable
private fun NotificationsCard() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    fun granted() = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    var allowed by remember { mutableStateOf(granted()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    if (allowed) return
    Section("Notifications") {
        Text("Show a notification with Pause, Stop and Kill while typing runs.")
        FilledTonalButton(onClick = { launcher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
            Text("Allow notifications")
        }
    }
}
