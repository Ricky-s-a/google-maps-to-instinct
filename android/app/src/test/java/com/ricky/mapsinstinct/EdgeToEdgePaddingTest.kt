package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Test

class EdgeToEdgePaddingTest {

    @Test fun android15AddsSystemBarAndActionBarHeights() {
        // Issue #17: on Android 15+ the status text was drawn behind the
        // status bar and action bar, so both heights must be padded.
        assertEquals(
            48 + 63 + 147,
            MainActivity.edgeToEdgePaddingPx(
                basePx = 48,
                systemBarInsetPx = 63,
                actionBarHeightPx = 147,
                sdkInt = 35,
            ),
        )
        assertEquals(
            48 + 63 + 147,
            MainActivity.edgeToEdgePaddingPx(
                basePx = 48,
                systemBarInsetPx = 63,
                actionBarHeightPx = 147,
                sdkInt = 36,
            ),
        )
    }

    @Test fun belowAndroid15KeepsBasePadding() {
        // The system already reserves bar space, so no extra padding.
        assertEquals(
            48,
            MainActivity.edgeToEdgePaddingPx(
                basePx = 48,
                systemBarInsetPx = 63,
                actionBarHeightPx = 147,
                sdkInt = 34,
            ),
        )
    }

    @Test fun bottomPaddingAddsOnlyNavigationInset() {
        assertEquals(
            48 + 40,
            MainActivity.edgeToEdgePaddingPx(
                basePx = 48,
                systemBarInsetPx = 40,
                actionBarHeightPx = 0,
                sdkInt = 35,
            ),
        )
    }
}
