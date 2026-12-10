package com.alph7.autotyper

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.alph7.autotyper.data.AppStore
import com.alph7.autotyper.data.Keys
import com.alph7.autotyper.data.PairedPc
import com.alph7.autotyper.data.appDataStore
import com.alph7.autotyper.net.EnrollResult
import com.alph7.autotyper.net.LinkState
import com.alph7.autotyper.net.PcLink
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/** The paired PCs, the live link to the one in use, and the commands sent to it. */
class RemoteViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as AutoTyperApp
    private val link = app.pcLink
    private val pcs = app.pairedPcs
    private val store = AppStore(application.appDataStore)
    private var settingsLoadedFor: String? = null // take each PC's settings once
    private var pendingStartId: String? = null // reused if a start has to be retried
    private val connectivity = application.getSystemService(ConnectivityManager::class.java)
    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            link.nudge()
        }
    }

    var paired by mutableStateOf<List<PairedPc>>(emptyList())
        private set
    var current by mutableStateOf<PairedPc?>(null)
        private set
    var status by mutableStateOf<PcStatus?>(null)
        private set
    var connection by mutableStateOf(LinkState.IDLE)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var text by mutableStateOf("")
        private set
    var settings by mutableStateOf(TypingSettings())
        private set
    var pairingFormOpen by mutableStateOf(false)
        private set
    var waitingForApproval by mutableStateOf(false)
        private set

    init {
        viewModelScope.launch {
            reload()
            askToRepairLegacyPairing()
        }
        viewModelScope.launch {
            link.status.collect { latest ->
                status = latest
                val pcId = current?.pcId
                if (latest != null && pcId != null && settingsLoadedFor != pcId) {
                    settings = latest.settings
                    settingsLoadedFor = pcId
                }
            }
        }
        viewModelScope.launch { link.state.collect { connection = it } }
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
            wifiCallback,
        )
    }

    /** Stay connected while the caller runs (the remote is on screen); cancel to let go. */
    suspend fun keepConnected() {
        link.acquire()
        try {
            awaitCancellation()
        } finally {
            link.release()
        }
    }

    /** Pair with a PC: it asks its user, then this phone saves the key before using it. */
    fun pair(request: PairRequest) {
        if (waitingForApproval) return
        waitingForApproval = true
        problem = null
        viewModelScope.launch {
            when (val result = PcLink.enroll(request, Build.MODEL ?: "Android phone")) {
                is EnrollResult.Paired -> try {
                    pcs.save(result.pc)
                    pairingFormOpen = false
                    reload()
                } catch (e: Exception) { // the Keystore or storage failed: the same code may be retried
                    problem = "Couldn't save the pairing on this phone. Try again."
                }
                is EnrollResult.Failed -> problem = result.message
            }
            waitingForApproval = false
        }
    }

    fun usePc(pcId: String) {
        viewModelScope.launch {
            pcs.use(pcId)
            reload()
        }
    }

    /** Forget a PC on this phone. To stop it accepting this phone too, unpair it on the PC. */
    fun unpair(pcId: String) {
        viewModelScope.launch {
            pcs.remove(pcId)
            reload()
        }
    }

    fun openPairingForm() {
        pairingFormOpen = true
    }

    fun closePairingForm() {
        pairingFormOpen = false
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

    fun start() {
        val id = pendingStartId ?: UUID.randomUUID().toString().also { pendingStartId = it }
        val message = JSONObject()
            .put("type", "start")
            .put("request_id", id)
            .put("text", text)
            .put("settings", settings.toJson())
        send(message, onAnswered = { pendingStartId = null })
    }

    fun pause() = send(command("pause"))

    fun resume() = send(command("resume"))

    fun stop() = send(command("stop"))

    /** Kill switch on the PC: stop at once and go to Standby there. */
    fun kill() = send(command("kill"))

    /** The PC's master switch (Enabled / Standby). */
    fun arm(on: Boolean) = send(command("arm").put("armed", on))

    override fun onCleared() {
        connectivity.unregisterNetworkCallback(wifiCallback)
    }

    private suspend fun reload() {
        val all = pcs.load()
        val currentId = pcs.currentId()
        paired = all
        val chosen = all.firstOrNull { it.pcId == currentId } ?: all.firstOrNull()
        if (chosen?.pcId != current?.pcId) settingsLoadedFor = null
        current = chosen
        link.use(chosen)
    }

    /** Protocol v1 kept a plaintext code; it no longer works. Drop it and say so once. */
    private suspend fun askToRepairLegacyPairing() {
        val legacy = store.snapshot()[Keys.PC_HOST] ?: return
        store.remove(Keys.PC_HOST, Keys.PC_PORT, Keys.PC_CODE)
        if (paired.isEmpty()) {
            problem = "Auto Typer now encrypts the connection to your PC. Pair $legacy again in Connection & Settings."
        }
    }

    private fun command(type: String) = JSONObject().put("type", type)

    private fun send(message: JSONObject, onAnswered: () -> Unit = {}) {
        viewModelScope.launch {
            try {
                link.request(message)
                onAnswered()
            } catch (e: PcException) {
                onAnswered()
                problem = e.message
            } catch (e: IOException) {
                // It may not have arrived; a retried start reuses its id, so it types once.
                problem = e.message ?: PcLink.NOT_CONNECTED
            }
        }
    }

    companion object {
        const val MAX_TEXT_LENGTH = 60_000 // keeps messages under the PC's 256 KB limit
    }
}
