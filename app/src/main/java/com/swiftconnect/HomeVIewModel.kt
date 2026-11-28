package com.swiftconnect

import android.app.Application
import android.bluetooth.BluetoothProfile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.swiftconnect.bluetooth.AudioDeviceInfo
import com.swiftconnect.bluetooth.CompanionAssociation
import com.swiftconnect.comm.ConfirmResult
import com.swiftconnect.comm.HandoffCoordinator
import com.swiftconnect.comm.HandoffState
import com.swiftconnect.comm.OfferResult
import com.swiftconnect.comm.PairingInitiator
import com.swiftconnect.comm.PairingUiState
import com.swiftconnect.comm.PeerClient
import com.swiftconnect.comm.PendingPairing
import com.swiftconnect.data.PeripheralEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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
import java.util.UUID

class HomeViewModel(app: Application) : AndroidViewModel(app) {

    // Shared with the background service: one BLE server, one set of responders.
    private val core = AppContainer.get(app)
    private val repo = core.repo
    private val bt = core.bt
    private val ble = core.ble
    private val localName = core.localName
    private val pairingResponder = core.pairingResponder

    private val pairingInitiator = PairingInitiator(ble, repo) { localName }

    private val peerClient = PeerClient(ble, repo)
    private val coordinator = HandoffCoordinator(ble, repo, bt, peerClient)

    /** Phone A: progress of the current handoff (drives the dialog). */
    val handoff: StateFlow<HandoffState> = coordinator.state
    private var handoffJob: Job? = null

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

    // ---- pairing UI state ----
    /** Phone A: the add-phone dialog. */
    var pairingState by mutableStateOf<PairingUiState>(PairingUiState.Idle)
        private set

    /** Phone B: someone is trying to add this phone. */
    val incomingPairing: StateFlow<PendingPairing?> = pairingResponder.pending

    private var pairingJob: Job? = null
    private var timerJob: Job? = null
    private var currentOffer: PairingInitiator.Offer? = null

    // ---- earbuds picker ----
    var pickerOptions by mutableStateOf<List<AudioDeviceInfo>?>(null)
        private set

    init {
        core.startListening()

        viewModelScope.launch {
            pairingResponder.events.collect { messageChannel.send(it) }
        }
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

        // "Released <earbuds> to <phone>" when another phone took the earbuds from this one.
        viewModelScope.launch {
            core.responder.events.collect { messageChannel.send(it) }
        }
    }

    private fun refreshLocalStatus(address: String) {
        setStatus(
            address,
            if (bt.isA2dpConnected(address)) DeviceStatus.ConnectedTo(localName, isThisPhone = true)
            else DeviceStatus.Offline
        )
    }

    fun onPermissionResult() = core.startListening()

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

    // ------------------------------------------------------------ add a phone (Step 6)

    fun onAddMobile() {
        if (pairingState != PairingUiState.Idle) return
        if (!bt.isBluetoothOn()) {
            messageChannel.trySend("Turn on Bluetooth first")
            return
        }
        if (!ble.hasPermissions()) {
            messageChannel.trySend("Bluetooth permissions are needed. Allow them in Settings > Apps > SwiftConnect.")
            return
        }
        pairingJob = viewModelScope.launch {
            pairingState = PairingUiState.Searching

            val known = repo.getMobiles()
                .mapNotNull { runCatching { UUID.fromString(it.deviceId) }.getOrNull() }
                .toSet()
            val peer = try {
                ble.findPeer(timeoutMs = 6_000, exclude = known)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (peer == null) {
                pairingState = PairingUiState.Failed(
                    "No new SwiftConnect phone found nearby. Open the app on the other phone and try again."
                )
                return@launch
            }

            when (val r = pairingInitiator.requestPairing(peer)) {
                is OfferResult.Failed -> pairingState = PairingUiState.Failed(r.reason)
                is OfferResult.Ok -> {
                    currentOffer = r.offer
                    pairingState = PairingUiState.EnterCode(
                        peerName = r.offer.peerName,
                        deadlineMs = System.currentTimeMillis() + CODE_WINDOW_MS
                    )
                    timerJob = launch {
                        delay(CODE_WINDOW_MS)
                        if (pairingState is PairingUiState.EnterCode) {
                            currentOffer = null
                            pairingState = PairingUiState.Failed("Time ran out. Nothing was added.")
                        }
                    }
                }
            }
        }
    }

    fun onCodeEntered(code: String) {
        val offer = currentOffer ?: return
        val state = pairingState as? PairingUiState.EnterCode ?: return
        if (code != offer.expectedCode) {
            pairingState = state.copy(error = "That code doesn't match the one on ${offer.peerName}")
            return
        }
        timerJob?.cancel()
        pairingState = PairingUiState.Confirming(offer.peerName)
        pairingJob = viewModelScope.launch {
            when (val r = pairingInitiator.confirm(offer)) {
                ConfirmResult.Ok -> {
                    messageChannel.send("Added ${offer.peerName}")
                    pairingState = PairingUiState.Idle
                }
                is ConfirmResult.Failed -> pairingState = PairingUiState.Failed(r.reason)
            }
            currentOffer = null
        }
    }

    /** Cancel button, or closing the dialog. */
    fun dismissPairing() {
        pairingJob?.cancel()
        timerJob?.cancel()
        currentOffer = null
        pairingState = PairingUiState.Idle
    }

    fun declineIncomingPairing() = pairingResponder.decline()

    // ------------------------------------------------------------ add earbuds (Step 4)

    fun onAddPeripheral() {
        if (!bt.isBluetoothOn()) {
            messageChannel.trySend("Turn on Bluetooth first")
            return
        }
        if (!bt.hasPermission()) {
            messageChannel.trySend("Bluetooth permission is needed to list paired earbuds")
            return
        }
        pickerOptions = bt.bondedAudioDevices()
    }

    fun dismissPicker() { pickerOptions = null }

    fun onPickPeripheral(info: AudioDeviceInfo) {
        viewModelScope.launch {
            repo.addPeripheral(PeripheralEntity(address = info.address, name = info.name))
            pickerOptions = null
        }
    }

    // TEMPORARY test cycle (like BTProbe): release, wait 3s, reconnect.
    // Becomes the real handoff in Step 8.
    // ------------------------------------------------------------ handoff (Step 8)

    fun onSwitchHere(device: Device) {
        if (!bt.isBluetoothOn()) {
            messageChannel.trySend("Turn on Bluetooth first")
            return
        }
        if (!ble.hasPermissions()) {
            messageChannel.trySend("Bluetooth permissions are needed. Allow them in Settings > Apps > SwiftConnect.")
            return
        }
        handoffJob = viewModelScope.launch { coordinator.run(device.id, device.name) }
    }

    /** Cancel, Close, or the result auto-dismissing. */
    fun dismissHandoff() {
        handoffJob?.cancel()
        coordinator.reset()
    }

    private companion object {
        const val TAG = "SwiftConnect"
        const val CODE_WINDOW_MS = 10_000L
    }
}