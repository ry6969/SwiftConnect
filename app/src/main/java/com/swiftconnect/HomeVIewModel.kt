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
import com.swiftconnect.comm.HandoffStage
import com.swiftconnect.comm.HandoffState
import com.swiftconnect.comm.OfferResult
import com.swiftconnect.comm.PairingInitiator
import com.swiftconnect.comm.PairingUiState
import com.swiftconnect.comm.PeerClient
import com.swiftconnect.comm.PeerState
import com.swiftconnect.comm.PeerStatusTracker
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
    private val tracker = PeerStatusTracker(ble, bt, repo, peerClient, viewModelScope)

    /** Phone A: progress of the current handoff (drives the dialog). */
    val handoff: StateFlow<HandoffState> = coordinator.state
    private var handoffJob: Job? = null

    /** "Syncing..." label while the screen has just opened. */
    val syncing: StateFlow<Boolean> = tracker.syncing

    // One-shot messages for the UI (shown as Toasts).
    private val messageChannel = Channel<String>(Channel.BUFFERED)
    val messages = messageChannel.receiveAsFlow()

    // Earbuds this phone itself holds (A2DP connected), stored upper-case.
    private val localHeld = MutableStateFlow<Set<String>>(emptySet())
    private val selectedId = MutableStateFlow<String?>(null)

    val devices: StateFlow<List<Device>> = combine(
        repo.mobiles, repo.peripherals, localHeld, tracker.states
    ) { mobiles, peripherals, held, peers ->
        val mobileRows = mobiles.map { m ->
            val status = when (val p = peers[m.deviceId]) {
                is PeerState.Holds -> DeviceStatus.ConnectedTo(p.accessoryName)
                PeerState.Nearby -> DeviceStatus.Nearby
                else -> DeviceStatus.Offline
            }
            Device(m.deviceId, m.btAddress, m.name, DeviceType.MOBILE, status)
        }
        val peripheralRows = peripherals.map { p ->
            val remoteHolder = mobiles.firstOrNull { m ->
                (peers[m.deviceId] as? PeerState.Holds)?.address.equals(p.address, ignoreCase = true)
            }
            val status = when {
                p.address.uppercase() in held -> DeviceStatus.ConnectedTo(localName, isThisPhone = true)
                remoteHolder != null -> DeviceStatus.ConnectedTo(remoteHolder.name)
                else -> DeviceStatus.Offline
            }
            Device(p.address, p.address, p.name, DeviceType.PERIPHERAL, status)
        }
        mobileRows + peripheralRows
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

        viewModelScope.launch { pairingResponder.events.collect { messageChannel.send(it) } }
        // "Released <earbuds> to <phone>" when another phone took the earbuds from this one.
        viewModelScope.launch { core.responder.events.collect { messageChannel.send(it) } }

        // Earbuds this phone holds: initial state once Bluetooth is ready, then live updates.
        viewModelScope.launch {
            bt.ready.first { it }
            repo.peripherals.collect { list -> list.forEach { refreshLocalHeld(it.address) } }
        }
        viewModelScope.launch {
            bt.events.collect { e ->
                if (e.profile == BluetoothProfile.A2DP) refreshLocalHeld(e.address)
            }
        }

        // Status sync only while the screen is visible: one scan, a few queries, no polling.
        viewModelScope.launch {
            AppVisibility.flow.collect { visible -> if (visible) tracker.start() else tracker.stop() }
        }

        // Don't compete with a handoff for Bluetooth connections.
        viewModelScope.launch {
            coordinator.state.collect { s ->
                val busy = when (s.stage) {
                    HandoffStage.IDLE, HandoffStage.DONE, HandoffStage.FAILED -> false
                    else -> true
                }
                tracker.setPaused(busy)
            }
        }
    }

    private fun refreshLocalHeld(address: String) {
        val key = address.uppercase()
        val held = bt.isA2dpConnected(address)
        localHeld.update { if (held) it + key else it - key }
    }

    fun onPermissionResult() = core.startListening()

    fun select(device: Device) { selectedId.value = device.id }
    fun dismissDetails() { selectedId.value = null }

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
        const val CODE_WINDOW_MS = 10_000L
    }
}