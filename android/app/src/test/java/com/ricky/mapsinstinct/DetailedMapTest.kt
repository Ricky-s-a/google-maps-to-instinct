package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp

/** Detailed-map layers, contours and protocol v4 (issue #112). */
class DetailedMapTest {

    private fun line(
        kind: LayerKind,
        points: Int,
        lat0: Double = 35.0,
    ): RoadWay = RoadWay(
        highway = if (kind == LayerKind.ROAD) "residential" else "",
        points = (0 until points).map {
            GeoPoint(lat0 + it * 0.0001, 139.0 + it * 0.0001)
        },
        kind = kind,
    )

    @Test fun selectionDefaultsToRoadsOnlyAndRoundTrips() {
        assertEquals(setOf(MapLayer.ROADS), MapLayer.decode(null))
        assertEquals(emptySet<MapLayer>(), MapLayer.decode(""))
        val selection = setOf(
            MapLayer.ROADS, MapLayer.CONTOURS, MapLayer.POINTS,
        )
        assertEquals(selection, MapLayer.decode(MapLayer.encode(selection)))
        assertEquals(
            setOf(MapLayer.ROADS),
            MapLayer.decode("ROADS,NOPE"),
        )
    }

    @Test fun budgetShares600PointsAndReturnsDrawOrder() {
        val lines = listOf(
            line(LayerKind.ROAD, 400),
            line(LayerKind.CONTOUR, 400, 35.1),
            line(LayerKind.PEAK, 1, 35.2),
            line(LayerKind.RAILWAY, 100, 35.3),
        )
        val kept = LayerBudget.apply(lines)
        assertTrue(kept.sumOf { it.points.size } <= 600)
        // Peak marker and railway survive; contours are thinned,
        // not dropped whole (long lines split before capping).
        assertTrue(kept.any { it.kind == LayerKind.PEAK })
        assertTrue(kept.any { it.kind == LayerKind.RAILWAY })
        assertTrue(kept.any { it.kind == LayerKind.CONTOUR })
        val orders = kept.map { it.kind.drawOrder }
        assertEquals(orders.sorted(), orders)
        assertTrue(kept.all { it.points.size <= 60 || it.kind.isPoint })
    }

    @Test fun deselectedLayerDisappearsFromQueryAndParse() {
        val query = OverpassRoads.buildQuery(
            listOf(GeoPoint(35.0, 139.0)),
            layers = setOf(MapLayer.ROADS, MapLayer.RAILWAY),
        )
        assertTrue(query.contains("highway"))
        assertTrue(query.contains("railway"))
        assertFalse(query.contains("waterway"))
        assertFalse(query.contains("aerialway"))

        val roadsOnly = OverpassRoads.buildQuery(
            listOf(GeoPoint(35.0, 139.0)),
        )
        assertFalse(roadsOnly.contains("railway"))
    }

    @Test fun parseClassifiesLayersAndPointNodes() {
        val json = """
            {"elements":[
              {"type":"way","tags":{"railway":"rail"},
               "geometry":[{"lat":35.0,"lon":139.0},
                           {"lat":35.001,"lon":139.001}]},
              {"type":"way","tags":{"waterway":"stream",
                                    "intermittent":"yes"},
               "geometry":[{"lat":35.0,"lon":139.0},
                           {"lat":35.001,"lon":139.0}]},
              {"type":"way","tags":{"natural":"wood"},
               "geometry":[{"lat":35.0,"lon":139.0},
                           {"lat":35.001,"lon":139.001},
                           {"lat":35.0,"lon":139.0}]},
              {"type":"node","tags":{"natural":"peak"},
               "lat":35.002,"lon":139.002},
              {"type":"node","tags":{"tourism":"alpine_hut"},
               "lat":35.003,"lon":139.003},
              {"type":"node","tags":{"amenity":"drinking_water"},
               "lat":35.004,"lon":139.004},
              {"type":"way","tags":{"building":"yes"},
               "geometry":[{"lat":35.0,"lon":139.0},
                           {"lat":35.001,"lon":139.001}]}
            ]}
        """.trimIndent()
        val parsed = OverpassRoads.parseResponse(json)
        assertEquals(
            listOf(
                LayerKind.RAILWAY, LayerKind.WATERWAY,
                LayerKind.FOREST_WATER_OUTLINE, LayerKind.PEAK,
                LayerKind.HUT, LayerKind.DRINKING_WATER,
            ),
            parsed.map { it.kind },
        )
        assertEquals(1, parsed[3].points.size)
    }

    @Test fun contourIntervalAdaptsToReliefAndExtent() {
        assertEquals(20, ContourGenerator.intervalFor(300.0, 800.0))
        assertEquals(50, ContourGenerator.intervalFor(500.0, 800.0))
        assertEquals(50, ContourGenerator.intervalFor(100.0, 1_600.0))
        assertEquals(10, ContourGenerator.intervalFor(100.0, 500.0))
    }

