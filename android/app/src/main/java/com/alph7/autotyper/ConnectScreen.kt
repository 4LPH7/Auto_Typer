package com.alph7.autotyper

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.alph7.autotyper.net.FoundPc
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/** Pair this phone with a PC: scan its QR code, or type its address and code. [waiting]: the PC is asking its user. */
@Composable
fun PairPcForm(
    onPair: (PairRequest) -> Unit,
    waiting: Boolean,
    found: List<FoundPc> = emptyList(),
    onCancel: (() -> Unit)? = null,
) {
    var address by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@rememberLauncherForActivityResult
        val request = PairRequest.fromQr(contents)
        if (request != null) onPair(request) else problem = "That QR code isn't from this version of Auto Typer."
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (waiting) {
            Text("Allow this phone on your PC to finish pairing.")
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }
        Text(
            "On the PC, click Phone, switch the remote on and choose Pair a new phone. Then scan its code.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            onClick = {
                problem = null
                scanner.launch(
                    ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setPrompt("Scan the code on your PC")
                        .setBeepEnabled(false)
                        .setOrientationLocked(false),
                )
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text("Scan QR code") }
        if (found.isNotEmpty()) {
            Text("On this Wi-Fi (tap to fill in the address):", color = MaterialTheme.colorScheme.onSurfaceVariant)
            found.forEach { pc ->
                TextButton(onClick = { address = "${pc.host}:${pc.port}" }) { Text("${pc.name} · ${pc.host}") }
            }
        }
        OutlinedTextField(
            value = address,
            onValueChange = { address = it },
            label = { Text("PC address") },
            placeholder = { Text("192.168.1.5:8765") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = code,
            onValueChange = { code = it },
            label = { Text("Code") },
            placeholder = { Text("XXXXX-XXXXX-XXXXX-XXXXX") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            onClick = {
                val request = PairRequest.fromTyped(address, code)
                if (request != null) {
                    onPair(request)
                } else {
                    problem = "Enter the address and the 20-character code shown on your PC."
                }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text("Connect") }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (onCancel != null) TextButton(onClick = onCancel) { Text("Cancel") }
    }
}
