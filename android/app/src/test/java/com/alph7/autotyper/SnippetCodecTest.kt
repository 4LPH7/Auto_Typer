package com.alph7.autotyper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SnippetCodecTest {
    @Test
    fun roundTripsSnippets() {
        val snippets = listOf(Snippet("1", "Greeting", "Hello{Enter}"), Snippet("2", "Sig", "Thanks,\nArul"))
        assertEquals(snippets, SnippetCodec.fromJson(SnippetCodec.toJson(snippets)))
    }

    @Test
    fun titleIsTheFirstNonBlankLine() {
        assertEquals("Hello", SnippetCodec.titleFor("\n  Hello  \nworld"))
        assertEquals("", SnippetCodec.titleFor("   "))
    }

    @Test
    fun longTitlesAreShortened() {
        val title = SnippetCodec.titleFor("x".repeat(100))
        assertEquals(41, title.length)
        assertTrue(title.endsWith("…"))
    }

    @Test
    fun badDataGivesNoSnippets() {
        assertEquals(emptyList<Snippet>(), SnippetCodec.fromJson(null))
        assertEquals(emptyList<Snippet>(), SnippetCodec.fromJson(""))
        assertEquals(emptyList<Snippet>(), SnippetCodec.fromJson("not json"))
    }

    @Test
    fun skipsBlankEntriesAndFillsMissingFields() {
        val read = SnippetCodec.fromJson("""[{"text":"  "},{"text":"Hi there"}]""")
        assertEquals(1, read.size)
        assertEquals("Hi there", read[0].title)
        assertTrue(read[0].id.isNotEmpty())
    }
}
