package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Synthetic GPX fixtures only (issue #106): no real trail,
 * account or location data.
 */
class GpxParserTest {

    private fun expectFailure(gpx: String, messagePart: String) {
        try {
            GpxParser.parse(gpx)
            fail("expected parse failure containing: $messagePart")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "message '${e.message}' should contain '$messagePart'",
                e.message.orEmpty().contains(messagePart),
            )
        }
    }

    @Test
    fun trackWithWaypointsParsesTrackLine() {
        val route = GpxParser.parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1" creator="synthetic"
                 xmlns="http://www.topografix.com/GPX/1/1">
              <metadata><name>Synthetic &amp; Trail</name></metadata>
              <wpt lat="35.0000" lon="139.0000"><name>Trailhead</name></wpt>
              <wpt lat="35.0100" lon="139.0100"><name>Summit</name></wpt>
              <trk><name>Synthetic Trail</name><trkseg>
                <trkpt lat="35.0000" lon="139.0000"><ele>100</ele></trkpt>
                <trkpt lat="35.0050" lon="139.0040"/>
                <trkpt lat="35.0100" lon="139.0100"/>
              </trkseg></trk>
            </gpx>
            """.trimIndent(),
        )
        assertEquals(GpxSourceKind.TRACK, route.sourceKind)
        assertEquals(3, route.points.size)
        assertEquals(2, route.waypointCount)
        assertEquals(GeoPoint(35.0, 139.0), route.start)
        assertEquals(GeoPoint(35.01, 139.01), route.end)
        assertTrue(route.distanceMeters > 1_000.0)
        assertEquals("Synthetic & Trail", route.name)
    }

    @Test
    fun routePointsParseWhenNoTrack() {
        val route = GpxParser.parse(
            """
            <gpx version="1.1"><rte><name>Planned</name>
              <rtept lon='139.0000' lat='35.0000'/>
              <rtept lon='139.0020' lat='35.0010'/>
              <rtept lon='139.0040' lat='35.0030'/>
            </rte></gpx>
            """.trimIndent(),
        )
        assertEquals(GpxSourceKind.ROUTE, route.sourceKind)
        assertEquals(3, route.points.size)
        assertEquals("Planned", route.name)
    }

    @Test
    fun waypointsOnlyParseAsRouteLine() {
        val route = GpxParser.parse(
            """
            <gpx version="1.0">
              <wpt lat="35.0" lon="139.0"/>
              <wpt lat="35.002" lon="139.001"/>
            </gpx>
            """.trimIndent(),
        )
        assertEquals(GpxSourceKind.WAYPOINTS, route.sourceKind)
        assertEquals(2, route.points.size)
    }

    @Test
    fun namespacedTagsParse() {
        val route = GpxParser.parse(
            """
            <g:gpx xmlns:g="http://www.topografix.com/GPX/1/1">
              <g:trk><g:trkseg>
                <g:trkpt lat="35.0" lon="139.0"/>
                <g:trkpt lat="35.001" lon="139.001"/>
              </g:trkseg></g:trk>
            </g:gpx>
            """.trimIndent(),
        )
        assertEquals(2, route.points.size)
    }

    @Test
    fun consecutiveDuplicatesAreRemoved() {
        val route = GpxParser.parse(
            """
            <gpx><trk><trkseg>
              <trkpt lat="35.0" lon="139.0"/>
              <trkpt lat="35.0" lon="139.0"/>
              <trkpt lat="35.001" lon="139.0"/>
            </trkseg></trk></gpx>
            """.trimIndent(),
        )
        assertEquals(2, route.points.size)
    }

    @Test
    fun nonGpxFailsWithReason() {
        expectFailure("<html><body>not a route</body></html>", "not GPX")
        expectFailure("", "empty")
    }

    @Test
    fun singlePointFailsWithCounts() {
        expectFailure(
            "<gpx><wpt lat=\"35.0\" lon=\"139.0\"/></gpx>",
            "at least 2 points",
        )
    }

    @Test
    fun brokenPointFailsInsteadOfBeingSkipped() {
        expectFailure(
            """
            <gpx><trk><trkseg>
              <trkpt lat="35.0" lon="139.0"/>
              <trkpt lat="north" lon="139.001"/>
              <trkpt lat="35.002" lon="139.002"/>
            </trkseg></trk></gpx>
            """.trimIndent(),
            "missing a valid lat/lon",
        )
        expectFailure(
            """
            <gpx><trk><trkseg>
              <trkpt lat="95.0" lon="139.0"/>
              <trkpt lat="35.002" lon="139.002"/>
            </trkseg></trk></gpx>
            """.trimIndent(),
            "out of range",
        )
    }

    @Test
    fun largeTrackSimplifiesWithinBudgetKeepingEndpoints() {
        val builder = StringBuilder("<gpx><trk><trkseg>")
        val count = 20_000
        for (i in 0 until count) {
            // Synthetic zigzag so simplification has work to do.
            val lat = 35.0 + i * 0.00005
            val lon = 139.0 + (i % 2) * 0.0002 + i * 0.00001
            builder.append(
                "<trkpt lat=\"$lat\" lon=\"$lon\"/>",
            )
        }
        builder.append("</trkseg></trk></gpx>")
        val route = GpxParser.parse(builder.toString())
        assertEquals(count, route.points.size)
        val simplified = route.simplifiedForWatch()
        assertTrue(
            "simplified ${simplified.size} over budget",
            simplified.size <= GpxRoute.MAX_WATCH_POINTS,
        )
        assertEquals(route.start, simplified.first())
        assertEquals(route.end, simplified.last())
    }

    @Test
    fun simplifiedRouteEncodesThroughExistingPayload() {
        val route = GpxParser.parse(
            """
            <gpx><trk><trkseg>
              <trkpt lat="35.0000" lon="139.0000"/>
              <trkpt lat="35.0050" lon="139.0040"/>
              <trkpt lat="35.0100" lon="139.0100"/>
            </trkseg></trk></gpx>
            """.trimIndent(),
        )
        val encoded = RoutePayload.encode(
            route.toRoute(),
            route.simplifiedForWatch(),
            emptyList(),
            transferId = 106,
            activityType = ActivityType.HIKE,
        )
        assertEquals(3, encoded.routePointCount)
        assertEquals(ActivityType.HIKE, encoded.activityType)
        assertTrue(encoded.chunks.isNotEmpty())
    }
}
