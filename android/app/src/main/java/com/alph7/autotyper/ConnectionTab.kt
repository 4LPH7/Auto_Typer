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
    val pairing = model.pairing
    Section("PC remote (Wi-Fi)") {
        if (pairing == null || model.changingPc) {
            PairPcForm(
                onPaired = model::pair,
                onCancel = if (pairing != null) model::cancelChangingPc else null,
            )
        } else {
            Text("Paired with ${pairing.host}:${pairing.port}", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = model::startChangingPc) { Text("Change PC") }
                TextButton(onClick = model::unpair) { Text("Unpair") }
            }
        }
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
