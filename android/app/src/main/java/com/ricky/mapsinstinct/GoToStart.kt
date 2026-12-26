package com.ricky.mapsinstinct

/**
 * Go to start (issue #114): guide from the current position
 * to a GPX route's start point, then follow the GPX route.
 *
 * Design: the approach leg (Google Routes, current position
 * to the GPX start) and the GPX line are combined into ONE
 * route line and sent in ONE protocol version 3 transfer.
 * The watch therefore needs no protocol change and no phase
 * state: guidance, turn vibration and remaining distance run
 * continuously over the junction at the GPX start, and the
 * activity recording is started exactly once by that single
 * transfer -- it cannot be double-started at the junction,
 * which is the acceptance risk of a two-transfer design.
 * The junction point itself is preserved exactly (it is the
 * last approach point and the first GPX point), so arriving
 * at the start is where the line turns onto the trail.
 *
 * When the current position is already within
 * [NEAR_START_METERS] of the start, the approach leg is
 * omitted entirely: no Google Routes call, GPX only.
 *
 * Google-derived approach points are sent to the watch for
 * this navigation only, exactly like a normal Google-routed
 * share; nothing is persisted (issue #68 policy).
 */
object GoToStartPlanner {

    /** Within this distance of the start, guidance is omitted. */
    const val NEAR_START_METERS = 50.0

    /** Point budget split inside the usual 200-point route. */
    const val MAX_APPROACH_POINTS = 70
    const val MAX_GPX_POINTS_WITH_APPROACH = 130

    data class Plan(
        /** Combined route (distance = approach + GPX). */
        val route: Route,
        /** Simplified combined line for the watch. */
        val simplified: List<GeoPoint>,
        /** Index of the GPX start in [simplified]. */
        val junctionIndex: Int,
        /** Approach distance, 0 when omitted. */
        val approachDistanceMeters: Double,
        /** True when already near the start (GPX only). */
        val approachOmitted: Boolean,
    )

    fun isNearStart(origin: GeoPoint, gpx: GpxRoute): Boolean =
        origin.distanceMetersTo(gpx.start) <= NEAR_START_METERS

    /**
     * Builds the combined plan. [approach] is the Google
     * route from the current position to [GpxRoute.start];
     * pass null when [isNearStart] (or it is ignored then).
     * Throws with a user-facing reason when a far start has
     * no usable approach route -- callers send nothing rather
     * than silently dropping the guidance the user asked for.
     */
    fun plan(
        origin: GeoPoint,
        approach: Route?,
        gpx: GpxRoute,
    ): Plan {
        if (isNearStart(origin, gpx)) {
            val simplified = gpx.simplifiedForWatch()
            return Plan(
                route = gpx.toRoute(),
                simplified = simplified,
                junctionIndex = 0,
                approachDistanceMeters = 0.0,
                approachOmitted = true,
            )
        }
        require(approach != null && approach.points.size >= 2) {
            "No route to the GPX start point was found. " +
                "Nothing was sent; open the GPX again and " +
                "choose \"Send GPX route only\" to skip guidance."
        }
        val approachSimplified = PolylineSimplifier.simplify(
            approach.points,
            toleranceMeters = 10.0,
            maxPoints = MAX_APPROACH_POINTS,
        ).toMutableList().apply {
            // Pin the junction exactly on the GPX start even
            // if the Routes polyline ends a few metres off.
            this[lastIndex] = gpx.start
        }
        val gpxSimplified = GpxRoute.simplifyGpxPoints(
            gpx.points,
            maxPoints = MAX_GPX_POINTS_WITH_APPROACH,
        )
        val combined = approachSimplified + gpxSimplified.drop(1)
        return Plan(
            route = Route(
                points = combined,
                distanceMeters =
                    approach.distanceMeters + gpx.distanceMeters,
                durationSeconds = approach.durationSeconds,
            ),
            simplified = combined,
            junctionIndex = approachSimplified.lastIndex,
            approachDistanceMeters = approach.distanceMeters,
            approachOmitted = false,
        )
    }
}
