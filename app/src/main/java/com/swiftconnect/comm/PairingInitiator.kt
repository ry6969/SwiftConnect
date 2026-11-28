package com.swiftconnect.comm

import com.swiftconnect.ble.BleResult
import com.swiftconnect.ble.BleTransport
import com.swiftconnect.ble.Peer
import com.swiftconnect.data.DeviceRepository
import com.swiftconnect.data.MobileDeviceEntity
import java.util.Base64

/** What the UI shows on phone A. */
sealed interface PairingUiState {
    data object Idle : PairingUiState
    data object Searching : PairingUiState
    data class EnterCode(val peerName: String, val deadlineMs: Long, val error: String? = null) : PairingUiState
    data class Confirming(val peerName: String) : PairingUiState
    data class Failed(val message: String) : PairingUiState
}

sealed interface OfferResult {
    data class Ok(val offer: PairingInitiator.Offer) : OfferResult
    data class Failed(val reason: String) : OfferResult
}

sealed interface ConfirmResult {
    data object Ok : ConfirmResult
    data class Failed(val reason: String) : ConfirmResult
}

/** Phone A side of pairing. */
class PairingInitiator(
    private val ble: BleTransport,
    private val repo: DeviceRepository,
    private val localName: () -> String
) {
    class Offer(
        val peer: Peer,
        val peerName: String,
        val key: ByteArray,
        val expectedCode: String
    )

    /** Steps 1-3: send our key, get the peer's key, work out the code the user must type. */
    suspend fun requestPairing(peer: Peer): OfferResult {
        val keys = Pairing.generateKeys()
        val request = Protocol.encode(
            Protocol.newMessage(MsgType.PAIR_REQUEST, ble.localId, Pairing.encodeHello(keys.publicBytes, localName())),
            null
        )
        val bytes = when (val r = ble.request(peer, request, timeoutMs = 6_000)) {
            is BleResult.Failure -> return OfferResult.Failed(r.reason)
            is BleResult.Success -> r.value
        }

        val parsed = Protocol.decode(bytes) ?: return OfferResult.Failed("Malformed reply")
        val m = parsed.message
        if (m.senderId != peer.deviceId) return OfferResult.Failed("Reply came from an unexpected device")

        if (m.type == MsgType.PAIR_DECLINED) {
            return OfferResult.Failed(
                when (DeclineReason.from(m.body.firstOrNull()?.toInt() ?: 0)) {
                    DeclineReason.BUSY -> "That phone is already handling a pairing request"
                    else -> "That phone declined"
                }
            )
        }
        if (m.type != MsgType.PAIR_OFFER) return OfferResult.Failed("Unexpected reply")

        val hello = Pairing.decodeHello(m.body) ?: return OfferResult.Failed("Malformed offer")
        val key = Pairing.deriveSecret(keys.privateKey, hello.publicBytes, keys.publicBytes, hello.publicBytes)
            ?: return OfferResult.Failed("Invalid key from the other phone")
        val code = Pairing.code(keys.publicBytes, hello.publicBytes)
        return OfferResult.Ok(Offer(peer, hello.name, key, code))
    }

    /** Steps 5-6: prove we typed the right code, then save the peer once it confirms. */
    suspend fun confirm(offer: Offer): ConfirmResult {
        val request = Protocol.encode(Protocol.newMessage(MsgType.PAIR_CONFIRM, ble.localId), offer.key)
        val bytes = when (val r = ble.request(offer.peer, request, timeoutMs = 6_000)) {
            is BleResult.Failure -> return ConfirmResult.Failed(r.reason)
            is BleResult.Success -> r.value
        }

        val parsed = Protocol.decode(bytes) ?: return ConfirmResult.Failed("Malformed reply")
        if (parsed.message.senderId != offer.peer.deviceId) return ConfirmResult.Failed("Unexpected sender")
        if (parsed.message.type == MsgType.PAIR_DECLINED) {
            return ConfirmResult.Failed("The other phone declined or the time ran out")
        }
        if (parsed.message.type != MsgType.PAIR_DONE || !Protocol.verify(parsed, offer.key)) {
            return ConfirmResult.Failed("The other phone's confirmation was invalid")
        }

        repo.addMobile(
            MobileDeviceEntity(
                deviceId = offer.peer.deviceId.toString(),
                name = offer.peerName,
                btAddress = "",
                sharedSecret = Base64.getEncoder().encodeToString(offer.key)
            )
        )
        return ConfirmResult.Ok
    }
}