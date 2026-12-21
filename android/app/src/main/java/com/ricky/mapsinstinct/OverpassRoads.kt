package com.ricky.mapsinstinct

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

/** One OpenStreetMap way (a road/path) drawn as a thin line under the route. */
data class RoadWay(val highway: String, val points: List<GeoPoint>)

/** Lat/lon bounding box in Overpass order: south, west, north, east. */
data class BoundingBox(
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
) {
    init {
        require(south <= north) { "south > north: $south > $north" }
        require(west <= east) { "west > east: $west > $east" }
    }

    val heightMeters: Double get() = (north - south) * METERS_PER_DEG_LAT
    val widthMeters: Double
        get() = (east - west) * METERS_PER_DEG_LAT *
            cos(Math.toRadians((south + north) / 2.0))

    companion object {
        const val METERS_PER_DEG_LAT = 111_320.0
    }
}

/**
 * Result of an underlay fetch. [failureReason] is null when the request
 * succeeded (even if zero roads came back, which is a valid answer for
 * e.g. a park), and a short human-readable reason ("Overpass timeout",
 * "Overpass error (HTTP 502)", "network error") when every endpoint
 * failed. The caller
 * shows it in the status text so a missing underlay is never silent
 * (issue #21).
 */
data class RoadFetchResult(
    val roads: List<RoadWay>,
    val failureReason: String?,
)

/**
 * Surrounding roads from the OpenStreetMap Overpass API (free, no key),
 * drawn on the watch as thin vector lines under the thick route line.
 *
 * The query follows the route corridor: the route is split into
 * roughly 1 km chunks and each chunk contributes its bounding box
 * (plus padding) to one union query, instead of one box around the
 * whole route. A diagonal route therefore does not ask the public
 * server for the whole rectangle around it. As the route grows, minor
 * highway classes are dropped so the payload stays small enough for
 * the watch. Ways are simplified and capped to a total point budget,
 * keeping major roads first.
 *
 * Personal-use frequency only; do not hammer the public endpoints.
 * One request per shared destination, retrying against mirror
 * endpoints when an attempt fails (the main instance intermittently
 * answers 502 / times out, and on 2026-12-21 both configured
 * instances were down at once; see issue #21). Attempts share one
 * total time budget so a full outage cannot stall the share flow
 * for minutes.
 */
