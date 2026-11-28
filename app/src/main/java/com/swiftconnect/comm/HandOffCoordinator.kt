package com.swiftconnect.comm

import android.os.SystemClock
import com.swiftconnect.ble.BleTransport
import com.swiftconnect.ble.Peer
import com.swiftconnect.bluetooth.BluetoothController
import com.swiftconnect.bluetooth.BtResult
import com.swiftconnect.data.DeviceRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/** Device 1 states from the spec. [step] drives the "Step n of 5" label. */
enum class HandoffStage(val step: Int) {
    IDLE(0), SEARCHING(1), QUERYING(2), REQUESTING(3),
    WAITING_FOR_CONFIRMATION(4), CONNECTING(5), DONE(5), FAILED(0)
}

data class HandoffState(
    val stage: HandoffStage = HandoffStage.IDLE,
    val accessoryName: String = "",
    val peerName: String? = null,
    val message: String? = null
)

/** Runs the Device 1 side of a handoff. One at a time. */
class HandoffCoordinator(
    private val ble: BleTransport,
    private val repo: DeviceRepository,
    private val bt: BluetoothController,
    private val client: PeerClient
) {
    private val _state = MutableStateFlow(HandoffState())
    val state: StateFlow<HandoffState> = _state

    fun reset() {
        _state.value = HandoffState()
    }

    suspend fun run(address: String, accessoryName: String) {
        if (_state.value.stage != HandoffStage.IDLE) return
        val t0 = SystemClock.elapsedRealtime()

        fun go(stage: HandoffStage, peer: String? = null) {
            _state.value = HandoffState(stage, accessoryName, peer)
        }
        fun fail(message: String) {
            _state.value = HandoffState(HandoffStage.FAILED, accessoryName, null, message)
        }
        fun done(peer: String?, message: String) {
            _state.value = HandoffState(HandoffStage.DONE, accessoryName, peer, message)
        }

        if (bt.isA2dpConnected(address)) {
            done(null, "It was already connected here.")
            return
        }

        // ---- Steps 1-3: find a registered phone and ask who holds the accessory ----
        go(HandoffStage.SEARCHING)
        val registered: Set<UUID> = repo.getMobiles()
            .filter { it.sharedSecret.isNotBlank() }
            .mapNotNull { runCatching { UUID.fromString(it.deviceId) }.getOrNull() }
            .toSet()

        var holder: Peer? = null
        var holderName: String? = null
        var foundAny = false
        var queryError: String? = null
        val tried = mutableSetOf<UUID>()
        val searchEnd = SystemClock.elapsedRealtime() + SEARCH_MS

        while (holder == null && registered.isNotEmpty()) {
            val remaining = searchEnd - SystemClock.elapsedRealtime()
            val candidates = registered - tried
            if (remaining <= 0 || candidates.isEmpty()) break

            go(HandoffStage.SEARCHING)
            val peer = try {
                ble.findPeer(timeoutMs = remaining, onlyIds = candidates)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("Bluetooth scan failed: ${e.message}")
                return
            } ?: break

            foundAny = true
            tried += peer.deviceId
            val peerName = repo.getMobile(peer.deviceId.toString())?.name ?: "the other phone"

            go(HandoffStage.QUERYING, peerName)
            when (val r = client.queryStatus(peer, QUERY_TIMEOUT_MS)) {
                is CallResult.Ok -> {
                    val s = Protocol.decodeStatus(r.message.body)
                    if (s != null && s.holds && s.address.equals(address, ignoreCase = true)) {
                        holder = peer
                        holderName = peerName
                    }
                }
                is CallResult.Refused -> queryError = refusalText(r.reason, peerName)
                is CallResult.Failed -> queryError = "Couldn't ask $peerName: ${r.reason}"
            }
        }

        if (registered.isNotEmpty() && !foundAny) {
            fail("Other device not found. Make sure SwiftConnect is running on it and Bluetooth is on.")
            return
        }
        // Never connect blindly: if a phone couldn't tell us its status, stop here.
        if (holder == null && queryError != null) {
            fail(queryError)
            return
        }

        // ---- Steps 4-6: ask the holder to let go; resend once if there's no confirmation ----
        if (holder != null) {
            var confirmed = false
            var lastError = "No confirmation from $holderName"
            for (attempt in 1..2) {
                go(HandoffStage.REQUESTING, holderName)
                val r = client.requestRelease(
                    holder, address, RELEASE_TIMEOUT_MS,
                    onSent = { go(HandoffStage.WAITING_FOR_CONFIRMATION, holderName) }
                )
                when (r) {
                    is CallResult.Ok ->
                        if (r.message.type == MsgType.RELEASE_CONFIRMED &&
                            r.message.body.contentEquals(Protocol.addressToBytes(address))
                        ) {
                            confirmed = true
                        } else {
                            lastError = "Unexpected reply from $holderName"
                        }
                    is CallResult.Refused -> {
                        fail(refusalText(r.reason, holderName ?: "The other phone"))
                        return
                    }
                    is CallResult.Failed -> lastError = r.reason
                }
                if (confirmed) break
            }
            if (!confirmed) {
                fail("$lastError. The earbuds were left as they were.")
                return
            }
        }

        // ---- Steps 7-8: connect only now; retry once after a short delay ----
        go(HandoffStage.CONNECTING, holderName)
        var result = bt.connectAccessory(address, CONNECT_TIMEOUT_MS)
        if (result is BtResult.Failure) {
            delay(1_000)
            result = bt.connectAccessory(address, CONNECT_TIMEOUT_MS)
        }
        when (result) {
            BtResult.Success -> {
                val secs = (SystemClock.elapsedRealtime() - t0) / 1000.0
                done(holderName, "Done in %.1f s.".format(secs))
            }
            is BtResult.Failure -> fail("Couldn't connect the earbuds: ${result.reason}")
        }
    }

    private fun refusalText(reason: RefuseReason, peer: String): String = when (reason) {
        RefuseReason.NOT_REGISTERED ->
            "$peer doesn't recognise this phone. Remove it on both phones and add it again."
        RefuseReason.STALE ->
            "The phones' clocks are too far apart. Turn on automatic date & time on both."
        RefuseReason.BAD_SIGNATURE ->
            "$peer rejected this phone's signature. Remove it on both phones and add it again."
        RefuseReason.REPLAY -> "$peer saw a repeated message. Please try again."
        RefuseReason.RELEASE_FAILED -> "$peer couldn't let go of the earbuds."
        RefuseReason.MALFORMED -> "$peer couldn't read the request."
    }

    private companion object {
        const val SEARCH_MS = 3_000L
        const val QUERY_TIMEOUT_MS = 4_000L
        const val RELEASE_TIMEOUT_MS = 4_000L // spec says 3 s; connection setup eats ~1-2 s of it
        const val CONNECT_TIMEOUT_MS = 5_000L
    }
}