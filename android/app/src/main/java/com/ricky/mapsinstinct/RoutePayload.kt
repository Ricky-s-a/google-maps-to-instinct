package com.ricky.mapsinstinct

import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Wire format for phone -> watch route transfer (protocol
 * version 4; version 3 streams are still produced when no
 * detailed-map layer is present, see below). Version 5 is the
 * road-underlay follow-up of issue #65, see [encodeUnderlayUpdate].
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
 * Version 4 (issue #112) inserts one layer-kind int per line
 * after the lengths, for detailed-map layers:
 *
 *   [..., roadLengths..., roadKinds..., routeXY..., roadXY...]
 *
 * A transfer whose lines are all plain roads keeps the exact
 * version 3 stream and chunk version, so the pre-#112 display
 * and an older watch keep working unchanged; only a transfer
 * with a non-road layer uses version 4, which an older watch
 * rejects by version (update the watch first, as with v3).
 * Point markers (peak/hut/water) are 1-point lines.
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
 *
 * Version 5 (issue #65): the route is sent first without an
 * underlay so a slow or failing road fetch cannot delay it, then
 * the same route plus the fetched underlay follows as a version 5
 * transfer. Its stream always carries the version 4 layer kinds
 * (kind 0 for plain roads) so the watch parses it with the same
 * layout, and its activity code is always 0. The watch applies it
 * only when the route points are exactly the route it is already
 * showing (merging the underlay without touching navigation or
 * recording state); a follow-up for an older route is dropped.
 * An older watch rejects version 5 chunks, so the watch app must
 * be updated first, as with versions 3 and 4; the route itself
 * still arrives as a version 3 transfer either way.
 */
object RoutePayload {
    const val VERSION = 4

    /** Chunk version for road-only transfers (pre-#112 form). */
    const val ROAD_ONLY_VERSION = 3

    /** Chunk version for a road-underlay follow-up (issue #65). */
    const val UNDERLAY_UPDATE_VERSION = 5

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

    /** Default chunk cap for detailed-map transfers (#111). */
    const val MAX_LAYER_CHUNKS = 3

    private const val METERS_PER_DEG_LAT = 111_320.0

    data class EncodedTransfer(
        val transferId: Int,
        val chunks: List<List<Int>>,
        val routePointCount: Int,
        val roadCount: Int,
        val roadPointCount: Int,
        val totalInts: Int,
        val activityType: ActivityType,
        /** Protocol version of the chunks (3 road-only, 4 layers). */
        val version: Int = ROAD_ONLY_VERSION,
        /** True when a non-road detailed-map layer is present. */
        val hasLayers: Boolean = false,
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

    /**
     * Encodes the road-underlay follow-up for a route already
     * sent on its own (issue #65): the identical simplified route
     * plus [roads], as a version 5 transfer with no recording
     * request. Repeating the route points is what lets the watch
     * verify the underlay belongs to the route on screen before
     * merging it; the route line itself is unchanged.
     */
    fun encodeUnderlayUpdate(
        route: Route,
        simplified: List<GeoPoint>,
        roads: List<RoadWay>,
        transferId: Int,
    ): EncodedTransfer {
        require(simplified.size >= 2) { "route needs at least 2 points" }
        require(roads.isNotEmpty()) { "underlay update needs roads" }
        val routePoints = capRoutePoints(simplified)
        return encodeStream(
            origin = routePoints.first(),
            routePoints = routePoints,
            distanceMeters = route.distanceMeters.roundToInt()
                .coerceAtLeast(0),
            roads = roads,
            transferId = transferId,
            activityType = ActivityType.NONE,
            underlayUpdate = true,
        )
    }

    private fun encodeStream(
        origin: GeoPoint,
        routePoints: List<GeoPoint>,
        distanceMeters: Int,
        roads: List<RoadWay>,
        transferId: Int,
        activityType: ActivityType,
        underlayUpdate: Boolean = false,
    ): EncodedTransfer {
        require(transferId > 0) { "transferId must be positive: $transferId" }
        val hasLayers = roads.any { it.kind != LayerKind.ROAD }
        // An underlay update (issue #65) always carries layer
        // kinds, even for plain roads, so version 5 has exactly
        // one stream layout (the version 4 layout).
        val includeKinds = hasLayers || underlayUpdate
        val version = when {
            underlayUpdate -> UNDERLAY_UPDATE_VERSION
            hasLayers -> VERSION
            else -> ROAD_ONLY_VERSION
        }
        // Layer transfers stay within 3 chunks by default
        // (issue #111): drop lowest-priority lines until the
        // stream fits, when the route itself leaves room. An
        // A road-only underlay update keeps the old road-only
        // completeness (no chunk cap, 600-point budget only);
        // dropping roads the old single transfer would have
        // carried would be a regression.
        val maxStreamInts = if (hasLayers) {
            MAX_LAYER_CHUNKS * CHUNK_INTS
        } else {
            Int.MAX_VALUE
        }
        val keptRoads = capRoads(
            roads, routePoints.size, includeKinds, maxStreamInts,
            // Priority capping only when a chunk cap applies;
            // otherwise keep the fetched order like road-only.
            priorityCap = hasLayers,
        )
        val metersPerDegLon = METERS_PER_DEG_LAT *
            cos(Math.toRadians(origin.lat)).coerceAtLeast(0.01)

        fun xMeters(point: GeoPoint): Int =
            ((point.lon - origin.lon) * metersPerDegLon).roundToInt()

        fun yMeters(point: GeoPoint): Int =
            ((point.lat - origin.lat) * METERS_PER_DEG_LAT).roundToInt()

        val roadPointCount = keptRoads.sumOf { it.points.size }
        val stream = ArrayList<Int>(
            STREAM_HEADER_INTS + keptRoads.size +
                (if (includeKinds) keptRoads.size else 0) +
                2 * (routePoints.size + roadPointCount),
        )
        stream.add(routePoints.size)
        stream.add(keptRoads.size)
        stream.add(roadPointCount)
        stream.add(distanceMeters)
        stream.add((origin.lat * 1_000_000).roundToInt())
        stream.add((origin.lon * 1_000_000).roundToInt())
        keptRoads.forEach { stream.add(it.points.size) }
        if (includeKinds) {
            keptRoads.forEach { stream.add(it.kind.code) }
        }
        routePoints.forEach { stream.add(xMeters(it)); stream.add(yMeters(it)) }
        keptRoads.forEach { road ->
            road.points.forEach { stream.add(xMeters(it)); stream.add(yMeters(it)) }
        }

        val totalChunks = (stream.size + CHUNK_INTS - 1) / CHUNK_INTS
        val chunks = (0 until totalChunks).map { index ->
            val from = index * CHUNK_INTS
            val to = minOf(from + CHUNK_INTS, stream.size)
            ArrayList<Int>(6 + (to - from)).apply {
                add(version)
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
            version = version,
            hasLayers = hasLayers,
        )
    }

    /** Parses a watch acknowledgement, or null if it is not one of ours. */
    fun parseAck(messageData: List<*>?): WatchAck? {
        if (messageData == null || messageData.size < 5) return null
        val values = messageData.take(5).map { (it as? Number)?.toInt() ?: return null }
        // The watch echoes the chunk version it received, so a
        // version 1 watch (or a version 1 transfer still in flight
        // during an update) acknowledges with version 1.
        if (values[0] !in MIN_SUPPORTED_VERSION..UNDERLAY_UPDATE_VERSION) {
            return null
        }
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

    /**
     * Drops whole lines until the 600-point budget (and, for
     * layer transfers, the 3-chunk stream cap) fits. Road-only
     * transfers keep the pre-#112 order; layer transfers drop
     * lowest budget-priority lines first and return the rest in
     * draw order.
     */
    private fun capRoads(
        roads: List<RoadWay>,
        routePointCount: Int,
        includeKinds: Boolean,
        maxStreamInts: Int,
        priorityCap: Boolean,
    ): List<RoadWay> {
        val usable = roads.filter {
            it.points.size >= if (it.kind.isPoint) 1 else 2
        }
        if (!priorityCap) {
            val kept = ArrayList<RoadWay>()
            var usedPoints = 0
            for (road in usable) {
                if (kept.size >= MAX_ROADS) break
                if (usedPoints + road.points.size > MAX_ROAD_POINTS) {
                    continue
                }
                kept.add(road)
                usedPoints += road.points.size
            }
            return kept
        }
        val byPriority = usable.indices.sortedWith(
            compareBy(
                { usable[it].kind.budgetPriority },
                { it },
            ),
        )
        val keptIndexes = mutableSetOf<Int>()
        var usedPoints = 0
        for (index in byPriority) {
            if (keptIndexes.size >= MAX_ROADS) break
            val size = usable[index].points.size
            if (usedPoints + size > MAX_ROAD_POINTS) continue
            // Stream ints if this line is kept: header + lengths
            // + kinds + route/line XY pairs.
            val streamInts = STREAM_HEADER_INTS +
                2 * (keptIndexes.size + 1) +
                2 * (routePointCount + usedPoints + size)
            if (streamInts > maxStreamInts) continue
            keptIndexes.add(index)
            usedPoints += size
        }
        return usable.filterIndexed { index, _ -> index in keptIndexes }
            .sortedWith(
                compareBy({ it.kind.drawOrder }, { it.kind.code }),
            )
    }
}
