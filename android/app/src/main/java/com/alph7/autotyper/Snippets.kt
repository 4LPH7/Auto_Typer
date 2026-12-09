package com.alph7.autotyper

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

/** A saved text the person can load into the text box. */
data class Snippet(val id: String, val title: String, val text: String)

/** Snippets as JSON, so they stay on this device in plain SharedPreferences. */
object SnippetCodec {
    const val MAX_SNIPPETS = 100
    private const val TITLE_LENGTH = 40

    /** A title for [text]: its first non-blank line, shortened. */
    fun titleFor(text: String): String {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        return if (line.length > TITLE_LENGTH) line.take(TITLE_LENGTH).trimEnd() + "…" else line
    }

    fun create(text: String) = Snippet(UUID.randomUUID().toString(), titleFor(text), text)

    fun toJson(snippets: List<Snippet>): String = JSONArray().also { array ->
        snippets.forEach {
            array.put(JSONObject().put("id", it.id).put("title", it.title).put("text", it.text))
        }
    }.toString()

    /** Reads snippets back; unreadable data gives an empty list rather than a crash. */
    fun fromJson(json: String?): List<Snippet> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val text = item.optString("text")
                if (text.isBlank()) return@mapNotNull null
                Snippet(
                    item.optString("id").ifEmpty { UUID.randomUUID().toString() },
                    item.optString("title").ifEmpty { titleFor(text) },
                    text,
                )
            }
        } catch (error: JSONException) {
            emptyList()
        }
    }
}

class SnippetStore(private val prefs: SharedPreferences) {
    fun load(): List<Snippet> = SnippetCodec.fromJson(prefs.getString(KEY, null))

    fun save(snippets: List<Snippet>) {
        prefs.edit().putString(KEY, SnippetCodec.toJson(snippets.take(SnippetCodec.MAX_SNIPPETS))).apply()
    }

    private companion object {
        const val KEY = "snippets"
    }
}
