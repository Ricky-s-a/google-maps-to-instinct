package com.ricky.mapsinstinct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Recorded-response pipeline test (issue #43): shared text ->
 * destination -> Routes response -> Overpass response -> simplify ->
 * watch payload chunks, with no network, API key, Garmin Connect
 * Mobile or watch.
 *
 * The fixtures are synthetic bodies in the exact wire formats the
 * parsers consume (the Routes polyline is Google's documented
 * example). They are not captures of a real account's traffic.
 *
 * The generated chunks are also written to
 * `build/payload-fixture/route-payload-chunks.jsonl` (one JSON array
 * per chunk message, in send order) so the watch side can replay
 * the exact phone output in the Connect IQ simulator without a
 * phone. The activity-level equivalent is the debug mock seam
 * (issue #100, MockInjectionRobolectricTest); see
 * docs/android-simulator-tests.md.
 */
class RecordedRoutePipelineTest {

    @Test
    fun recordedResponsesProduceVerifiableWatchPayload() {
        val destination = DestinationExtractor.extract(SHARED_TEXT)
        assertEquals(GeoPoint(38.5, -120.2), destination)

        val route = GoogleRoutesRouter.parseResponse(ROUTES_RESPONSE_JSON)
        assertEquals(12_345.0, route.distanceMeters, 0.0)
        assertEquals(3, route.points.size)

        val simplified = PolylineSimplifier.simplify(route.points)
        assertTrue(simplified.size >= 2)

        var overpassQuery: String? = null
        val roadResult = OverpassRoads(
            endpoints = listOf("https://overpass.example.invalid/api/interpreter"),
            queryPoster = { _, query, _ ->
                overpassQuery = query
                OVERPASS_RESPONSE_JSON
            },
        ).fetchRoadsResult(simplified)
        assertNull(roadResult.failureReason)
        assertEquals(2, roadResult.roads.size)
        assertTrue(overpassQuery!!.startsWith("[out:json]"))
        assertTrue(overpassQuery!!.contains("way[\"highway\""))

        val encoded = RoutePayload.encode(
            route = route,
            simplified = simplified,
            roads = roadResult.roads,
            transferId = TRANSFER_ID,
            activityType = ActivityType.WALK,
        )

        // Chunk headers: version, transferId, index, totalChunks,
        // totalInts, activityCode (Walk = 1).
        encoded.chunks.forEachIndexed { index, chunk ->
            assertEquals(
                listOf(
                    RoutePayload.ROAD_ONLY_VERSION,
                    TRANSFER_ID,
                    index,
                    encoded.chunks.size,
                    encoded.totalInts,
                    ActivityType.WALK.code,
                ),
                chunk.subList(0, 6),
            )
            assertTrue(chunk.size <= 6 + RoutePayload.CHUNK_INTS)
        }

        // Reassembled stream header: routePointCount, roadCount,
        // roadPointCount, distanceMeters, origin lat/lon microdegrees.
        val stream = encoded.chunks.flatMap { it.drop(6) }
        assertEquals(encoded.totalInts, stream.size)
        assertEquals(encoded.routePointCount, stream[0])
        assertEquals(2, stream[1])
        assertEquals(encoded.roadPointCount, stream[2])
        assertEquals(12_345, stream[3])
        assertEquals(38_500_000, stream[4])
        assertEquals(-120_200_000, stream[5])
        assertEquals(
            RoutePayload.STREAM_HEADER_INTS + encoded.roadCount +
                2 * (encoded.routePointCount + encoded.roadPointCount),
            encoded.totalInts,
        )

        writePayloadFixture(encoded)
    }

    private fun writePayloadFixture(encoded: RoutePayload.EncodedTransfer) {
        val outDir = File("build/payload-fixture").apply { mkdirs() }
        val chunksFile = File(outDir, "route-payload-chunks.jsonl")
        chunksFile.writeText(
            encoded.chunks.joinToString(separator = "\n", postfix = "\n") { chunk ->
                chunk.joinToString(prefix = "[", postfix = "]", separator = ",")
            },
        )
        File(outDir, "route-payload-summary.txt").writeText(
            """
            version=${RoutePayload.ROAD_ONLY_VERSION}
            transferId=$TRANSFER_ID
            activity=${encoded.activityType.name} (${encoded.activityType.code})
            chunks=${encoded.chunks.size}
            totalInts=${encoded.totalInts}
            routePoints=${encoded.routePointCount}
            roads=${encoded.roadCount}
            roadPoints=${encoded.roadPointCount}
            """.trimIndent() + "\n",
        )
        assertTrue(chunksFile.length() > 0)
        assertEquals(
            encoded.chunks.size,
            chunksFile.readLines().count { it.isNotBlank() },
        )
    }

    private companion object {
        const val TRANSFER_ID = 424_242

        const val SHARED_TEXT =
            "Example Place https://www.google.com/maps/place/Example/" +
                "@38.5,-120.2,17z/data=!3d38.5!4d-120.2"

        // Google's documented encoded-polyline example:
        // (38.5, -120.2), (40.7, -120.95), (43.252, -126.453).
        const val ROUTES_RESPONSE_JSON = """
            {"routes": [{
              "distanceMeters": 12345,
              "duration": "3600s",
              "polyline": {"encodedPolyline": "_p~iF~ps|U_ulLnnqC_mqNvxq`@"}
            }]}
        """

        const val OVERPASS_RESPONSE_JSON = """
            {"version":0.6,"elements":[
              {"type":"way","id":1,"tags":{"highway":"residential"},
               "geometry":[{"lat":38.5000,"lon":-120.2000},
                           {"lat":38.5010,"lon":-120.1990},
                           {"lat":38.5020,"lon":-120.2000}]},
              {"type":"way","id":2,"tags":{"highway":"primary"},
               "geometry":[{"lat":38.5030,"lon":-120.1980},
                           {"lat":38.5040,"lon":-120.1970}]}
            ]}
        """
    }
}
