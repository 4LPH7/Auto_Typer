package com.alph7.autotyper

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alph7.autotyper.data.AppStore
import com.alph7.autotyper.data.Keys
import com.alph7.autotyper.data.appDataStore
import kotlinx.coroutines.launch

/**
 * Works without any PC: saved snippets (templates with {Enter}, {Sleep 500} and friends), and clips
 * staged from the clipboard to use or save later. Everything stays on this phone.
 */
class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val store = AppStore(application.appDataStore)

    var snippets by mutableStateOf<List<Snippet>>(emptyList())
        private set
    var staged by mutableStateOf<List<Snippet>>(emptyList())
        private set

    init {
        viewModelScope.launch {
            val saved = store.snapshot()
            snippets = SnippetCodec.fromJson(saved[Keys.SNIPPETS])
            staged = SnippetCodec.fromJson(saved[Keys.STAGED])
        }
    }

    /** Saves [text] as a new snippet, or replaces [editing] with it. */
    fun save(text: String, editing: Snippet? = null) {
        if (text.isBlank()) return
        val updated = if (editing == null) {
            listOf(SnippetCodec.create(text)) + snippets
        } else {
            snippets.map { if (it.id == editing.id) it.copy(title = SnippetCodec.titleFor(text), text = text) else it }
        }
        snippets = updated.take(SnippetCodec.MAX_SNIPPETS)
        persist()
    }

    fun delete(snippet: Snippet) {
        snippets = snippets.filterNot { it.id == snippet.id }
        persist()
    }

    /** Adds a clip read from the clipboard (in the foreground, as Android 10+ requires). */
    fun stage(text: String) {
        if (text.isBlank() || staged.any { it.text == text }) return
        staged = (listOf(SnippetCodec.create(text)) + staged).take(MAX_STAGED)
        persist()
    }

    fun unstage(clip: Snippet) {
        staged = staged.filterNot { it.id == clip.id }
        persist()
    }

    /** Moves a staged clip into the snippets. */
    fun keep(clip: Snippet) {
        unstage(clip)
        save(clip.text)
    }

    private fun persist() {
        val savedSnippets = SnippetCodec.toJson(snippets)
        val savedStaged = SnippetCodec.toJson(staged)
        viewModelScope.launch {
            store.put(Keys.SNIPPETS, savedSnippets)
            store.put(Keys.STAGED, savedStaged)
        }
    }

    private companion object {
        const val MAX_STAGED = 20
    }
}
