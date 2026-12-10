package com.alph7.autotyper.net

import org.json.JSONObject
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Protocol v2 cryptography (docs/remote-protocol.md), the phone's side of the Rust core's
 * `crypto.rs` and `protocol.rs`. Only platform APIs: HMAC-SHA256 for HKDF, AES-256-GCM frames,
 * P-256 ECDH. SecureChannelTest pins the same vectors as the Rust and Python tests.
 */
object SecureChannel {
    const val VERSION = 2
    const val CODE_LENGTH = 20
    const val MODE_DEVICE = "device"
    const val MODE_ENROLL = "enroll"
    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val ENROLL_SALT = "autotyper-enroll-v2".toByteArray()
    private val LABEL_C2S = "at2 c2s".toByteArray()
    private val LABEL_S2C = "at2 s2c".toByteArray()
    private val AT2 = "at2".toByteArray()
    private const val TAG_BITS = 128
    private val random = SecureRandom()

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** HKDF-SHA256 (RFC 5869), one 32-byte output block. An empty salt means 32 zero bytes. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, ikm)
        return hmac(prk, info + byteArrayOf(1))
    }

    /** The code as typed (dashes, spaces, lowercase, I/L/O look-alikes) to its 20-character form. */
    fun canonicalCode(raw: String): String? {
        val out = StringBuilder()
        for (char in raw) {
            val c = when (val upper = char.uppercaseChar()) {
                '-', ' ' -> continue
                'I', 'L' -> '1'
                'O' -> '0'
                else -> upper
            }
            if (c !in CROCKFORD) return null
            out.append(c)
        }
        return out.toString().takeIf { it.length == CODE_LENGTH }
    }

    fun enrollSecret(canonical: String): ByteArray =
        hkdf(canonical.toByteArray(Charsets.US_ASCII), ENROLL_SALT, ByteArray(0))

    /** Changes every session, so a listener can't link one phone's sessions. */
    fun deviceTag(deviceKey: ByteArray, clientNonce: ByteArray): String =
        hex(hmac(deviceKey, clientNonce).copyOf(16))

    /** SHA-256 of `"at2"` then each field as u16 big-endian length and bytes. */
    fun transcriptHash(fields: List<ByteArray>): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(AT2)
        for (field in fields) {
            require(field.size <= 0xFFFF) { "handshake fields are short" }
            digest.update(byteArrayOf((field.size shr 8).toByte(), field.size.toByte()))
            digest.update(field)
        }
        return digest.digest()
    }

    /** (phone→PC key, PC→phone key). */
    fun sessionKeys(
        secret: ByteArray,
        ecdhShared: ByteArray,
        clientNonce: ByteArray,
        serverNonce: ByteArray,
        transcript: ByteArray,
    ): Pair<ByteArray, ByteArray> {
        val salt = clientNonce + serverNonce
        val ikm = secret + ecdhShared
        return hkdf(ikm, salt, LABEL_C2S + transcript) to hkdf(ikm, salt, LABEL_S2C + transcript)
    }

    /** `counter (u64 BE) ‖ AES-256-GCM(nonce = 0⁴ ‖ counter, aad = "at2" ‖ counter)`. */
    fun seal(key: ByteArray, counter: Long, plaintext: ByteArray): ByteArray {
        val counterBytes = longBytes(counter)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding") // a new instance per frame
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce(counterBytes)))
        cipher.updateAAD(AT2 + counterBytes)
        return counterBytes + cipher.doFinal(plaintext)
    }

    /** The plaintext, or null for a wrong counter (replay, reorder, drop) or a bad tag. */
    fun open(key: ByteArray, expectedCounter: Long, frame: ByteArray): ByteArray? {
        if (frame.size < 8 + TAG_BITS / 8) return null
        val counterBytes = frame.copyOfRange(0, 8)
        if (ByteBuffer.wrap(counterBytes).long != expectedCounter) return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce(counterBytes)))
            cipher.updateAAD(AT2 + counterBytes)
            cipher.doFinal(frame, 8, frame.size - 8)
        } catch (e: GeneralSecurityException) {
            null
        }
    }

    fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun unb64(text: String): ByteArray? = runCatching { Base64.getDecoder().decode(text) }.getOrNull()

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun longBytes(value: Long) = ByteBuffer.allocate(8).putLong(value).array()

    private fun nonce(counterBytes: ByteArray) = ByteArray(4) + counterBytes
}

