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
        // sending a wrong key. There is no fallback to the
        // companion's main API key.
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
}
