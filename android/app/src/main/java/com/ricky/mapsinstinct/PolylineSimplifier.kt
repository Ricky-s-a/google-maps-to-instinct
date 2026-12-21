package com.ricky.mapsinstinct

import kotlin.math.abs
import kotlin.math.cos

/**
 * Douglas-Peucker simplification so the route fits the watch's small memory
 * and the Connect IQ message size. Tolerance is in meters.
 */
object PolylineSimplifier {

    fun simplify(points: List<GeoPoint>, toleranceMeters: Double = 10.0, maxPoints: Int = 200): List<GeoPoint> {
        if (points.size <= 2) return points
        var tolerance = toleranceMeters
        var result = douglasPeucker(points, tolerance)
        while (result.size > maxPoints && tolerance < 1_000.0) {
            tolerance *= 2
            result = douglasPeucker(points, tolerance)
        }
        return result
    }

    private fun douglasPeucker(points: List<GeoPoint>, toleranceMeters: Double): List<GeoPoint> {
        if (points.size <= 2) return points
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.lastIndex] = true
        simplifyRange(points, 0, points.lastIndex, toleranceMeters, keep)
        return points.filterIndexed { i, _ -> keep[i] }
    }

    private fun simplifyRange(
        points: List<GeoPoint>, start: Int, end: Int, toleranceMeters: Double, keep: BooleanArray,
    ) {
        if (end - start < 2) return
        var maxDist = 0.0
        var maxIndex = -1
        for (i in start + 1 until end) {
            val d = perpendicularMeters(points[i], points[start], points[end])
            if (d > maxDist) { maxDist = d; maxIndex = i }
        }
        if (maxDist > toleranceMeters && maxIndex > 0) {
            keep[maxIndex] = true
            simplifyRange(points, start, maxIndex, toleranceMeters, keep)
            simplifyRange(points, maxIndex, end, toleranceMeters, keep)
        }
    }

    // Local equirectangular projection around the segment; good enough at route scale.
    private fun perpendicularMeters(p: GeoPoint, a: GeoPoint, b: GeoPoint): Double {
        val metersPerDegLat = 111_320.0
        val metersPerDegLon = 111_320.0 * cos(Math.toRadians(a.lat))
        val ax = a.lon * metersPerDegLon; val ay = a.lat * metersPerDegLat
        val bx = b.lon * metersPerDegLon; val by = b.lat * metersPerDegLat
        val px = p.lon * metersPerDegLon; val py = p.lat * metersPerDegLat
        val dx = bx - ax; val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq == 0.0) return kotlin.math.hypot(px - ax, py - ay)
        val t = ((px - ax) * dx + (py - ay) * dy) / lenSq
        val cx = ax + t * dx; val cy = ay + t * dy
        return abs(kotlin.math.hypot(px - cx, py - cy))
    }
}
