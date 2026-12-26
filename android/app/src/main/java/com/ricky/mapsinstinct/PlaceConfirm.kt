package com.ricky.mapsinstinct

import kotlin.math.roundToInt

/**
 * Travel-mode segment on the place-search confirmation screen
 * (issue #150): walk / bicycle / motorbike. Switching the segment
 * re-computes the preview route with [routesTravelMode] and
 * pre-selects [defaultActivity] in the existing activity picker,
 * so the recording choice (run, hike, no recording, ...) stays
 * available exactly as in the share flow.
 */
enum class PlaceTravelMode(
    val label: String,
    val routesTravelMode: String,
    val defaultActivity: ActivityType,
) {
    WALK("徒歩", "WALK", ActivityType.WALK),
    BIKE("自転車", "BICYCLE", ActivityType.CYCLING),
    MOTO("バイク", "DRIVE", ActivityType.MOTORBIKE),
    ;

    companion object {
        /** Segment matching a remembered activity choice. */
        fun fromActivity(activityType: ActivityType): PlaceTravelMode =
            entries.firstOrNull {
                it.routesTravelMode == activityType.routesTravelMode
            } ?: WALK
    }
}

/** Human duration for the confirmation sheet, e.g. 約55分 / 約1時間5分. */
fun formatPlaceDuration(durationSeconds: Double): String {
    val minutes = (durationSeconds / 60.0).roundToInt()
    return when {
        minutes < 1 -> "約1分未満"
        minutes < 60 -> "約${minutes}分"
        minutes % 60 == 0 -> "約${minutes / 60}時間"
        else -> "約${minutes / 60}時間${minutes % 60}分"
    }
}

/** Distance + duration line under the destination name (#150). */
fun placeRouteSummary(route: Route): String =
    "${PlaceCandidate.formatDistance(route.distanceMeters)}" +
        "・${formatPlaceDuration(route.durationSeconds)}"

/**
 * One computed confirmation preview (issue #150): the Google route
 * line plus the OSM road lines around it. The preview is display
 * only; nothing here is persisted, and the actual send re-runs the
 * existing pipeline so it always routes from the freshest origin.
 */
data class PlacePreview(
    val mode: PlaceTravelMode,
    val origin: GeoPoint?,
    val route: Route?,
    val roads: List<RoadWay>,
    /** Why the route line is missing, when [route] is null. */
    val failureReason: String? = null,
) {
    /** Summary line for the bottom sheet in every preview state. */
    fun summaryText(destination: GeoPoint): String {
        if (route != null) return placeRouteSummary(route)
        if (origin == null) {
            return "現在地が分かるとルートと所要時間を表示します"
        }
        val straight = PlaceCandidate.formatDistance(
            origin.distanceMetersTo(destination),
        )
        return "直線で$straight" +
            (failureReason?.let { "・ルートを表示できませんでした" } ?: "")
    }
}
