package com.swiftconnect

import android.app.Application
import android.bluetooth.BluetoothProfile
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.swiftconnect.ble.BleResult
import com.swiftconnect.ble.BleTransport
import com.swiftconnect.bluetooth.AssociationResult
import com.swiftconnect.bluetooth.AudioDeviceInfo
import com.swiftconnect.bluetooth.BluetoothController
import com.swiftconnect.bluetooth.BtResult
import com.swiftconnect.bluetooth.CompanionAssociation
import com.swiftconnect.data.AppDatabase
import com.swiftconnect.data.DeviceRepository
import com.swiftconnect.data.PeripheralEntity
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class HomeViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = DeviceRepository(AppDatabase.get(app))
    private val bt = BluetoothController.get(app)

    private val ble = BleTransport.get(app)

    // One-shot messages for the UI (shown as Toasts).
    private val messageChannel = Channel<String>(Channel.BUFFERED)
    val messages = messageChannel.receiveAsFlow()

    // Live status by device id. Not stored in the database.
    private val runtimeStatus = MutableStateFlow<Map<String, DeviceStatus>>(emptyMap())
    private val selectedId = MutableStateFlow<String?>(null)

    val devices: StateFlow<List<Device>> = combine(
        repo.mobiles, repo.peripherals, runtimeStatus
    ) { mobiles, peripherals, status ->
        mobiles.map {
            Device(it.deviceId, it.btAddress, it.name, DeviceType.MOBILE,
                status[it.deviceId] ?: DeviceStatus.Offline)
        } + peripherals.map {
            Device(it.address, it.address, it.name, DeviceType.PERIPHERAL,
                status[it.address] ?: DeviceStatus.Offline)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val selected: StateFlow<Device?> = combine(devices, selectedId) { list, id ->
        list.firstOrNull { it.id == id }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {

        // TEMPORARY test handler for Step 5a. Replaced by the signed protocol in 5b.
        ble.requestHandler = { request ->
            if (request.decodeToString() == "PING") "PONG".encodeToByteArray() else null
        }
        ble.startServer()

        bt.start()

        // Once Bluetooth is ready, set each stored peripheral's status from this phone's own state.
        viewModelScope.launch {
            bt.ready.first { it }
            repo.peripherals.collect { list -> list.forEach { refreshLocalStatus(it.address) } }
        }
        // Keep it live as A2DP connects/disconnects.
        viewModelScope.launch {
            bt.events.collect { e ->
                if (e.profile == BluetoothProfile.A2DP) refreshLocalStatus(e.address)
            }
        }
    }

    // TEMPORARY: "This phone" becomes the real device name in Step 6.
    private fun refreshLocalStatus(address: String) {
        setStatus(
            address,
            if (bt.isA2dpConnected(address)) DeviceStatus.ConnectedTo(THIS_PHONE) else DeviceStatus.Offline
        )
    }

    fun onPermissionResult() {
        bt.start()
        ble.startServer()
    }

    fun select(device: Device) { selectedId.value = device.id }
    fun dismissDetails() { selectedId.value = null }

    fun setStatus(id: String, status: DeviceStatus) =
        runtimeStatus.update { it + (id to status) }

    fun delete(device: Device) {
        viewModelScope.launch {
            when (device.type) {
                DeviceType.MOBILE -> repo.deleteMobile(device.id)
                DeviceType.PERIPHERAL -> {
                    repo.getPeripheral(device.id)?.cdmAssociationId?.let {
                        CompanionAssociation.disassociate(getApplication<Application>(), it)
                    }
                    repo.deletePeripheral(device.id)
                }
            }
            selectedId.value = null
        }
    }

        // TEMPORARY Step 5a test: find another phone running the app and PING it.
        // Replaced by the real add-device flow in Step 6.
        fun onAddMobile() {
            viewModelScope.launch {
                messageChannel.send("Searching for another SwiftConnect phone...")
                val t0 = SystemClock.elapsedRealtime()
                val peer = ble.findPeer(timeoutMs = 5_000)
                if (peer == null) {
                    messageChannel.send("Other device not found")
                    return@launch
                }
                val found = SystemClock.elapsedRealtime() - t0
                when (val r = ble.request(peer, "PING".encodeToByteArray(), timeoutMs = 5_000)) {
                    is BleResult.Success -> {
                        val total = SystemClock.elapsedRealtime() - t0
                        messageChannel.send(
                            "Got ${r.value.decodeToString()} from ${peer.deviceId.toString().take(8)} " +
                                    "(found in $found ms, round trip $total ms)"
                        )
                    }
                    is BleResult.Failure -> messageChannel.send("Request failed: ${r.reason}")
                }
            }
        }

    fun onPeripheralAssociated(result: AssociationResult.Created) {
        viewModelScope.launch {
            repo.addPeripheral(
                PeripheralEntity(
                    address = result.address,
                    name = result.name,
                    cdmAssociationId = result.associationId
                )
            )
        }
    }

    // TEMPORARY test cycle (like BTProbe): release, wait 3s, reconnect.
    // Becomes the real handoff in Step 8.
    fun onSwitchHere(device: Device) {
        viewModelScope.launch {
            Log.d(TAG, "--- test cycle on ${device.name} (${device.id}) ---")
            Log.d(TAG, "release -> ${describe(bt.releaseAccessory(device.id))}")
            delay(3_000)
            Log.d(TAG, "connect -> ${describe(bt.connectAccessory(device.id))}")
        }
    }

    private fun describe(r: BtResult) = when (r) {
        BtResult.Success -> "SUCCESS"
        is BtResult.Failure -> "FAILED: ${r.reason}"
    }

    private companion object {
        const val TAG = "SwiftConnect"
        const val THIS_PHONE = "This phone"
    }

    // null = picker closed
    var pickerOptions by mutableStateOf<List<AudioDeviceInfo>?>(null)
        private set

    fun onAddPeripheral() {
        pickerOptions = bt.bondedAudioDevices()
    }

    fun dismissPicker() { pickerOptions = null }

    fun onPickPeripheral(info: AudioDeviceInfo) {
        viewModelScope.launch {
            repo.addPeripheral(PeripheralEntity(address = info.address, name = info.name))
            pickerOptions = null
        }
    }
}