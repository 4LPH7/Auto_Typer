package com.alph7.autotyper

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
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
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/** Pair this phone with a PC: scan its QR code, or type its address and code. */
@Composable
fun PairPcForm(onPaired: (Pairing) -> Unit, onCancel: (() -> Unit)? = null) {
    var address by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@rememberLauncherForActivityResult
        val pairing = Pairing.fromQr(contents)
        if (pairing != null) onPaired(pairing) else problem = "That QR code isn't from Auto Typer."
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            "On the PC, click Phone and switch the remote on, then scan its code.",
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
            placeholder = { Text("K7Q2 M9XD") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            onClick = {
                val pairing = Pairing.fromTyped(address, code)
                if (pairing != null) {
                    onPaired(pairing)
                } else {
                    problem = "Enter the address and the 8-character code shown on your PC."
                }
            },
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text("Connect") }
        problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (onCancel != null) TextButton(onClick = onCancel) { Text("Cancel") }
    }
}
