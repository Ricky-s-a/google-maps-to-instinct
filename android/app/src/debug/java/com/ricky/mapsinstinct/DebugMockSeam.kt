package com.ricky.mapsinstinct

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.garmin.android.connectiq.ConnectIQ
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Debug-build mock injection seam (issue #100).
 *
 * This file lives in the debug source set only; the release
 * source set has a stub with the same API that never injects.
 * Nothing here -- extra keys, recorded-response handling, the
 * file sender -- is compiled into a release build. CI verifies
 * that by scanning the release dex for these strings.
 *
 * Injection is opt-in per share intent and needs the explicit
 * enabled extra, so a stray extra on a normal share cannot
 * silently reroute a send:
 *
 *   adb shell am start -a android.intent.action.SEND \
 *     -t text/plain --es android.intent.extra.TEXT '<shared>' \
 *     --ez com.ricky.mapsinstinct.mock.ENABLED true \
 *     --ed com.ricky.mapsinstinct.mock.ORIGIN_LAT 38.4 \
 *     --ed com.ricky.mapsinstinct.mock.ORIGIN_LON -120.3 \
 *     --es com.ricky.mapsinstinct.mock.ROUTES_JSON '<json>' \
 *     --es com.ricky.mapsinstinct.mock.OVERPASS_JSON '<json>' \
 *     --es com.ricky.mapsinstinct.mock.TRANSPORT file \
 *     -n com.ricky.mapsinstinct/.MainActivity
 *
 * TRANSPORT is "file" (default: write the generated chunks to
 * external files payload/route-payload-chunks.jsonl for replay
 * into the watch simulator) or "tethered" (send through
 * IQConnectType.TETHERED, which talks to the Connect IQ
 * simulator over `adb forward tcp:7381 tcp:7381` once the
 * simulator connection is started; needs a PC emulator with
 * KVM or a real device, so it is not exercised in CI).
 *
 * Recorded responses must stay synthetic: no API key and no
 * personal location data may ride in these extras or fixtures.
 */
internal object DebugMockSeam {

    const val EXTRA_ENABLED = "com.ricky.mapsinstinct.mock.ENABLED"
    const val EXTRA_ORIGIN_LAT = "com.ricky.mapsinstinct.mock.ORIGIN_LAT"
    const val EXTRA_ORIGIN_LON = "com.ricky.mapsinstinct.mock.ORIGIN_LON"
    const val EXTRA_ROUTES_JSON = "com.ricky.mapsinstinct.mock.ROUTES_JSON"
    const val EXTRA_OVERPASS_JSON =
        "com.ricky.mapsinstinct.mock.OVERPASS_JSON"
    const val EXTRA_TRANSPORT = "com.ricky.mapsinstinct.mock.TRANSPORT"
    const val EXTRA_PLACES_JSON = "com.ricky.mapsinstinct.mock.PLACES_JSON"
    const val EXTRA_ROUTES_JSON_BICYCLE =
        "com.ricky.mapsinstinct.mock.ROUTES_JSON_BICYCLE"
    const val EXTRA_ROUTES_JSON_DRIVE =
        "com.ricky.mapsinstinct.mock.ROUTES_JSON_DRIVE"

    fun fromIntent(intent: Intent?): MockInjection? {
        if (intent == null || !intent.getBooleanExtra(EXTRA_ENABLED, false)) {
            return null
        }
        val origin = if (intent.hasExtra(EXTRA_ORIGIN_LAT) &&
            intent.hasExtra(EXTRA_ORIGIN_LON)
        ) {
            val lat = intent.getDoubleExtra(EXTRA_ORIGIN_LAT, Double.NaN)
            val lon = intent.getDoubleExtra(EXTRA_ORIGIN_LON, Double.NaN)
            if (lat in -90.0..90.0 && lon in -180.0..180.0) {
                GeoPoint(lat, lon)
            } else {
                null
            }
        } else {
            null
        }
        return MockInjection(
            origin = origin,
            routesResponseJson = intent.getStringExtra(EXTRA_ROUTES_JSON)
                ?.takeIf { it.isNotBlank() },
            overpassResponseJson = intent.getStringExtra(EXTRA_OVERPASS_JSON)
                ?.takeIf { it.isNotBlank() },
            placesResponseJson = intent.getStringExtra(EXTRA_PLACES_JSON)
                ?.takeIf { it.isNotBlank() },
            routesResponseJsonByMode = buildMap {
                intent.getStringExtra(EXTRA_ROUTES_JSON_BICYCLE)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { put("BICYCLE", it) }
                intent.getStringExtra(EXTRA_ROUTES_JSON_DRIVE)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { put("DRIVE", it) }
            },
            transport = when (
                intent.getStringExtra(EXTRA_TRANSPORT)?.lowercase()
            ) {
                "tethered" -> MockTransport.TETHERED
                else -> MockTransport.FILE
            },
        )
    }

    fun createSender(
        activity: Activity,
        mock: MockInjection,
    ): GarminRouteSender = when (mock.transport) {
        MockTransport.FILE -> FileRouteSender(activity)
        MockTransport.TETHERED -> ConnectIqGarminRouteSender(
            activity,
            ConnectIQ.IQConnectType.TETHERED,
        )
    }
}

/**
 * Debug-only sender that writes the exact chunk messages the
 * phone would send to external files, one JSON array per chunk
 * in send order, instead of talking to Garmin Connect Mobile.
 * The watch simulator harness replays that file through the
 * real RouteReceiver path (tools/simulator-ui --chunks-file),
 * which is the E2E substitute until a PC emulator with KVM can
 * drive the TETHERED transport directly.
 *
 * A re-share overwrites the file with the newest transfer, the
 * same latest-wins rule the real sender applies on the watch.
 * A road-underlay follow-up (issue #65) appends its chunks after
 * the route chunks it belongs to, so replaying the file sends
 * route first and underlay second, exactly as the phone does.
 */
internal class FileRouteSender(
    private val activity: Activity,
) : GarminRouteSender {

    @Volatile
    private var cancelled = false

    override fun cancel() {
        cancelled = true
    }

    override fun send(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        underlayFailure: String?,
        activityType: ActivityType,
        priorTimings: List<PhaseTiming>,
        shareStartedAtMs: Long,
        underlayPending: Boolean,
        onComplete: ((SendCompletion) -> Unit)?,
        onResult: (String) -> Unit,
    ) {
        cancelled = false
        val transferId = nextTransferId()
        thread {
            var success = true
            val message = try {
                val encoded = RoutePayload.encode(
                    route, simplified, roads, transferId, activityType,
                )
                val outDir = File(
                    activity.getExternalFilesDir(null), "payload",
                ).apply { mkdirs() }
                val chunksFile = File(outDir, CHUNKS_FILE_NAME)
                chunksFile.writeText(
                    encoded.chunks.joinToString(
                        separator = "\n", postfix = "\n",
                    ) { chunk ->
                        chunk.joinToString(
                            prefix = "[", postfix = "]", separator = ",",
                        )
                    },
                )
                File(outDir, SUMMARY_FILE_NAME).writeText(
                    """
                    version=${encoded.version}
                    transferId=$transferId
                    activity=${encoded.activityType.name} (${encoded.activityType.code})
                    chunks=${encoded.chunks.size}
                    totalInts=${encoded.totalInts}
                    routePoints=${encoded.routePointCount}
                    roads=${encoded.roadCount}
                    roadPoints=${encoded.roadPointCount}
                    distanceMeters=${route.distanceMeters.toInt()}
                    """.trimIndent() + "\n",
                )
                "Route sent to watch (mock file): " +
                    "${encoded.chunks.size} chunks, " +
                    if (underlayPending) {
                        "road underlay pending"
                    } else {
                        underlayStatus(
                            encoded.roadCount,
                            encoded.roadPointCount,
                            underlayFailure,
                            hasLayers = encoded.hasLayers,
                        )
                    } + ", " + recordingStatus(activityType)
            } catch (e: Exception) {
                success = false
                "Error: could not write mock payload (${e.message})"
            }
            if (!cancelled) {
                Handler(Looper.getMainLooper()).post {
                    onResult(message)
                    onComplete?.invoke(SendCompletion(success, message))
                }
            }
        }
    }

    override fun sendUnderlayUpdate(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        priorTimings: List<PhaseTiming>,
        shareStartedAtMs: Long,
        onComplete: ((SendCompletion) -> Unit)?,
        onResult: (String) -> Unit,
    ) {
        cancelled = false
        val transferId = nextTransferId()
        thread {
            var success = true
            val message = try {
                val encoded = RoutePayload.encodeUnderlayUpdate(
                    route, simplified, roads, transferId,
                )
                val outDir = File(
                    activity.getExternalFilesDir(null), "payload",
                ).apply { mkdirs() }
                // Append after the route chunks: replay order is
                // route first, underlay follow-up second (#65).
                File(outDir, CHUNKS_FILE_NAME).appendText(
                    encoded.chunks.joinToString(
                        separator = "\n", postfix = "\n",
                    ) { chunk ->
                        chunk.joinToString(
                            prefix = "[", postfix = "]", separator = ",",
                        )
                    },
                )
                File(outDir, SUMMARY_FILE_NAME).appendText(
                    """
                    underlayVersion=${encoded.version}
                    underlayTransferId=$transferId
                    underlayChunks=${encoded.chunks.size}
                    underlayRoads=${encoded.roadCount}
                    underlayRoadPoints=${encoded.roadPointCount}
                    """.trimIndent() + "\n",
                )
                "Road underlay sent to watch (mock file): " +
                    "${encoded.chunks.size} chunks, " +
                    underlayStatus(
                        encoded.roadCount,
                        encoded.roadPointCount,
                        underlayFailure = null,
                        hasLayers = encoded.hasLayers,
                    )
            } catch (e: Exception) {
                success = false
                "Error: could not write mock underlay (${e.message})"
            }
            if (!cancelled) {
                Handler(Looper.getMainLooper()).post {
                    onResult(message)
                    onComplete?.invoke(SendCompletion(success, message))
                }
            }
        }
    }

    override fun sendSurroundingMap(
        center: GeoPoint,
        roads: List<RoadWay>,
        radiusMeters: Int,
        underlayFailure: String?,
        priorTimings: List<PhaseTiming>,
        shareStartedAtMs: Long,
        onComplete: ((SendCompletion) -> Unit)?,
        onResult: (String) -> Unit,
    ) {
        cancelled = false
        val transferId = nextTransferId()
        thread {
            var success = true
            val message = try {
                val encoded = RoutePayload.encodeSurroundingMap(
                    center, roads, radiusMeters, transferId,
                )
                val outDir = File(
                    activity.getExternalFilesDir(null), "payload",
                ).apply { mkdirs() }
                File(outDir, CHUNKS_FILE_NAME).writeText(
                    encoded.chunks.joinToString(
                        separator = "\n", postfix = "\n",
                    ) { chunk ->
                        chunk.joinToString(
                            prefix = "[", postfix = "]", separator = ",",
                        )
                    },
                )
                "Surrounding map sent to watch (mock file): " +
                    "${encoded.chunks.size} chunks, " +
                    underlayStatus(
                        encoded.roadCount,
                        encoded.roadPointCount,
                        underlayFailure,
                        hasLayers = encoded.hasLayers,
                    ) + ", no route, no recording"
            } catch (e: Exception) {
                success = false
                "Error: could not write mock payload (${e.message})"
            }
            if (!cancelled) {
                Handler(Looper.getMainLooper()).post {
                    onResult(message)
                    onComplete?.invoke(SendCompletion(success, message))
                }
            }
        }
    }

    companion object {
        const val CHUNKS_FILE_NAME = "route-payload-chunks.jsonl"
        const val SUMMARY_FILE_NAME = "route-payload-summary.txt"

        private val counter = AtomicInteger(0)

        /** Distinct per send, so a re-share is a new transfer. */
        private fun nextTransferId(): Int =
            ((System.currentTimeMillis() and 0x7fff_ffffL).toInt() +
                counter.incrementAndGet()).coerceAtLeast(1)
    }
}
