package com.alph7.autotyper.hid

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.alph7.autotyper.engine.KeyWriter
import java.io.IOException
import java.util.concurrent.TimeUnit

/** What the keyboard role is doing, for the screen. */
data class HidState(
    /** False when this phone has no Bluetooth or cannot act as a Bluetooth keyboard. */
    val supported: Boolean = true,
    /** The keyboard role is registered, so a host can pair with this phone. */
    val registered: Boolean = false,
    /** The name of the connected host, or null. */
    val host: String? = null,
    val error: String? = null,
)

/** A paired device this phone can connect to as a keyboard. */
data class HostDevice(val name: String, val address: String)

/**
 * The phone as a Bluetooth keyboard (`BluetoothHidDevice`, API 28+). Call [start] once Bluetooth permission is
 * granted; [write] then sends key reports to the connected host. State changes arrive on the main thread.
 */
@SuppressLint("MissingPermission") // every entry point checks hasPermission() first
class HidKeyboard(context: Context) : KeyWriter {
    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter
    private var proxy: BluetoothHidDevice? = null
    @Volatile private var host: BluetoothDevice? = null

    var state = HidState(supported = adapter != null)
        private set
    var onStateChanged: ((HidState) -> Unit)? = null

    /** Characters the keymap could not type since [resetSkipped]. */
    @Volatile var skipped = 0
        private set

    fun resetSkipped() {
        skipped = 0
    }

    fun hasPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /** Registers the keyboard role. Safe to call again; does nothing while already started. */
    fun start() {
        if (proxy != null) return
        if (adapter == null) return publish(state.copy(supported = false, error = "This phone has no Bluetooth."))
        if (!hasPermission()) return publish(state.copy(error = "Allow Bluetooth access first."))
        if (!adapter.getProfileProxy(appContext, serviceListener, BluetoothProfile.HID_DEVICE)) {
            publish(state.copy(supported = false, error = "This phone can't act as a Bluetooth keyboard."))
        }
    }

    fun stop() {
        val hid = proxy ?: return
        if (hasPermission()) hid.unregisterApp()
        adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
        proxy = null
        host = null
        publish(HidState(supported = state.supported))
    }

    /** Devices this phone is paired with: the hosts it can type into. */
    fun pairedHosts(): List<HostDevice> {
        if (!hasPermission()) return emptyList()
        return adapter?.bondedDevices.orEmpty()
            .map { HostDevice(it.name ?: it.address, it.address) }
            .sortedBy { it.name.lowercase() }
    }

    fun connect(address: String) {
        val device = adapter?.takeIf { hasPermission() }?.bondedDevices?.firstOrNull { it.address == address }
        if (device == null || proxy?.connect(device) != true) {
            publish(state.copy(error = "Could not connect. Pair the phone from the other device first."))
        }
    }

    fun disconnect() {
        host?.let { proxy?.disconnect(it) }
    }

    override fun write(text: String, keys: List<String>, intervalSeconds: Double, cancelled: () -> Boolean) {
        try {
            var index = 0
            while (index < text.length) {
                if (cancelled()) return
                val codePoint = text.codePointAt(index)
                index += Character.charCount(codePoint)
                if (codePoint == '\r'.code) continue // Windows line endings: the "\n" presses Enter
                val key = HidKeymap.forChar(codePoint)
                if (key == null) {
                    skipped++
                } else {
                    tap(key)
                    pause(intervalSeconds, cancelled)
                }
            }
            for (name in keys) {
                if (cancelled()) return
                HidKeymap.forKey(name)?.let {
                    tap(it)
                    pause(intervalSeconds, cancelled)
                }
            }
        } finally {
            // A kill can land between a key's press and release: always leave the host with no key
            // (and no modifier) held. Ignore a failure here: the connection may be what failed.
            if (cancelled()) runCatching { send(HidKeymap.RELEASE) }
        }
    }

    private fun tap(key: HidKey) {
        send(HidKeymap.press(key))
        send(HidKeymap.RELEASE)
    }

    private fun send(report: ByteArray) {
        val hid = proxy
        val target = host
        if (hid == null || target == null) throw IOException("Not connected to a device.")
        if (!hid.sendReport(target, HidKeymap.REPORT_ID, report)) {
            throw IOException("The device did not accept the key. Check the Bluetooth connection.")
        }
    }

    /** Sleeps in short slices so a cancel is noticed within [PAUSE_SLICE_NANOS]. */
    private fun pause(seconds: Double, cancelled: () -> Boolean) {
        val end = System.nanoTime() + (seconds * 1e9).toLong()
        while (!cancelled()) {
            val left = end - System.nanoTime()
            if (left <= 0) return
            TimeUnit.NANOSECONDS.sleep(minOf(left, PAUSE_SLICE_NANOS))
        }
    }

    private companion object {
        val PAUSE_SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(10)
    }

    private fun publish(next: HidState) {
        state = next
        onStateChanged?.invoke(next)
    }

    private val serviceListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, service: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val hid = service as BluetoothHidDevice
            proxy = hid
            val sdp = BluetoothHidDeviceAppSdpSettings(
                "Auto Typer",
                "Types text from your phone",
                "Auto Typer",
                BluetoothHidDevice.SUBCLASS1_KEYBOARD,
                HidKeymap.DESCRIPTOR,
            )
            if (!hid.registerApp(sdp, null, null, appContext.mainExecutor, callback)) {
                publish(state.copy(supported = false, error = "This phone can't act as a Bluetooth keyboard."))
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            proxy = null
            host = null
            publish(HidState(supported = state.supported))
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            publish(state.copy(registered = registered, error = null))
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, connectionState: Int) {
            when (connectionState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    publish(state.copy(host = device.name ?: device.address, error = null))
                }
                BluetoothProfile.STATE_DISCONNECTED -> if (device == host) {
                    host = null
                    publish(state.copy(host = null))
                }
            }
        }
    }
}
