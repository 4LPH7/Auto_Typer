package com.alph7.autotyper

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alph7.autotyper.data.AppStore
import com.alph7.autotyper.data.Keys
import com.alph7.autotyper.data.appDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/** Holds the pairing, polls the PC while the remote is visible, and sends commands. */
class RemoteViewModel(application: Application) : AndroidViewModel(application) {
    private val store = AppStore(application.appDataStore)
    private var client: PcClient? = null
    private var settingsLoaded = false // take the PC's settings once per pairing
    private var pendingStartId: String? = null // reused if a start has to be retried
    private val wakeUp = Channel<Unit>(Channel.CONFLATED) // a Wi-Fi change or a command polls at once
    private val connectivity = application.getSystemService(ConnectivityManager::class.java)
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            wakeUp.trySend(Unit)
        }
    }

    var pairing by mutableStateOf<Pairing?>(null)
        private set
    var status by mutableStateOf<PcStatus?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var text by mutableStateOf("")
        private set
    var settings by mutableStateOf(TypingSettings())
        private set
    var changingPc by mutableStateOf(false) // true while the pairing form is open again
        private set

    init {
        viewModelScope.launch {
            val saved = store.snapshot()
            val host = saved[Keys.PC_HOST]
            val code = saved[Keys.PC_CODE]
            if (host != null && code != null && pairing == null) {
                usePairing(Pairing(host, saved[Keys.PC_PORT] ?: Pairing.DEFAULT_PORT, code))
            }
        }
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            wifiCallback,
        )
    }

    fun pair(newPairing: Pairing) {
        viewModelScope.launch {
            store.put(Keys.PC_HOST, newPairing.host)
            store.put(Keys.PC_PORT, newPairing.port)
            store.put(Keys.PC_CODE, newPairing.code)
        }
        changingPc = false
        usePairing(newPairing)
    }

    /** Forget this PC. */
    fun unpair() {
        viewModelScope.launch { store.remove(Keys.PC_HOST, Keys.PC_PORT, Keys.PC_CODE) }
        pairing = null
        client = null
        status = null
        problem = null
    }

    fun startChangingPc() {
        changingPc = true
    }

    fun cancelChangingPc() {
        changingPc = false
    }

    fun updateText(value: String) {
        text = value.take(MAX_TEXT_LENGTH)
        pendingStartId = null
    }

    fun updateSettings(value: TypingSettings) {
        settings = value
        pendingStartId = null
    }

    fun clearProblem() {
        problem = null
    }

    /** Polls until cancelled: fast while typing, slower when idle or unreachable. */
    suspend fun poll() {
        while (true) {
            val current = client ?: return
            val wait = try {
                val latest = withContext(Dispatchers.IO) { current.status() }
                status = latest
                if (!settingsLoaded) {
                    settings = latest.settings
                    settingsLoaded = true
                }
                if (latest.running) 250L else 1_000L
            } catch (e: PcException) {
                problem = e.message
                2_000L
            } catch (e: IOException) {
                status = null
                problem = UNREACHABLE
                2_000L
            }
            withTimeoutOrNull(wait) { wakeUp.receive() }
        }
    }

    fun start() {
        val id = pendingStartId ?: UUID.randomUUID().toString().also { pendingStartId = it }
        send(onAnswered = { pendingStartId = null }) { it.start(id, text, settings) }
    }

    fun pause() = send { it.pause() }

    fun resume() = send { it.resume() }

    fun stop() = send { it.stop() }

    /** Kill switch on the PC: stop at once and go to Standby there. */
    fun kill() = send { it.kill() }

    /** The PC's master switch (Enabled / Standby). */
    fun arm(on: Boolean) = send { it.arm(on) }

    override fun onCleared() {
        connectivity.unregisterNetworkCallback(wifiCallback)
    }

    private fun usePairing(newPairing: Pairing) {
        pairing = newPairing
        client = PcClient(newPairing)
        status = null
        problem = null
        settingsLoaded = false
    }

    private fun send(onAnswered: () -> Unit = {}, action: (PcClient) -> Unit) {
        val current = client ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { action(current) }
                onAnswered()
                status = withContext(Dispatchers.IO) { current.status() }
            } catch (e: PcException) {
                onAnswered()
                problem = e.message
            } catch (e: IOException) {
                // It may not have arrived; a retried start reuses its id, so it types once.
                problem = UNREACHABLE
            }
            wakeUp.trySend(Unit)
        }
    }

    companion object {
        const val MAX_TEXT_LENGTH = 60_000 // keeps requests under the PC's 256 KB limit
        private const val UNREACHABLE =
            "Can't reach your PC. Check that its phone remote is on and you're on the same Wi-Fi."
    }
}
