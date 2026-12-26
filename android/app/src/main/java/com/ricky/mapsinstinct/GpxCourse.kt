package com.ricky.mapsinstinct

import java.util.Locale

/**
 * GPX 1.1 course generation for the Garmin Connect hand-off
 * (issue #50, plan A).
 *
 * Instead of recording in the watch app (which hit a real-device
 * save failure, issue #23), the route is written as a GPX track
 * and handed to Garmin Connect, where the user saves it as a
 * course, sends it to the watch, and starts a native activity.
 * Recording, saving and sync are then Garmin's job; the trade-off
 * is losing the road underlay (native navigation shows the route
 * line only). The existing watch-send flow stays as an option.
 *
 * Pure functions only, so the format is unit-tested without
 * Android. The file writing and intent live in MainActivity.
 */
object GpxCourse {

    /**
     * Builds a GPX 1.1 document with a single track. Garmin
     * Connect imports a track GPX as a course; the course type
     * (Walk/Hike/...) is chosen by the user in Garmin Connect, so
     * no activity type is baked in here.
     *
     * [createdAtIso8601] is optional metadata (e.g.
     * "2026-12-22T23:41:00Z"); track points carry no timestamps
     * because this is a planned course, not a recorded activity.
     */
    fun buildGpx(
        name: String,
        points: List<GeoPoint>,
        createdAtIso8601: String? = null,
    ): String {
        require(points.size >= 2) {
            "A course needs at least 2 points, got ${points.size}"
        }
        val escapedName = escapeXml(name)
        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine(
                """<gpx version="1.1" creator="Maps to Instinct" """ +
                    """xmlns="http://www.topografix.com/GPX/1/1">""",
            )
            appendLine("  <metadata>")
            appendLine("    <name>$escapedName</name>")
            if (createdAtIso8601 != null) {
                appendLine("    <time>${escapeXml(createdAtIso8601)}</time>")
            }
            appendLine("  </metadata>")
            appendLine("  <trk>")
            appendLine("    <name>$escapedName</name>")
            appendLine("    <trkseg>")
            for (point in points) {
                appendLine(
                    """      <trkpt lat="${formatCoordinate(point.lat)}" """ +
                        """lon="${formatCoordinate(point.lon)}"/>""",
                )
            }
            appendLine("    </trkseg>")
            appendLine("  </trk>")
            appendLine("</gpx>")
        }
    }

    /**
     * File name for the generated GPX. Devices distinguish courses
     * by the first 15 characters of the name, so [uniquePrefix]
     * (a timestamp like "1222-2345") goes first and the readable
     * [name] follows; characters that are unsafe in file names or
     * course names are replaced with '-'.
     */
    fun fileName(uniquePrefix: String, name: String): String {
        val stem = listOf(uniquePrefix, name)
            .map { sanitize(it) }
            .filter { it.isNotEmpty() }
            .joinToString("-")
            .take(MAX_FILE_STEM_LENGTH)
            .trim('-')
        return "${stem.ifEmpty { "course" }}.gpx"
    }

    /** 7 decimal places is ~1 cm; Locale.US keeps '.' as separator. */
    internal fun formatCoordinate(value: Double): String =
        String.format(Locale.US, "%.7f", value)

    internal fun escapeXml(text: String): String = buildString {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private fun sanitize(text: String): String =
        text.map { ch ->
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '-'
        }.joinToString("")
            .replace(Regex("-+"), "-")
            .trim('-')

    private const val MAX_FILE_STEM_LENGTH = 60
}
