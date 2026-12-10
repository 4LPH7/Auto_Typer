package com.alph7.autotyper

import android.app.Application
import android.os.Build
import com.alph7.autotyper.data.KeystoreKeyWrapper
import com.alph7.autotyper.data.PairedPc
import com.alph7.autotyper.data.PairedPcs
import com.alph7.autotyper.data.appDataStore
import com.alph7.autotyper.net.LinkState
import com.alph7.autotyper.net.PcDiscovery
import com.alph7.autotyper.net.PcLink
import com.alph7.autotyper.net.fitsThePc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException

/**
 * Holds what the screen, the foreground service and the clipboard tile share: the one
 * [TypeController], and the one [PcLink] (the PC keeps a single session per phone, so a second
 * link would knock the first off).
 */
class AutoTyperApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val controller: TypeController by lazy { TypeController(this) }
    val deviceName: String get() = Build.MODEL ?: "Android phone"
    val pcLink: PcLink by lazy { PcLink(scope, deviceName) }
    val pairedPcs: PairedPcs by lazy { PairedPcs(appDataStore, KeystoreKeyWrapper()) }
    val discovery: PcDiscovery by lazy { PcDiscovery(this) }

    /** The PC in use: the one chosen last, else the first paired. */
    suspend fun currentPc(): PairedPc? {
        val all = pairedPcs.load()
        val id = pairedPcs.currentId()
        return all.firstOrNull { it.pcId == id } ?: all.firstOrNull()
    }

    /**
     * Send text from the phone's clipboard to the PC in use, connecting for the moment if nothing
     * else holds the link. [SendResult.message] is what to tell the user.
     */
    suspend fun sendClip(text: String, mode: String): SendResult {
        fun failed(message: String) = SendResult(false, message)
        if (!fitsThePc(text)) return failed("That text is too long for your PC (256 KB at most).")
        val pc = currentPc() ?: return failed("Pair your PC first in Auto Typer.")
        if (!pc.usable) return failed("Pair ${pc.host} again in Auto Typer.")
        if (pcLink.state.value != LinkState.CONNECTED) pcLink.use(pc)
        pcLink.acquire()
        return try {
            val up = withTimeoutOrNull(CONNECT_MS) { pcLink.state.first { it == LinkState.CONNECTED } }
            if (up == null) return failed("Can't reach your PC. Is its phone remote on?")
            pcLink.request(JSONObject().put("type", "clipboard").put("text", text).put("mode", mode))
            SendResult(
                true,
                when (mode) {
                    "type" -> "Typing on your PC."
                    "load" -> "Loaded into Auto Typer on your PC."
                    else -> "Copied to your PC's clipboard."
                },
            )
        } catch (e: PcException) {
            failed(e.message ?: "Your PC refused that.")
        } catch (e: IOException) {
            failed(e.message ?: PcLink.NOT_CONNECTED)
        } finally {
            pcLink.release()
        }
    }

    private companion object {
        const val CONNECT_MS = 4_000L
    }
}

class SendResult(val ok: Boolean, val message: String)
