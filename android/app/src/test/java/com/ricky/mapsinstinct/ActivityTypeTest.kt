package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityTypeTest {

    @Test
    fun codesAreUniqueAndStable() {
        // Wire codes shared with ActivityRecorder.mc on the watch;
        // renumbering would break mixed old/new app versions.
        assertEquals(0, ActivityType.NONE.code)
        assertEquals(1, ActivityType.WALK.code)
        assertEquals(2, ActivityType.RUN.code)
        assertEquals(3, ActivityType.TRAIL_RUN.code)
        assertEquals(4, ActivityType.HIKE.code)
        assertEquals(5, ActivityType.MOUNTAINEERING.code)
        assertEquals(6, ActivityType.CYCLING.code)
        assertEquals(7, ActivityType.MOTORBIKE.code)
        assertEquals(
            ActivityType.entries.size,
            ActivityType.entries.map { it.code }.toSet().size,
        )
    }

    @Test
    fun defaultIsWalk() {
        assertEquals(ActivityType.WALK, ActivityType.DEFAULT)
    }

    @Test
    fun pickerOrderStartsWithWalkAndEndsWithNoRecording() {
        assertEquals(ActivityType.WALK, ActivityType.PICKER_ORDER.first())
        assertEquals(ActivityType.NONE, ActivityType.PICKER_ORDER.last())
        assertEquals(
            ActivityType.entries.toSet(),
            ActivityType.PICKER_ORDER.toSet(),
        )
    }

    @Test
    fun fromCodeRoundTripsAndUnknownMeansNoRecording() {
        ActivityType.entries.forEach { type ->
            assertEquals(type, ActivityType.fromCode(type.code))
        }
        assertEquals(ActivityType.NONE, ActivityType.fromCode(99))
        assertEquals(ActivityType.NONE, ActivityType.fromCode(-1))
    }

    @Test
    fun cyclingUsesBicycleTravelMode() {
        assertEquals("BICYCLE", ActivityType.CYCLING.routesTravelMode)
        ActivityType.entries
            .filter { it != ActivityType.CYCLING && it != ActivityType.MOTORBIKE }
            .forEach {
                assertEquals("WALK", it.routesTravelMode)
            }
    }

    @Test
    fun motorbikeUsesDriveTravelMode() {
        // TWO_WHEELER is not offered in Japan, so motorbike routes
        // use DRIVE (issue #105); walk/cycling stay unchanged.
        assertEquals("DRIVE", ActivityType.MOTORBIKE.routesTravelMode)
        assertEquals(
            listOf(
                ActivityType.WALK, ActivityType.RUN, ActivityType.TRAIL_RUN,
                ActivityType.HIKE, ActivityType.MOUNTAINEERING,
                ActivityType.CYCLING, ActivityType.MOTORBIKE,
                ActivityType.NONE,
            ),
            ActivityType.PICKER_ORDER,
        )
    }

    @Test
    fun recordingStatusText() {
        assertEquals("no recording", recordingStatus(ActivityType.NONE))
        assertEquals("recording: Walk", recordingStatus(ActivityType.WALK))
        assertTrue(recordingStatus(ActivityType.HIKE).contains("Hike"))
    }
}
