package com.swiftconnect

import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.provider.Settings
import com.swiftconnect.ble.BleTransport
import com.swiftconnect.bluetooth.BluetoothController
import com.swiftconnect.comm.HandoffResponder
import com.swiftconnect.comm.PairingResponder
import com.swiftconnect.data.AppDatabase
import com.swiftconnect.data.DeviceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Is the app's UI on screen right now? Drives notifications and the status sync. */
object AppVisibility {
    private val _flow = MutableStateFlow(false)
    val flow: StateFlow<Boolean> = _flow

    var inForeground: Boolean
        get() = _flow.value
        set(value) { _flow.value = value }
}

/**
 * Everything that must exist exactly once, shared by the screen (ViewModel)
 * and the background service.
 */
class AppContainer private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val repo = DeviceRepository(AppDatabase.get(appContext))
    val bt: BluetoothController = BluetoothController.get(appContext)
    val ble: BleTransport = BleTransport.get(appContext)

    /** The phone's own name, shown to other phones and in "Connected to ..." labels. */
    val localName: String =
        Settings.Global.getString(appContext.contentResolver, "device_name")
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    val pairingResponder = PairingResponder(repo, ble.localId) { localName }
    val responder = HandoffResponder(repo, bt, ble.localId, pairingResponder)

    init {
        ble.requestHandler = { bytes -> responder.handle(bytes) }

        // Whenever an audio device connects/disconnects here, change the number we advertise
        // so other phones know to re-check us (instead of polling us).
        scope.launch {
            bt.events.collect { e ->
                if (e.profile == BluetoothProfile.A2DP &&
                    (e.state == BluetoothProfile.STATE_CONNECTED || e.state == BluetoothProfile.STATE_DISCONNECTED)
                ) {
                    ble.bumpStateVersion()
                }
            }
        }
    }

    /** Safe to call many times. Starts Bluetooth profiles and the BLE server if possible. */
    fun startListening() {
        bt.start()
        if (bt.isBluetoothOn()) ble.startServer()
    }

    companion object {
        @Volatile private var instance: AppContainer? = null

        fun get(context: Context): AppContainer =
            instance ?: synchronized(this) {
                instance ?: AppContainer(context).also { instance = it }
            }
    }
}