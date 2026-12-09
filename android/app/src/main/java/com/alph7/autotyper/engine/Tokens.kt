package com.alph7.autotyper.engine

/**
 * Text tokenizer, a port of `auto_typer/keys.py`: raw text becomes characters and markers.
 *
 * Markers are `{Enter}`, `{F5}`, `{Win}`, combos such as `{Ctrl+Shift+S}` and pauses such as
 * `{Sleep 500}`. Unknown `{...}` sequences are typed literally.
 */
sealed interface Token {
    /** One typed character (a single Unicode code point, so an emoji is one token). */
    data class Typed(val text: String) : Token

    /** A named key such as `enter` or `f5`, pressed rather than typed. */
    data class Key(val name: String) : Token

    /** A key pressed while modifiers are held, e.g. `ctrl+shift+s`. */
    data class Combo(val modifiers: List<String>, val key: String) : Token {
        val name: String get() = (modifiers + key).joinToString("+")
    }

    /** A wait in the middle of the text; nothing is typed. */
    data class Pause(val seconds: Double) : Token
}

const val MAX_PAUSE_MS = 60_000L

private val MARKER = Regex("""\{([^{}]+)\}""")
private val PAUSE = Regex("""(?:sleep|delay|wait|pause)\s+(\d+)""", RegexOption.IGNORE_CASE)

// User-facing key names (case-insensitive) mapped to canonical names.
private val SPECIAL_KEYS: Map<String, String> = buildMap {
    put("enter", "enter")
    put("return", "enter")
    put("tab", "tab")
    put("space", "space")
    put("backspace", "backspace")
    put("delete", "delete")
    put("del", "delete")
    put("esc", "esc")
    put("escape", "esc")
    for (name in listOf("up", "down", "left", "right", "home", "end", "pageup", "pagedown")) {
        put(name, name)
    }
    put("win", "win")
    put("windows", "win")
    for (number in 1..12) put("f$number", "f$number")
}

// Modifier names allowed in a combo, mapped to their canonical form.
private val MODIFIERS: Map<String, String> = mapOf(
    "ctrl" to "ctrl", "control" to "ctrl",
    "alt" to "alt",
    "shift" to "shift",
    "win" to "win", "windows" to "win", "cmd" to "win", "super" to "win",
)

private val WORD_GAP_KEYS = setOf("enter", "tab", "space")

/** The canonical key name for [name], or null if it is not a known key. */
fun normalizeKeyName(name: String): String? = SPECIAL_KEYS[name.trim().lowercase()]

/** Interprets the inside of a `{...}` marker, or null if it is not one. */
fun parseMarker(raw: String): Token? {
    normalizeKeyName(raw)?.let { return Token.Key(it) }
    PAUSE.matchEntire(raw.trim())?.let { match ->
        val milliseconds = match.groupValues[1].toLongOrNull() ?: Long.MAX_VALUE
        return Token.Pause(minOf(milliseconds, MAX_PAUSE_MS) / 1000.0)
    }
    val parts = raw.split("+").map { it.trim().lowercase() }
    if (parts.size < 2 || parts.any { it.isEmpty() }) return null
    val modifiers = parts.dropLast(1)
    if (!modifiers.all { it in MODIFIERS }) return null
    val last = parts.last()
    val key = normalizeKeyName(last)
        ?: last.takeIf { it.codePointCount(0, it.length) == 1 }
        ?: return null
    return Token.Combo(modifiers.map { MODIFIERS.getValue(it) }.distinct(), key)
}

/** Splits [text] into single characters and marker tokens. */
fun tokenize(text: String): List<Token> {
    val tokens = ArrayList<Token>()
    var position = 0
    for (match in MARKER.findAll(text)) {
        addCharacters(tokens, text.substring(position, match.range.first))
        val marker = parseMarker(match.groupValues[1])
        if (marker == null) addCharacters(tokens, match.value) else tokens.add(marker)
        position = match.range.last + 1
    }
    addCharacters(tokens, text.substring(position))
    return tokens
}

private fun addCharacters(out: MutableList<Token>, text: String) {
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        out.add(Token.Typed(String(Character.toChars(codePoint))))
        index += Character.charCount(codePoint)
    }
}

/** True for a token between words: whitespace, or the Enter, Tab or Space key. */
fun isWordGap(token: Token): Boolean = when (token) {
    is Token.Key -> token.name in WORD_GAP_KEYS
    is Token.Typed -> token.text.codePointAt(0).let { Character.isWhitespace(it) || Character.isSpaceChar(it) }
    else -> false
}

/** How many key presses [tokens] take: one per character, key or combo; pauses take none. */
fun keystrokes(tokens: Iterable<Token>): Int = tokens.count { it !is Token.Pause }

/** The total time [tokens] spend in `{Sleep}` pauses, in seconds. */
fun pauseSeconds(tokens: Iterable<Token>): Double =
    tokens.sumOf { (it as? Token.Pause)?.seconds ?: 0.0 }

/**
 * Transforms [text] by [mode]: `as_is`, `uppercase`, `lowercase` or `sentence_case`.
 * Markers keep working whatever the case: `{ENTER}` is still Enter. Unknown modes leave the text as is.
 */
fun applyCapsMode(text: String, mode: String): String = when (mode) {
    "uppercase" -> text.uppercase()
    "lowercase" -> text.lowercase()
    "sentence_case" -> sentenceCase(text)
    else -> text
}

private fun sentenceCase(text: String): String {
    val out = StringBuilder(text.length)
    var capitalizeNext = true
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        index += Character.charCount(codePoint)
        val character = String(Character.toChars(codePoint))
        if (capitalizeNext && Character.isLetter(codePoint)) {
            out.append(character.uppercase())
            capitalizeNext = false
        } else {
            out.append(character)
            if (character in SENTENCE_ENDS) capitalizeNext = true
        }
    }
    return out.toString()
}

private val SENTENCE_ENDS = setOf(".", "!", "?", "\n")
