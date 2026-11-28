package com.swiftconnect.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.lang.reflect.InvocationTargetException

/** A connection change on one profile (BluetoothProfile.A2DP or HEADSET). */
data class ConnectionEvent(val profile: Int, val address: String, val state: Int)

data class AudioDeviceInfo(val name: String, val address: String)

sealed interface BtResult {
    data object Success : BtResult
    data class Failure(val reason: String) : BtResult
}

/**
 * Wraps everything we learned in BTProbe:
 *  - A2DP + HEADSET profile proxies (public API)
 *  - non-public connect/disconnect through reflection
 *  - results verified through getConnectionState() and the public broadcasts
 */
@SuppressLint("MissingPermission") // permission is checked in hasPermission()
class BluetoothController private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter

    private var a2dp: BluetoothProfile? = null
    private var headset: BluetoothProfile? = null
    private var proxiesRequested = false
    private var receiverRegistered = false

    private val _ready = MutableStateFlow(false)
    /** True once both profile proxies are available. */
    val ready: StateFlow<Boolean> = _ready

    private val _events = MutableSharedFlow<ConnectionEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<ConnectionEvent> = _events

    private val _bluetoothOn = MutableStateFlow(adapter?.isEnabled == true)
    val bluetoothOn: StateFlow<Boolean> = _bluetoothOn

    fun isBluetoothOn(): Boolean = adapter?.isEnabled == true

    // ---------- setup ----------

    fun hasPermission(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

    /** Safe to call many times. Call again after the permission is granted or Bluetooth turns on. */
    @Synchronized
    fun start() {
        registerReceiverOnce()
        if (proxiesRequested || !hasPermission()) return
        val ad = adapter ?: return
        if (!ad.isEnabled) return // can't request proxies while Bluetooth is off; retried on STATE_ON
        proxiesRequested = true
        ad.getProfileProxy(appContext, proxyListener, BluetoothProfile.A2DP)
        ad.getProfileProxy(appContext, proxyListener, BluetoothProfile.HEADSET)
    }

    private val proxyListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dp = proxy
                BluetoothProfile.HEADSET -> headset = proxy
            }
            _ready.value = a2dp != null && headset != null
            Log.d(TAG, "proxy ready: profile=$profile, ready=${_ready.value}")
        }

        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.A2DP -> a2dp = null
                BluetoothProfile.HEADSET -> headset = null
            }
            _ready.value = false
            proxiesRequested = false // lets start() request them again
        }
    }

    private fun registerReceiverOnce() {
        if (receiverRegistered) return
        receiverRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val device = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    ?: return
                val profile = if (i.action == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                    BluetoothProfile.HEADSET else BluetoothProfile.A2DP
                val state = i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                Log.d(TAG, "event: ${profileName(profile)} ${device.address} -> ${stateName(state)}")
                _events.tryEmit(ConnectionEvent(profile, device.address, state))
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        // EXPORTED, same as BTProbe: these broadcasts come from the Bluetooth app.
        appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)

        // Bluetooth turned on/off: keep our flag current and re-request the profile proxies.
        val stateReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                    BluetoothAdapter.STATE_ON -> {
                        _bluetoothOn.value = true
                        start()
                    }
                    BluetoothAdapter.STATE_OFF -> _bluetoothOn.value = false
                }
            }
        }
        appContext.registerReceiver(
            stateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), Context.RECEIVER_EXPORTED
        )
    }

    // ---------- queries (public API only) ----------

    /** The earbuds currently connected over A2DP or headset, if any. */
    fun connectedAudioDevice(): AudioDeviceInfo? {
        if (!hasPermission()) return null
        val d = a2dp?.connectedDevices?.firstOrNull()
            ?: headset?.connectedDevices?.firstOrNull()
            ?: return null
        return d.toInfo()
    }

    /** Paired audio devices (earbuds, headphones, speakers). */
    fun bondedAudioDevices(): List<AudioDeviceInfo> {
        if (!hasPermission()) return emptyList()
        return adapter?.bondedDevices.orEmpty()
            .filter { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO }
            .map { it.toInfo() }
    }

    fun isA2dpConnected(address: String): Boolean {
        val device = remoteDevice(address) ?: return false
        return a2dp?.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED
    }

    // ---------- actions ----------

    /**
     * Step 6 of the handoff on Device 2: disconnect A2DP + HEADSET, then wait
     * until both report DISCONNECTED. Only returns Success when they really are.
     */
    suspend fun releaseAccessory(address: String, timeoutMs: Long = 3_000): BtResult {
        val (device, a, h) = prepare(address) ?: return notReady()

        for ((name, proxy) in listOf("A2DP" to a, "HEADSET" to h)) {
            val s = proxy.getConnectionState(device)
            if (s == BluetoothProfile.STATE_CONNECTED || s == BluetoothProfile.STATE_CONNECTING) {
                val r = invokeHidden(proxy, "disconnect", device)
                if (r is BtResult.Failure) return BtResult.Failure("$name: ${r.reason}")
            }
        }

        val done = waitFor(timeoutMs) {
            a.getConnectionState(device) == BluetoothProfile.STATE_DISCONNECTED &&
                    h.getConnectionState(device) == BluetoothProfile.STATE_DISCONNECTED
        }
        return if (done) BtResult.Success
        else BtResult.Failure("Timed out waiting for both profiles to disconnect")
    }

    /**
     * Step 7 of the handoff on Device 1: connect A2DP only (the headset profile
     * reconnects on its own) and wait until A2DP reports CONNECTED.
     */
    suspend fun connectAccessory(address: String, timeoutMs: Long = 5_000): BtResult {
        val (device, a, _) = prepare(address) ?: return notReady()

        if (a.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED) return BtResult.Success

        val r = invokeHidden(a, "connect", device)
        if (r is BtResult.Failure) return BtResult.Failure("A2DP: ${r.reason}")

        val done = waitFor(timeoutMs) {
            a.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED
        }
        return if (done) BtResult.Success
        else BtResult.Failure("Timed out waiting for A2DP to connect")
    }

    // ---------- internals ----------

    private data class Prepared(val device: BluetoothDevice, val a2dp: BluetoothProfile, val headset: BluetoothProfile)

    private fun prepare(address: String): Prepared? {
        if (!hasPermission()) return null
        val device = remoteDevice(address) ?: return null
        val a = a2dp ?: return null
        val h = headset ?: return null
        return Prepared(device, a, h)
    }

    private fun notReady() = BtResult.Failure(
        if (!hasPermission()) "Bluetooth permission not granted"
        else "Bluetooth profiles not ready or invalid address"
    )

    private fun remoteDevice(address: String): BluetoothDevice? = try {
        adapter?.getRemoteDevice(address)
    } catch (e: IllegalArgumentException) {
        null
    }

    /** Calls a non-public method (connect/disconnect) by name, same as BTProbe. */
    private fun invokeHidden(target: Any, name: String, device: BluetoothDevice): BtResult = try {
        val m = target.javaClass.getMethod(name, BluetoothDevice::class.java)
        val ok = m.invoke(target, device) as? Boolean ?: true
        Log.d(TAG, "$name(${device.address}) returned $ok")
        if (ok) BtResult.Success else BtResult.Failure("$name returned false")
    } catch (e: NoSuchMethodException) {
        BtResult.Failure("$name not reachable (blocked or missing)")
    } catch (e: InvocationTargetException) {
        BtResult.Failure("$name rejected by system: ${e.targetException}")
    } catch (e: Exception) {
        BtResult.Failure("$name error: $e")
    }

    private suspend fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (condition()) return true
            if (SystemClock.elapsedRealtime() >= deadline) return false
            delay(100)
        }
    }

    private fun BluetoothDevice.toInfo() =
        AudioDeviceInfo(name = alias ?: name ?: address, address = address)

    companion object {
        private const val TAG = "SwiftConnect"

        @Volatile private var instance: BluetoothController? = null

        // Singleton: the foreground service (Step 7) shares this instance.
        fun get(context: Context): BluetoothController =
            instance ?: synchronized(this) {
                instance ?: BluetoothController(context).also { instance = it }
            }

        fun stateName(s: Int) = when (s) {
            BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
            BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
            BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
            BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
            else -> "UNKNOWN($s)"
        }

        fun profileName(p: Int) = if (p == BluetoothProfile.HEADSET) "HEADSET" else "A2DP"
    }
}