package com.alph7.autotyper.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairedPcsTest {
    /** Stands in for the Android Keystore, which unit tests can't reach. */
    private val fake = object : KeyWrapper {
        override fun wrap(plain: ByteArray) = WrappedKey(byteArrayOf(9), plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray())
        override fun unwrap(wrapped: WrappedKey) =
            if (wrapped.iv.contentEquals(byteArrayOf(9))) wrapped.blob.map { (it.toInt() xor 0x5a).toByte() }.toByteArray() else null
    }
    private val key = ByteArray(32) { it.toByte() }
    private val pc = PairedPc("pc-1", "Desk", "192.168.1.5", 8765, "dev-1", key)

    @Test
    fun savedPcsComeBackWithTheirWrappedKeys() {
        val json = PairedPcsCodec.encode(listOf(pc), mapOf("pc-1" to fake.wrap(key)))
        assertFalse("the key is never stored as is", json.contains(com.alph7.autotyper.net.SecureChannel.b64(key)))
        val (saved, wrapped) = PairedPcsCodec.decode(json).single()
        assertEquals(listOf("pc-1", "Desk", "192.168.1.5", "dev-1"), listOf(saved.pcId, saved.name, saved.host, saved.deviceId))
        assertEquals(8765, saved.port)
        assertArrayEquals(key, fake.unwrap(wrapped))
    }

    @Test
    fun malformedEntriesAreDropped() {
        assertTrue(PairedPcsCodec.decode(null).isEmpty())
        assertTrue(PairedPcsCodec.decode("not json").isEmpty())
        assertTrue(PairedPcsCodec.decode("""[{"pc_id":"x","iv":"AA==","key":"%%"}, {"iv":"AA==","key":"AA=="}]""").isEmpty())
    }

    @Test
    fun aPcWhoseKeyCantBeReadNeedsPairingAgain() {
        assertFalse(PairedPc("pc-1", "Desk", "h", 1, "d", null).usable)
        assertTrue(pc.usable)
        assertEquals("10.0.0.2:9000", pc.withAddress("10.0.0.2", 9000).address)
    }
}
