package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Sent-time message encoding (issue #64): the watch judges
 * route freshness from this, so unusable values must encode
 * to null (unknown-age, no auto-record) rather than to a
 * time that could look fresh.
 */
class RouteSentAtMessageTest {

    @Test
    fun encodesTypeSubtypeTransferAndEpochSeconds() {
        assertEquals(
            listOf(5, 1, 42, 1_700_000_000),
            RouteSentAtMessage.encode(42, 1_700_000_000L),
        )
    }

    @Test
    fun rejectsUnusableValues() {
        assertNull(RouteSentAtMessage.encode(0, 1_700_000_000L))
        assertNull(RouteSentAtMessage.encode(-1, 1_700_000_000L))
        assertNull(RouteSentAtMessage.encode(42, 0L))
        assertNull(RouteSentAtMessage.encode(42, -1L))
        assertNull(
            RouteSentAtMessage.encode(42, Int.MAX_VALUE + 1L),
        )
    }
}
