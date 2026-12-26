package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutePayloadTest {

    private val origin = GeoPoint(35.7638, 139.8698)

    private fun routeOf(points: List<GeoPoint>) =
        Route(points, distanceMeters = 1_234.6, durationSeconds = 900.0)

    @Test
    fun encodesHeaderLengthsAndMeterCoordinates() {
        val routePoints = listOf(
            origin,
            GeoPoint(35.7645, 139.8712),
            GeoPoint(35.7659, 139.8718),
        )
        val roads = listOf(
            RoadWay(
                "residential",
                listOf(GeoPoint(35.7625, 139.8690), GeoPoint(35.7660, 139.8693)),
            ),
        )
        val encoded = RoutePayload.encode(
            routeOf(routePoints), routePoints, roads, 42, ActivityType.WALK,
        )

        assertEquals(1, encoded.chunks.size)
        assertEquals(ActivityType.WALK, encoded.activityType)
        val chunk = encoded.chunks[0]
        // Chunk header: version, transferId, index, totalChunks,
        // totalInts, activityCode (issue #23).
        assertEquals(
            listOf(3, 42, 0, 1, encoded.totalInts, ActivityType.WALK.code),
            chunk.take(6),
        )
        val stream = chunk.drop(6)
        assertEquals(encoded.totalInts, stream.size)
        // Stream header: route points, roads, road points, distance, origin.
        assertEquals(3, stream[0])
        assertEquals(1, stream[1])
        assertEquals(2, stream[2])
        assertEquals(1235, stream[3])
        assertEquals(35_763_800, stream[4])
        assertEquals(139_869_800, stream[5])
        // Road lengths, then route XY starting at the origin (0, 0).
        assertEquals(2, stream[6])
        assertEquals(0, stream[7])
        assertEquals(0, stream[8])
        // Second route point is north-east of the origin.
        assertTrue(stream[9] > 0)
        assertTrue(stream[10] > 0)
    }

    @Test
    fun splitsLargePayloadIntoBoundedChunks() {
        val routePoints = (0 until 200).map { i ->
            GeoPoint(35.76 + i * 0.0001, 139.87 + i * 0.0001)
        }
        val roads = (0 until 100).map { r ->
            RoadWay(
                "residential",
                (0 until 15).map { i ->
                    GeoPoint(35.76 + r * 0.0001 + i * 0.00001, 139.87 + i * 0.00001)
                },
            )
        }
        val encoded = RoutePayload.encode(
            routeOf(routePoints), routePoints, roads, 7, ActivityType.TRAIL_RUN,
        )

        assertEquals(200, encoded.routePointCount)
        assertEquals(600, encoded.roadPointCount)
        assertTrue(encoded.chunks.size > 1)
        encoded.chunks.forEachIndexed { index, chunk ->
            assertEquals(3, chunk[0])
            assertEquals(7, chunk[1])
            assertEquals(index, chunk[2])
            assertEquals(encoded.chunks.size, chunk[3])
            assertEquals(encoded.totalInts, chunk[4])
            // Every chunk carries the activity code, so a watch that
            // restarts mid-transfer still learns the type.
            assertEquals(ActivityType.TRAIL_RUN.code, chunk[5])
            assertTrue(chunk.size - 6 <= RoutePayload.CHUNK_INTS)
        }
        // Reassembling the chunk payloads reproduces the stream length.
        assertEquals(encoded.totalInts, encoded.chunks.sumOf { it.size - 6 })
    }

    @Test
    fun capsRoadsToPointBudget() {
        val routePoints = listOf(origin, GeoPoint(35.77, 139.88))
        val roads = (0 until 200).map {
            RoadWay(
                "residential",
                (0 until 15).map { i -> GeoPoint(35.76 + i * 0.0001, 139.87) },
            )
        }
        val encoded = RoutePayload.encode(
            routeOf(routePoints), routePoints, roads, 3, ActivityType.NONE,
        )
        assertTrue(encoded.roadPointCount <= RoutePayload.MAX_ROAD_POINTS)
        assertTrue(encoded.roadCount <= RoutePayload.MAX_ROADS)
    }

    @Test
    fun encodesNoRecordingAsActivityCodeZero() {
        val routePoints = listOf(origin, GeoPoint(35.77, 139.88))
        val encoded = RoutePayload.encode(
            routeOf(routePoints), routePoints, emptyList(), 5, ActivityType.NONE,
        )
        assertEquals(0, encoded.chunks[0][5])
    }

    @Test
    fun parsesWatchAck() {
        // Version 3 acknowledgement (current watch app).
        val ack = RoutePayload.parseAck(listOf(3, 42, 3, 4, 0))
        assertEquals(RoutePayload.WatchAck(42, 3, 4, false), ack)
        val done = RoutePayload.parseAck(listOf(3L, 42L, 9L, 10L, 1L))
        assertEquals(RoutePayload.WatchAck(42, 9, 10, true), done)
        // Version 1/2 acknowledgements (old watch app / in-flight
        // older transfer during an update) are still accepted.
        val old = RoutePayload.parseAck(listOf(1, 42, 3, 4, 1))
        assertEquals(RoutePayload.WatchAck(42, 3, 4, true), old)
        val old2 = RoutePayload.parseAck(listOf(2, 42, 3, 4, 0))
        assertEquals(RoutePayload.WatchAck(42, 3, 4, false), old2)
        assertNull(RoutePayload.parseAck(null))
        // Version 4 is the detailed-map layer protocol (#112).
        assertEquals(
            RoutePayload.WatchAck(42, 3, 4, false),
            RoutePayload.parseAck(listOf(4, 42, 3, 4, 0)),
        )
        assertNull(RoutePayload.parseAck(listOf(5, 42, 3, 4, 0)))
        assertNull(RoutePayload.parseAck(listOf(0, 42, 3, 4, 0)))
        assertNull(RoutePayload.parseAck(listOf("hello")))
    }

    @Test
    fun encodesSurroundingMapWithoutRoute() {
        val roads = listOf(
            RoadWay(
                "path",
                listOf(GeoPoint(35.7625, 139.8690), GeoPoint(35.7660, 139.8693)),
            ),
        )
        val encoded = RoutePayload.encodeSurroundingMap(
            origin, roads, radiusMeters = 400, transferId = 9,
        )
        assertEquals(0, encoded.routePointCount)
        assertEquals(ActivityType.NONE, encoded.activityType)
        assertEquals(0, encoded.chunks[0][5])
        val stream = encoded.chunks[0].drop(6)
        // routePoints=0, roads=1, roadPoints=2, radius=400, origin.
        assertEquals(listOf(0, 1, 2, 400, 35_763_800, 139_869_800),
            stream.take(6))
        assertEquals(encoded.totalInts, stream.size)
    }

    @Test
    fun encodesEmptySurroundingMapToClearStaleMap() {
        val encoded = RoutePayload.encodeSurroundingMap(
            origin, emptyList(), radiusMeters = 400, transferId = 10,
        )
        assertEquals(6, encoded.totalInts)
        assertEquals(1, encoded.chunks.size)
        assertEquals(listOf(0, 0, 0, 400),
            encoded.chunks[0].drop(6).take(4))
    }

}
