package com.alph7.autotyper.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class DiscoveryAndSyncTest {
    private val v4 = InetAddress.getByName("192.168.1.5")
    private val v6 = InetAddress.getByName("fe80::1")
    private fun txt(vararg pairs: Pair<String, String>) = pairs.associate { (k, v) -> k to v.toByteArray() }

    @Test
    fun aPcIsFoundByItsTxtIdAndIpv4Address() {
        assertEquals(
            FoundPc("ab12", "Desk", "192.168.1.5", 8765),
            foundPc("Desk", txt("v" to "2", "id" to "ab12"), listOf(v6, v4), 8765),
        )
    }

    @Test
    fun otherServicesAndIpv6OnlyAnswersAreIgnored() {
        assertNull(foundPc("Desk", txt("v" to "1", "id" to "ab12"), listOf(v4), 8765)) // old protocol
        assertNull(foundPc("Desk", txt("v" to "2"), listOf(v4), 8765)) // no id
        assertNull(foundPc("Desk", txt("v" to "2", "id" to "ab12"), listOf(v6), 8765)) // the PC listens on IPv4
        assertNull(foundPc("Desk", mapOf("v" to "2".toByteArray(), "id" to null), listOf(v4), 8765))
    }

    @Test
    fun autoSyncSendsEachCopyOnceAndNeverPrivateClips() {
        val gate = AutoSyncGate()
        val clip = PhoneClip("hello", sensitive = false, timestamp = 10)
        assertFalse(gate.shouldSend(returnedFromBackground = false, clip = clip)) // a dialog closing, not a return
        assertTrue(gate.shouldSend(returnedFromBackground = true, clip = clip))
        assertFalse(gate.shouldSend(returnedFromBackground = true, clip = clip)) // same copy
        assertFalse(gate.shouldSend(true, PhoneClip("secret", sensitive = true, timestamp = 11)))
        assertFalse(gate.shouldSend(true, PhoneClip("x".repeat(MAX_CLIP_BYTES + 1), false, 12)))
        assertTrue(gate.shouldSend(true, PhoneClip("next", false, 13)))
        assertFalse(gate.shouldSend(true, null))
    }
}
