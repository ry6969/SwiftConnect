package com.swiftconnect.comm

import com.swiftconnect.data.DeviceRepository
import com.swiftconnect.data.MobileDeviceEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Base64
import java.util.UUID

/** What the UI shows on phone B while a pairing request is open. */
class PendingPairing(val peerId: UUID, val peerName: String, val code: String, val expiresAtMs: Long)

/** Phone B side of pairing. Called by HandoffResponder for PAIR_* messages. */
class PairingResponder(
    private val repo: DeviceRepository,
    private val localId: UUID,
    private val localName: () -> String
) {
    private class Session(val peerId: UUID, val peerName: String, val key: ByteArray)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private var session: Session? = null

    private val _pending = MutableStateFlow<PendingPairing?>(null)
    val pending: StateFlow<PendingPairing?> = _pending

    /** Short messages for the UI (e.g. "Added Pixel 8"). */
    val events = MutableSharedFlow<String>(extraBufferCapacity = 4)

    suspend fun handle(parsed: ParsedMessage): ByteArray? = lock.withLock {
        when (parsed.message.type) {
            MsgType.PAIR_REQUEST -> onRequest(parsed.message)
            MsgType.PAIR_CONFIRM -> onConfirm(parsed)
            else -> null
        }
    }

    fun decline() {
        scope.launch {
            lock.withLock {
                session = null
                _pending.value = null
            }
        }
    }

    private fun onRequest(msg: Message): ByteArray {
        if (session != null) return declined(DeclineReason.BUSY)
        val hello = Pairing.decodeHello(msg.body) ?: return declined(DeclineReason.MALFORMED)

        val keys = Pairing.generateKeys()
        val key = Pairing.deriveSecret(keys.privateKey, hello.publicBytes, hello.publicBytes, keys.publicBytes)
            ?: return declined(DeclineReason.MALFORMED)
        val code = Pairing.code(hello.publicBytes, keys.publicBytes)

        val s = Session(msg.senderId, hello.name, key)
        session = s
        _pending.value = PendingPairing(msg.senderId, hello.name, code, System.currentTimeMillis() + DISPLAY_MS)

        // The prompt disappears after 10 s; the session lives a few seconds longer
        // so a code typed at the last moment still has time to arrive.
        scope.launch {
            delay(DISPLAY_MS)
            lock.withLock { if (session === s) _pending.value = null }
            delay(GRACE_MS)
            lock.withLock { if (session === s) session = null }
        }

        return Protocol.encode(
            Protocol.newMessage(MsgType.PAIR_OFFER, localId, Pairing.encodeHello(keys.publicBytes, localName())),
            null
        )
    }

    private suspend fun onConfirm(parsed: ParsedMessage): ByteArray {
        val s = session ?: return declined(DeclineReason.EXPIRED)
        if (parsed.message.senderId != s.peerId) return declined(DeclineReason.MALFORMED)
        // Only someone who typed the right code can have computed this key.
        if (!Protocol.verify(parsed, s.key)) return declined(DeclineReason.BAD_CONFIRM)

        repo.addMobile(
            MobileDeviceEntity(
                deviceId = s.peerId.toString(),
                name = s.peerName,
                btAddress = "",
                sharedSecret = Base64.getEncoder().encodeToString(s.key)
            )
        )
        session = null // single use
        _pending.value = null
        events.tryEmit("Added ${s.peerName}")
        return Protocol.encode(Protocol.newMessage(MsgType.PAIR_DONE, localId), s.key)
    }

    private fun declined(reason: DeclineReason): ByteArray =
        Protocol.encode(
            Protocol.newMessage(MsgType.PAIR_DECLINED, localId, byteArrayOf(reason.code.toByte())),
            null
        )

    private companion object {
        const val DISPLAY_MS = 10_000L
        const val GRACE_MS = 3_000L
    }
}