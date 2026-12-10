package com.alph7.autotyper.net

import com.alph7.autotyper.PairRequest
import com.alph7.autotyper.PcException
import com.alph7.autotyper.PcStatus
import com.alph7.autotyper.data.PairedPc
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class LinkState { IDLE, CONNECTING, CONNECTED, OFFLINE, REPAIR_NEEDED, LOCKED_OUT }

/** A message from the socket, in arrival order. */
private sealed interface Incoming {
    class Text(val text: String) : Incoming
    class Binary(val bytes: ByteArray) : Incoming
    class Closed(val code: Int) : Incoming
}

private class ChannelListener(private val incoming: Channel<Incoming>) : WebSocketListener() {
    override fun onMessage(webSocket: WebSocket, text: String) {
        incoming.trySend(Incoming.Text(text))
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        incoming.trySend(Incoming.Binary(bytes.toByteArray()))
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        incoming.trySend(Incoming.Closed(code))
        incoming.close()
        webSocket.close(1000, null)
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        incoming.trySend(Incoming.Closed(-1))
        incoming.close()
    }
}

private fun Incoming?.json(): JSONObject? =
    (this as? Incoming.Text)?.let { runCatching { JSONObject(it.text) }.getOrNull() }

private fun Session.openJson(message: Incoming?): JSONObject? {
    val frame = (message as? Incoming.Binary)?.bytes ?: return null
    val plain = open(frame) ?: return null
    return runCatching { JSONObject(String(plain, Charsets.UTF_8)) }.getOrNull()
}

private fun Session.sealJson(json: JSONObject): ByteString = seal(json.toString().toByteArray(Charsets.UTF_8)).toByteString()

/**
 * The one encrypted connection to the PC in use (docs/remote-protocol.md), shared by the whole
 * app: the PC keeps one session per phone, so two links would keep replacing each other.
 * Connects while something holds it ([acquire]) and reconnects with backoff.
 */
