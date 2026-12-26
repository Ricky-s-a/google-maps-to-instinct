package com.ricky.mapsinstinct

/**
 * GPX import (issue #106).
 *
 * A GPX file exported by a trail / route-planning service is
 * parsed on the phone and converted to the existing [Route]
 * shape, so the watch receives it through the unchanged
 * protocol version 3 transfer: route line, current position,
 * turn vibration, remaining distance and the recording screen
 * all behave exactly as for a Google-routed share. No GPX data
 * is persisted on the watch beyond that one transfer, and no
 * server is involved (ADR-0006).
 *
 * Parsing is deliberately a small, dependency-free scanner over
 * the point elements instead of a full XML parser: GPX point
 * elements carry everything needed in their lat/lon attributes,
 * exporters vary in namespaces and attribute order, and a pure
 * Kotlin parser is unit-testable on the JVM with synthetic
 * fixtures. Anything that cannot be understood fails closed
 * with a reason the user can act on; a bad file never falls
 * back to a previous route.
 */
enum class GpxSourceKind {
    /** `<trk>` / `<trkpt>` track points (recorded or planned). */
    TRACK,

    /** `<rte>` / `<rtept>` planned-route points. */
    ROUTE,

    /** Bare `<wpt>` waypoints used as the route line. */
    WAYPOINTS,
}

data class GpxRoute(
    /** Track/route name from the file, if present. */
    val name: String?,
    /** Route line points in file order, duplicates removed. */
    val points: List<GeoPoint>,
    /** Number of `<wpt>` elements in the file (may exceed the line). */
    val waypointCount: Int,
    val sourceKind: GpxSourceKind,
    /** Sum of segment distances along [points], in metres. */
    val distanceMeters: Double,
) {
    val start: GeoPoint get() = points.first()
    val end: GeoPoint get() = points.last()

    /** Existing transfer shape; duration is unknown for GPX. */
    fun toRoute(): Route = Route(points, distanceMeters, 0.0)

    /**
     * Points simplified for the watch budget. Very large files
     * are first downsampled evenly (endpoints kept) so the
     * Douglas-Peucker pass stays bounded, then simplified to
     * [MAX_WATCH_POINTS]; start and end always survive, which
     * the acceptance criteria require.
     */
    fun simplifiedForWatch(): List<GeoPoint> =
        simplifyGpxPoints(points)

    companion object {
        const val MAX_WATCH_POINTS = 200
        const val PRESIMPLIFY_POINTS = 4_000

        fun simplifyGpxPoints(
            points: List<GeoPoint>,
            maxPoints: Int = MAX_WATCH_POINTS,
        ): List<GeoPoint> {
            require(points.size >= 2) { "GPX route needs at least 2 points" }
            val bounded = if (points.size <= PRESIMPLIFY_POINTS) {
                points
            } else {
                (0 until PRESIMPLIFY_POINTS).map { i ->
                    points[
                        (i.toLong() * (points.size - 1) /
                            (PRESIMPLIFY_POINTS - 1)).toInt()
                    ]
                }
            }
            // 5 m tolerance keeps trail switchbacks better than
            // the 10 m road-route default while the point cap
            // still bounds the transfer.
            val simplified = PolylineSimplifier.simplify(
                bounded,
                toleranceMeters = 5.0,
                maxPoints = maxPoints,
            )
            // Douglas-Peucker keeps endpoints, but pin them
            // explicitly so the guarantee does not depend on
            // the simplifier's internals.
            return simplified.toMutableList().apply {
                this[0] = points.first()
                this[lastIndex] = points.last()
            }
        }
    }
}

object GpxParser {

    /** Files larger than this are rejected before parsing. */
    const val MAX_FILE_BYTES = 10 * 1024 * 1024

    /** Parsed point elements beyond this are rejected. */
    const val MAX_POINT_ELEMENTS = 200_000

