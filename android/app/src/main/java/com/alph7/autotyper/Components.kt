package com.alph7.autotyper

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.roundToInt

/** Markers people insert most; they're typed as keys or waits, not as text. */
val MACROS = listOf("{Enter}", "{Tab}", "{Sleep 500}", "{Ctrl+A}", "{Ctrl+V}", "{Backspace}", "{Win+R}")

/** A rounded label for the connection state, always visible at the top of the remote. */
@Composable
fun StatusPill(text: String, container: Color, content: Color) {
    Surface(color = container, contentColor = content, shape = CircleShape) {
        Text(text, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
    }
}

/** The text to type, with one-tap markers below it. */
@Composable
fun TextEditor(text: String, onChange: (String) -> Unit, label: String = "Text to type") {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = onChange,
            label = { Text(label) },
            minLines = 6,
            modifier = Modifier.fillMaxWidth(),
        )
        MacroChips { marker -> onChange(text + marker) }
    }
}

@Composable
fun MacroChips(onInsert: (String) -> Unit) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        MACROS.forEach { marker -> AssistChip(onClick = { onInsert(marker) }, label = { Text(marker) }) }
    }
}

/** The countdown before typing: on/off, and 0–30 s in 0.1 s steps. */
@Composable
fun StartDelayControl(ms: Int, enabled: Boolean, onChange: (ms: Int, enabled: Boolean) -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Countdown before typing", style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (enabled) String.format(Locale.US, "%.1f s", ms / 1000f) else "Off: types at once",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = enabled, onCheckedChange = { onChange(ms, it) })
        }
        if (enabled) {
            Slider(
                value = ms / 1000f,
                onValueChange = { seconds -> onChange((seconds * 10).roundToInt() * 100, true) },
                valueRange = 0f..30f,
                steps = 299,
            )
        }
    }
}

/** Live progress of the current or last run. */
@Composable
fun ProgressCard(title: String, detail: String?, progress: Float) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (!detail.isNullOrBlank()) {
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** The kill switch: unmistakable (error colours), with a tactile reject buzz. */
@Composable
fun KillButton(onKill: () -> Unit) {
    val view = LocalView.current
    Button(
        onClick = {
            view.performHapticFeedback(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    HapticFeedbackConstants.REJECT
                } else {
                    HapticFeedbackConstants.LONG_PRESS
                },
            )
            onKill()
        },
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
        Icon(Icons.Filled.Close, contentDescription = null)
        Spacer(Modifier.width(8.dp))
        Text("Kill switch", fontWeight = FontWeight.SemiBold)
    }
}

/** A labelled on/off row. */
@Composable
fun SwitchRow(label: String, checked: Boolean, enabled: Boolean = true, supporting: String? = null, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            supporting?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
