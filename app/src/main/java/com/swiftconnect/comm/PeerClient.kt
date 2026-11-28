package com.swiftconnect.comm

import com.swiftconnect.ble.BleResult
import com.swiftconnect.ble.BleTransport
import com.swiftconnect.ble.Peer
import com.swiftconnect.data.DeviceRepository

sealed interface CallResult {
    data class Ok(val message: Message) : CallResult
    /** [signed] false = the peer doesn't know this phone (it could not sign its refusal). */
    data class Refused(val reason: RefuseReason, val signed: Boolean) : CallResult
    data class Failed(val reason: String) : CallResult
}

/** Device 1 side: sends one signed request to a peer and checks the signed reply. */
class PeerClient(
    private val ble: BleTransport,
    private val repo: DeviceRepository
) {
    private val replayGuard = ReplayGuard()

    suspend fun queryStatus(peer: Peer, timeoutMs: Long = 5_000): CallResult =
        call(peer, MsgType.STATUS_QUERY, ByteArray(0), timeoutMs)

    suspend fun requestRelease(
        peer: Peer,
        accessoryAddress: String,
        timeoutMs: Long = 5_000,
        onSent: () -> Unit = {}
    ): CallResult =
        call(peer, MsgType.RELEASE_REQUEST, Protocol.addressToBytes(accessoryAddress), timeoutMs, onSent)

    private suspend fun call(
        peer: Peer,
        type: MsgType,
        body: ByteArray,
        timeoutMs: Long,
        onSent: () -> Unit = {}
    ): CallResult {
        val entity = repo.getMobile(peer.deviceId.toString())
            ?: return CallResult.Failed("That phone is not registered here")
        val secret = Protocol.secretFromBase64(entity.sharedSecret)
            ?: return CallResult.Failed("No shared secret for that phone")

        val request = Protocol.encode(Protocol.newMessage(type, ble.localId, body), secret)
        return when (val r = ble.request(peer, request, timeoutMs, onSent)) {
            is BleResult.Failure -> CallResult.Failed(r.reason)
            is BleResult.Success -> interpret(r.value, peer, secret)
        }
    }

    private fun interpret(bytes: ByteArray, peer: Peer, secret: ByteArray): CallResult {
        val parsed = Protocol.decode(bytes) ?: return CallResult.Failed("Malformed reply")
        val m = parsed.message
        if (m.senderId != peer.deviceId) return CallResult.Failed("Reply came from an unexpected device")

        // An unsigned refusal is information only: never act on it.
        if (m.type == MsgType.RELEASE_REFUSED && Protocol.isUnsigned(parsed.tag)) {
            return CallResult.Refused(RefuseReason.from(m.body.firstOrNull()?.toInt() ?: 0), signed = false)
        }
        if (!Protocol.verify(parsed, secret)) return CallResult.Failed("Reply signature is invalid")

        when (replayGuard.check(m.senderId, m.timestampMs, m.nonce)) {
            ReplayGuard.Result.STALE -> return CallResult.Failed("Reply is stale (check both phones' clocks)")
            ReplayGuard.Result.REPLAY -> return CallResult.Failed("Replayed reply")
            ReplayGuard.Result.OK -> Unit
        }

        return if (m.type == MsgType.RELEASE_REFUSED) {
            CallResult.Refused(RefuseReason.from(m.body.firstOrNull()?.toInt() ?: 0), signed = true)
        } else {
            CallResult.Ok(m)
        }
    }
}