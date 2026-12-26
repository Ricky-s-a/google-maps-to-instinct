package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Synthetic fixtures only (issue #114). */
class GoToStartPlannerTest {

    private val gpx = GpxParser.parse(
        """
        <gpx><trk><name>Synthetic Trail</name><trkseg>
          <trkpt lat="35.0100" lon="139.0100"/>
          <trkpt lat="35.0150" lon="139.0140"/>
          <trkpt lat="35.0200" lon="139.0200"/>
        </trkseg></trk></gpx>
        """.trimIndent(),
    )

    @Test
    fun nearStartOmitsApproach() {
        // ~11 m from the start.
        val origin = GeoPoint(35.0101, 139.0100)
        assertTrue(GoToStartPlanner.isNearStart(origin, gpx))
        val plan = GoToStartPlanner.plan(origin, approach = null, gpx)
        assertTrue(plan.approachOmitted)
        assertEquals(0, plan.junctionIndex)
        assertEquals(gpx.start, plan.simplified.first())
        assertEquals(gpx.end, plan.simplified.last())
        assertEquals(gpx.distanceMeters, plan.route.distanceMeters, 0.001)
    }

    @Test
    fun farStartCombinesApproachAndGpxAtJunction() {
        val origin = GeoPoint(35.0000, 139.0000)
        assertFalse(GoToStartPlanner.isNearStart(origin, gpx))
        val approach = Route(
            points = listOf(
                origin,
                GeoPoint(35.0050, 139.0040),
                // Routes polyline ending slightly off the start:
                GeoPoint(35.0099, 139.0099),
            ),
            distanceMeters = 1_500.0,
            durationSeconds = 1_080.0,
        )
        val plan = GoToStartPlanner.plan(origin, approach, gpx)
        assertFalse(plan.approachOmitted)
        assertEquals(1_500.0, plan.approachDistanceMeters, 0.001)
        assertEquals(
            1_500.0 + gpx.distanceMeters,
            plan.route.distanceMeters,
            0.001,
        )
        // Junction is exactly the GPX start, once.
        assertEquals(gpx.start, plan.simplified[plan.junctionIndex])
        assertEquals(
            1,
            plan.simplified.count { it == gpx.start },
        )
        assertEquals(origin, plan.simplified.first())
        assertEquals(gpx.end, plan.simplified.last())
        assertTrue(
            plan.simplified.size <=
                GoToStartPlanner.MAX_APPROACH_POINTS +
                GoToStartPlanner.MAX_GPX_POINTS_WITH_APPROACH - 1,
        )
    }

    @Test
    fun farStartWithoutApproachFailsClosed() {
        try {
            GoToStartPlanner.plan(
                GeoPoint(35.0, 139.0),
                approach = null,
                gpx,
            )
            fail("expected failure")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                e.message.orEmpty().contains("Nothing was sent"),
            )
        }
    }

    @Test
    fun combinedPlanEncodesAsOneTransfer() {
        val origin = GeoPoint(35.0, 139.0)
        val approach = Route(
            points = listOf(origin, GeoPoint(35.005, 139.005), gpx.start),
            distanceMeters = 1_500.0,
            durationSeconds = 900.0,
        )
        val plan = GoToStartPlanner.plan(origin, approach, gpx)
        val encoded = RoutePayload.encode(
            plan.route,
            plan.simplified,
            emptyList(),
            transferId = 114,
            activityType = ActivityType.HIKE,
        )
        // One transfer, one recording start (activity code in
        // every chunk header of this single transfer).
        assertEquals(plan.simplified.size, encoded.routePointCount)
        assertTrue(
            encoded.chunks.all {
                it[5] == ActivityType.HIKE.code
            },
        )
    }
}
