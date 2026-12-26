package com.ricky.mapsinstinct

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Golden test for the phone -> watch wire format (issue #40).
 *
 * protocol/payload-v3-golden.txt at the repository root pins one
 * fixed transfer: 120 route points, 5 roads (200 road points),
 * TRAIL_RUN, split into 2 chunks. This test asserts the encoder
 * reproduces those chunk ints exactly for the documented input
 * geometry; the watch Run No Evil tests feed the same ints (via
 * the generated watch/source/PayloadGoldenFixture.mc) to
 * RouteReceiver and assert the reassembled route, roads and
 * activity code. A format drift on either side therefore fails
 * at least one suite instead of passing both.
 *
 * Regenerate the fixture with protocol/generate_payload_golden.py
 * (see protocol/README.md); never edit the ints by hand.
 */
class RoutePayloadGoldenTest {

    private data class GoldenFixture(
        val metadata: Map<String, Int>,
        val chunks: List<List<Int>>,
    )

    private fun loadFixture(): GoldenFixture {
        // Gradle runs unit tests from android/app, but walk up so
        // the test also works from android/ or the repository root.
        val workingDir = System.getProperty("user.dir") ?: "."
        var dir: File? = File(workingDir)
        var fixtureFile: File? = null
        while (dir != null && fixtureFile == null) {
            val candidate = File(dir, "protocol/payload-v3-golden.txt")
            if (candidate.isFile) {
                fixtureFile = candidate
            } else {
                dir = dir.parentFile
            }
        }
        if (fixtureFile == null) {
            fail("protocol/payload-v3-golden.txt not found above " +
                workingDir)
        }
        val metadata = mutableMapOf<String, Int>()
        val chunks = mutableListOf<List<Int>>()
        fixtureFile!!.readLines().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.isEmpty() || line.startsWith("#") -> Unit
                line.startsWith("chunk ") -> {
                    val ints = line.substringAfter(":").trim()
                        .split(Regex("\\s+")).map { it.toInt() }
                    chunks.add(ints)
                }
                else -> {
                    val parts = line.split(Regex("\\s+"))
                    metadata[parts[0]] = parts[1].toInt()
                }
            }
        }
        return GoldenFixture(metadata, chunks)
    }

    // Input geometry documented in the fixture header and mirrored
    // in protocol/generate_payload_golden.py. Keep the arithmetic
    // in the same order in both places so the doubles match.
    private fun goldenRoutePoints(): List<GeoPoint> =
        (0 until 120).map { i ->
            GeoPoint(
                35.7638 + i * 0.0001 + ((i * 7) % 5) * 0.00001,
                139.8698 + i * 0.00012 + ((i * 3) % 4) * 0.00001,
            )
        }

    private fun goldenRoads(): List<RoadWay> =
        listOf(40, 37, 42, 35, 46).mapIndexed { r, length ->
            RoadWay(
                "residential",
                (0 until length).map { j ->
                    GeoPoint(
                        35.7638 - 0.002 + r * 0.001 + j * 0.00012,
                        139.8698 - 0.0015 + r * 0.0007 + j * 0.00005 -
                            (j % 4) * 0.00001,
                    )
                },
            )
        }

    @Test
    fun encoderReproducesGoldenChunksExactly() {
        val fixture = loadFixture()
        val routePoints = goldenRoutePoints()
        val encoded = RoutePayload.encode(
            Route(routePoints, distanceMeters = 5_432.1,
                durationSeconds = 3_600.0),
            routePoints,
            goldenRoads(),
            transferId = fixture.metadata.getValue("transferId"),
            activityType = ActivityType.fromCode(
                fixture.metadata.getValue("activityCode"),
            ),
        )

        assertEquals(ActivityType.TRAIL_RUN, encoded.activityType)
        assertEquals(
            fixture.metadata.getValue("routePointCount"),
            encoded.routePointCount,
        )
        assertEquals(
            fixture.metadata.getValue("roadCount"), encoded.roadCount,
        )
        assertEquals(
            fixture.metadata.getValue("roadPointCount"),
            encoded.roadPointCount,
        )
        assertEquals(
            fixture.metadata.getValue("totalInts"), encoded.totalInts,
        )
        // The whole point of the fixture: every chunk int, headers
        // included, matches what the watch tests feed RouteReceiver.
        assertEquals(fixture.chunks, encoded.chunks)
    }

    @Test
    fun goldenFixtureIsInternallyConsistent() {
        val fixture = loadFixture()
        val metadata = fixture.metadata
        // Road-only fixture stays protocol v3 (#112: v4 is layers only).
        assertEquals(
            RoutePayload.ROAD_ONLY_VERSION,
            metadata.getValue("version"),
        )
        assertEquals(
            metadata.getValue("chunkCount"), fixture.chunks.size,
        )

        val stream = mutableListOf<Int>()
        fixture.chunks.forEachIndexed { index, chunk ->
            // Chunk header: version, transferId, chunkIndex,
            // totalChunks, totalInts, activityCode.
            assertEquals(
                listOf(
                    metadata.getValue("version"),
                    metadata.getValue("transferId"),
                    index,
                    metadata.getValue("chunkCount"),
                    metadata.getValue("totalInts"),
                    metadata.getValue("activityCode"),
                ),
                chunk.take(6),
            )
            assertTrue(chunk.size - 6 <= RoutePayload.CHUNK_INTS)
            stream.addAll(chunk.drop(6))
        }
        assertEquals(metadata.getValue("totalInts"), stream.size)

        // Stream header and road lengths agree with the metadata,
        // so a hand-edited fixture cannot silently contradict
        // itself (the encoder test above is the real pin).
        assertEquals(metadata.getValue("routePointCount"), stream[0])
        assertEquals(metadata.getValue("roadCount"), stream[1])
        assertEquals(metadata.getValue("roadPointCount"), stream[2])
        assertEquals(metadata.getValue("distanceMeters"), stream[3])
        val roadLengths = stream.subList(6, 6 + stream[1])
        assertEquals(stream[2], roadLengths.sum())
        assertEquals(
            RoutePayload.STREAM_HEADER_INTS + stream[1] +
                2 * (stream[0] + stream[2]),
            stream.size,
        )
    }
}
