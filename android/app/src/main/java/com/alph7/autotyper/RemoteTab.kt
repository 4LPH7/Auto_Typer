package com.alph7.autotyper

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
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.alph7.autotyper.net.ClipMode
import com.alph7.autotyper.net.LinkState

const val TARGET_BLUETOOTH = "bluetooth"
const val TARGET_PC = "pc"

/** Type now: into a PC over Wi-Fi, or into any device as a Bluetooth keyboard. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteTab(
    target: String,
    onTargetChange: (String) -> Unit,
    bluetooth: BluetoothViewModel,
    pc: RemoteViewModel,
    onOpenConnection: () -> Unit,
) {
    var showOptions by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf(TARGET_PC to "PC", TARGET_BLUETOOTH to "Bluetooth device").forEachIndexed { index, (value, label) ->
                SegmentedButton(
                    selected = target == value,
                    onClick = { onTargetChange(value) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = 2),
                ) { Text(label) }
            }
        }
        if (target == TARGET_PC) {
            PcRemote(pc, onOpenConnection) { showOptions = true }
        } else {
            BluetoothRemote(bluetooth, onOpenConnection) { showOptions = true }
        }
    }
    if (showOptions) {
        ModalBottomSheet(onDismissRequest = { showOptions = false }) {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .padding(bottom = 32.dp),
            ) {
                if (target == TARGET_PC) {
                    TypingSettingsForm(pc.settings, pc::updateSettings, showPcOptions = true)
                } else {
                    TypingSettingsForm(bluetooth.settings, bluetooth::updateSettings, showPcOptions = false)
                }
            }
        }
    }
}

@Composable
private fun PcRemote(model: RemoteViewModel, onOpenConnection: () -> Unit, onOptions: () -> Unit) {
    val pc = model.current
    if (pc == null) {
        NotConnectedCard("No PC paired yet", "Pair your PC in Connection & Settings.", "Pair a PC", onOpenConnection)
        return
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        // Connected only while the remote is on screen: Android stops background sockets anyway.
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) { model.keepConnected() }
    }
    val status = model.status
    val colors = MaterialTheme.colorScheme
    when {
        model.connection == LinkState.REPAIR_NEEDED ->
            StatusPill("Re-pair needed", colors.errorContainer, colors.onErrorContainer)
        model.connection == LinkState.LOCKED_OUT ->
            StatusPill("Locked out for a minute", colors.errorContainer, colors.onErrorContainer)
        status == null && model.connection == LinkState.OFFLINE ->
            StatusPill("Offline", colors.surfaceVariant, colors.onSurfaceVariant)
        status == null -> StatusPill("Connecting to ${pc.host}…", colors.surfaceVariant, colors.onSurfaceVariant)
        status.killLock -> StatusPill("Standby · killed", colors.errorContainer, colors.onErrorContainer)
        !status.armed -> StatusPill("Standby", colors.tertiaryContainer, colors.onTertiaryContainer)
        else -> StatusPill("Connected · encrypted", colors.primaryContainer, colors.onPrimaryContainer)
    }
    // One tap: this phone's clipboard to the PC (read now, while the app is in front).
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(
            onClick = { model.sendClipboard(ClipMode.CLIPBOARD) },
            enabled = status != null,
            modifier = Modifier.weight(1f),
        ) { Text("Sync clipboard") }
        OutlinedButton(
            onClick = { model.sendClipboard(ClipMode.LOAD) },
            enabled = status != null,
            modifier = Modifier.weight(1f),
        ) { Text("Load clipboard") }
    }
    SwitchRow(
        label = "Enabled",
        checked = status?.armed ?: true,
        enabled = status != null && !(status.killLock && !status.armed),
        supporting = if (status?.killLock == true) "Kill switch used: switch it on again at the PC" else null,
        onChange = model::arm,
    )
    TextEditor(model.text, model::updateText)
    val settings = model.settings
    StartDelayControl(settings.startDelayMs, settings.startDelayEnabled) { ms, enabled ->
        model.updateSettings(settings.copy(startDelayMs = ms, startDelayEnabled = enabled))
    }
    FilledTonalButton(onClick = onOptions, modifier = Modifier.fillMaxWidth()) { Text("Typing options") }
    ProgressCard(status?.title ?: "Connecting…", status?.detail, status?.progress ?: 0f)
    RunControls(
        running = status?.running == true,
        paused = status?.paused == true,
        canStart = status != null && status.armed && model.text.isNotBlank(),
        onStart = model::start,
        onPause = model::pause,
        onResume = model::resume,
        onStop = model::stop,
    )
    KillButton(model::kill)
}

@Composable
private fun BluetoothRemote(model: BluetoothViewModel, onOpenConnection: () -> Unit, onOptions: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val host = model.keyboard.host
    when {
        !model.permissionGranted || !model.keyboard.supported -> {
            NotConnectedCard("Bluetooth keyboard", model.keyboard.describe(), "Set up Bluetooth", onOpenConnection)
            return
        }
        !model.armed -> StatusPill("Standby", colors.errorContainer, colors.onErrorContainer)
        host != null -> StatusPill("Connected to $host", colors.primaryContainer, colors.onPrimaryContainer)
        else -> StatusPill("Not connected", colors.surfaceVariant, colors.onSurfaceVariant)
    }
    SwitchRow("Enabled", model.armed, onChange = model::setArmed)
    TextEditor(model.text, model::updateText)
    StartDelayControl(model.startDelayMs, model.startDelayEnabled, model::updateStartDelay)
    FilledTonalButton(onClick = onOptions, modifier = Modifier.fillMaxWidth()) { Text("Typing options") }
    val progress = if (model.total > 0) model.done.toFloat() / model.total else 0f
    ProgressCard(model.phase.label(model.countdown), model.message, progress)
    RunControls(
        running = model.running,
        paused = model.phase == RunPhase.PAUSED,
        canStart = host != null && model.armed && model.text.isNotBlank(),
        onStart = model::start,
        onPause = model::pause,
        onResume = model::resume,
        onStop = model::stop,
    )
    if (host == null) {
        FilledTonalButton(onClick = onOpenConnection, modifier = Modifier.fillMaxWidth()) { Text("Connect a device") }
    }
    KillButton(model::kill)
}

private fun RunPhase.label(countdown: Int): String = when (this) {
    RunPhase.READY -> "Ready"
    RunPhase.COUNTDOWN -> "Starting in $countdown…"
    RunPhase.TYPING -> "Typing"
    RunPhase.PAUSED -> "Paused"
    RunPhase.DONE -> "Done"
    RunPhase.STOPPED -> "Stopped"
    RunPhase.KILLED -> "Killed: on Standby until you switch Enabled on"
    RunPhase.FAILED -> "Stopped: connection problem"
}

@Composable
private fun RunControls(
    running: Boolean,
    paused: Boolean,
    canStart: Boolean,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
) {
    if (running) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledTonalButton(
                onClick = if (paused) onResume else onPause,
                modifier = Modifier.weight(1f).height(52.dp),
            ) { Text(if (paused) "Resume" else "Pause") }
            FilledTonalButton(onClick = onStop, modifier = Modifier.weight(1f).height(52.dp)) { Text("Stop") }
        }
    } else {
        Button(onClick = onStart, enabled = canStart, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("Start typing")
        }
    }
}

@Composable
private fun NotConnectedCard(title: String, body: String, action: String, onAction: () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FilledTonalButton(onClick = onAction) { Text(action) }
        }
    }
}
