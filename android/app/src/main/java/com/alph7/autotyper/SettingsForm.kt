package com.alph7.autotyper

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

private val CASES = listOf(
    "as_is" to "As is",
    "uppercase" to "UPPER",
    "lowercase" to "lower",
    "sentence_case" to "Sentence",
)

/**
 * The typing options shared by the Bluetooth keyboard and the PC remote.
 * [showPcOptions] adds the two that only exist on the PC: paste mode and the focus guard.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TypingSettingsForm(
    settings: TypingSettings,
    onChange: (TypingSettings) -> Unit,
    showPcOptions: Boolean,
    extra: @Composable () -> Unit = {},
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Settings", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NumberField("Key delay", "ms", settings.speedMs, Modifier.weight(1f)) {
                onChange(settings.copy(speedMs = it))
            }
            NumberField("Word pause", "ms", settings.delayMs, Modifier.weight(1f)) {
                onChange(settings.copy(delayMs = it))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            NumberField("Repeat (0 = ∞)", "×", settings.loopCount, Modifier.weight(1f)) {
                onChange(settings.copy(loopCount = it))
            }
            NumberField("Jitter", "±%", settings.jitterPct, Modifier.weight(1f)) {
                onChange(settings.copy(jitterPct = it))
            }
        }
        extra()
        Text(
            "Letter case",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            CASES.forEachIndexed { index, (value, label) ->
                SegmentedButton(
                    selected = settings.capsMode == value,
                    onClick = { onChange(settings.copy(capsMode = value)) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = CASES.size),
                ) { Text(label) }
            }
        }
        if (showPcOptions) {
            SettingSwitch("Paste instead of typing", settings.pasteMode) {
                onChange(settings.copy(pasteMode = it))
            }
            SettingSwitch("Pause if the window changes", settings.focusGuard) {
                onChange(settings.copy(focusGuard = it))
            }
        }
    }
}

@Composable
private fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** A whole-number field with its unit; keeps what the person typed while it's not a number. */
@Composable
fun NumberField(
    label: String,
    unit: String,
    value: Int,
    modifier: Modifier,
    onChange: (Int) -> Unit,
) {
    var typed by remember(value) { mutableStateOf(value.toString()) }
    OutlinedTextField(
        value = typed,
        onValueChange = { input ->
            typed = input.filter(Char::isDigit).take(5)
            typed.toIntOrNull()?.let(onChange)
        },
        label = { Text(label, maxLines = 1) },
        suffix = { Text(unit) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}
