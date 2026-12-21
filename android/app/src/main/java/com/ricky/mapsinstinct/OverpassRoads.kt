package com.ricky.mapsinstinct

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max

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
 * Surrounding roads from the OpenStreetMap Overpass API (free, no key),
 * drawn on the watch as thin vector lines under the thick route line.
 *
 * The query covers the route's bounding box plus padding. As the box
 * grows (long routes), minor highway classes are dropped so the public
 * server is not asked for a whole city's footpaths and the payload stays
 * small enough for the watch. Ways are simplified and capped to a total
 * point budget, keeping major roads first.
 *
 * Personal-use frequency only; do not hammer the public endpoint.
 * One request per shared destination, no retries.
 */
class OverpassRoads(
    private val endpoint: String = "https://overpass-api.de/api/interpreter",
) {

    /** Blocking; call from a background thread. */
    fun fetchRoads(
        routePoints: List<GeoPoint>,
        paddingMeters: Double = DEFAULT_PADDING_METERS,
    ): List<RoadWay> {
        val query = buildQuery(boundingBox(routePoints, paddingMeters))
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "google-maps-to-instinct/0.1")
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.doOutput = true
        try {
            val body = "data=" + URLEncoder.encode(query, "UTF-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            check(conn.responseCode == 200) { "Overpass HTTP ${conn.responseCode}" }
            val json = conn.inputStream.bufferedReader().use { it.readText() }
            return simplifyRoads(parseResponse(json))
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val DEFAULT_PADDING_METERS = 250.0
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
         * Highway classes to request for a box of this size. Small areas get
         * every walkable way; large areas only major roads, so a long route
         * does not pull down (or try to draw) tens of thousands of paths.
         */
        fun highwayClassesFor(box: BoundingBox): List<String> {
            val maxDimension = max(box.widthMeters, box.heightMeters)
            return when {
                maxDimension <= 2_000.0 -> HIGHWAY_PRIORITY
                maxDimension <= 6_000.0 -> HIGHWAY_PRIORITY - setOf(
                    "living_street", "footway", "path", "service",
                )
                else -> listOf("motorway", "trunk", "primary", "secondary", "tertiary")
            }
        }

        fun buildQuery(box: BoundingBox): String {
            val classes = highwayClassesFor(box).joinToString("|")
            fun coord(value: Double) = String.format(Locale.US, "%.6f", value)
            return "[out:json][timeout:25];" +
                "way[\"highway\"~\"^($classes)$\"]" +
                "(${coord(box.south)},${coord(box.west)}," +
                "${coord(box.north)},${coord(box.east)});" +
                "out geom;"
        }

        /**
         * Parses an `out geom;` response: each way element carries its
         * geometry inline, so no separate node lookup is needed.
         * Non-way elements and ways with fewer than 2 usable points are skipped.
         */
        fun parseResponse(json: String): List<RoadWay> {
            val elements = JSONObject(json).optJSONArray("elements") ?: return emptyList()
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
