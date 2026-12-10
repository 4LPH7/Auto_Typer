package com.alph7.autotyper.net

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SecureChannelTest {
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun hex(b: ByteArray) = SecureChannel.hex(b)
    private val key = ByteArray(32) { it.toByte() }
    private val cn = ByteArray(32) { 2 }
    private val sn = ByteArray(32) { 3 }

    @Test
    fun hkdfMatchesRfc5869Case1() {
        val okm = SecureChannel.hkdf(
            ikm = ByteArray(22) { 0x0b },
            salt = ByteArray(13) { it.toByte() },
            info = ByteArray(10) { (0xf0 + it).toByte() },
        )
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf", hex(okm))
    }

    // The same vectors are pinned in rust/core/src/crypto.rs and computed by tests/v2_client.py.
    @Test
    fun sharedVectorsMatchRustAndPython() {
        assertEquals(
            "2e400a91b33d4a84e3fa236e57662c84c0c4652af956f32d9ae05520077b7034",
            hex(SecureChannel.enrollSecret("0123456789ABCDEFGHJK")),
        )
        assertEquals("591e135c72153a8234a6530701e17242", SecureChannel.deviceTag(key, cn))
        val fields = listOf("2", "device", "tag").map { it.toByteArray() } +
            listOf(cn, "\u0004pub".toByteArray(), "pc-1".toByteArray(), sn, "\u0004spub".toByteArray())
        assertEquals(
            "1b1aad210bfd485032385e47e900d7c9603818eb03110bd1d45615ee78deae7c",
            hex(SecureChannel.transcriptHash(fields)),
        )
        val (c2s, s2c) = SecureChannel.sessionKeys(key, ByteArray(32) { 1 }, cn, sn, ByteArray(32) { 4 })
        assertEquals("975fdaec5fd7afce725fd2d7bb38dda0bdf4d85141fbf9931d92ec791747bb0c", hex(c2s))
        assertEquals("47572270b6c9c06ca8a934ba57e3b57d1efd90f6ce008b3c1fa11ff6911ac65a", hex(s2c))
        assertEquals(
            "0000000000000005f0c4ae0eac0ec4a9676e9c16d1d57d6e55c75fc607",
            hex(SecureChannel.seal(key, 5, "hello".toByteArray())),
        )
    }

    @Test
    fun framesOpenOnlyInOrderAndUntampered() {
        val frame = SecureChannel.seal(key, 0, "hi".toByteArray())
        assertArrayEquals("hi".toByteArray(), SecureChannel.open(key, 0, frame))
        assertNull(SecureChannel.open(key, 1, frame)) // replayed
        val tampered = frame.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertNull(SecureChannel.open(key, 0, tampered))
        assertNull(SecureChannel.open(ByteArray(32), 0, frame))
    }

    @Test
    fun canonicalCodeForgivesTypingSlips() {
        assertEquals("0123456789ABCDEFGHJK", SecureChannel.canonicalCode("o1234-56789 abcde-fghjk"))
        assertEquals("1100000000000000000K", SecureChannel.canonicalCode("IL000-00000-00000-0000k"))
        assertNull(SecureChannel.canonicalCode("0123456789ABCDEFGHJ")) // short
        assertNull(SecureChannel.canonicalCode("0123456789ABCDEFGHJU")) // U isn't Crockford
    }

    @Test
    fun ephemeralKeysAgree() {
        val a = Ephemeral()
        val b = Ephemeral()
        assertEquals(65, a.public.size)
        assertArrayEquals(a.agree(b.public), b.agree(a.public))
        assertNull(a.agree(ByteArray(65)))
    }

    @Test
    fun handshakeGivesTheSameKeysAsThePc() {
        val client = ClientHandshake.device(key)
        val hello = client.hello
        // The PC's side, written out with the same primitives.
        val server = Ephemeral()
        val cpub = SecureChannel.unb64(hello.getString("cpub"))!!
        val clientNonce = SecureChannel.unb64(hello.getString("cn"))!!
        assertEquals(SecureChannel.deviceTag(key, clientNonce), hello.getString("tag"))
        val serverNonce = SecureChannel.randomBytes(32)
        val transcript = SecureChannel.transcriptHash(
            listOf(
                "2".toByteArray(), "device".toByteArray(), hello.getString("tag").toByteArray(),
                clientNonce, cpub, "pc-1".toByteArray(), serverNonce, server.public,
            ),
        )
        val (c2s, s2c) = SecureChannel.sessionKeys(key, server.agree(cpub)!!, clientNonce, serverNonce, transcript)
        val challenge = JSONObject()
            .put("v", 2)
            .put("pc_id", "pc-1")
            .put("sn", SecureChannel.b64(serverNonce))
            .put("spub", SecureChannel.b64(server.public))

        assertNull(ClientHandshake.device(key).finish(challenge, "pc-other"))
        val session = client.finish(challenge, "pc-1")
        assertNotNull(session)
        val auth = session!!.seal("auth".toByteArray())
        assertArrayEquals("auth".toByteArray(), SecureChannel.open(c2s, 0, auth))
        val welcome = SecureChannel.seal(s2c, 0, "welcome".toByteArray())
        assertArrayEquals("welcome".toByteArray(), session.open(welcome))
        assertNull(session.open(welcome)) // replay
    }
}
