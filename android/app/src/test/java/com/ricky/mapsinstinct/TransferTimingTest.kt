package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferTimingTest {

    @Test fun formatsPhaseTimingsAndTotal() {
        assertEquals(
            "Timing: resolve 0.3s, route 0.8s, roads 2.1s, total 3.2s",
            formatTimingSummary(
                listOf(
                    PhaseTiming("resolve", 300),
                    PhaseTiming("route", 800),
                    PhaseTiming("roads", 2_100),
                ),
                totalMs = 3_200,
            ),
        )
    }

    @Test fun negativeElapsedClampsToZero() {
        assertEquals("0.0s", formatSeconds(-500))
    }
}