class PcLink(
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val client: OkHttpClient = defaultClient(),
) {
    private val _state = MutableStateFlow(LinkState.IDLE)
    val state: StateFlow<LinkState> = _state.asStateFlow()
    private val _status = MutableStateFlow<PcStatus?>(null)
    val status: StateFlow<PcStatus?> = _status.asStateFlow()

    private val lock = Any()
    private var target: PairedPc? = null
    private var holders = 0
    private var job: Job? = null
    private var live: Pair<WebSocket, Session>? = null // guarded by lock: one sender at a time
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Talk to [pc] from now on (null: none). */
    fun use(pc: PairedPc?) {
        synchronized(lock) {
            val current = target
            val same = pc?.pcId == current?.pcId && pc?.address == current?.address &&
                pc?.key.contentEquals(current?.key)
            if (!same) {
                target = pc
                restartLocked()
            }
        }
    }

    fun acquire() {
        synchronized(lock) {
            holders += 1
            if (holders == 1) restartLocked()
        }
    }

    fun release() {
        synchronized(lock) {
            holders -= 1
            if (holders == 0) restartLocked()
        }
    }

    /** The network came back: retry now instead of waiting out the backoff. */
    fun nudge() {
        wake.trySend(Unit)
    }

    private fun restartLocked() {
        job?.cancel()
        job = null
        _status.value = null
        val pc = target
        _state.value = when {
            pc == null || holders == 0 -> LinkState.IDLE
            !pc.usable -> LinkState.REPAIR_NEEDED
            else -> {
                job = scope.launch { run(pc) }
                LinkState.CONNECTING
            }
        }
    }

    private suspend fun run(pc: PairedPc) {
        var backoff = MIN_BACKOFF_MS
        while (scope.isActive) {
            _state.value = LinkState.CONNECTING
            when (val end = session(pc)) {
                End.RePair -> {
                    _state.value = LinkState.REPAIR_NEEDED // keep the key until the user unpairs
                    return
                }
                End.LockedOut -> {
                    _state.value = LinkState.LOCKED_OUT
                    delay(LOCKOUT_MS)
                }
                is End.Dropped -> {
                    _status.value = null
                    _state.value = LinkState.OFFLINE
                    if (end.hadSession) backoff = MIN_BACKOFF_MS
                    withTimeoutOrNull(backoff) { wake.receive() }
                    backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            }
        }
    }

    private sealed interface End {
        data object RePair : End
        data object LockedOut : End
        class Dropped(val hadSession: Boolean) : End
    }

    private suspend fun session(pc: PairedPc): End {
        val incoming = Channel<Incoming>(Channel.UNLIMITED)
        val ws = client.newWebSocket(Request.Builder().url("ws://${pc.address}/v2").build(), ChannelListener(incoming))
        try {
            val handshake = ClientHandshake.device(requireNotNull(pc.key))
            ws.send(handshake.hello.toString())
            val challenge = withTimeoutOrNull(HANDSHAKE_MS) { incoming.receiveCatching().getOrNull() }.json() ?: return End.Dropped(false)
            if (challenge.optString("type") == "reject") {
                return when (challenge.optString("code")) {
                    "unknown_device" -> End.RePair
                    "locked_out" -> End.LockedOut
                    else -> End.Dropped(false)
                }
            }
            // Another PC at this address (the IP moved): not ours, try again later.
            val session = handshake.finish(challenge, pc.pcId) ?: return End.Dropped(false)
            ws.send(session.sealJson(JSONObject().put("type", "auth").put("device_name", deviceName)))
            val reply = withTimeoutOrNull(HANDSHAKE_MS) { incoming.receiveCatching().getOrNull() }
            if (reply is Incoming.Closed && reply.code == CLOSE_AUTH_FAILED) return End.RePair
            val welcome = session.openJson(reply)?.takeIf { it.optString("type") == "welcome" }
                ?: return End.Dropped(false)
            synchronized(lock) { live = ws to session }
            welcome.optJSONObject("status")?.let { status ->
                _status.value = PcStatus.fromJson(status).copy(
                    armed = welcome.optBoolean("armed", true),
                    killLock = welcome.optBoolean("kill_lock", false),
                )
            }
            _state.value = LinkState.CONNECTED
            serve(ws, session, incoming)
            return End.Dropped(true)
        } finally {
            synchronized(lock) { if (live?.first === ws) live = null }
            ws.cancel()
            val lost = IOException(NOT_CONNECTED)
            pending.values.forEach { it.completeExceptionally(lost) }
        }
    }

    /** Read frames until the socket ends; ping so the PC (45 s idle limit) and we see it's alive. */
    private suspend fun serve(ws: WebSocket, session: Session, incoming: Channel<Incoming>) = coroutineScope {
        var lastHeard = System.currentTimeMillis()
        val pinger = launch {
            while (true) {
                delay(PING_MS)
                if (System.currentTimeMillis() - lastHeard > SILENCE_MS || !sendSealed(JSONObject().put("type", "ping"))) {
                    ws.cancel()
                    return@launch
                }
            }
        }
        for (message in incoming) {
            if (message !is Incoming.Binary) break
            val json = session.openJson(message)
            if (json == null) { // tampered, replayed or out of order: the session can't continue
                ws.close(4400, "bad frame")
                break
            }
            lastHeard = System.currentTimeMillis()
            when (json.optString("type")) {
                "status" -> json.optJSONObject("status")?.let { _status.value = PcStatus.fromJson(it) }
                "ack" -> pending[json.optString("ref")]?.complete(json)
            }
        }
        pinger.cancel()
    }

    private fun sendSealed(message: JSONObject): Boolean = synchronized(lock) {
        val (ws, session) = live ?: return false
        ws.send(session.sealJson(message)) // counter, seal and send in one step
    }

    /** Send a command and wait for its ack. Throws [PcException] if the PC refuses, IOException if unreachable. */
    suspend fun request(message: JSONObject): JSONObject {
        val id = message.optString("request_id").ifEmpty {
            UUID.randomUUID().toString().also { message.put("request_id", it) }
        }
        val reply = CompletableDeferred<JSONObject>()
        pending[id] = reply
        try {
            if (!sendSealed(message)) throw IOException(NOT_CONNECTED)
            val ack = withTimeoutOrNull(ACK_MS) { reply.await() } ?: throw IOException("Your PC didn't answer.")
            if (!ack.optBoolean("ok")) {
                val code = ack.optString("error")
                throw PcException(code, refusal(code, ack.optString("message")))
            }
            return ack
        } finally {
            pending.remove(id)
        }
    }

    companion object {
        const val NOT_CONNECTED = "Not connected to your PC."
        private const val HANDSHAKE_MS = 5_000L
        private const val ACK_MS = 8_000L
        private const val PING_MS = 15_000L
        private const val SILENCE_MS = 40_000L
        private const val MIN_BACKOFF_MS = 500L
        private const val MAX_BACKOFF_MS = 8_000L
        private const val LOCKOUT_MS = 60_000L
        private const val APPROVAL_MS = 130_000L // the PC asks its user for up to 120 s
        private const val CLOSE_AUTH_FAILED = 4401

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // liveness comes from our pings
            .build()

        fun refusal(code: String, message: String): String = when (code) {
            "standby" -> "Auto Typer on your PC is on Standby. Switch it on first."
            "rearm_at_pc" -> "The kill switch was used. Switch Auto Typer back on at the PC."
            "running" -> "Your PC is already typing."
            "too_long" -> "That text is too long for your PC."
            "busy", "timeout" -> "Your PC is busy. Try again."
            "invalid" -> "Your PC couldn't use that."
            else -> message.ifEmpty { "Your PC refused that." }
        }

        /**
         * Pair with a PC using the one-time code on its screen. The PC asks its user first, so
         * this waits up to [APPROVAL_MS]. A retry with the same code after a lost reply gets the
         * same key. The caller saves the result before connecting with it.
         */
        suspend fun enroll(request: PairRequest, deviceName: String, client: OkHttpClient = defaultClient()): EnrollResult {
            // The PC doesn't read while its user decides, so no pings on this socket.
            val slow = client.newBuilder().pingInterval(0, TimeUnit.MILLISECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
            val incoming = Channel<Incoming>(Channel.UNLIMITED)
            val url = "ws://${request.host}:${request.port}/v2"
            val ws = slow.newWebSocket(Request.Builder().url(url).build(), ChannelListener(incoming))
            try {
                val handshake = ClientHandshake.enroll(request.code)
                ws.send(handshake.hello.toString())
                val challenge = withTimeoutOrNull(HANDSHAKE_MS) { incoming.receiveCatching().getOrNull() }.json()
                    ?: return EnrollResult.Failed("Can't reach ${request.host}. Check the address, Wi-Fi and that the PC's phone remote is on.")
                if (challenge.optString("type") == "reject") {
                    return EnrollResult.Failed(
                        when (challenge.optString("code")) {
                            "enroll_expired" -> "That code expired or was used. Make a new one on your PC."
                            "locked_out" -> "Too many wrong tries. Wait a minute, then try again."
                            else -> "Your PC refused to pair."
                        },
                    )
                }
                val session = handshake.finish(challenge, request.pcId)
                    ?: return EnrollResult.Failed("That address isn't the PC from the QR code.")
                ws.send(session.sealJson(JSONObject().put("type", "auth").put("device_name", deviceName)))
                val reply = withTimeoutOrNull(APPROVAL_MS) { incoming.receiveCatching().getOrNull() }
                if (reply is Incoming.Closed && reply.code == CLOSE_AUTH_FAILED) {
                    return EnrollResult.Failed("The code is wrong. Check it and try again.")
                }
                val answer = session.openJson(reply)
                    ?: return EnrollResult.Failed("No answer from your PC. Allow this phone there, then try again.")
                return when (answer.optString("type")) {
                    "enrolled" -> {
                        val key = SecureChannel.unb64(answer.optString("device_key"))?.takeIf { it.size == 32 }
                        val pcId = challenge.optString("pc_id")
                        if (key == null || answer.optString("pc_id") != pcId) {
                            EnrollResult.Failed("Your PC sent a pairing this phone can't use.")
                        } else {
                            EnrollResult.Paired(
                                PairedPc(pcId, request.host, request.host, request.port, answer.optString("device_id"), key),
                            )
                        }
                    }
                    else -> EnrollResult.Failed(
                        when (answer.optString("reason")) {
                            "busy" -> "Your PC is approving another phone. Try again in a moment."
                            "save_failed" -> "Your PC couldn't save the pairing. Try again."
                            else -> "Pairing was declined on your PC."
                        },
                    )
                }
            } finally {
                ws.cancel()
            }
        }
    }
}

sealed interface EnrollResult {
    class Paired(val pc: PairedPc) : EnrollResult
    class Failed(val message: String) : EnrollResult
}
