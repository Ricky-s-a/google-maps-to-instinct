package com.ricky.mapsinstinct

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * On-emulator recorded-response pipeline (issue #43): the same
 * share -> Routes -> Overpass -> payload path as the JVM
 * RecordedRoutePipelineTest, executed inside the Android runtime
 * so org.json, threading and file output behave as on a device.
 *
 * The generated chunk messages are written to the app's external
 * files directory (`payload/route-payload-chunks.jsonl`, one JSON
 * array per chunk in send order) where `adb pull` / CI artifacts
 * can pick them up for watch-simulator replay. No network, API
 * key, account or watch is used.
 */
@RunWith(AndroidJUnit4::class)
class RecordedPayloadInstrumentedTest {

    @Test
    fun recordedResponsesProducePayloadFileOnDevice() {
        val destination = DestinationExtractor.extract(SHARED_TEXT)
        assertEquals(GeoPoint(38.5, -120.2), destination)

        val route = GoogleRoutesRouter.parseResponse(ROUTES_RESPONSE_JSON)
        val simplified = PolylineSimplifier.simplify(route.points)
        assertTrue(simplified.size >= 2)

        val roadResult = OverpassRoads(
            endpoints = listOf("https://overpass.example.invalid/api/interpreter"),
            queryPoster = { _, _, _ -> OVERPASS_RESPONSE_JSON },
        ).fetchRoadsResult(simplified)
        assertNull(roadResult.failureReason)
        assertEquals(2, roadResult.roads.size)

        val encoded = RoutePayload.encode(
            route = route,
            simplified = simplified,
            roads = roadResult.roads,
            transferId = TRANSFER_ID,
            activityType = ActivityType.WALK,
        )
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
        }
        val stream = encoded.chunks.flatMap { it.drop(6) }
        assertEquals(encoded.totalInts, stream.size)
        assertEquals(12_345, stream[3])

        val context = ApplicationProvider.getApplicationContext<Context>()
        val outDir = File(context.getExternalFilesDir(null), "payload")
            .apply { mkdirs() }
        val chunksFile = File(outDir, "route-payload-chunks.jsonl")
        chunksFile.writeText(
            encoded.chunks.joinToString(separator = "\n", postfix = "\n") { chunk ->
                chunk.joinToString(prefix = "[", postfix = "]", separator = ",")
            },
        )
        assertTrue(chunksFile.absolutePath, chunksFile.length() > 0)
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