class OverpassRoads(
    private val endpoints: List<String> = DEFAULT_ENDPOINTS,
    // Injectable so tests can script endpoint responses (including the
    // XML error pages Overpass serves with HTTP 200) without network.
    // The third argument is this attempt's share of the time budget.
    private val queryPoster: (endpoint: String, query: String, timeoutMs: Long) -> String =
        { endpoint, query, timeoutMs -> postQuery(endpoint, query, timeoutMs) },
    private val totalBudgetMs: Long = TOTAL_BUDGET_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {

    /** Blocking; call from a background thread. Never throws. */
    fun fetchRoadsResult(
        routePoints: List<GeoPoint>,
        paddingMeters: Double = DEFAULT_PADDING_METERS,
    ): RoadFetchResult {
        val deadlineMs = nowMs() + totalBudgetMs
        var lastFailure: String? = null
        for ((index, endpoint) in endpoints.withIndex()) {
            val remainingMs = deadlineMs - nowMs()
            // Too little budget left for another attempt to be useful;
            // send the route without an underlay instead of stalling.
            if (remainingMs < MIN_ATTEMPT_BUDGET_MS) break
            // Split what is left evenly over the endpoints still to
            // try: a fast failure (502 in ~1 s) leaves more for the
            // rest, while four hanging endpoints cost about
            // totalBudgetMs in all, not four full timeouts.
            val attemptBudgetMs = minOf(
                MAX_ATTEMPT_BUDGET_MS,
                remainingMs / (endpoints.size - index),
            )
            // Ask the server to give up around when we do, so an
            // abandoned attempt does not keep a public worker busy.
            val serverTimeoutSeconds =
                maxOf(1L, (attemptBudgetMs + 999) / 1_000).toInt()
            val query = buildQuery(routePoints, paddingMeters, serverTimeoutSeconds)
            try {
                val body = queryPoster(endpoint, query, attemptBudgetMs)
                return RoadFetchResult(simplifyRoads(parseResponse(body)), null)
            } catch (e: Exception) {
                lastFailure = failureReason(e)
            }
        }
        return RoadFetchResult(emptyList(), lastFailure ?: "Overpass timeout")
    }

    class OverpassHttpException(val statusCode: Int) :
        IOException("Overpass HTTP $statusCode")

    /**
     * HTTP 200 but not usable JSON. Overpass serves its runtime errors
     * (query timeout, broken mirror database, ...) as an XML/HTML page
     * with status 200 even for `[out:json]` queries, and can also embed
     * a "remark" runtime error in a JSON body. [reason] is the short
     * status-text classification; the raw body never reaches the UI.
     */
    class OverpassResponseException(val reason: String) : IOException(reason)

    companion object {
        // Identifies the app (with a contact/repo URL) as the public
        // Overpass usage policy asks.
        const val USER_AGENT =
            "google-maps-to-instinct/0.1 " +
                "(+https://github.com/Ricky-s-a/google-maps-to-instinct)"

        /**
         * Public instances with global coverage, tried in order
         * (OSM wiki "Public Overpass API instances", checked
         * 2026-12-21). Personal-use frequency only for all of them:
         * - overpass-api.de: main FOSSGIS instance.
         * - overpass.private.coffee: formerly overpass.kumi.systems
         *   (the old hostname points at the same service, so it is
         *   not a separate candidate); no rate limit published,
         *   notify before large-scale use.
         * - overpass.openstreetmap.fr: global data, welcome for any
         *   purpose up to 1,000 queries/day per project, so revisit
         *   before any wider distribution.
         * - maps.mail.ru (VK Maps): no request limits published, but
         *   listed as temporarily suspended since 2026-03-16 and
         *   answering 504 when checked, hence last.
         * Excluded after checking: overpass.nchc.org.tw and
         * overpass.osm.jp (hostnames do not resolve),
         * overpass.openstreetmap.ru (timed out, policy unknown),
         * z/lz4.overpass-api.de (same service as the main instance).
         */
        val DEFAULT_ENDPOINTS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://overpass.openstreetmap.fr/api/interpreter",
            "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
        )

        /** Overall cap for trying every endpoint, in milliseconds. */
        const val TOTAL_BUDGET_MS = 40_000L

        /** Per-attempt cap; healthy corridor queries answer in ~1-3 s. */
        const val MAX_ATTEMPT_BUDGET_MS = 15_000L

        /** Below this, another attempt is not worth starting. */
        const val MIN_ATTEMPT_BUDGET_MS = 2_000L

        const val DEFAULT_PADDING_METERS = 250.0

        /** Route chunk length for the corridor segment boxes. */
        const val SEGMENT_LENGTH_METERS = 1_000.0

        /** Cap on union terms, so a very long route keeps a sane query. */
        const val MAX_SEGMENTS = 40
        const val SIMPLIFY_TOLERANCE_METERS = 5.0

        /** Total underlay points sent to the watch; route itself is separate. */
        const val MAX_TOTAL_POINTS = 1_500

        /** Per-way cap, applied by [PolylineSimplifier]. */
        const val MAX_POINTS_PER_WAY = 200

        // Most important first; also the order roads survive the point budget.
        private val HIGHWAY_PRIORITY = listOf(
            "motorway", "trunk", "primary", "secondary", "tertiary",
            "unclassified", "residential", "living_street", "pedestrian",
            "cycleway", "footway", "path", "service",
        )

        /** Route bounding box expanded by [paddingMeters] on every side. */
        fun boundingBox(points: List<GeoPoint>, paddingMeters: Double): BoundingBox {
            require(points.isNotEmpty()) { "route points must not be empty" }
            val latPad = paddingMeters / BoundingBox.METERS_PER_DEG_LAT
            val centerLat = (points.minOf { it.lat } + points.maxOf { it.lat }) / 2.0
            // Guard against the poles, where a degree of longitude vanishes.
            val metersPerDegLon = BoundingBox.METERS_PER_DEG_LAT *
                max(cos(Math.toRadians(centerLat)), 0.01)
            val lonPad = paddingMeters / metersPerDegLon
            return BoundingBox(
                south = (points.minOf { it.lat } - latPad).coerceAtLeast(-90.0),
                west = (points.minOf { it.lon } - lonPad).coerceAtLeast(-180.0),
                north = (points.maxOf { it.lat } + latPad).coerceAtMost(90.0),
                east = (points.maxOf { it.lon } + lonPad).coerceAtMost(180.0),
            )
        }

        /**
         * Highway classes to request for a route of this length. Short
         * routes get every walkable way except service roads and paths
         * (driveways / informal trails: many elements, little value as
         * an underlay, and they were a large share of the response that
         * timed out in issue #21). Longer routes keep residential
         * streets, which the old bounding-box rule dropped entirely
         * past 6 km, because the corridor query only asks for the
         * route's surroundings.
         */
        fun highwayClassesForRouteLength(routeLengthMeters: Double): List<String> {
            return when {
                routeLengthMeters <= 3_000.0 ->
                    HIGHWAY_PRIORITY - setOf("path", "service")
                routeLengthMeters <= 8_000.0 -> HIGHWAY_PRIORITY - setOf(
                    "living_street", "pedestrian", "cycleway",
                    "footway", "path", "service",
                )
                else -> listOf(
                    "motorway", "trunk", "primary", "secondary", "tertiary",
                    "unclassified", "residential",
                )
            }
        }

        /** Approximate route length in meters (equirectangular). */
        fun routeLengthMeters(points: List<GeoPoint>): Double {
            var total = 0.0
            for (i in 1 until points.size) {
                total += distanceMeters(points[i - 1], points[i])
            }
            return total
        }

        private fun distanceMeters(a: GeoPoint, b: GeoPoint): Double {
            val dy = (b.lat - a.lat) * BoundingBox.METERS_PER_DEG_LAT
            val dx = (b.lon - a.lon) * BoundingBox.METERS_PER_DEG_LAT *
                cos(Math.toRadians((a.lat + b.lat) / 2.0))
            return sqrt(dx * dx + dy * dy)
        }

        /**
         * Corridor segment boxes: the route split into chunks of about
         * [SEGMENT_LENGTH_METERS] (longer when needed to stay within
         * [MAX_SEGMENTS]), each chunk's bounding box padded by
         * [paddingMeters]. Consecutive chunks share their boundary
         * point, so the corridor has no gaps.
         */
        fun segmentBoxes(
            points: List<GeoPoint>,
            paddingMeters: Double = DEFAULT_PADDING_METERS,
        ): List<BoundingBox> {
            require(points.isNotEmpty()) { "route points must not be empty" }
            if (points.size == 1) return listOf(boundingBox(points, paddingMeters))
            val chunkLength = max(
                SEGMENT_LENGTH_METERS,
                routeLengthMeters(points) / MAX_SEGMENTS,
            )
            val boxes = mutableListOf<BoundingBox>()
            var chunk = mutableListOf(points.first())
            var chunkMeters = 0.0
            for (i in 1 until points.size) {
                chunkMeters += distanceMeters(points[i - 1], points[i])
                chunk.add(points[i])
                if (chunkMeters >= chunkLength && i < points.size - 1) {
                    boxes.add(boundingBox(chunk, paddingMeters))
                    chunk = mutableListOf(points[i])
                    chunkMeters = 0.0
                }
            }
            boxes.add(boundingBox(chunk, paddingMeters))
            return boxes
        }

        /**
         * One union query over the corridor segment boxes. `out geom qt;`
         * keeps the response ordering cheap for the server; duplicate
         * ways matched by several boxes are returned once.
         */
        fun buildQuery(
            routePoints: List<GeoPoint>,
            paddingMeters: Double = DEFAULT_PADDING_METERS,
            serverTimeoutSeconds: Int = 15,
        ): String {
            val classes = highwayClassesForRouteLength(routeLengthMeters(routePoints))
                .joinToString("|")
            fun coord(value: Double) = String.format(Locale.US, "%.6f", value)
            val terms = segmentBoxes(routePoints, paddingMeters).joinToString("") { box ->
                "way[\"highway\"~\"^($classes)$\"]" +
                    "(${coord(box.south)},${coord(box.west)}," +
                    "${coord(box.north)},${coord(box.east)});"
            }
            return "[out:json][timeout:$serverTimeoutSeconds];($terms);out geom qt;"
        }

        /**
         * Short status-text reason for a failed fetch attempt. Never
         * the raw exception message: a JSON parse failure on an XML
         * error page used to surface as "Value <?xml of type
         * java.lang.String cannot be converted to ..." (issue #21).
         */
        fun failureReason(error: Exception): String = when (error) {
            is OverpassResponseException -> error.reason
            is OverpassHttpException -> "Overpass error (HTTP ${error.statusCode})"
            is SocketTimeoutException -> "Overpass timeout"
            is IOException -> "network error"
            else -> "unknown error"
        }

        /**
         * Blocking POST of one query; throws on non-200.
         * [timeoutMs] is this attempt's share of the total budget:
         * the read timeout takes most of it, connecting a slice.
         */
        private fun postQuery(endpoint: String, query: String, timeoutMs: Long): String {
            val conn = URL(endpoint).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = minOf(5_000L, maxOf(1_000L, timeoutMs / 3)).toInt()
            conn.readTimeout = timeoutMs.coerceIn(1_000L, Int.MAX_VALUE.toLong()).toInt()
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.doOutput = true
            try {
                val body = "data=" + URLEncoder.encode(query, "UTF-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val status = conn.responseCode
                // Drain the body either way; on error it is an XML/HTML
                // page we classify by status only, never show raw.
                val stream = if (status == 200) conn.inputStream else conn.errorStream
                val response = stream?.bufferedReader()?.use { it.readText() } ?: ""
                if (status != 200) throw OverpassHttpException(status)
                return response
            } finally {
                conn.disconnect()
            }
        }

        /**
         * Classifies an Overpass error body (XML/HTML page, or the
         * "remark" text of a JSON response) into a short reason.
         */
        fun responseErrorReason(body: String): String {
            val text = body.lowercase()
            return when {
                "rate_limited" in text || "too many requests" in text ->
                    "Overpass rate limited"
                "timed out" in text || "timeout" in text -> "Overpass timeout"
                "runtime error" in text -> "Overpass server error"
                else -> "Overpass error"
            }
        }

        /**
         * Parses an `out geom;` response: each way element carries its
         * geometry inline, so no separate node lookup is needed.
         * Non-way elements and ways with fewer than 2 usable points are skipped.
         */
        fun parseResponse(json: String): List<RoadWay> {
            // Overpass error pages are XML/HTML with HTTP 200, even for
            // [out:json] queries; treat them as a failed attempt so the
            // caller retries against the mirror endpoint.
            if (!json.trimStart().startsWith("{")) {
                throw OverpassResponseException(responseErrorReason(json))
            }
            val root = try {
                JSONObject(json)
            } catch (e: JSONException) {
                throw OverpassResponseException("Overpass error")
            }
            // A query that hits the server timeout can still return
            // JSON, with the failure in "remark" and partial/no data.
            val remark = root.optString("remark")
            if (remark.contains("runtime error", ignoreCase = true)) {
                throw OverpassResponseException(responseErrorReason(remark))
            }
            val elements = root.optJSONArray("elements") ?: return emptyList()
            val roads = mutableListOf<RoadWay>()
            for (i in 0 until elements.length()) {
                val element = elements.optJSONObject(i) ?: continue
                if (element.optString("type") != "way") continue
                val geometry = element.optJSONArray("geometry") ?: continue
                val points = mutableListOf<GeoPoint>()
                for (j in 0 until geometry.length()) {
                    val node = geometry.optJSONObject(j) ?: continue
                    val lat = node.optDouble("lat", Double.NaN)
                    val lon = node.optDouble("lon", Double.NaN)
                    if (lat.isNaN() || lon.isNaN()) continue
                    runCatching { GeoPoint(lat, lon) }.getOrNull()?.let { points.add(it) }
                }
                if (points.size < 2) continue
                val highway = element.optJSONObject("tags")?.optString("highway") ?: ""
                roads.add(RoadWay(highway, points))
            }
            return roads
        }

        /**
         * Simplifies every way, then enforces the total point budget by
         * keeping major roads first. Kept roads are returned in their
         * original (response) order.
         */
        fun simplifyRoads(
            roads: List<RoadWay>,
            toleranceMeters: Double = SIMPLIFY_TOLERANCE_METERS,
            maxTotalPoints: Int = MAX_TOTAL_POINTS,
        ): List<RoadWay> {
            val simplified = roads
                .map {
                    it.copy(
                        points = PolylineSimplifier.simplify(
                            it.points, toleranceMeters, MAX_POINTS_PER_WAY,
                        ),
                    )
                }
                .filter { it.points.size >= 2 }
            if (simplified.sumOf { it.points.size } <= maxTotalPoints) return simplified

            fun priority(road: RoadWay): Int {
                val index = HIGHWAY_PRIORITY.indexOf(road.highway)
                return if (index >= 0) index else HIGHWAY_PRIORITY.size
            }
            val keptIndexes = mutableSetOf<Int>()
            var usedPoints = 0
            val byPriority = simplified.indices.sortedBy { priority(simplified[it]) }
            for (index in byPriority) {
                val size = simplified[index].points.size
                if (usedPoints + size <= maxTotalPoints) {
                    keptIndexes.add(index)
                    usedPoints += size
                }
            }
            return simplified.filterIndexed { index, _ -> index in keptIndexes }
        }
    }
}
