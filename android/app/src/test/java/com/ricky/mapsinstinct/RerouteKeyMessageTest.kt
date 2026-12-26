package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Key-provisioning message tests (issues #12, #119). Dummy
 * keys only.
 */
class RerouteKeyMessageTest {

    @Test
    fun encodesKeyAsCharacterCodesBoundToTransfer() {
        val message = RerouteKeyMessage.encode(
            42, "DUMMY-REROUTE-KEY-0123456789",
        )
        assertEquals(
            listOf(4, 1, 42) +
                "DUMMY-REROUTE-KEY-0123456789".map { it.code },
            message,
        )
    }

    @Test
    fun unusableKeysEncodeToNull() {
        // Unset, placeholder-ish, too short, bad charset and
        // bad transfer id all disable rerouting instead of
        // sending a wrong key.
        assertNull(RerouteKeyMessage.encode(42, ""))
        assertNull(RerouteKeyMessage.encode(42, "SHORT"))
        assertNull(
            RerouteKeyMessage.encode(42, "has spaces in it ok"),
        )
        assertNull(
            RerouteKeyMessage.encode(0, "DUMMY-REROUTE-KEY-0123"),
        )
        assertFalse(RerouteKeyMessage.isUsable(""))
        assertTrue(
            RerouteKeyMessage.isUsable("DUMMY-REROUTE-KEY-0123"),
        )
    }

    @Test
    fun dedicatedKeyWinsOverMainKey() {
        assertEquals(
            "DUMMY-REROUTE-KEY-0123",
            RerouteKeyMessage.resolveKey(
                "DUMMY-REROUTE-KEY-0123",
                "DUMMY-MAIN-KEY-456789",
            ),
        )
    }

    @Test
    fun unsetDedicatedKeyFallsBackToMainKey() {
        // Single-key operation until distribution (issue #146).
        assertEquals(
            "DUMMY-MAIN-KEY-456789",
            RerouteKeyMessage.resolveKey("", "DUMMY-MAIN-KEY-456789"),
        )
        assertEquals(
            "DUMMY-MAIN-KEY-456789",
            RerouteKeyMessage.resolveKey("  ", "DUMMY-MAIN-KEY-456789"),
        )
        assertEquals("", RerouteKeyMessage.resolveKey("", ""))
    }
}
