package com.alph7.autotyper.data

import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The one-time move from the 2.3 SharedPreferences files into DataStore. */
class AppStoreMigrationTest {
    @Test
    fun bluetoothFileMovesTextSettingsSnippetsAndCountdown() {
        val old = mapOf(
            "text" to "hello{Enter}",
            "settings" to """{"speed_ms":40}""",
            "snippets" to """[{"id":"1","title":"a","text":"a"}]""",
            "countdown" to 5,
        )
        val migrated = migrateLegacy("bluetooth", old, emptyPreferences())
        assertEquals("hello{Enter}", migrated[Keys.TEXT])
        assertEquals("""{"speed_ms":40}""", migrated[Keys.BT_SETTINGS])
        assertEquals("""[{"id":"1","title":"a","text":"a"}]""", migrated[Keys.SNIPPETS])
        assertEquals(5_000, migrated[Keys.START_DELAY_MS]) // seconds became milliseconds
        assertEquals(true, migrated[Keys.START_DELAY_ENABLED])
    }

    @Test
    fun aZeroCountdownBecomesTheDelaySwitchedOff() {
        val migrated = migrateLegacy("bluetooth", mapOf("countdown" to 0), emptyPreferences())
        assertEquals(0, migrated[Keys.START_DELAY_MS])
        assertEquals(false, migrated[Keys.START_DELAY_ENABLED])
    }

    @Test
    fun modeBecomesTheTargetAndPairingKeepsTheV1Pc() {
        assertEquals("pc", migrateLegacy("app", mapOf("mode" to "pc"), emptyPreferences())[Keys.TARGET])
        val pairing = migrateLegacy(
            "pairing",
            mapOf("host" to "192.168.1.5", "port" to 8765, "code" to "K7Q2M9XD"),
            emptyPreferences(),
        )
        assertEquals("192.168.1.5", pairing[Keys.PC_HOST])
        assertEquals(8765, pairing[Keys.PC_PORT])
        assertEquals("K7Q2M9XD", pairing[Keys.PC_CODE])
    }

    @Test
    fun newerDataIsNeverOverwritten() {
        val current = mutablePreferencesOf(Keys.TEXT to "newer")
        assertEquals("newer", migrateLegacy("bluetooth", mapOf("text" to "older"), current)[Keys.TEXT])
    }

    @Test
    fun wrongTypesAndUnknownFilesAreIgnored() {
        val migrated = migrateLegacy("bluetooth", mapOf("countdown" to "five", "text" to 3), emptyPreferences())
        assertNull(migrated[Keys.START_DELAY_MS])
        assertNull(migrated[Keys.TEXT])
        assertEquals(emptyPreferences(), migrateLegacy("other", mapOf("text" to "x"), emptyPreferences()))
    }
}
