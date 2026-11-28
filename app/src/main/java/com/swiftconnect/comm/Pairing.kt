package com.swiftconnect.comm

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

class PairingKeys(val privateKey: PrivateKey, val publicBytes: ByteArray)

/** Body of PAIR_REQUEST and PAIR_OFFER: a public key plus a display name. */
class Hello(val publicBytes: ByteArray, val name: String)

enum class DeclineReason(val code: Int) {
    BUSY(1), MALFORMED(2), EXPIRED(3), BAD_CONFIRM(4);

    companion object {
        fun from(code: Int) = entries.firstOrNull { it.code == code } ?: MALFORMED
    }
}

/** Pure crypto for pairing (no Android classes, so it can be unit-tested on a laptop). */
object Pairing {
    private const val PUB_LEN = 65 // 0x04 + X(32) + Y(32)
    private const val MAX_NAME_BYTES = 24

    private val ecParams: ECParameterSpec by lazy {
        val ap = AlgorithmParameters.getInstance("EC")
        ap.init(ECGenParameterSpec("secp256r1"))
        ap.getParameterSpec(ECParameterSpec::class.java)
    }

    fun generateKeys(): PairingKeys {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        val pair = gen.generateKeyPair()
        return PairingKeys(pair.private, encodePublic(pair.public as ECPublicKey))
    }

    /**
     * Shared secret = SHA-256(label + ECDH result + both public keys).
     * Returns null if the peer's public key is invalid.
     */
    fun deriveSecret(
        own: PrivateKey,
        peerPublic: ByteArray,
        initiatorPub: ByteArray,
        responderPub: ByteArray
    ): ByteArray? = try {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(own)
        ka.doPhase(decodePublic(peerPublic), true)
        val md = MessageDigest.getInstance("SHA-256")
        md.update("SwiftConnect-pair-v1".encodeToByteArray())
        md.update(ka.generateSecret())
        md.update(initiatorPub)
        md.update(responderPub)
        md.digest()
    } catch (e: Exception) {
        null
    }

    /** The 6-digit code both phones can compute from the two public keys. */
    fun code(initiatorPub: ByteArray, responderPub: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update("SwiftConnect-code-v1".encodeToByteArray())
        md.update(initiatorPub)
        md.update(responderPub)
        val d = md.digest()
        val n = ((d[0].toLong() and 0xFF) shl 24) or ((d[1].toLong() and 0xFF) shl 16) or
                ((d[2].toLong() and 0xFF) shl 8) or (d[3].toLong() and 0xFF)
        return "%06d".format(n % 1_000_000)
    }

    fun encodeHello(publicBytes: ByteArray, name: String): ByteArray {
        var n = name
        while (n.encodeToByteArray().size > MAX_NAME_BYTES) n = n.dropLast(1)
        val nameBytes = n.encodeToByteArray()
        return publicBytes + byteArrayOf(nameBytes.size.toByte()) + nameBytes
    }

    fun decodeHello(body: ByteArray): Hello? {
        if (body.size < PUB_LEN + 1) return null
        val nameLen = body[PUB_LEN].toInt() and 0xFF
        if (body.size != PUB_LEN + 1 + nameLen) return null
        val pub = body.copyOfRange(0, PUB_LEN)
        if (pub[0].toInt() != 4) return null
        return Hello(pub, body.copyOfRange(PUB_LEN + 1, body.size).decodeToString())
    }

    // ---- key encoding ----

    private fun encodePublic(k: ECPublicKey): ByteArray =
        byteArrayOf(4) + fixed32(k.w.affineX) + fixed32(k.w.affineY)

    private fun decodePublic(bytes: ByteArray): PublicKey {
        require(bytes.size == PUB_LEN && bytes[0].toInt() == 4) { "bad public key" }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), ecParams))
    }

    private fun fixed32(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return when {
            b.size == 32 -> b
            b.size == 33 && b[0].toInt() == 0 -> b.copyOfRange(1, 33)
            b.size < 32 -> ByteArray(32 - b.size) + b
            else -> error("unexpected coordinate size")
        }
    }
}