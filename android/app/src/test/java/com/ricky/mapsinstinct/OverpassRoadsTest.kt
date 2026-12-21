package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class OverpassRoadsTest {

    @Test fun boundingBoxPadsRouteExtent() {
        val route = listOf(GeoPoint(35.7600, 139.8700), GeoPoint(35.7700, 139.8800))
        val box = OverpassRoads.boundingBox(route, paddingMeters = 250.0)
        // 250 m of latitude is about 0.002246 degrees.
        assertEquals(35.7600 - 0.002246, box.south, 0.0001)
        assertEquals(35.7700 + 0.002246, box.north, 0.0001)
        assertTrue(box.west < 139.8700)
        assertTrue(box.east > 139.8800)
        // Longitude padding is wider in degrees than latitude padding in Tokyo.
        assertTrue(139.8700 - box.west > 35.7600 - box.south)
    }

    @Test fun buildQueryIsCorridorUnionOverSegmentBoxes() {
        // ~2.2 km diagonal route: split into segment boxes, one union query.
        val route = listOf(
            GeoPoint(35.7600, 139.8700),
            GeoPoint(35.7675, 139.8775),
            GeoPoint(35.7750, 139.8850),
        )
        val query = OverpassRoads.buildQuery(route)
        assertTrue(query.startsWith("[out:json][timeout:15];(way[\"highway\"~\"^("))
        assertTrue(query.endsWith(");out geom qt;"))
        // More than one segment term, each south,west,north,east.
        assertTrue(query.split("way[").size > 2)
        assertTrue(query.contains("(35.757754,139.8672"))
        // Short routes drop service/path but keep footway (issue #21).
        assertFalse(query.contains("service"))
        assertFalse(query.contains("|path"))
        assertTrue(query.contains("footway"))
        assertTrue(query.contains("residential"))
    }

    @Test fun highwayClassesByRouteLength() {
        val short = OverpassRoads.highwayClassesForRouteLength(1_000.0)
        assertTrue("residential" in short)
        assertTrue("footway" in short)
        assertFalse("service" in short)
        assertFalse("path" in short)

        val medium = OverpassRoads.highwayClassesForRouteLength(5_000.0)
        assertTrue("residential" in medium)
        assertFalse("footway" in medium)

        // Long routes still keep residential streets along the corridor;
        // the old bounding-box rule dropped them past 6 km.
        val long = OverpassRoads.highwayClassesForRouteLength(15_000.0)
        assertEquals(
            listOf(
                "motorway", "trunk", "primary", "secondary", "tertiary",
                "unclassified", "residential",
            ),
            long,
        )
    }

    @Test fun segmentBoxesSplitLongRouteAndCapCount() {
        // ~11 km straight north: about one box per kilometre.
        val route = (0..10).map { GeoPoint(35.7000 + it * 0.01, 139.8700) }
        val boxes = OverpassRoads.segmentBoxes(route)
        assertTrue(boxes.size in 8..12)
        // Corridor covers the whole route extent.
        assertTrue(boxes.first().south < 35.7000)
        assertTrue(boxes.last().north > 35.8000)
        // Consecutive boxes overlap (shared boundary point + padding).
        for (i in 1 until boxes.size) {
            assertTrue(boxes[i].south <= boxes[i - 1].north)
        }

        // ~110 km: capped at MAX_SEGMENTS union terms.
        val veryLong = (0..100).map { GeoPoint(35.0000 + it * 0.01, 139.8700) }
        assertTrue(
            OverpassRoads.segmentBoxes(veryLong).size <= OverpassRoads.MAX_SEGMENTS,
        )
    }

    @Test fun failureReasonDistinguishesTimeoutHttpAndNetwork() {
        assertEquals("timeout", OverpassRoads.failureReason(SocketTimeoutException()))
        assertEquals(
            "HTTP 502",
            OverpassRoads.failureReason(OverpassRoads.OverpassHttpException(502)),
        )
        assertEquals("network error", OverpassRoads.failureReason(IOException("boom")))
    }

    @Test fun fetchFailureIsReportedNotSwallowed() {
        // Nothing listens on 127.0.0.1:1, so every endpoint fails fast.
        val result = OverpassRoads(
            endpoints = listOf("http://127.0.0.1:1/a", "http://127.0.0.1:1/b"),
        ).fetchRoadsResult(listOf(GeoPoint(35.76, 139.87), GeoPoint(35.77, 139.88)))
        assertEquals(emptyList<RoadWay>(), result.roads)
        assertEquals("network error", result.failureReason)
    }

    @Test fun underlayStatusDistinguishesFetchedEmptyAndFailed() {
        assertEquals("12 roads (340 points)", underlayStatus(12, 340, null))
        assertEquals("no roads found nearby", underlayStatus(0, 0, null))
        assertEquals("no road underlay: timeout", underlayStatus(0, 0, "timeout"))
        assertEquals("no road underlay: HTTP 502", underlayStatus(0, 0, "HTTP 502"))
    }

    @Test fun parseResponseReadsWayGeometryAndSkipsOtherElements() {
        val json = """
            {"version":0.6,"elements":[
              {"type":"node","id":1,"lat":35.76,"lon":139.87},
              {"type":"way","id":2,"tags":{"highway":"residential"},
               "geometry":[{"lat":35.7600,"lon":139.8700},
                           {"lat":35.7610,"lon":139.8710},
                           {"lat":35.7620,"lon":139.8700}]},
              {"type":"way","id":3,"tags":{"highway":"primary"},
               "geometry":[{"lat":35.7630,"lon":139.8720},
                           {"lat":35.7640,"lon":139.8730}]},
              {"type":"way","id":4,"tags":{"highway":"footway"},
               "geometry":[{"lat":35.7650,"lon":139.8740}]},
              {"type":"way","id":5,"tags":{"highway":"path"}}
            ]}
        """.trimIndent()
        val roads = OverpassRoads.parseResponse(json)
        assertEquals(2, roads.size)
        assertEquals("residential", roads[0].highway)
        assertEquals(3, roads[0].points.size)
        assertEquals(GeoPoint(35.7600, 139.8700), roads[0].points[0])
        assertEquals("primary", roads[1].highway)
        assertEquals(2, roads[1].points.size)
    }

    @Test fun parseResponseWithoutElementsIsEmpty() {
        assertEquals(emptyList<RoadWay>(), OverpassRoads.parseResponse("""{"elements":[]}"""))
        assertEquals(emptyList<RoadWay>(), OverpassRoads.parseResponse("""{}"""))
    }

    @Test fun simplifyRoadsDropsCollinearPoints() {
        val straight = RoadWay(
            "residential",
            (0..10).map { GeoPoint(35.7600 + it * 0.001, 139.8700) },
        )
        val simplified = OverpassRoads.simplifyRoads(listOf(straight))
        assertEquals(1, simplified.size)
        assertEquals(2, simplified[0].points.size)
        assertEquals(straight.points.first(), simplified[0].points.first())
        assertEquals(straight.points.last(), simplified[0].points.last())
    }

    @Test fun simplifyRoadsKeepsMajorRoadsWithinPointBudget() {
        fun zigzag(highway: String, baseLat: Double): RoadWay = RoadWay(
            highway,
            (0..19).map {
                GeoPoint(baseLat + it * 0.001, 139.8700 + if (it % 2 == 0) 0.0 else 0.001)
            },
        )
        // Minor roads listed first; the primary road must still survive.
        val roads = listOf(
            zigzag("footway", 35.760),
            zigzag("residential", 35.790),
            zigzag("primary", 35.820),
        )
        val kept = OverpassRoads.simplifyRoads(roads, maxTotalPoints = 25)
        assertTrue(kept.sumOf { it.points.size } <= 25)
        assertTrue(kept.any { it.highway == "primary" })
        // Original response order is preserved among the kept roads.
        assertEquals(kept.map { it.highway }.sortedBy { roads.indexOfFirst { r -> r.highway == it } },
            kept.map { it.highway })
    }
}