    private val GPX_ROOT = Regex("""<([A-Za-z_][\w.-]*:)?gpx[\s>]""")
    private val POINT_TAG = Regex(
        """<([A-Za-z_][\w.-]*:)?(trkpt|rtept|wpt)\b([^>]*)>""",
    )
    private val NAME_TAG = Regex(
        """<([A-Za-z_][\w.-]*:)?name[^>]*>([^<]*)</([A-Za-z_][\w.-]*:)?name\s*>""",
    )

    private fun attribute(attrs: String, name: String): String? {
        val pattern = Regex(
            """\b$name\s*=\s*(?:"([^"]*)"|'([^']*)')""",
        )
        val match = pattern.find(attrs) ?: return null
        return match.groupValues[1].ifEmpty { match.groupValues[2] }
    }

    /**
     * Parses [text] as GPX. Throws [IllegalArgumentException]
     * with a user-facing reason for anything unusable; callers
     * show the reason and send nothing.
     */
    fun parse(text: String): GpxRoute {
        val body = text.removePrefix("\uFEFF")
        require(body.isNotBlank()) { "GPX file is empty." }
        require(GPX_ROOT.containsMatchIn(body)) {
            "This file is not GPX (no <gpx> element). " +
                "Export the route as GPX and open that file."
        }

        val track = mutableListOf<GeoPoint>()
        val route = mutableListOf<GeoPoint>()
        val waypoints = mutableListOf<GeoPoint>()
        var elements = 0
        for (match in POINT_TAG.findAll(body)) {
            elements++
            require(elements <= MAX_POINT_ELEMENTS) {
                "GPX file has too many points " +
                    "(over $MAX_POINT_ELEMENTS); split or simplify it first."
            }
            val tag = match.groupValues[2]
            val attrs = match.groupValues[3]
            val latText = attribute(attrs, "lat")
            val lonText = attribute(attrs, "lon")
            val lat = latText?.toDoubleOrNull()
            val lon = lonText?.toDoubleOrNull()
            require(lat != null && lon != null) {
                "GPX <$tag> point is missing a valid lat/lon; " +
                    "the file looks broken, so nothing was sent."
            }
            val point = try {
                GeoPoint(lat, lon)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException(
                    "GPX <$tag> point is out of range " +
                        "(lat=$latText, lon=$lonText); nothing was sent.",
                )
            }
            when (tag) {
                "trkpt" -> track.add(point)
                "rtept" -> route.add(point)
                else -> waypoints.add(point)
            }
        }

        val (rawPoints, kind) = when {
            track.size >= 2 -> track to GpxSourceKind.TRACK
            route.size >= 2 -> route to GpxSourceKind.ROUTE
            waypoints.size >= 2 -> waypoints to GpxSourceKind.WAYPOINTS
            else -> throw IllegalArgumentException(
                "GPX file has no usable route line " +
                    "(track points: ${track.size}, route points: " +
                    "${route.size}, waypoints: ${waypoints.size}); " +
                    "at least 2 points are needed. Nothing was sent.",
            )
        }

        val points = rawPoints.filterIndexed { index, point ->
            index == 0 || point != rawPoints[index - 1]
        }
        require(points.size >= 2) {
            "GPX route points are all the same place; nothing was sent."
        }
        val distance = points.zipWithNext { a, b -> a.distanceMetersTo(b) }
            .sum()
        require(distance > 0.0) {
            "GPX route has zero length; nothing was sent."
        }

        return GpxRoute(
            name = extractName(body),
            points = points,
            waypointCount = waypoints.size,
            sourceKind = kind,
            distanceMeters = distance,
        )
    }

    private fun extractName(body: String): String? {
        val raw = NAME_TAG.find(body)?.groupValues?.get(2) ?: return null
        val decoded = raw
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
            .trim()
        return decoded.takeIf { it.isNotEmpty() }?.take(80)
    }

    /** One-line summary for the status text / picker. */
    fun summary(route: GpxRoute): String {
        val label = route.name ?: "GPX route"
        val km = route.distanceMeters / 1_000.0
        return String.format(
            java.util.Locale.US,
            "%s: %.1f km, %d points",
            label,
            km,
            route.points.size,
        )
    }
}
