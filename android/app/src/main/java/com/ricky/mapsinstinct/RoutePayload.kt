package com.ricky.mapsinstinct

import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Wire format for phone -> watch route transfer (protocol version 3).
 *
 * Coordinates travel as integer meters east/north of the route start
 * (the origin), which keeps every value a plain Int and lets the watch
 * draw and detect turns without floating-point lat/lon math. The full
 * payload is one flat Int stream:
 *
 *   [routePointCount, roadCount, roadPointCount, distanceMeters,
 *    originLatMicrodegrees, originLonMicrodegrees,
 *    roadLengths..., routeXY..., roadXY...]
 *
 * The stream is split into chunks of at most [CHUNK_INTS] ints. Each
 * chunk message is:
 *
 *   [version, transferId, chunkIndex, totalChunks, totalInts,
 *    activityCode, ints...]
 *
 * routePointCount == 0 is a route-less surrounding map
 * (issue #107, see [encodeSurroundingMap]): the origin is the
 * map center, distanceMeters carries the coverage radius, and
 * activityCode is always 0. An older watch app rejects such a
 * stream, so the watch must be updated first, as with version 3.
 *
 * activityCode (issue #23) is the [ActivityType.code] the watch
 * records as a FIT activity while navigating, or 0 for no recording.
 * It rides in every chunk header, so the watch knows the type even
 * if it restarts mid-transfer and asks for a re-send from chunk 0.
 *
 * Compatibility: version 1 chunks had a 5-int header without
 * activityCode and 240-int chunks; version 2 added activityCode,
 * still 240-int chunks. Version 3 doubles the chunk size to
 * [CHUNK_INTS] ints (issue #47: on a real watch each chunk took
 * ~3.6 s of Garmin Connect Mobile round-trip, so halving the chunk
 * count is the cheapest speedup). A version 3 watch accepts all
 * three (version 1 means no recording, because the old phone app
 * never asked) and echoes the received version in
 * acknowledgements; [parseAck] accepts all three. An older watch
 * rejects version 3 chunks (its chunk-count check fails), so the
 * watch app must be updated before (or together with) this phone
 * app.
 *
 * The watch acknowledges every chunk with:
 *
 *   [version, transferId, chunkIndex, nextExpectedIndex, complete]
 *
 * where complete is 1 on the final acknowledgement and
 * nextExpectedIndex is -1 if the assembled stream failed validation.
 * Acknowledgements are only a bonus signal (issue #24): Garmin
 * Connect Mobile may never deliver them to the phone, so the sender
 * pipelines chunks with pacing and treats mailbox delivery of
 * every chunk as success (see TransferSequencer). The watch
 * buffers out-of-order chunks and deduplicates by index, so
 * pipelining and re-sends are harmless (issue #47).
 */
object RoutePayload {
    const val VERSION = 3

    /** Oldest chunk/acknowledgement version [parseAck] accepts. */
    const val MIN_SUPPORTED_VERSION = 1

    /**
     * Payload ints per chunk message, excluding the 6-int header.
     * Was 240 in protocol versions 1-2; doubled in version 3
     * (issue #47). The watch derives the expected chunk size from
     * the version, so old phone apps keep working.
     */
    const val CHUNK_INTS = 480

    /** Stream header ints before the road lengths. */
    const val STREAM_HEADER_INTS = 6

    // Watch-side caps (Instinct 2X watch apps get 96 KB). The route is
    // normally simplified to at most 200 points and the road underlay
    // to at most 600 (issue #47); these caps only guard pathological inputs.
    const val MAX_ROUTE_POINTS = 500
    const val MAX_ROAD_POINTS = 600
    const val MAX_ROADS = 750

    private const val METERS_PER_DEG_LAT = 111_320.0

    data class EncodedTransfer(
        val transferId: Int,
        val chunks: List<List<Int>>,
        val routePointCount: Int,
        val roadCount: Int,
        val roadPointCount: Int,
        val totalInts: Int,
        val activityType: ActivityType,
    )

    data class WatchAck(
        val transferId: Int,
        val chunkIndex: Int,
        val nextExpectedIndex: Int,
        val complete: Boolean,
    )

    fun encode(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        transferId: Int,
        activityType: ActivityType,
    ): EncodedTransfer {
        require(simplified.size >= 2) { "route needs at least 2 points" }
        val routePoints = capRoutePoints(simplified)
        return encodeStream(
            origin = routePoints.first(),
            routePoints = routePoints,
            distanceMeters = route.distanceMeters.roundToInt()
                .coerceAtLeast(0),
            roads = roads,
            transferId = transferId,
            activityType = activityType,
        )
    }

    /**
     * Encodes a route-less surrounding map (issue #107): roads
     * around [center] with no route line, no destination and no
     * recording. distanceMeters carries [radiusMeters] (the
     * fetched coverage radius) so the watch can mark the map
     * OUT OF MAP once the position leaves it. Empty [roads] is
     * valid and clears a stale map after a failed fetch.
     */
    fun encodeSurroundingMap(
        center: GeoPoint,
        roads: List<RoadWay>,
        radiusMeters: Int,
        transferId: Int,
    ): EncodedTransfer {
        require(radiusMeters > 0) { "radius must be positive" }
        return encodeStream(
            origin = center,
            routePoints = emptyList(),
            distanceMeters = radiusMeters,
            roads = roads,
            transferId = transferId,
            activityType = ActivityType.NONE,
        )
    }

    private fun encodeStream(
        origin: GeoPoint,
        routePoints: List<GeoPoint>,
        distanceMeters: Int,
        roads: List<RoadWay>,
        transferId: Int,
        activityType: ActivityType,
    ): EncodedTransfer {
        require(transferId > 0) { "transferId must be positive: $transferId" }
        val keptRoads = capRoads(roads)
        val metersPerDegLon = METERS_PER_DEG_LAT *
            cos(Math.toRadians(origin.lat)).coerceAtLeast(0.01)

        fun xMeters(point: GeoPoint): Int =
            ((point.lon - origin.lon) * metersPerDegLon).roundToInt()

        fun yMeters(point: GeoPoint): Int =
            ((point.lat - origin.lat) * METERS_PER_DEG_LAT).roundToInt()

        val roadPointCount = keptRoads.sumOf { it.points.size }
        val stream = ArrayList<Int>(
            STREAM_HEADER_INTS + keptRoads.size +
                2 * (routePoints.size + roadPointCount),
        )
        stream.add(routePoints.size)
        stream.add(keptRoads.size)
        stream.add(roadPointCount)
        stream.add(distanceMeters)
        stream.add((origin.lat * 1_000_000).roundToInt())
        stream.add((origin.lon * 1_000_000).roundToInt())
        keptRoads.forEach { stream.add(it.points.size) }
        routePoints.forEach { stream.add(xMeters(it)); stream.add(yMeters(it)) }
        keptRoads.forEach { road ->
            road.points.forEach { stream.add(xMeters(it)); stream.add(yMeters(it)) }
        }

        val totalChunks = (stream.size + CHUNK_INTS - 1) / CHUNK_INTS
        val chunks = (0 until totalChunks).map { index ->
            val from = index * CHUNK_INTS
            val to = minOf(from + CHUNK_INTS, stream.size)
            ArrayList<Int>(6 + (to - from)).apply {
                add(VERSION)
                add(transferId)
                add(index)
                add(totalChunks)
                add(stream.size)
                add(activityType.code)
                addAll(stream.subList(from, to))
            }
        }
        return EncodedTransfer(
            transferId = transferId,
            chunks = chunks,
            routePointCount = routePoints.size,
            roadCount = keptRoads.size,
            roadPointCount = roadPointCount,
            totalInts = stream.size,
            activityType = activityType,
        )
    }

    /** Parses a watch acknowledgement, or null if it is not one of ours. */
    fun parseAck(messageData: List<*>?): WatchAck? {
        if (messageData == null || messageData.size < 5) return null
        val values = messageData.take(5).map { (it as? Number)?.toInt() ?: return null }
        // The watch echoes the chunk version it received, so a
        // version 1 watch (or a version 1 transfer still in flight
        // during an update) acknowledges with version 1.
        if (values[0] !in MIN_SUPPORTED_VERSION..VERSION) return null
        return WatchAck(
            transferId = values[1],
            chunkIndex = values[2],
            nextExpectedIndex = values[3],
            complete = values[4] != 0,
        )
    }

    /** Evenly downsamples an over-long route, keeping both endpoints. */
    private fun capRoutePoints(points: List<GeoPoint>): List<GeoPoint> {
        if (points.size <= MAX_ROUTE_POINTS) return points
        return (0 until MAX_ROUTE_POINTS).map { i ->
            points[(i.toLong() * (points.size - 1) / (MAX_ROUTE_POINTS - 1)).toInt()]
        }
    }

    /** Drops whole roads from the end until the point budget fits. */
    private fun capRoads(roads: List<RoadWay>): List<RoadWay> {
        val kept = ArrayList<RoadWay>()
        var usedPoints = 0
        for (road in roads) {
            if (road.points.size < 2) continue
            if (kept.size >= MAX_ROADS) break
            if (usedPoints + road.points.size > MAX_ROAD_POINTS) continue
            kept.add(road)
            usedPoints += road.points.size
        }
        return kept
    }
}
