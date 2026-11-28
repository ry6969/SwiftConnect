package com.swiftconnect.comm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class ProtocolTest {
    private val secret = ByteArray(32) { it.toByte() }
    private val otherSecret = ByteArray(32) { (it + 1).toByte() }
    private val id = UUID.randomUUID()

    private fun releaseRequest() = Protocol.newMessage(
        MsgType.RELEASE_REQUEST, id, Protocol.addressToBytes("AA:BB:CC:DD:EE:FF")
    )

    @Test fun roundTripVerifies() {
        val parsed = Protocol.decode(Protocol.encode(releaseRequest(), secret))
        assertNotNull(parsed)
        assertTrue(Protocol.verify(parsed!!, secret))
        assertEquals(MsgType.RELEASE_REQUEST, parsed.message.type)
        assertEquals(id, parsed.message.senderId)
        assertEquals("AA:BB:CC:DD:EE:FF", Protocol.bytesToAddress(parsed.message.body))
    }

    @Test fun tamperedBodyFailsVerification() {
        val bytes = Protocol.encode(releaseRequest(), secret)
        bytes[35] = (bytes[35].toInt() xor 0x01).toByte() // first body byte
        val parsed = Protocol.decode(bytes)!!
        assertFalse(Protocol.verify(parsed, secret))
    }

    @Test fun wrongSecretFailsVerification() {
        val parsed = Protocol.decode(Protocol.encode(releaseRequest(), secret))!!
        assertFalse(Protocol.verify(parsed, otherSecret))
    }

    @Test fun unsignedMessageFailsVerification() {
        val parsed = Protocol.decode(Protocol.encode(releaseRequest(), null))!!
        assertTrue(Protocol.isUnsigned(parsed.tag))
        assertFalse(Protocol.verify(parsed, secret))
    }

    @Test fun garbageIsRejected() {
        assertEquals(null, Protocol.decode(ByteArray(10)))
        assertEquals(null, Protocol.decode(ByteArray(60)))
    }

    @Test fun replayGuardAcceptsOnceThenRejects() {
        val guard = ReplayGuard()
        val m = releaseRequest()
        assertEquals(ReplayGuard.Result.OK, guard.check(id, m.timestampMs, m.nonce))
        assertEquals(ReplayGuard.Result.REPLAY, guard.check(id, m.timestampMs, m.nonce))
    }

    @Test fun replayGuardRejectsStaleAndFuture() {
        val guard = ReplayGuard()
        val now = System.currentTimeMillis()
        val old = Protocol.newMessage(MsgType.STATUS_QUERY, id, now = now - 60_000)
        val future = Protocol.newMessage(MsgType.STATUS_QUERY, id, now = now + 60_000)
        assertEquals(ReplayGuard.Result.STALE, guard.check(id, old.timestampMs, old.nonce, now))
        assertEquals(ReplayGuard.Result.STALE, guard.check(id, future.timestampMs, future.nonce, now))
    }

    @Test fun statusRoundTrip() {
        val info = StatusInfo(true, "11:22:33:44:55:66", "Xiaomi Buds Pro")
        val decoded = Protocol.decodeStatus(Protocol.encodeStatus(info))!!
        assertTrue(decoded.holds)
        assertEquals("11:22:33:44:55:66", decoded.address)
        assertEquals("Xiaomi Buds Pro", decoded.name)
        assertFalse(Protocol.decodeStatus(Protocol.encodeStatus(StatusInfo(false, null, null)))!!.holds)
    }

    @Test fun biggestStatusReplyFitsInOneBleWrite() {
        val longName = "N".repeat(100)
        val body = Protocol.encodeStatus(StatusInfo(true, "11:22:33:44:55:66", longName))
        val bytes = Protocol.encode(Protocol.newMessage(MsgType.STATUS_REPLY, id, body), secret)
        assertTrue("size was ${bytes.size}", bytes.size <= 182) // MTU 185 - 3
    }
}