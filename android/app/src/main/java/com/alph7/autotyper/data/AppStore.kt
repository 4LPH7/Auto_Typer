package com.alph7.autotyper.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.migrations.SharedPreferencesMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

/**
 * Everything the app keeps on this phone, in one DataStore file. It is left out of Android backups
 * (res/xml/data_extraction_rules.xml): snippets and staged clips may hold private text.
 */
object Keys {
    val TEXT = stringPreferencesKey("text")
    val BT_SETTINGS = stringPreferencesKey("bt_settings") // TypingSettings JSON for Bluetooth typing
    val START_DELAY_MS = intPreferencesKey("start_delay_ms")
    val START_DELAY_ENABLED = booleanPreferencesKey("start_delay_enabled")
    val SNIPPETS = stringPreferencesKey("snippets") // SnippetCodec JSON
    val STAGED = stringPreferencesKey("staged") // SnippetCodec JSON: clips waiting to be used or saved
    val TARGET = stringPreferencesKey("target") // "bluetooth" or "pc"
    val BT_ARMED = booleanPreferencesKey("bt_armed")
    val PAIRED_PCS = stringPreferencesKey("paired_pcs") // PairedPcsCodec JSON; device keys Keystore-wrapped
    val CURRENT_PC = stringPreferencesKey("current_pc") // pc id
    val AUTO_SYNC_CLIPBOARD = booleanPreferencesKey("auto_sync_clipboard") // opt-in, off by default
    // Protocol v1 pairing (plaintext code): read once to ask for re-pairing, then deleted.
    val PC_HOST = stringPreferencesKey("pc_host")
    val PC_PORT = intPreferencesKey("pc_port")
    val PC_CODE = stringPreferencesKey("pc_code")
}

/** The SharedPreferences files used before DataStore, moved over once on first use. */
val LEGACY_FILES = listOf("bluetooth", "app", "pairing")

/**
 * Maps one legacy SharedPreferences file onto the DataStore keys. Values already in [current] win,
 * so running a migration twice never overwrites newer data.
 */
fun migrateLegacy(file: String, old: Map<String, Any?>, current: Preferences): Preferences {
    val next = current.toMutablePreferences()
    fun <T> fill(key: Preferences.Key<T>, value: T?) {
        if (value != null && next[key] == null) next[key] = value
    }
    when (file) {
        "bluetooth" -> {
            fill(Keys.TEXT, old["text"] as? String)
            fill(Keys.BT_SETTINGS, old["settings"] as? String)
            fill(Keys.SNIPPETS, old["snippets"] as? String)
            (old["countdown"] as? Int)?.let { seconds ->
                fill(Keys.START_DELAY_MS, seconds.coerceIn(0, 30) * 1_000)
                fill(Keys.START_DELAY_ENABLED, seconds > 0)
            }
        }
        "app" -> fill(Keys.TARGET, old["mode"] as? String)
        "pairing" -> {
            fill(Keys.PC_HOST, old["host"] as? String)
            fill(Keys.PC_PORT, old["port"] as? Int)
            fill(Keys.PC_CODE, old["code"] as? String)
        }
    }
    return next.toPreferences()
}

val Context.appDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "auto_typer",
    produceMigrations = { context ->
        LEGACY_FILES.map { file ->
            SharedPreferencesMigration<Preferences>(context, file) { view, current ->
                migrateLegacy(file, view.getAll(), current)
            }
        }
    },
)

/** Small helpers over the store: read a snapshot, write one value. */
class AppStore(private val store: DataStore<Preferences>) {
    suspend fun snapshot(): Preferences = store.data.first()

    suspend fun <T> put(key: Preferences.Key<T>, value: T) {
        store.edit { it[key] = value }
    }

    suspend fun remove(vararg keys: Preferences.Key<*>) {
        store.edit { prefs -> keys.forEach { prefs.remove(it) } }
    }
}
