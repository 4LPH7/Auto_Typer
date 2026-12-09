package com.alph7.autotyper.engine

import com.alph7.autotyper.engine.Token.Combo
import com.alph7.autotyper.engine.Token.Key
import com.alph7.autotyper.engine.Token.Pause
import com.alph7.autotyper.engine.Token.Typed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun typed(text: String): List<Token> = text.codePoints().toArray().map { Typed(String(Character.toChars(it))) }

class TokensTest {
    @Test
    fun splitsPlainTextIntoCharacters() {
        assertEquals(typed("ab c"), tokenize("ab c"))
        assertEquals(emptyList<Token>(), tokenize(""))
    }

    @Test
    fun readsSpecialKeysCaseInsensitively() {
        assertEquals(listOf(Key("enter"), Key("tab")), tokenize("{Enter}{TAB}"))
        assertEquals(listOf(Key("enter")), tokenize("{return}"))
        assertEquals(listOf(Key("f5"), Key("f12")), tokenize("{F5}{f12}"))
        assertEquals(listOf(Key("delete"), Key("esc"), Key("win")), tokenize("{Del}{Escape}{Windows}"))
        assertEquals(listOf(Key("pageup"), Key("pagedown")), tokenize("{PageUp}{PageDown}"))
    }

    @Test
    fun unknownOrUnmatchedMarkersAreTypedLiterally() {
        assertEquals(typed("{Bogus}"), tokenize("{Bogus}"))
        assertEquals(typed("{}"), tokenize("{}"))
        assertEquals(typed("a{b"), tokenize("a{b"))
        assertEquals(typed("{F13}"), tokenize("{F13}"))
    }

    @Test
    fun keepsTextAroundKeysInOrder() {
        assertEquals(typed("a") + Key("enter") + typed("b"), tokenize("a{Enter}b"))
    }

    @Test
    fun treatsAnEmojiAsOneToken() {
        assertEquals(listOf(Typed("é"), Typed("🙂")), tokenize("é🙂"))
    }

    @Test
    fun readsKeyCombos() {
        assertEquals(listOf(Combo(listOf("ctrl"), "a")), tokenize("{Ctrl+A}"))
        assertEquals(listOf(Combo(listOf("ctrl", "shift"), "s")), tokenize("{Ctrl+Shift+S}"))
        assertEquals(listOf(Combo(listOf("alt"), "f4")), tokenize("{Alt+F4}"))
        assertEquals(listOf(Combo(listOf("win"), "r")), tokenize("{Win+R}"))
        assertEquals(listOf(Combo(listOf("ctrl"), "enter")), tokenize("{Ctrl+Enter}"))
    }

    @Test
    fun keepsModifierOrderAndNamesTheCombo() {
        val combo = tokenize("{Shift+Ctrl+S}").single() as Combo
        assertEquals(listOf("shift", "ctrl"), combo.modifiers)
        assertEquals("shift+ctrl+s", combo.name)
        assertEquals("ctrl+shift+s", (tokenize("{Ctrl+Shift+S}").single() as Combo).name)
    }

    @Test
    fun acceptsModifierAliasesAndSpacing() {
        assertEquals(listOf(Combo(listOf("ctrl"), "c")), tokenize("{ Control + c }"))
        assertEquals(listOf(Combo(listOf("win"), "d")), tokenize("{Windows+d}"))
        assertEquals(listOf(Combo(listOf("win"), "e")), tokenize("{Cmd+E}"))
    }

    @Test
    fun malformedCombosAreTypedLiterally() {
        assertEquals(typed("{Ctrl+}"), tokenize("{Ctrl+}"))
        assertEquals(typed("{+a}"), tokenize("{+a}"))
        assertEquals(typed("{Foo+a}"), tokenize("{Foo+a}"))
        assertEquals(typed("{Ctrl+abc}"), tokenize("{Ctrl+abc}"))
    }

    @Test
    fun aComboIsOneKeystroke() {
        assertEquals(1, keystrokes(tokenize("{Ctrl+A}")))
        assertEquals(4, keystrokes(tokenize("ab{Enter}{Ctrl+C}")))
    }

    @Test
    fun readsPausesInMilliseconds() {
        assertEquals(listOf(Pause(0.5)), tokenize("{Sleep 500}"))
        for (name in listOf("Delay", "Wait", "pause", "SLEEP")) {
            assertEquals(listOf(Pause(0.1)), tokenize("{$name 100}"))
        }
        assertEquals(listOf(Pause(60.0)), tokenize("{Sleep 9999999999999999999}"))
        assertEquals(listOf(Pause(60.0)), tokenize("{Sleep 70000}"))
    }

    @Test
    fun badPausesAreTypedLiterally() {
        assertEquals(typed("{Sleep}"), tokenize("{Sleep}"))
        assertEquals(typed("{Sleep abc}"), tokenize("{Sleep abc}"))
    }

    @Test
    fun pausesTakeNoKeystrokes() {
        val tokens = tokenize("a{Sleep 500}b")
        assertEquals(2, keystrokes(tokens))
        assertEquals(0.5, pauseSeconds(tokens), 0.0001)
    }

    @Test
    fun normalizesKeyNames() {
        assertEquals("enter", normalizeKeyName(" RETURN "))
        assertEquals("esc", normalizeKeyName("escape"))
        assertNull(normalizeKeyName("nope"))
    }

    @Test
    fun spacesAndEnterSeparateWords() {
        assertTrue(isWordGap(Typed(" ")))
        assertTrue(isWordGap(Typed("\n")))
        assertTrue(isWordGap(Key("enter")))
        assertTrue(isWordGap(Key("tab")))
        assertTrue(!isWordGap(Typed("a")))
        assertTrue(!isWordGap(Key("f5")))
        assertTrue(!isWordGap(Pause(1.0)))
    }

    @Test
    fun appliesCapsModes() {
        assertEquals("Hello", applyCapsMode("Hello", "as_is"))
        assertEquals("HELLO", applyCapsMode("Hello", "uppercase"))
        assertEquals("hello", applyCapsMode("Hello", "lowercase"))
    }

    @Test
    fun markersSurviveCaseChanges() {
        assertEquals(listOf(Key("enter")), tokenize(applyCapsMode("{enter}", "uppercase")))
        assertEquals(listOf(Key("enter")), tokenize(applyCapsMode("{ENTER}", "lowercase")))
    }

    @Test
    fun sentenceCaseCapitalizesAfterBoundaries() {
        assertEquals("Hello. World! Ok? Yes\nNo", applyCapsMode("hello. world! ok? yes\nno", "sentence_case"))
        assertEquals("HELLO wORLD", applyCapsMode("hELLO wORLD", "sentence_case"))
    }
}