    @Test fun syntheticHillYieldsContoursFlatYieldsNone() {
        val size = 65
        val hill = Array(size) { y ->
            DoubleArray(size) { x ->
                val dx = (x - size / 2) * 12.5
                val dy = (y - size / 2) * 12.5
                100.0 + 300.0 * exp(-(dx * dx + dy * dy) / (2 * 200.0 * 200.0))
            }
        }
        val generated = ContourGenerator.contoursFromGrid(
            hill, 12.5, GeoPoint(35.6, 139.2), 800.0,
        )
        assertEquals(20, generated.intervalMeters)
        assertTrue(generated.lines.isNotEmpty())
        assertTrue(generated.lines.all { it.kind == LayerKind.CONTOUR })
        val points = LayerBudget.apply(generated.lines)
            .sumOf { it.points.size }
        assertTrue("contour points $points over budget", points <= 600)

        val flat = Array(9) { DoubleArray(9) { 2.0 } }
        assertTrue(
            ContourGenerator.contoursFromGrid(
                flat, 100.0, GeoPoint(35.7, 139.8), 800.0,
            ).lines.isEmpty(),
        )
    }

    @Test fun elevationPixelDecoding() {
        // GSI: 123.45 m -> 12345 = 0x003039; nodata 2^23 -> 0.
        val gsi = ContourGenerator.Companion.TileSource.GSI
        assertEquals(123.45, gsi.elevation(0xFF003039.toInt()), 0.001)
        assertEquals(0.0, gsi.elevation(0xFF800000.toInt()), 0.001)
        // Terrarium: (r*256+g+b/256)-32768; 0x808000 -> 128 m.
        val terrarium =
            ContourGenerator.Companion.TileSource.TERRARIUM
        assertEquals(128.0, terrarium.elevation(0xFF808000.toInt()), 0.01)
        assertEquals(
            ContourGenerator.Companion.TileSource.GSI,
            ContourGenerator.sourceFor(GeoPoint(35.6, 139.2)),
        )
        assertEquals(
            ContourGenerator.Companion.TileSource.TERRARIUM,
            ContourGenerator.sourceFor(GeoPoint(46.5, 8.0)),
        )
    }

    @Test fun tileFetchFailureDegradesToNoContours() {
        val generator = ContourGenerator { throw java.io.IOException("x") }
        val result = generator.fetchContours(GeoPoint(35.6, 139.2), 800.0)
        assertTrue(result.lines.isEmpty())
        assertTrue(result.failureReason!!.contains("network"))
    }

    @Test fun roadOnlyTransferStaysVersion3() {
        val route = Route(
            points = listOf(GeoPoint(35.0, 139.0), GeoPoint(35.01, 139.01)),
            distanceMeters = 1_400.0,
            durationSeconds = 900.0,
        )
        val encoded = RoutePayload.encode(
            route, route.points,
            listOf(line(LayerKind.ROAD, 3)), 7, ActivityType.NONE,
        )
        assertEquals(3, encoded.version)
        assertTrue(encoded.chunks.all { it[0] == 3 })
    }

    @Test fun layerTransferIsVersion4WithKindsAndThreeChunks() {
        val routePoints = (0 until 50).map {
            GeoPoint(35.0 + it * 0.0002, 139.0 + it * 0.0002)
        }
        val route = Route(routePoints, 1_500.0, 900.0)
        val lines = listOf(
            line(LayerKind.CONTOUR, 60, 35.1),
            line(LayerKind.ROAD, 60, 35.2),
            line(LayerKind.PEAK, 1, 35.3),
        ) + (0 until 20).map { line(LayerKind.CONTOUR, 60, 35.4 + it * 0.01) }
        val encoded = RoutePayload.encode(
            route, routePoints, lines, 8, ActivityType.NONE,
        )
        assertEquals(4, encoded.version)
        assertTrue(encoded.chunks.all { it[0] == 4 })
        assertTrue(
            "chunks ${encoded.chunks.size} over 3",
            encoded.chunks.size <= 3,
        )
        // Reassemble the stream and check the kind array.
        val stream = encoded.chunks.flatMap { it.drop(6) }
        val roadCount = stream[1]
        val kinds = stream.subList(6 + roadCount, 6 + 2 * roadCount)
        assertTrue(kinds.contains(LayerKind.CONTOUR.code))
        assertTrue(kinds.contains(LayerKind.PEAK.code))
        assertEquals(
            stream.size,
            6 + 2 * roadCount + 2 * (stream[0] + stream[2]),
        )
        // A version 4 acknowledgement parses.
        assertEquals(
            8,
            RoutePayload.parseAck(listOf(4, 8, 0, 1, 0))?.transferId,
        )
        // Version 5 is the underlay follow-up (#65); 6 is unknown.
        assertEquals(
            8,
            RoutePayload.parseAck(listOf(5, 8, 0, 1, 0))?.transferId,
        )
        assertNull(RoutePayload.parseAck(listOf(6, 8, 0, 1, 0)))
    }

    @Test fun attributionCoversAllSources() {
        val text = MapAttribution.TEXT
        assertTrue(text.contains("OpenStreetMap"))
        assertTrue(text.contains("ODbL"))
        assertTrue(text.contains("Geospatial Information Authority"))
        assertTrue(text.contains("Terrain Tiles"))
        assertTrue(text.contains("Google"))
    }
}
