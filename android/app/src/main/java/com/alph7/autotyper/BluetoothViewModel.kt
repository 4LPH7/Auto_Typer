package com.alph7.autotyper

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alph7.autotyper.data.AppStore
import com.alph7.autotyper.data.Keys
import com.alph7.autotyper.data.appDataStore
import com.alph7.autotyper.engine.TypingEngine
import com.alph7.autotyper.hid.HidState
import com.alph7.autotyper.hid.HostDevice
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject

/** Bluetooth keyboard state: the text, options, start delay, paired devices, the switch and the run. */
class BluetoothViewModel(application: Application) : AndroidViewModel(application) {
    private val controller = (application as AutoTyperApp).controller
    private val store = AppStore(application.appDataStore)

    var text by mutableStateOf("")
        private set
    var settings by mutableStateOf(TypingSettings())
        private set
    var startDelayMs by mutableIntStateOf(TypingEngine.DEFAULT_COUNTDOWN_MS)
        private set
    var startDelayEnabled by mutableStateOf(true)
        private set
    var hosts by mutableStateOf<List<HostDevice>>(emptyList())
        private set
    var keyboard by mutableStateOf(controller.hid.state)
        private set
    var permissionGranted by mutableStateOf(controller.hid.hasPermission())
        private set

    val phase get() = controller.phase
    val done get() = controller.done
    val total get() = controller.total
    val countdown get() = controller.countdown
    val message get() = controller.message
    val armed get() = controller.armed
    val running get() = controller.phase in ACTIVE_PHASES

    init {
        controller.hid.onStateChanged = {
            keyboard = it
            refreshHosts()
        }
        viewModelScope.launch {
            val saved = store.snapshot()
            if (text.isEmpty()) text = saved[Keys.TEXT].orEmpty()
            settings = parseSettings(saved[Keys.BT_SETTINGS])
            startDelayMs = saved[Keys.START_DELAY_MS] ?: TypingEngine.DEFAULT_COUNTDOWN_MS
            startDelayEnabled = saved[Keys.START_DELAY_ENABLED] ?: true
            controller.armed = saved[Keys.BT_ARMED] ?: true
        }
        onPermissionChanged()
    }

    /** Call after the Bluetooth permission prompt, and when the screen comes back. */
    fun onPermissionChanged() {
        permissionGranted = controller.hid.hasPermission()
        if (permissionGranted) controller.hid.start()
        refreshHosts()
    }

    fun refreshHosts() {
        hosts = controller.hid.pairedHosts()
    }

    fun connect(host: HostDevice) = controller.hid.connect(host.address)

    fun disconnect() = controller.hid.disconnect()

    fun updateText(value: String) {
        text = value.take(MAX_TEXT_LENGTH)
        viewModelScope.launch { store.put(Keys.TEXT, text) }
    }

    fun updateSettings(value: TypingSettings) {
        settings = value
        viewModelScope.launch { store.put(Keys.BT_SETTINGS, value.toJson().toString()) }
    }

    fun updateStartDelay(ms: Int, enabled: Boolean) {
        startDelayMs = ms.coerceIn(0, TypingEngine.MAX_COUNTDOWN_MS)
        startDelayEnabled = enabled
        viewModelScope.launch {
            store.put(Keys.START_DELAY_MS, startDelayMs)
            store.put(Keys.START_DELAY_ENABLED, enabled)
        }
    }

    /** The phone's own Enabled / Standby switch for Bluetooth typing. */
    fun setArmed(on: Boolean) {
        controller.armed = on
        if (!on) controller.stop()
        viewModelScope.launch { store.put(Keys.BT_ARMED, on) }
    }

    fun start() {
        if (text.isNotBlank()) {
            controller.start(text, settings, if (startDelayEnabled) startDelayMs else 0)
        }
    }

    fun pause() = controller.pause()

    fun resume() = controller.resume()

    fun stop() = controller.stop()

    /** Kill switch: stop at once, release every key, and go to Standby. */
    fun kill() {
        controller.kill()
        viewModelScope.launch { store.put(Keys.BT_ARMED, false) }
    }

    override fun onCleared() {
        controller.hid.onStateChanged = null
        if (!controller.active) controller.hid.stop() // a running session keeps the keyboard registered
    }

    private fun parseSettings(json: String?): TypingSettings = try {
        TypingSettings.fromJson(JSONObject(json ?: "{}"))
    } catch (error: JSONException) {
        TypingSettings()
    }

    companion object {
        const val MAX_TEXT_LENGTH = 60_000
        private val ACTIVE_PHASES = setOf(RunPhase.COUNTDOWN, RunPhase.TYPING, RunPhase.PAUSED)
    }
}

/** A short sentence for the connection card. */
fun HidState.describe(): String = when {
    !supported -> error ?: "This phone can't act as a Bluetooth keyboard."
    host != null -> "Connected to $host"
    registered -> "Ready. Pair this phone from the other device's Bluetooth settings, then connect below."
    else -> error ?: "Starting Bluetooth…"
}
