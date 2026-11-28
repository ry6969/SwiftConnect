package com.swiftconnect.comm

import com.swiftconnect.bluetooth.BluetoothController
import com.swiftconnect.bluetooth.BtResult
import com.swiftconnect.data.DeviceRepository
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

enum class ResponderState { LISTENING, VERIFYING, DISCONNECTING, CONFIRMING, DONE }

/**
 * Device 2 side of the handoff. Plugged into BleTransport.requestHandler.
 * Order of checks: known sender -> signature -> freshness/replay -> act.
 */
class HandoffResponder(
    private val repo: DeviceRepository,
    private val bt: BluetoothController,
    private val localId: UUID,
    private val pairing: PairingResponder
) {
    private val replayGuard = ReplayGuard()

    private val _state = MutableStateFlow(ResponderState.LISTENING)
    val state: StateFlow<ResponderState> = _state
    /** Short messages for the UI, e.g. "Released Buds to Pixel 8". */
    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val events: SharedFlow<String> = _events

    suspend fun handle(bytes: ByteArray): ByteArray? {
        val parsed = Protocol.decode(bytes) ?: return null // garbage: no reply
        val msg = parsed.message
        if (msg.type.isPairing) return pairing.handle(parsed)
        _state.value = ResponderState.VERIFYING

        // 1. Registered sender? Otherwise refuse (unsigned: we have no secret for them).
        val entity = repo.getMobile(msg.senderId.toString())
        val secret = entity?.let { Protocol.secretFromBase64(it.sharedSecret) }
        if (secret == null) {
            _state.value = ResponderState.LISTENING
            return refuse(null, RefuseReason.NOT_REGISTERED)
        }

        // 2. Signature, BEFORE touching the replay cache so garbage can't fill it.
        if (!Protocol.verify(parsed, secret)) {
            _state.value = ResponderState.LISTENING
            return refuse(secret, RefuseReason.BAD_SIGNATURE)
        }

        // 3. Fresh and not replayed?
        when (replayGuard.check(msg.senderId, msg.timestampMs, msg.nonce)) {
            ReplayGuard.Result.STALE -> { _state.value = ResponderState.LISTENING; return refuse(secret, RefuseReason.STALE) }
            ReplayGuard.Result.REPLAY -> { _state.value = ResponderState.LISTENING; return refuse(secret, RefuseReason.REPLAY) }
            ReplayGuard.Result.OK -> Unit
        }

        // 4. Act.
        return when (msg.type) {
            MsgType.STATUS_QUERY -> {
                val reply = reply(secret, MsgType.STATUS_REPLY, Protocol.encodeStatus(currentStatus()))
                _state.value = ResponderState.LISTENING
                reply
            }
            MsgType.RELEASE_REQUEST -> handleRelease(secret, msg)
            else -> { _state.value = ResponderState.LISTENING; refuse(secret, RefuseReason.MALFORMED) }
        }
    }

    private suspend fun handleRelease(secret: ByteArray, msg: Message): ByteArray {
        if (msg.body.size != 6) {
            _state.value = ResponderState.LISTENING
            return refuse(secret, RefuseReason.MALFORMED)
        }
        val address = Protocol.bytesToAddress(msg.body)

        _state.value = ResponderState.DISCONNECTING
        // Waits until BOTH profiles report DISCONNECTED (or times out).
        return when (bt.releaseAccessory(address)) {
            BtResult.Success -> {
                _state.value = ResponderState.CONFIRMING
                val confirmed = reply(secret, MsgType.RELEASE_CONFIRMED, msg.body)
                _state.value = ResponderState.DONE

                val accessory = repo.getPeripheral(address)?.name ?: address
                val peer = repo.getMobile(msg.senderId.toString())?.name ?: "another phone"
                _events.tryEmit("Released $accessory to $peer")
                confirmed
            }
            is BtResult.Failure -> {
                _state.value = ResponderState.LISTENING
                refuse(secret, RefuseReason.RELEASE_FAILED)
            }
        }
    }

    /** The registered earbuds this phone currently has connected over A2DP, if any. */
    private suspend fun currentStatus(): StatusInfo {
        val held = repo.getPeripherals().firstOrNull { bt.isA2dpConnected(it.address) }
            ?: return StatusInfo(false, null, null)
        return StatusInfo(true, held.address, held.name)
    }

    private fun reply(secret: ByteArray, type: MsgType, body: ByteArray): ByteArray =
        Protocol.encode(Protocol.newMessage(type, localId, body), secret)

    private fun refuse(secret: ByteArray?, reason: RefuseReason): ByteArray =
        Protocol.encode(
            Protocol.newMessage(MsgType.RELEASE_REFUSED, localId, byteArrayOf(reason.code.toByte())),
            secret
        )
}