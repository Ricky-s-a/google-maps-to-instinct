package com.ricky.mapsinstinct

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Route(val points: List<GeoPoint>, val distanceMeters: Double, val durationSeconds: Double)

/**
 * Walking route from the Google Routes API (Compute Routes).
 *
 * The API key is supplied by the caller from BuildConfig, which Gradle
 * fills from the gitignored android/secrets.properties. Never hard-code
 * or commit the key. Free tier is 10,000 requests/month, which is far
 * above personal use (one request per shared destination, no retries).
 */
class GoogleRoutesRouter(
    private val apiKey: String,
    private val endpoint: String = "https://routes.googleapis.com/directions/v2:computeRoutes",
) {
    /** Blocking; call from a background thread. */
    fun fetchRoute(from: GeoPoint, to: GeoPoint): Route {
        check(apiKey.isNotBlank()) {
            "Google Routes API key is not set. Copy android/secrets.properties.example " +
                "to android/secrets.properties and fill in GOOGLE_ROUTES_API_KEY."
        }
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10_000
        conn.readTimeout = 15_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("X-Goog-Api-Key", apiKey)
        conn.setRequestProperty(
            "X-Goog-FieldMask",
            "routes.distanceMeters,routes.duration,routes.polyline.encodedPolyline",
        )
        try {
            conn.outputStream.use { it.write(buildRequestBody(from, to).toByteArray()) }
            val code = conn.responseCode
            if (code != 200) {
                val detail = conn.errorStream?.bufferedReader()?.use { it.readText() }
                    ?.take(300).orEmpty()
                error("Google Routes API HTTP $code: $detail")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return parseResponse(body)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        fun buildRequestBody(from: GeoPoint, to: GeoPoint): String {
            fun waypoint(point: GeoPoint) = JSONObject().put(
                "location",
                JSONObject().put(
                    "latLng",
                    JSONObject()
                        .put("latitude", point.lat)
                        .put("longitude", point.lon),
                ),
            )
            return JSONObject()
                .put("origin", waypoint(from))
                .put("destination", waypoint(to))
                .put("travelMode", "WALK")
                .put("polylineQuality", "HIGH_QUALITY")
                .put("units", "METRIC")
                .toString()
        }

        fun parseResponse(json: String): Route {
            val routes = JSONObject(json).optJSONArray("routes")
            check(routes != null && routes.length() > 0) { "Google Routes API returned no route" }
            val route = routes.getJSONObject(0)
            val encoded = route.getJSONObject("polyline").getString("encodedPolyline")
            return Route(
                points = decodePolyline(encoded),
                distanceMeters = route.getDouble("distanceMeters"),
                durationSeconds = parseDurationSeconds(route.getString("duration")),
            )
        }

        /** Routes API durations look like "3600s" (possibly fractional). */
        fun parseDurationSeconds(duration: String): Double =
            duration.removeSuffix("s").toDouble()

        /** Decodes a Google encoded polyline into points. */
        fun decodePolyline(encoded: String): List<GeoPoint> {
            val points = mutableListOf<GeoPoint>()
            var index = 0
            var latE5 = 0
            var lonE5 = 0
            fun nextDelta(): Int {
                var result = 0
                var shift = 0
                while (true) {
                    check(index < encoded.length) { "Truncated encoded polyline" }
                    val byte = encoded[index++].code - 63
                    result = result or ((byte and 0x1f) shl shift)
                    shift += 5
                    if (byte < 0x20) break
                }
                return if (result and 1 != 0) (result shr 1).inv() else result shr 1
            }
            while (index < encoded.length) {
                latE5 += nextDelta()
                lonE5 += nextDelta()
                points.add(GeoPoint(lat = latE5 / 1e5, lon = lonE5 / 1e5))
            }
            return points
        }
    }
}
