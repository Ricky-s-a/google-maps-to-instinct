package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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

    @Test fun buildQueryUsesSouthWestNorthEastOrder() {
        val box = BoundingBox(south = 35.76, west = 139.86, north = 35.77, east = 139.88)
        val query = OverpassRoads.buildQuery(box)
        assertTrue(query.startsWith("[out:json][timeout:25];way[\"highway\"~\"^("))
        assertTrue(query.contains("](35.760000,139.860000,35.770000,139.880000);out geom;"))
    }

    @Test fun smallBoxRequestsWalkableWaysLargeBoxOnlyMajorRoads() {
        val small = BoundingBox(south = 35.760, west = 139.870, north = 35.765, east = 139.875)
        val smallClasses = OverpassRoads.highwayClassesFor(small)
        assertTrue("residential" in smallClasses)
        assertTrue("footway" in smallClasses)

        // Roughly 11 km tall: only major roads, no residential/footway flood.
        val large = BoundingBox(south = 35.70, west = 139.80, north = 35.80, east = 139.90)
        val largeClasses = OverpassRoads.highwayClassesFor(large)
        assertEquals(
            listOf("motorway", "trunk", "primary", "secondary", "tertiary"),
            largeClasses,
        )
        assertFalse(OverpassRoads.buildQuery(large).contains("residential"))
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
