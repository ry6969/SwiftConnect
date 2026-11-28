package com.swiftconnect.comm

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class MsgType(val code: Int) {
    STATUS_QUERY(1), STATUS_REPLY(2), RELEASE_REQUEST(3), RELEASE_CONFIRMED(4), RELEASE_REFUSED(5),
    PAIR_REQUEST(10), PAIR_OFFER(11), PAIR_CONFIRM(12), PAIR_DONE(13), PAIR_DECLINED(14);

    val isPairing: Boolean get() = code >= 10

    companion object {
        fun from(code: Int) = entries.firstOrNull { it.code == code }
    }
}

enum class RefuseReason(val code: Int) {
    NOT_REGISTERED(1), STALE(2), BAD_SIGNATURE(3), REPLAY(4), RELEASE_FAILED(5), MALFORMED(6);

    companion object {
        fun from(code: Int) = entries.firstOrNull { it.code == code } ?: MALFORMED
    }
}

class Message(
    val type: MsgType,
    val senderId: UUID,
    val timestampMs: Long,
    val nonce: ByteArray,
    val body: ByteArray
)

/** Parsed from the wire, signature NOT yet checked. */
class ParsedMessage(val message: Message, val signedBytes: ByteArray, val tag: ByteArray)

/** What a phone says it holds. [holds] means an accessory is connected over A2DP right now. */
class StatusInfo(val holds: Boolean, val address: String?, val name: String?)

object Protocol {
    private const val VERSION = 1
    private const val HEADER = 35 // version 1 + type 1 + sender 16 + timestamp 8 + nonce 8 + bodyLen 1
    const val TAG_LEN = 16
    private const val MAX_BODY = 100
    private const val MAX_NAME_BYTES = 32
    private val random = SecureRandom()

    fun newMessage(
        type: MsgType,
        senderId: UUID,
        body: ByteArray = ByteArray(0),
        now: Long = System.currentTimeMillis()
    ): Message {
        val nonce = ByteArray(8).also { random.nextBytes(it) }
        return Message(type, senderId, now, nonce, body)
    }

    /** Signs with [secret]. With a null secret the tag is all zeros (only used for refusals). */
    fun encode(m: Message, secret: ByteArray?): ByteArray {
        require(m.body.size <= MAX_BODY) { "body too large" }
        val buf = ByteBuffer.allocate(HEADER + m.body.size + TAG_LEN)
        buf.put(VERSION.toByte())
        buf.put(m.type.code.toByte())
        buf.putLong(m.senderId.mostSignificantBits).putLong(m.senderId.leastSignificantBits)
        buf.putLong(m.timestampMs)
        buf.put(m.nonce)
        buf.put(m.body.size.toByte())
        buf.put(m.body)
        val signed = buf.array().copyOfRange(0, HEADER + m.body.size)
        buf.put(if (secret != null) hmac(secret, signed) else ByteArray(TAG_LEN))
        return buf.array()
    }

    fun decode(bytes: ByteArray): ParsedMessage? {
        if (bytes.size < HEADER + TAG_LEN) return null
        val buf = ByteBuffer.wrap(bytes)
        if (buf.get().toInt() != VERSION) return null
        val type = MsgType.from(buf.get().toInt()) ?: return null
        val sender = UUID(buf.long, buf.long)
        val ts = buf.long
        val nonce = ByteArray(8).also { buf.get(it) }
        val bodyLen = buf.get().toInt() and 0xFF
        if (bytes.size != HEADER + bodyLen + TAG_LEN) return null
        val body = ByteArray(bodyLen).also { buf.get(it) }
        val tag = ByteArray(TAG_LEN).also { buf.get(it) }
        return ParsedMessage(
            Message(type, sender, ts, nonce, body),
            bytes.copyOfRange(0, HEADER + bodyLen),
            tag
        )
    }

    fun verify(p: ParsedMessage, secret: ByteArray): Boolean =
        MessageDigest.isEqual(hmac(secret, p.signedBytes), p.tag)

    fun isUnsigned(tag: ByteArray): Boolean = tag.all { it == 0.toByte() }

    private fun hmac(secret: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(data).copyOf(TAG_LEN)
    }

    // ---- secret + body helpers ----

    fun secretFromBase64(s: String): ByteArray? =
        if (s.isBlank()) null else try { Base64.getDecoder().decode(s) } catch (e: IllegalArgumentException) { null }

    fun addressToBytes(address: String): ByteArray =
        address.split(":").map { it.toInt(16).toByte() }.toByteArray()

    fun bytesToAddress(b: ByteArray, offset: Int = 0): String =
        (0 until 6).joinToString(":") { "%02X".format(b[offset + it]) }

    fun encodeStatus(info: StatusInfo): ByteArray {
        if (!info.holds || info.address == null) return byteArrayOf(0)
        var name = info.name ?: ""
        while (name.encodeToByteArray().size > MAX_NAME_BYTES) name = name.dropLast(1)
        val nameBytes = name.encodeToByteArray()
        return byteArrayOf(1) + addressToBytes(info.address) + byteArrayOf(nameBytes.size.toByte()) + nameBytes
    }

    fun decodeStatus(body: ByteArray): StatusInfo? {
        if (body.isEmpty()) return null
        if (body[0].toInt() == 0) return StatusInfo(false, null, null)
        if (body.size < 8) return null
        val address = bytesToAddress(body, 1)
        val nameLen = body[7].toInt() and 0xFF
        if (body.size != 8 + nameLen) return null
        return StatusInfo(true, address, body.copyOfRange(8, 8 + nameLen).decodeToString())
    }
}

/** Rejects messages that are too old/new, or whose nonce was already seen inside the window. */
class ReplayGuard(private val windowMs: Long = 30_000) {
    enum class Result { OK, STALE, REPLAY }

    private val seen = HashMap<String, Long>() // sender + nonce -> timestamp

    @Synchronized
    fun check(senderId: UUID, timestampMs: Long, nonce: ByteArray, now: Long = System.currentTimeMillis()): Result {
        if (kotlin.math.abs(now - timestampMs) > windowMs) return Result.STALE
        seen.entries.removeAll { now - it.value > windowMs }
        val key = senderId.toString() + nonce.joinToString("") { "%02x".format(it) }
        if (seen.containsKey(key)) return Result.REPLAY
        seen[key] = timestampMs
        return Result.OK
    }
}