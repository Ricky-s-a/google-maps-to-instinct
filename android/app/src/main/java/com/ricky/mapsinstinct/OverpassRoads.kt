package com.ricky.mapsinstinct

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.URI
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sqrt

/**
 * One map line (or point marker) drawn under the route.
 * [highway] is the OSM highway class for [LayerKind.ROAD] and
 * empty for other layers; [kind] is the detailed-map layer
 * (issue #112), defaulting to the pre-#112 road underlay.
 */
data class RoadWay(
    val highway: String,
    val points: List<GeoPoint>,
    val kind: LayerKind = LayerKind.ROAD,
)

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
    /** Per-endpoint attempts, for the timing summary (issue #35). */
    val attempts: List<RoadAttempt> = emptyList(),
    /** Wall time of the whole fetch, including hedged attempts. */
    val elapsedMs: Long = 0L,
)

/** One Overpass endpoint attempt: host, duration, short outcome. */
data class RoadAttempt(
    val endpointHost: String,
    val elapsedMs: Long,
    /** "ok", a failure reason, or "abandoned" (a hedge won first). */
    val outcome: String,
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
 * Normally one request per shared destination. When an attempt
 * fails, the next mirror starts at once; when an attempt is merely
 * slow (still running after [HEDGE_DELAY_MS]), the next mirror
 * starts alongside it as a hedge, at most [MAX_CONCURRENT_ATTEMPTS]
 * at a time, and the first success wins (issue #35: sequential
 * retries made a hanging main instance cost its full timeout
 * before a healthy mirror was even asked). Attempts share one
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
    private val hedgeDelayMs: Long = HEDGE_DELAY_MS,
) {

    /**
     * Surrounding-map fetch (issue #107): one box of
     * [SURROUNDING_RADIUS_METERS] half-side around [center],
     * including paths/tracks/steps (trails matter without a
     * route to follow) but not service roads. Manual sends
     * only; there is no continuous re-fetch, so transfer and
     * battery cost stay bounded by the user's taps. Blocking;
     * call from a background thread. Never throws.
     */
    fun fetchSurroundingRoadsResult(
        center: GeoPoint,
        layers: Set<MapLayer> = MapLayer.DEFAULT,
        maxTotalPoints: Int = MAX_TOTAL_POINTS,
        detailRadiusMeters: Double = SURROUNDING_DETAIL_RADIUS_METERS,
    ): RoadFetchResult =
        fetchRoadsResult(
            listOf(center),
            paddingMeters = SURROUNDING_RADIUS_METERS,
            highwayClasses = SURROUNDING_HIGHWAY_CLASSES,
            layers = layers,
            detailRadiusMeters = detailRadiusMeters,
            maxTotalPoints = maxTotalPoints,
        )

    /** Blocking; call from a background thread. Never throws. */
    fun fetchRoadsResult(
        routePoints: List<GeoPoint>,
        paddingMeters: Double = DEFAULT_PADDING_METERS,
        highwayClasses: List<String>? = null,
        layers: Set<MapLayer> = MapLayer.DEFAULT,
        detailRadiusMeters: Double = DETAIL_CORRIDOR_METERS,
        maxTotalPoints: Int = MAX_TOTAL_POINTS,
    ): RoadFetchResult {
        val startedMs = nowMs()
        val deadlineMs = startedMs + totalBudgetMs
        val outcomes = LinkedBlockingQueue<AttemptOutcome>()
        val attempts = mutableListOf<RoadAttempt>()
        val running = mutableMapOf<Int, Thread>()
        var nextIndex = 0
        var lastStartMs = startedMs
        var lastFailure: String? = null

        fun startAttempt(index: Int) {
            val endpoint = endpoints[index]
            val remainingMs = deadlineMs - nowMs()
            // Cap one attempt, but let it use the whole remaining
            // budget: a hedged mirror may succeed while the first
            // attempt is still hanging, so splitting the budget
            // evenly (the old sequential scheme) only starved both.
            // Ask the server to give up around when we do, so an
            // abandoned attempt does not keep a public worker busy.
            val attemptBudgetMs = minOf(MAX_ATTEMPT_BUDGET_MS, remainingMs)
            val serverTimeoutSeconds =
                maxOf(1L, (attemptBudgetMs + 999) / 1_000).toInt()
            val query = buildQuery(
                routePoints, paddingMeters, serverTimeoutSeconds,
                highwayClasses, layers,
            )
            val attemptStartedMs = nowMs()
            lastStartMs = attemptStartedMs
            val thread = Thread {
                val outcome = try {
                    val body = queryPoster(endpoint, query, attemptBudgetMs)
                    AttemptOutcome(
                        index, endpoint, nowMs() - attemptStartedMs,
                        simplifyRoadsLod(
                            parseResponse(body).filter {
                                it.kind in MapLayer.kindsOf(layers)
                            },
                            routePoints, detailRadiusMeters,
                            maxTotalPoints,
                        ), null,
                    )
                } catch (e: Exception) {
                    AttemptOutcome(
                        index, endpoint, nowMs() - attemptStartedMs,
                        null, failureReason(e),
                    )
                }
                outcomes.put(outcome)
            }
            // Daemon: an abandoned attempt (its hedge won) must not
            // keep the process alive; its socket timeout ends it.
            thread.isDaemon = true
            running[index] = thread
            thread.start()
        }

        while (true) {
            val remainingMs = deadlineMs - nowMs()
            if (running.isEmpty()) {
                if (nextIndex >= endpoints.size ||
                    remainingMs < MIN_ATTEMPT_BUDGET_MS
                ) {
                    break
                }
                startAttempt(nextIndex)
                nextIndex += 1
                continue
            }
            // Wake up when an attempt finishes, when the next hedge
            // is due, or when the budget runs out.
            val hedgeDueInMs = if (nextIndex < endpoints.size &&
                running.size < MAX_CONCURRENT_ATTEMPTS
            ) {
                maxOf(0L, lastStartMs + hedgeDelayMs - nowMs())
            } else {
                Long.MAX_VALUE
            }
            val waitMs = minOf(remainingMs, hedgeDueInMs)
            if (waitMs <= 0L) {
                if (remainingMs <= 0L) break
                startAttempt(nextIndex)
                nextIndex += 1
                continue
            }
            val outcome = outcomes.poll(waitMs, TimeUnit.MILLISECONDS)
            if (outcome == null) {
                // Hedge delay elapsed with an attempt still running:
                // ask the next mirror alongside it.
                if (nextIndex < endpoints.size &&
                    running.size < MAX_CONCURRENT_ATTEMPTS &&
                    deadlineMs - nowMs() >= MIN_ATTEMPT_BUDGET_MS
                ) {
                    startAttempt(nextIndex)
                    nextIndex += 1
                }
                continue
            }
            running.remove(outcome.index)
            attempts.add(
                RoadAttempt(
                    endpointHost(outcome.endpoint),
                    outcome.elapsedMs,
                    if (outcome.roads != null) "ok" else outcome.failureReason ?: "error",
                ),
            )
            if (outcome.roads != null) {
                // First success wins; record still-running hedges as
                // abandoned so the timing summary shows they ran.
                for ((index, _) in running) {
                    attempts.add(
                        RoadAttempt(
                            endpointHost(endpoints[index]),
                            nowMs() - startedMs,
                            "abandoned",
                        ),
                    )
                }
                return RoadFetchResult(
                    outcome.roads, null,
                    attempts,
                    nowMs() - startedMs,
                )
            }
            lastFailure = outcome.failureReason
        }
        // Budget exhausted or every endpoint failed. Attempts still
        // running at the deadline count as abandoned.
        for ((index, _) in running) {
            attempts.add(
                RoadAttempt(
                    endpointHost(endpoints[index]),
                    nowMs() - startedMs,
                    "abandoned",
                ),
            )
        }
        return RoadFetchResult(
            emptyList(),
            lastFailure ?: "Overpass timeout",
            attempts,
            nowMs() - startedMs,
        )
    }

    private data class AttemptOutcome(
        val index: Int,
        val endpoint: String,
        val elapsedMs: Long,
        val roads: List<RoadWay>?,
        val failureReason: String?,
    )

    private fun endpointHost(endpoint: String): String =
        runCatching { URI(endpoint).host }.getOrNull() ?: endpoint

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

        /**
         * Overall cap for the whole fetch, in milliseconds. Was
         * 40 s sequential; hedging plus this shorter cap bounds a
         * full outage at 24 s while a healthy mirror is asked
         * within [HEDGE_DELAY_MS] of a hanging attempt (issue #35).
         */
        const val TOTAL_BUDGET_MS = 24_000L

        /** Per-attempt cap; healthy corridor queries answer in ~1-3 s. */
        const val MAX_ATTEMPT_BUDGET_MS = 12_000L

        /**
         * Start the next mirror alongside a still-running attempt
         * after this long. Healthy queries answer in ~1-3 s, so a
         * fast success still costs exactly one request; only a
         * slow/hanging endpoint triggers the extra request.
         */
        const val HEDGE_DELAY_MS = 4_000L

        /** Hedging cap, to bound load on the public endpoints. */
        const val MAX_CONCURRENT_ATTEMPTS = 2

        /** Below this, another attempt is not worth starting. */
        const val MIN_ATTEMPT_BUDGET_MS = 2_000L

        /**
         * Wide-map corridor padding (issue #113): 500 m each side
         * of the route, double the old 250 m, so the 1600 m and
         * 3200 m zoom levels still show roads around the route
         * instead of a narrow strip in a blank field. The point
         * budget does not grow (issue #111: 600 points / 3 chunks
         * default); the wide band is thinned harder instead (see
         * [simplifyRoadsLod]).
         */
        const val DEFAULT_PADDING_METERS = 500.0

        /** Detail band half-width along a route: old corridor. */
        const val DETAIL_CORRIDOR_METERS = 250.0

        /**
         * Surrounding-map half-side (issues #107, #113): 800 m,
         * double the old 400 m, i.e. a 1600 m box matching the
         * watch's 1600 m zoom level. Measured in issue #111: a
         * dense urban box fills the 600-point budget (3 chunks),
         * so the outer band is thinned harder rather than the
         * budget growing.
         */
        const val SURROUNDING_RADIUS_METERS = 800.0

        /** Detail band radius for the surrounding map (old box). */
        const val SURROUNDING_DETAIL_RADIUS_METERS = 400.0

        /** Simplification tolerance in the wide band (issue #113). */
        const val WIDE_SIMPLIFY_TOLERANCE_METERS = 20.0

        /**
         * Point-budget split between the detail and wide bands
         * (issue #113). Each band is guaranteed its share, so a
         * dense center cannot starve the wide skeleton and the
         * wide band cannot eat the near-zoom detail; unused share
         * flows to the other band, detail first.
         */
        const val DETAIL_POINT_BUDGET = 400
        const val WIDE_POINT_BUDGET = 200 // MAX_TOTAL_POINTS (600) - DETAIL_POINT_BUDGET

        /** Route chunk length for the corridor segment boxes. */
        const val SEGMENT_LENGTH_METERS = 1_000.0

        /** Cap on union terms, so a very long route keeps a sane query. */
        const val MAX_SEGMENTS = 40
        const val SIMPLIFY_TOLERANCE_METERS = 5.0

        /**
         * Total underlay points sent to the watch; route itself is
         * separate. Was 1,500; cut to 600 in issue #47 because road
         * points dominate the payload (845 of ~2,050 ints on a
         * 0.7 km route) and every chunk costs seconds of Garmin
         * Connect Mobile round-trip on a real watch. Major roads
         * survive first (see [simplifyRoads]), so the underlay gets
         * sparser on minor streets rather than disappearing.
         */
        const val MAX_TOTAL_POINTS = 600

        /** Per-way cap, applied by [PolylineSimplifier]. */
        const val MAX_POINTS_PER_WAY = 200

        /**
         * Phone-preview density (issue #152). The place
         * confirmation preview is drawn on the phone screen, not
         * sent to the watch, so it must not inherit the watch's
         * 600-point budget: a dense urban 1.6 km box holds
         * roughly 900 ways / 6,300 points (measured around
         * Kanamachi station), and 600 points left under a tenth
         * of the streets, so the preview looked empty. The
         * preview budget keeps a whole urban corridor; the
         * fetch still runs once per confirmation / mode switch
         * inside the same total time budget, and results are
         * cached per segment by the caller.
         */
        const val PREVIEW_POINT_BUDGET = 12_000

        /** Preview corridor padding: fills the phone screen. */
        const val PREVIEW_PADDING_METERS = 800.0


        // Most important first; also the order roads survive the point budget.
        private val HIGHWAY_PRIORITY = listOf(
            "motorway", "trunk", "primary", "secondary", "tertiary",
            "unclassified", "residential", "living_street", "pedestrian",
            "cycleway", "footway", "path", "track", "steps", "service",
        )

/**
         * Preview highway classes: every walkable class except
         * service roads, regardless of route length. The watch
         * query drops minor classes on longer routes to fit its
         * budget; the preview keeps them because sidewalks and
         * paths are what make a street map read as a map.
         */
        val PREVIEW_HIGHWAY_CLASSES: List<String> =
            HIGHWAY_PRIORITY - setOf("service")

        /** Surrounding-map classes: trails in, service roads out. */
        val SURROUNDING_HIGHWAY_CLASSES: List<String> =
            HIGHWAY_PRIORITY - setOf("service")

        /**
         * Classes kept in the wide band (issue #113): the road
         * skeleton that stays readable at 1600-6400 m zoom, plus
         * trails. Minor streets/paths are dropped there only;
         * the detail band keeps every fetched class, so near
         * zoom detail is unchanged.
         */
        val WIDE_HIGHWAY_CLASSES: List<String> = listOf(
            "motorway", "trunk", "primary", "secondary", "tertiary",
            "unclassified", "residential", "path", "track",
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
            highwayClasses: List<String>? = null,
            layers: Set<MapLayer> = MapLayer.DEFAULT,
        ): String {
            val classes = (highwayClasses
                ?: highwayClassesForRouteLength(routeLengthMeters(routePoints)))
                .joinToString("|")
            fun coord(value: Double) = String.format(Locale.US, "%.6f", value)
            val terms = segmentBoxes(routePoints, paddingMeters).joinToString("") { box ->
                val bbox = "(${coord(box.south)},${coord(box.west)}," +
                    "${coord(box.north)},${coord(box.east)})"
                buildString {
                    // Roads only is the pre-#112 query, unchanged.
                    if (MapLayer.ROADS in layers) {
                        append("way[\"highway\"~\"^($classes)$\"]$bbox;")
                    }
                    if (MapLayer.RAILWAY in layers) {
                        append(
                            "way[\"railway\"~\"^(rail|light_rail|subway|" +
                                "tram|narrow_gauge|monorail)$\"]$bbox;",
                        )
                    }
                    if (MapLayer.WATERWAYS in layers) {
                        append(
                            "way[\"waterway\"~\"^(river|stream|canal|" +
                                "ditch|drain)$\"]$bbox;",
                        )
                    }
                    if (MapLayer.FOREST_WATER in layers) {
                        // Outline only on the watch (no fill);
                        // way polygons only, relations are skipped
                        // to bound the response (issue #112).
                        append(
                            "way[\"natural\"~\"^(wood|water)$\"]$bbox;",
                        )
                        append("way[\"landuse\"=\"forest\"]$bbox;")
                    }
                    if (MapLayer.CLIFFS in layers) {
                        append("way[\"natural\"=\"cliff\"]$bbox;")
                    }
                    if (MapLayer.LIFTS in layers) {
                        append("way[\"aerialway\"]$bbox;")
                    }
                    if (MapLayer.POINTS in layers) {
                        append("node[\"natural\"=\"peak\"]$bbox;")
                        append(
                            "node[\"tourism\"~\"^(alpine_hut|hut)$\"]$bbox;",
                        )
                        append(
                            "node[\"amenity\"=\"drinking_water\"]$bbox;",
                        )
                    }
                }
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
                val tags = element.optJSONObject("tags")
                fun tag(name: String): String =
                    tags?.optString(name) ?: ""
                val kind = classifyTags(
                    highway = tag("highway"),
                    railway = tag("railway"),
                    waterway = tag("waterway"),
                    natural = tag("natural"),
                    landuse = tag("landuse"),
                    aerialway = tag("aerialway"),
                    tourism = tag("tourism"),
                    amenity = tag("amenity"),
                ) ?: continue
                if (element.optString("type") == "node") {
                    if (!kind.isPoint) continue
                    val lat = element.optDouble("lat", Double.NaN)
                    val lon = element.optDouble("lon", Double.NaN)
                    val point = runCatching { GeoPoint(lat, lon) }
                        .getOrNull() ?: continue
                    roads.add(RoadWay("", listOf(point), kind))
                    continue
                }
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
                roads.add(RoadWay(tag("highway"), points, kind))
            }
            return roads
        }

        /**
         * Layer for one OSM element's tags (issue #112), or null
         * for elements no layer draws. A way that is both a road
         * and something else stays a road (the route underlay is
         * the primary reading); seasonal streams
         * (`intermittent=yes`) are plain waterways on the watch,
         * told apart by the dashed style from roads already.
         */
        fun classifyTags(
            highway: String,
            railway: String,
            waterway: String,
            natural: String,
            landuse: String,
            aerialway: String,
            tourism: String,
            amenity: String,
        ): LayerKind? = when {
            natural == "peak" -> LayerKind.PEAK
            tourism == "alpine_hut" || tourism == "hut" -> LayerKind.HUT
            amenity == "drinking_water" -> LayerKind.DRINKING_WATER
            highway.isNotEmpty() -> LayerKind.ROAD
            railway.isNotEmpty() -> LayerKind.RAILWAY
            waterway.isNotEmpty() -> LayerKind.WATERWAY
            natural == "cliff" -> LayerKind.CLIFF
            aerialway.isNotEmpty() -> LayerKind.LIFT
            natural == "wood" || natural == "water" ||
                landuse == "forest" -> LayerKind.FOREST_WATER_OUTLINE
            else -> null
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
                    if (it.kind.isPoint) {
                        it
                    } else {
                        it.copy(
                            points = PolylineSimplifier.simplify(
                                it.points, toleranceMeters,
                                MAX_POINTS_PER_WAY,
                            ),
                        )
                    }
                }
                .filter {
                    it.points.size >= if (it.kind.isPoint) 1 else 2
                }
            if (simplified.all { it.kind == LayerKind.ROAD }) {
                // Pre-#112 behaviour, unchanged: major roads
                // survive the budget first, original order kept.
                if (simplified.sumOf { it.points.size } <= maxTotalPoints) {
                    return simplified
                }
                fun priority(road: RoadWay): Int {
                    val index = HIGHWAY_PRIORITY.indexOf(road.highway)
                    return if (index >= 0) index else HIGHWAY_PRIORITY.size
                }
                val keptIndexes = mutableSetOf<Int>()
                var usedPoints = 0
                val byPriority = simplified.indices
                    .sortedBy { priority(simplified[it]) }
                for (index in byPriority) {
                    val size = simplified[index].points.size
                    if (usedPoints + size <= maxTotalPoints) {
                        keptIndexes.add(index)
                        usedPoints += size
                    }
                }
                return simplified.filterIndexed { index, _ ->
                    index in keptIndexes
                }
            }
            // Detailed map (#112): one 600-point budget shared by
            // every layer; roads keep their class priority inside
            // their layer share via the sort below.
            val ordered = simplified.sortedWith(
                compareBy(
                    { it.kind.budgetPriority },
                    {
                        val index = HIGHWAY_PRIORITY.indexOf(it.highway)
                        if (index >= 0) index else HIGHWAY_PRIORITY.size
                    },
                ),
            )
            // LayerBudget re-sorts by priority/length; feed it in
            // class order and cap line length by splitting there.
            return LayerBudget.apply(ordered, maxTotalPoints)
        }

        /**
         * Wide-map LOD thinning (issue #113). Roads whose closest
         * point lies within [detailRadiusMeters] of the focus
         * (route polyline, or the single surrounding-map center)
         * form the detail band: simplified at the usual
         * [SIMPLIFY_TOLERANCE_METERS], every class kept, so near
         * zoom looks as before. Roads entirely outside form the
         * wide band: minor classes dropped ([WIDE_HIGHWAY_CLASSES])
         * and simplified at [WIDE_SIMPLIFY_TOLERANCE_METERS], so
         * the doubled coverage fits the same [MAX_TOTAL_POINTS]
         * budget (issue #111: points do not grow with area, the
         * thinning does). Each band is guaranteed its budget
         * share ([DETAIL_POINT_BUDGET] / [WIDE_POINT_BUDGET]);
         * leftover flows to the other band, detail first. Kept
         * roads are returned in response order, major first
         * within each band's selection.
         */
        fun simplifyRoadsLod(
            roads: List<RoadWay>,
            focusPoints: List<GeoPoint>,
            detailRadiusMeters: Double,
            maxTotalPoints: Int = MAX_TOTAL_POINTS,
        ): List<RoadWay> {
            require(focusPoints.isNotEmpty()) { "focus points must not be empty" }
            // Proportional share: 400 of the watch's 600, and
            // the same fraction of a larger preview budget
            // (issue #152) instead of capping detail at 400.
            val detailBudget =
                maxTotalPoints * DETAIL_POINT_BUDGET / MAX_TOTAL_POINTS
            val wideBudget = maxTotalPoints - detailBudget
            data class Banded(val index: Int, val road: RoadWay, val detail: Boolean)
            val banded = roads.mapIndexedNotNull { index, road ->
                val detail = minDistanceToFocusMeters(road, focusPoints) <=
                    detailRadiusMeters
                // Wide band drops minor road classes only;
                // detailed-map layers (#112) are already sparse
                // and share the same budget below.
                if (!detail && road.kind == LayerKind.ROAD &&
                    road.highway !in WIDE_HIGHWAY_CLASSES
                ) {
                    return@mapIndexedNotNull null
                }
                val tolerance = if (detail) {
                    SIMPLIFY_TOLERANCE_METERS
                } else {
                    WIDE_SIMPLIFY_TOLERANCE_METERS
                }
                val simplified = if (road.kind.isPoint) {
                    road
                } else {
                    road.copy(
                        points = PolylineSimplifier.simplify(
                            road.points, tolerance, MAX_POINTS_PER_WAY,
                        ),
                    )
                }
                if (simplified.points.size <
                    if (road.kind.isPoint) 1 else 2
                ) {
                    null
                } else {
                    Banded(index, simplified, detail)
                }
            }
            fun priority(road: RoadWay): Int {
                val idx = HIGHWAY_PRIORITY.indexOf(road.highway)
                val classPriority =
                    if (idx >= 0) idx else HIGHWAY_PRIORITY.size
                // Layer priority first (#112), road class inside
                // the road layer; road-only input is unchanged
                // because every kind priority is then equal.
                return road.kind.budgetPriority * 100 + classPriority
            }
            val kept = mutableSetOf<Int>()
            var usedPoints = 0
            val bandUsedPoints = mutableMapOf(true to 0, false to 0)
            // Pass 1: each band up to its guaranteed share, so a
            // dense center cannot starve the wide skeleton (and
            // vice versa). Pass 2: leftover to detail first, then
            // wide, so a sparse wide band never costs near detail.
            for (pass in 1..2) {
                for (detailBand in listOf(true, false)) {
                    val bandCap = when {
                        pass == 2 -> maxTotalPoints
                        detailBand -> detailBudget
                        else -> wideBudget
                    }
                    val candidates = banded
                        .filter { it.detail == detailBand && it.index !in kept }
                        .sortedBy { priority(it.road) }
                    for (candidate in candidates) {
                        val size = candidate.road.points.size
                        if (usedPoints + size <= maxTotalPoints &&
                            (bandUsedPoints[detailBand] ?: 0) + size <= bandCap
                        ) {
                            kept.add(candidate.index)
                            usedPoints += size
                            bandUsedPoints[detailBand] =
                                (bandUsedPoints[detailBand] ?: 0) + size
                        }
                    }
                }
            }
            return banded.filter { it.index in kept }
                .sortedBy { it.index }
                .map { it.road }
        }

        /** Closest approach of any road point to the focus polyline. */
        fun minDistanceToFocusMeters(
            road: RoadWay,
            focusPoints: List<GeoPoint>,
        ): Double {
            var best = Double.MAX_VALUE
            for (point in road.points) {
                if (focusPoints.size == 1) {
                    best = minOf(best, distanceMeters(point, focusPoints.first()))
                } else {
                    for (i in 1 until focusPoints.size) {
                        best = minOf(
                            best,
                            pointToSegmentMeters(
                                point, focusPoints[i - 1], focusPoints[i],
                            ),
                        )
                    }
                }
                if (best == 0.0) return 0.0
            }
            return best
        }

        private fun pointToSegmentMeters(
            point: GeoPoint,
            segStart: GeoPoint,
            segEnd: GeoPoint,
        ): Double {
            // Equirectangular meters relative to the segment start;
            // plenty at corridor scale.
            val cosLat = max(
                cos(Math.toRadians((segStart.lat + segEnd.lat) / 2.0)), 0.01,
            )
            fun x(p: GeoPoint) =
                (p.lon - segStart.lon) * BoundingBox.METERS_PER_DEG_LAT * cosLat
            fun y(p: GeoPoint) =
                (p.lat - segStart.lat) * BoundingBox.METERS_PER_DEG_LAT
            val px = x(point); val py = y(point)
            val ex = x(segEnd); val ey = y(segEnd)
            val lengthSq = ex * ex + ey * ey
            val t = if (lengthSq == 0.0) 0.0 else
                ((px * ex + py * ey) / lengthSq).coerceIn(0.0, 1.0)
            val dx = px - t * ex; val dy = py - t * ey
            return sqrt(dx * dx + dy * dy)
        }
    }
}