/** A one-session P-256 key pair; its public key goes on the wire as SEC1 uncompressed (65 bytes). */
class Ephemeral {
    private val pair: KeyPair = KeyPairGenerator.getInstance("EC")
        .apply { initialize(ECGenParameterSpec("secp256r1")) }
        .generateKeyPair()

    val public: ByteArray = (pair.public as ECPublicKey).w.let {
        byteArrayOf(4) + fixed32(it.affineX) + fixed32(it.affineY)
    }

    /** The ECDH shared secret (the x coordinate), or null for a malformed or off-curve key. */
    fun agree(peer: ByteArray): ByteArray? {
        if (peer.size != 65 || peer[0] != 4.toByte()) return null
        val point = ECPoint(BigInteger(1, peer.copyOfRange(1, 33)), BigInteger(1, peer.copyOfRange(33, 65)))
        return try {
            val params = (pair.public as ECPublicKey).params
            val key = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, params))
            KeyAgreement.getInstance("ECDH").run {
                init(pair.private)
                doPhase(key, true)
                generateSecret()
            }
        } catch (e: GeneralSecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun fixed32(n: BigInteger): ByteArray {
        val raw = n.toByteArray() // big-endian, may carry a sign byte or be short
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32 - raw.size) + raw
        }
    }
}

/** One direction-keyed, counter-checked session. Callers serialize [seal] and [open] themselves. */
class Session(private val sendKey: ByteArray, private val recvKey: ByteArray) {
    private var sendCounter = 0L
    private var recvCounter = 0L

    fun seal(plaintext: ByteArray): ByteArray = SecureChannel.seal(sendKey, sendCounter++, plaintext)

    fun open(frame: ByteArray): ByteArray? =
        SecureChannel.open(recvKey, recvCounter, frame)?.also { recvCounter++ }
}

/** The phone's half of the handshake: send [hello], then [finish] with the PC's challenge. */
class ClientHandshake private constructor(
    private val mode: String,
    private val secret: ByteArray,
    private val clientNonce: ByteArray,
    private val tag: String,
) {
    private val ephemeral = Ephemeral()

    val hello: JSONObject
        get() = JSONObject()
            .put("v", SecureChannel.VERSION)
            .put("mode", mode)
            .put("tag", tag)
            .put("cn", SecureChannel.b64(clientNonce))
            .put("cpub", SecureChannel.b64(ephemeral.public))

    /** The session, or null if the challenge is malformed or from another PC than [expectedPcId]. */
    fun finish(challenge: JSONObject, expectedPcId: String?): Session? {
        val pcId = challenge.optString("pc_id")
        if (challenge.optInt("v") != SecureChannel.VERSION || pcId.isEmpty()) return null
        if (expectedPcId != null && expectedPcId != pcId) return null
        val serverNonce = SecureChannel.unb64(challenge.optString("sn"))?.takeIf { it.size == 32 } ?: return null
        val serverPub = SecureChannel.unb64(challenge.optString("spub")) ?: return null
        val shared = ephemeral.agree(serverPub) ?: return null
        val transcript = SecureChannel.transcriptHash(
            listOf(
                SecureChannel.VERSION.toString().toByteArray(),
                mode.toByteArray(),
                tag.toByteArray(),
                clientNonce,
                ephemeral.public,
                pcId.toByteArray(),
                serverNonce,
                serverPub,
            ),
        )
        val (c2s, s2c) = SecureChannel.sessionKeys(secret, shared, clientNonce, serverNonce, transcript)
        return Session(sendKey = c2s, recvKey = s2c)
    }

    companion object {
        fun device(deviceKey: ByteArray): ClientHandshake {
            val nonce = SecureChannel.randomBytes(32)
            return ClientHandshake(
                SecureChannel.MODE_DEVICE,
                deviceKey,
                nonce,
                SecureChannel.deviceTag(deviceKey, nonce),
            )
        }

        fun enroll(canonicalCode: String) = ClientHandshake(
            SecureChannel.MODE_ENROLL,
            SecureChannel.enrollSecret(canonicalCode),
            SecureChannel.randomBytes(32),
            SecureChannel.MODE_ENROLL,
        )
    }
}
