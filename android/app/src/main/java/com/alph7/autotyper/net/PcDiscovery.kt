package com.alph7.autotyper.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.InetAddress

/** A PC answering on the LAN. Only a hint: the phone still checks `pc_id` in the handshake. */
data class FoundPc(val pcId: String, val name: String, val host: String, val port: Int)

/**
 * A PC from an mDNS answer: TXT `v=2` and `id`, an IPv4 address (the PC listens on IPv4 only).
 * Matched by the TXT id, never by the service name, which the user can change.
 */
fun foundPc(serviceName: String, attributes: Map<String, ByteArray?>, addresses: List<InetAddress>, port: Int): FoundPc? {
    fun text(key: String) = attributes[key]?.toString(Charsets.UTF_8)
    if (text("v") != SecureChannel.VERSION.toString()) return null
    val id = text("id")?.takeIf { it.isNotBlank() } ?: return null
    val ipv4 = addresses.firstOrNull { it is Inet4Address }?.hostAddress ?: return null
    if (port !in 1..65535) return null
    return FoundPc(id, serviceName, ipv4, port)
}

/**
 * Looks for Auto Typer PCs (`_autotyper._tcp`) while something holds it. Resolves one service at
 * a time: older Android versions fail a second resolve that overlaps the first.
 */
class PcDiscovery(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val _found = MutableStateFlow<Map<String, FoundPc>>(emptyMap()) // by pc id
    val found: StateFlow<Map<String, FoundPc>> = _found.asStateFlow()

    private val lock = Any()
    private var holders = 0
    private var listener: NsdManager.DiscoveryListener? = null
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    fun acquire() {
        synchronized(lock) {
            holders += 1
            if (holders == 1) begin()
        }
    }

    fun release() {
        synchronized(lock) {
            holders -= 1
            if (holders == 0) end()
        }
    }

    private fun begin() {
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = enqueue(info)
            override fun onServiceLost(info: NsdServiceInfo) {
                _found.value = _found.value.filterValues { it.name != info.serviceName }
            }
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        listener = discovery
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery) }
    }

    private fun end() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        queue.clear()
        _found.value = emptyMap()
    }

    private fun enqueue(info: NsdServiceInfo) {
        synchronized(lock) {
            queue.addLast(info)
            resolveNext()
        }
    }

    // Holding lock.
    @Suppress("DEPRECATION") // resolveService still works on 34+, and one code path is simpler
    private fun resolveNext() {
        if (resolving || listener == null) return
        val info = queue.removeFirstOrNull() ?: return
        resolving = true
        val done = object : NsdManager.ResolveListener {
            override fun onServiceResolved(resolved: NsdServiceInfo) {
                record(resolved)
                finished()
            }

            override fun onResolveFailed(failed: NsdServiceInfo, errorCode: Int) = finished()
        }
        runCatching { nsd.resolveService(info, done) }.onFailure { resolving = false }
    }

    private fun finished() {
        synchronized(lock) {
            resolving = false
            resolveNext()
        }
    }

    private fun record(info: NsdServiceInfo) {
        val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        val pc = foundPc(info.serviceName, info.attributes, addresses, info.port) ?: return
        _found.value = _found.value + (pc.pcId to pc)
    }

    private companion object {
        const val SERVICE_TYPE = "_autotyper._tcp"
    }
}
