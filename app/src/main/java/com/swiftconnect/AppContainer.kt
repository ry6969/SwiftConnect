package com.swiftconnect

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.swiftconnect.ble.BleTransport
import com.swiftconnect.bluetooth.BluetoothController
import com.swiftconnect.comm.HandoffResponder
import com.swiftconnect.comm.PairingResponder
import com.swiftconnect.data.AppDatabase
import com.swiftconnect.data.DeviceRepository

/** Is the app's UI on screen right now? Used to decide whether to show notifications. */
object AppVisibility {
    @Volatile var inForeground = false
}

/**
 * Everything that must exist exactly once, shared by the screen (ViewModel)
 * and the background service.
 */
class AppContainer private constructor(context: Context) {
    private val appContext = context.applicationContext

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