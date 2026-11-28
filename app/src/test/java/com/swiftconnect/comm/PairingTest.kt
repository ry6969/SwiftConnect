package com.swiftconnect.comm

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class PairingTest {

    @Test fun bothSidesDeriveTheSameSecretAndCode() {
        val a = Pairing.generateKeys()
        val b = Pairing.generateKeys()
        val keyA = Pairing.deriveSecret(a.privateKey, b.publicBytes, a.publicBytes, b.publicBytes)!!
        val keyB = Pairing.deriveSecret(b.privateKey, a.publicBytes, a.publicBytes, b.publicBytes)!!
        assertArrayEquals(keyA, keyB)
        assertEquals(32, keyA.size)

        val code = Pairing.code(a.publicBytes, b.publicBytes)
        assertEquals(6, code.length)
        assertTrue(code.all { it.isDigit() })
    }

    @Test fun differentPeersGiveDifferentSecrets() {
        val a = Pairing.generateKeys()
        val b = Pairing.generateKeys()
        val c = Pairing.generateKeys()
        val ab = Pairing.deriveSecret(a.privateKey, b.publicBytes, a.publicBytes, b.publicBytes)!!
        val ac = Pairing.deriveSecret(a.privateKey, c.publicBytes, a.publicBytes, c.publicBytes)!!
        assertFalse(ab.contentEquals(ac))
    }

    @Test fun manInTheMiddleSeesDifferentCodes() {
        val a = Pairing.generateKeys()
        val b = Pairing.generateKeys()
        val m1 = Pairing.generateKeys() // attacker's key shown to A
        val m2 = Pairing.generateKeys() // attacker's key shown to B
        val seenByA = Pairing.code(a.publicBytes, m1.publicBytes)
        val shownOnB = Pairing.code(m2.publicBytes, b.publicBytes)
        assertNotEquals(seenByA, shownOnB) // a 1-in-a-million fluke is possible, rerun if it ever fails
    }

    @Test fun invalidPublicKeyIsRejected() {
        val a = Pairing.generateKeys()
        val garbage = ByteArray(65).also { it[0] = 4 } // point (0,0) is not on the curve
        assertNull(Pairing.deriveSecret(a.privateKey, garbage, a.publicBytes, garbage))
        assertNull(Pairing.deriveSecret(a.privateKey, ByteArray(10), a.publicBytes, ByteArray(10)))
    }

    @Test fun helloRoundTripAndLongNameIsTrimmed() {
        val k = Pairing.generateKeys()
        val hello = Pairing.decodeHello(Pairing.encodeHello(k.publicBytes, "Harry's Phone"))!!
        assertEquals("Harry's Phone", hello.name)
        assertArrayEquals(k.publicBytes, hello.publicBytes)

        val long = Pairing.decodeHello(Pairing.encodeHello(k.publicBytes, "X".repeat(100)))!!
        assertTrue(long.name.encodeToByteArray().size <= 24)
        assertNull(Pairing.decodeHello(ByteArray(20)))
    }

    @Test fun confirmSignedWithDerivedKeyVerifiesAndWrongKeyDoesNot() {
        val a = Pairing.generateKeys()
        val b = Pairing.generateKeys()
        val key = Pairing.deriveSecret(a.privateKey, b.publicBytes, a.publicBytes, b.publicBytes)!!
        val other = Pairing.deriveSecret(a.privateKey, Pairing.generateKeys().publicBytes, a.publicBytes, b.publicBytes)!!

        val bytes = Protocol.encode(Protocol.newMessage(MsgType.PAIR_CONFIRM, UUID.randomUUID()), key)
        val parsed = Protocol.decode(bytes)!!
        assertTrue(Protocol.verify(parsed, key))
        assertFalse(Protocol.verify(parsed, other))
    }

    @Test fun pairingMessagesFitInOneBleWrite() {
        val k = Pairing.generateKeys()
        val body = Pairing.encodeHello(k.publicBytes, "N".repeat(24))
        val bytes = Protocol.encode(Protocol.newMessage(MsgType.PAIR_REQUEST, UUID.randomUUID(), body), null)
        assertTrue("size was ${bytes.size}", bytes.size <= 182)
        assertNotNull(Protocol.decode(bytes))
    }
}