package com.alph7.autotyper

import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.alph7.autotyper.engine.applyCapsMode

private val CASE_PREVIEWS = listOf(
    "as_is" to "As is",
    "uppercase" to "UPPER",
    "lowercase" to "lower",
    "sentence_case" to "Sentence",
)

/**
 * Works with no PC at all: saved templates (with {Enter}, {Sleep 500} and friends) and clips staged
 * from the clipboard. [onUse] puts a text into the remote, ready to type.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SnippetsTab(library: LibraryViewModel, onUse: (String) -> Unit, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    var editing by remember { mutableStateOf<Snippet?>(null) }
    var editorOpen by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Snippets", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            FilledTonalButton(onClick = {
                editing = null
                editorOpen = true
            }) { Text("New snippet") }
        }
        OutlinedButton(
            onClick = {
                // Read only on this tap, in the foreground: Android 10+ allows nothing else.
                val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                if (text.isNullOrBlank()) onMessage("The clipboard has no text") else library.stage(text)
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Stage text from the clipboard") }

        if (library.staged.isNotEmpty()) {
            Text("Staged", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            library.staged.forEach { clip ->
                SnippetCard(clip) {
                    TextButton(onClick = { onUse(clip.text) }) { Text("Use") }
                    TextButton(onClick = { library.keep(clip) }) { Text("Save") }
                    TextButton(onClick = { library.unstage(clip) }) { Text("Remove") }
                }
            }
        }

        if (library.snippets.isEmpty()) {
            Text(
                "Save texts you type often. They stay on this phone and work without a PC.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        library.snippets.forEach { snippet ->
            SnippetCard(snippet) {
                TextButton(onClick = { onUse(snippet.text) }) { Text("Use") }
                TextButton(onClick = {
                    editing = snippet
                    editorOpen = true
                }) { Text("Edit") }
                TextButton(onClick = { library.delete(snippet) }) { Text("Delete") }
            }
        }
    }

    if (editorOpen) {
        ModalBottomSheet(onDismissRequest = { editorOpen = false }) {
            SnippetEditor(initial = editing?.text.orEmpty()) { text ->
                library.save(text, editing)
                editorOpen = false
            }
        }
    }
}

@Composable
private fun SnippetCard(snippet: Snippet, actions: @Composable () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            Text(snippet.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                snippet.text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) { actions() }
        }
    }
}

@Composable
private fun SnippetEditor(initial: String, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    var preview by rememberSaveable { mutableStateOf("as_is") }
    Column(
        Modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp)
            .padding(bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Snippet", style = MaterialTheme.typography.titleLarge)
        TextEditor(text, { text = it.take(BluetoothViewModel.MAX_TEXT_LENGTH) }, label = "Text and markers")
        Text("Preview with letter case", style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            CASE_PREVIEWS.forEachIndexed { index, (value, label) ->
                SegmentedButton(
                    selected = preview == value,
                    onClick = { preview = value },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = CASE_PREVIEWS.size),
                ) { Text(label) }
            }
        }
        Text(
            applyCapsMode(text, preview).ifBlank { "Nothing to preview yet" },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 6,
            overflow = TextOverflow.Ellipsis,
        )
        Button(onClick = { onSave(text) }, enabled = text.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
            Text("Save snippet")
        }
    }
}
