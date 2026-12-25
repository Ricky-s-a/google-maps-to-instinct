package com.ricky.mapsinstinct

/**
 * Activity the watch records while navigating the route (issue #23).
 *
 * [code] is the wire value carried in the protocol version 2+ chunk
 * header (see [RoutePayload]); the watch maps it to a FIT
 * sport/sub-sport pair in ActivityRecorder.mc. Codes are append-only:
 * never renumber, so a watch app built against an older list still
 * interprets the codes it knows. [NONE] means navigation only, no
 * FIT recording on the watch.
 */
enum class ActivityType(val code: Int, val label: String) {
    NONE(0, "No recording"),
    WALK(1, "Walk"),
    RUN(2, "Run"),
    TRAIL_RUN(3, "Trail run"),
    HIKE(4, "Hike"),
    MOUNTAINEERING(5, "Mountaineering"),
    CYCLING(6, "Cycling"),
    ;

    /** Google Routes API travel mode for this activity (issue #54). */
    val routesTravelMode: String
        get() = if (this == CYCLING) "BICYCLE" else "WALK"

    companion object {
        /** Pre-selected in the share-time picker (issue #23). */
        val DEFAULT: ActivityType = WALK

        /** Picker order: recording types first, [NONE] last. */
        val PICKER_ORDER: List<ActivityType> = listOf(
            WALK, RUN, TRAIL_RUN, HIKE, MOUNTAINEERING, CYCLING, NONE,
        )

        /** Unknown codes fall back to [NONE]: never record unasked. */
        fun fromCode(code: Int): ActivityType =
            entries.firstOrNull { it.code == code } ?: NONE
    }
}
